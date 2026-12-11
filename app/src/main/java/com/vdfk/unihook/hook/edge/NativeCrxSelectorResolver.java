package com.vdfk.unihook.hook.edge;

import android.content.pm.ApplicationInfo;
import com.vdfk.unihook.hook.core.ApkCodePaths;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Resolves the CRX-install integer selector inside Chromium's JNI Zero dispatcher (e.g. Java_J_N_VO)
 * directly from Edge's arm64 native library so selector shifts across Edge updates do not break sideloading.
 */
final class NativeCrxSelectorResolver {
    private static final int EM_AARCH64 = 183;
    private static final int PT_LOAD = 1;
    private static final int SHT_DYNSYM = 11;
    private static final int MAX_CASE_SCAN_BYTES = 0x400;
    private static final long MIN_BROWSER_LIB_BYTES = 10L * 1024L * 1024L;
    private static final String CRX_EXTENSION = ".crx";

    private NativeCrxSelectorResolver() {}

    static String jniSymbolName(String className, String methodName) {
        return "Java_" + escapeJni(className).replace('.', '_') + "_" + escapeJni(methodName);
    }

    static int resolve(ApplicationInfo info, String nativeClassName, String nativeMethodName) throws IOException {
        if (info == null) throw new IOException("ApplicationInfo unavailable");
        String symbol = jniSymbolName(nativeClassName, nativeMethodName);
        List<String> diagnostics = new ArrayList<>();

        if (info.nativeLibraryDir != null && !info.nativeLibraryDir.isEmpty()) {
            File dir = new File(info.nativeLibraryDir);
            File[] files = dir.listFiles();
            if (files != null) {
                Arrays.sort(files, (a, b) -> Integer.compare(libPriority(a.getName()), libPriority(b.getName())));
                for (File file : files) {
                    if (!file.isFile() || !file.getName().endsWith(".so")) continue;
                    if (libPriority(file.getName()) > 2 && file.length() < MIN_BROWSER_LIB_BYTES) continue;
                    try {
                        Integer found = tryResolveFromElf(file, symbol);
                        if (found != null) return found;
                    } catch (IOException | RuntimeException error) {
                        diagnostics.add(file.getName() + ": " + error.getMessage());
                    }
                }
            }
        }

        for (String apkPath : ApkCodePaths.collect(info)) {
            File apkFile = new File(apkPath);
            if (!apkFile.isFile()) continue;
            try {
                Integer found = tryResolveFromApk(apkFile, symbol);
                if (found != null) return found;
            } catch (IOException | RuntimeException error) {
                diagnostics.add(apkFile.getName() + ": " + error.getMessage());
            }
        }

        throw new IllegalStateException(
                "Unable to resolve CRX selector for " + symbol + " from native libraries; details=" + diagnostics);
    }

    static int resolveFromApk(File apkFile, String jniSymbol) throws IOException {
        Integer found = tryResolveFromApk(apkFile, jniSymbol);
        if (found == null) throw new IllegalStateException("Symbol " + jniSymbol + " not found in " + apkFile);
        return found;
    }

    static int resolveFromElf(File elfFile, String jniSymbol) throws IOException {
        Integer found = tryResolveFromElf(elfFile, jniSymbol);
        if (found == null) throw new IllegalStateException("Symbol " + jniSymbol + " not found in " + elfFile);
        return found;
    }

    private static Integer tryResolveFromElf(File elfFile, String jniSymbol) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(elfFile, "r")) {
            return resolveFromSlice(new SliceReader(raf, 0L, raf.length()), jniSymbol);
        }
    }

    private static Integer tryResolveFromApk(File apkFile, String jniSymbol) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(apkFile, "r")) {
            List<StoredEntry> entries = findStoredArm64Libs(raf);
            entries.sort((a, b) -> Integer.compare(libPriority(a.baseName), libPriority(b.baseName)));
            for (StoredEntry entry : entries) {
                if (libPriority(entry.baseName) > 2 && entry.size < MIN_BROWSER_LIB_BYTES) continue;
                Integer found = resolveFromSlice(new SliceReader(raf, entry.dataOffset, entry.size), jniSymbol);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static int libPriority(String fileName) {
        if ("libchrome.so".equals(fileName)) return 0;
        if ("libmonochrome_64.so".equals(fileName)) return 1;
        if ("libmonochrome.so".equals(fileName)) return 2;
        return 3;
    }

    private static String escapeJni(String name) {
        return name.replace("_", "_1");
    }

    private static Integer resolveFromSlice(SliceReader reader, String jniSymbol) throws IOException {
        if (reader.length < 64) return null;
        ByteBuffer ehdr = reader.readBuffer(0, 64);
        if (ehdr.get(0) != 0x7F || ehdr.get(1) != 'E' || ehdr.get(2) != 'L' || ehdr.get(3) != 'F') return null;
        if (ehdr.get(4) != 2 || ehdr.get(5) != 1) return null; // ELFCLASS64, little-endian
        int machine = ehdr.getShort(18) & 0xFFFF;
        if (machine != EM_AARCH64) return null;

        long phoff = ehdr.getLong(32);
        long shoff = ehdr.getLong(40);
        int phentsize = ehdr.getShort(54) & 0xFFFF;
        int phnum = ehdr.getShort(56) & 0xFFFF;
        int shentsize = ehdr.getShort(58) & 0xFFFF;
        int shnum = ehdr.getShort(60) & 0xFFFF;
        if (shoff <= 0 || shentsize < 64 || shnum <= 0) return null;

        List<Segment> loadSegments = new ArrayList<>();
        if (phoff > 0 && phentsize >= 56 && phnum > 0) {
            ByteBuffer phbuf = reader.readBuffer(phoff, phnum * phentsize);
            for (int i = 0; i < phnum; i++) {
                int base = i * phentsize;
                int type = phbuf.getInt(base);
                if (type != PT_LOAD) continue;
                int flags = phbuf.getInt(base + 4);
                long offset = phbuf.getLong(base + 8);
                long vaddr = phbuf.getLong(base + 16);
                long filesz = phbuf.getLong(base + 32);
                loadSegments.add(new Segment(vaddr, offset, filesz, flags));
            }
        }

        ByteBuffer shbuf = reader.readBuffer(shoff, shnum * shentsize);
        long dynsymOff = -1;
        long dynsymSize = 0;
        int dynstrIndex = -1;
        for (int i = 0; i < shnum; i++) {
            int base = i * shentsize;
            int type = shbuf.getInt(base + 4);
            if (type == SHT_DYNSYM) {
                dynsymOff = shbuf.getLong(base + 24);
                dynsymSize = shbuf.getLong(base + 32);
                dynstrIndex = shbuf.getInt(base + 40);
                break;
            }
        }
        if (dynsymOff < 0 || dynsymSize < 24 || dynstrIndex < 0 || dynstrIndex >= shnum) return null;

        int strBase = dynstrIndex * shentsize;
        long dynstrOff = shbuf.getLong(strBase + 24);
        long dynstrSize = shbuf.getLong(strBase + 32);
        if (dynstrOff < 0 || dynstrSize <= 0 || dynstrSize > 16L * 1024L * 1024L) return null;

        byte[] dynstr = reader.readBytes(dynstrOff, (int) dynstrSize);
        ByteBuffer dynsym = reader.readBuffer(dynsymOff, (int) dynsymSize);
        int symCount = (int) (dynsymSize / 24);

        long funcVa = -1;
        long funcSize = 0;
        String overloadedPrefix = jniSymbol + "__";
        for (int i = 0; i < symCount; i++) {
            int pos = i * 24;
            int nameOff = dynsym.getInt(pos);
            long value = dynsym.getLong(pos + 8);
            long size = dynsym.getLong(pos + 16);
            if (value == 0 || size <= 0 || nameOff < 0 || nameOff >= dynstr.length) continue;
            String name = readNullTerminated(dynstr, nameOff);
            if (jniSymbol.equals(name) || name.startsWith(overloadedPrefix)) {
                funcVa = value;
                funcSize = size;
                if (jniSymbol.equals(name)) break;
            }
        }
        if (funcVa < 0 || funcSize <= 0) return null;

        ElfView elf = new ElfView(reader, loadSegments);
        SwitchTable table = parseSwitchTable(elf, funcVa, funcSize);
        return locateCrxSelector(elf, funcVa, funcSize, table);
    }

    private static SwitchTable parseSwitchTable(ElfView elf, long funcVa, long funcSize) throws IOException {
        int scanBytes = (int) Math.min(funcSize, 256);
        ByteBuffer code = elf.readAtVa(funcVa, scanBytes);
        int insnCount = scanBytes / 4;

        long[] regAddr = new long[32];
        boolean[] regAddrKnown = new boolean[32];
        int minSelector = 0;
        int entryCount = -1;
        int lastCmpImm = -1;

        int tableReg = -1;
        int offReg = -1;
        int entryBytes = 0;
        boolean entrySigned = true;

        int baseReg = -1;
        int targetReg = -1;
        int shift = 0;

        for (int i = 0; i < insnCount; i++) {
            long pc = funcVa + i * 4L;
            int insn = code.getInt(i * 4);

            // ADRP Xd, label
            if ((insn & 0x9F000000) == 0x90000000) {
                int rd = insn & 0x1F;
                long imm = (((long) ((insn >>> 5) & 0x7FFFF)) << 2) | ((insn >>> 29) & 0x3);
                if ((imm & (1L << 20)) != 0) imm -= (1L << 21);
                regAddr[rd] = (pc & ~0xFFFL) + (imm << 12);
                regAddrKnown[rd] = true;
                continue;
            }
            // ADR Xd, label
            if ((insn & 0x9F000000) == 0x10000000) {
                int rd = insn & 0x1F;
                long imm = (((long) ((insn >>> 5) & 0x7FFFF)) << 2) | ((insn >>> 29) & 0x3);
                if ((imm & (1L << 20)) != 0) imm -= (1L << 21);
                regAddr[rd] = pc + imm;
                regAddrKnown[rd] = true;
                continue;
            }
            // ADD Xd, Xn, #imm12
            if ((insn & 0xFF800000) == 0x91000000) {
                int rd = insn & 0x1F;
                int rn = (insn >>> 5) & 0x1F;
                int imm = ((insn >>> 10) & 0xFFF) << (12 * ((insn >>> 22) & 1));
                if (rn != 31 && regAddrKnown[rn]) {
                    regAddr[rd] = regAddr[rn] + imm;
                    regAddrKnown[rd] = true;
                } else {
                    regAddrKnown[rd] = false;
                }
                continue;
            }
            // SUB / SUBS Wd, Wn, #imm12 (with W2 as JNI jint selector argument)
            if ((insn & 0xDF800000) == 0x51000000) {
                int rd = insn & 0x1F;
                int rn = (insn >>> 5) & 0x1F;
                int imm = ((insn >>> 10) & 0xFFF) << (12 * ((insn >>> 22) & 1));
                if (rd == 31) {
                    // CMP Wn, #imm12 (SUBS WZR, Wn, #imm12)
                    lastCmpImm = imm;
                } else if (rn == 2 && entryCount < 0) {
                    minSelector = imm;
                }
                continue;
            }
            // B.cond after CMP
            if ((insn & 0xFF000010) == 0x54000000 && lastCmpImm >= 0 && entryCount < 0) {
                int cond = insn & 0xF;
                if (cond == 8) { // B.HI: unsigned > lastCmpImm -> valid [0..lastCmpImm]
                    entryCount = lastCmpImm + 1;
                } else if (cond == 2) { // B.HS/B.CS: unsigned >= lastCmpImm -> valid [0..lastCmpImm-1]
                    entryCount = lastCmpImm;
                }
                continue;
            }
            // LDRSW Xt, [Xn, Xm, LSL #2]
            if ((insn & 0xFFE0EC00) == 0xB8A06800) {
                offReg = insn & 0x1F;
                tableReg = (insn >>> 5) & 0x1F;
                entryBytes = 4;
                entrySigned = true;
                continue;
            }
            // LDRH Wt, [Xn, Xm, LSL #1]
            if ((insn & 0xFFE0EC00) == 0x78606800) {
                offReg = insn & 0x1F;
                tableReg = (insn >>> 5) & 0x1F;
                entryBytes = 2;
                entrySigned = false;
                continue;
            }
            // LDRSH Xt/Wt, [Xn, Xm, LSL #1]
            if ((insn & 0xFFA0EC00) == 0x78A06800) {
                offReg = insn & 0x1F;
                tableReg = (insn >>> 5) & 0x1F;
                entryBytes = 2;
                entrySigned = true;
                continue;
            }
            // LDRB Wt, [Xn, Xm]
            if ((insn & 0xFFE0EC00) == 0x38606800) {
                offReg = insn & 0x1F;
                tableReg = (insn >>> 5) & 0x1F;
                entryBytes = 1;
                entrySigned = false;
                continue;
            }
            // LDRSB Xt/Wt, [Xn, Xm]
            if ((insn & 0xFFA0EC00) == 0x38A06800) {
                offReg = insn & 0x1F;
                tableReg = (insn >>> 5) & 0x1F;
                entryBytes = 1;
                entrySigned = true;
                continue;
            }
            // ADD Xd, Xn, Xm, LSL #imm
            if ((insn & 0xFF200000) == 0x8B000000 && offReg >= 0) {
                int rd = insn & 0x1F;
                int rn = (insn >>> 5) & 0x1F;
                int rm = (insn >>> 16) & 0x1F;
                int imm = (insn >>> 10) & 0x3F;
                if (rm == offReg && regAddrKnown[rn]) {
                    baseReg = rn;
                    targetReg = rd;
                    shift = imm;
                } else if (rn == offReg && imm == 0 && regAddrKnown[rm]) {
                    baseReg = rm;
                    targetReg = rd;
                    shift = 0;
                }
                continue;
            }
            // ADD Xd, Xn, Wm, <ext> #imm
            if ((insn & 0xFFE00000) == 0x8B200000 && offReg >= 0) {
                int rd = insn & 0x1F;
                int rn = (insn >>> 5) & 0x1F;
                int rm = (insn >>> 16) & 0x1F;
                int imm = (insn >>> 10) & 0x7;
                if (rm == offReg && regAddrKnown[rn]) {
                    baseReg = rn;
                    targetReg = rd;
                    shift = imm;
                }
                continue;
            }
            // BR Xn
            if ((insn & 0xFFFFFC1F) == 0xD61F0000) {
                int rn = (insn >>> 5) & 0x1F;
                if (rn == targetReg && tableReg >= 0 && baseReg >= 0
                        && regAddrKnown[tableReg] && regAddrKnown[baseReg]
                        && entryCount > 0 && entryCount <= 4096 && entryBytes > 0) {
                    long tableVa = regAddr[tableReg];
                    long baseVa = regAddr[baseReg];
                    ByteBuffer raw = elf.readAtVa(tableVa, entryCount * entryBytes);
                    long[] targets = new long[entryCount];
                    for (int idx = 0; idx < entryCount; idx++) {
                        long delta;
                        if (entryBytes == 4) {
                            delta = raw.getInt(idx * 4);
                        } else if (entryBytes == 2) {
                            short v = raw.getShort(idx * 2);
                            delta = entrySigned ? v : (v & 0xFFFFL);
                        } else {
                            byte v = raw.get(idx);
                            delta = entrySigned ? v : (v & 0xFFL);
                        }
                        targets[idx] = baseVa + (delta << shift);
                    }
                    return new SwitchTable(minSelector, targets);
                }
                break;
            }
        }
        throw new IllegalStateException("ARM64 switch jump table not found in function at 0x" + Long.toHexString(funcVa));
    }

    private static int locateCrxSelector(ElfView elf, long funcVa, long funcSize, SwitchTable table) throws IOException {
        long funcEnd = funcVa + funcSize;
        int count = table.targets.length;
        long[] bodyStarts = new long[count];
        TreeSet<Long> boundaries = new TreeSet<>();
        boundaries.add(funcEnd);

        for (int i = 0; i < count; i++) {
            long target = table.targets[i];
            boundaries.add(target);
            long body = followCaseStub(elf, target, funcVa, funcEnd);
            bodyStarts[i] = body;
            boundaries.add(body);
        }

        // Pass 1: direct ".crx" string reference inside the case body (matches Edge 158 uniquely).
        LinkedHashSet<Integer> directMatches = new LinkedHashSet<>();
        Map<Integer, List<Long>> caseCalls = new HashMap<>();
        for (int i = 0; i < count; i++) {
            int selector = table.minSelector + i;
            long body = bodyStarts[i];
            if (body < funcVa || body >= funcEnd) continue;
            Long next = boundaries.higher(body);
            long end = Math.min(next != null ? next : funcEnd, body + MAX_CASE_SCAN_BYTES);
            ScanResult scan = scanBlock(elf, body, (int) (end - body));
            if (scan.strings.contains(CRX_EXTENSION)) {
                directMatches.add(selector);
            }
            if (!scan.calls.isEmpty()) {
                caseCalls.put(selector, scan.calls);
            }
        }
        if (directMatches.size() == 1) {
            return directMatches.iterator().next();
        }
        if (directMatches.size() > 1) {
            throw new IllegalStateException("Ambiguous direct CRX selectors in dispatcher: " + directMatches);
        }

        // Pass 2: if the C++ handler was not inlined into the switch body, inspect 1-level callees.
        LinkedHashSet<Integer> calleeMatches = new LinkedHashSet<>();
        for (Map.Entry<Integer, List<Long>> entry : caseCalls.entrySet()) {
            int checked = 0;
            for (long callee : entry.getValue()) {
                if (checked++ >= 6 || !elf.isExecutableVa(callee)) continue;
                ScanResult sub = scanBlock(elf, callee, MAX_CASE_SCAN_BYTES);
                if (sub.strings.contains(CRX_EXTENSION)) {
                    calleeMatches.add(entry.getKey());
                    break;
                }
            }
        }
        if (calleeMatches.size() == 1) {
            return calleeMatches.iterator().next();
        }
        throw new IllegalStateException(String.format(
                Locale.US,
                "Expected unique CRX selector in switch table (entries=%d), direct=%s, callee=%s",
                count,
                directMatches,
                calleeMatches));
    }

    private static long followCaseStub(ElfView elf, long target, long funcVa, long funcEnd) throws IOException {
        long current = target;
        for (int hop = 0; hop < 2; hop++) {
            if (current < funcVa || current >= funcEnd) return current;
            int bytes = (int) Math.min(48, funcEnd - current);
            ByteBuffer stub = elf.readAtVa(current, bytes);
            long jumped = -1;
            for (int i = 0; i < bytes / 4; i++) {
                int insn = stub.getInt(i * 4);
                if (insn == 0xD65F03C0) return current; // RET
                if ((insn & 0xFC000000) == 0x14000000) { // unconditional B
                    int imm = insn & 0x3FFFFFF;
                    if ((imm & (1 << 25)) != 0) imm -= (1 << 26);
                    long dest = current + i * 4L + imm * 4L;
                    if (dest >= funcVa && dest < funcEnd && dest != current) {
                        jumped = dest;
                    }
                    break;
                }
            }
            if (jumped < 0) return current;
            current = jumped;
        }
        return current;
    }

    private static ScanResult scanBlock(ElfView elf, long startVa, int maxBytes) throws IOException {
        if (maxBytes <= 0) return new ScanResult(Collections.emptySet(), Collections.emptyList());
        ByteBuffer code = elf.readAtVa(startVa, maxBytes);
        int count = maxBytes / 4;
        long[] regAddr = new long[32];
        boolean[] regKnown = new boolean[32];
        Set<String> strings = new HashSet<>();
        List<Long> calls = new ArrayList<>();

        for (int i = 0; i < count; i++) {
            long pc = startVa + i * 4L;
            int insn = code.getInt(i * 4);
            if (insn == 0xD65F03C0) break; // RET

            if ((insn & 0x9F000000) == 0x90000000) { // ADRP
                int rd = insn & 0x1F;
                long imm = (((long) ((insn >>> 5) & 0x7FFFF)) << 2) | ((insn >>> 29) & 0x3);
                if ((imm & (1L << 20)) != 0) imm -= (1L << 21);
                regAddr[rd] = (pc & ~0xFFFL) + (imm << 12);
                regKnown[rd] = true;
            } else if ((insn & 0x9F000000) == 0x10000000) { // ADR
                int rd = insn & 0x1F;
                long imm = (((long) ((insn >>> 5) & 0x7FFFF)) << 2) | ((insn >>> 29) & 0x3);
                if ((imm & (1L << 20)) != 0) imm -= (1L << 21);
                long addr = pc + imm;
                regAddr[rd] = addr;
                regKnown[rd] = true;
                String str = elf.readAsciiAtVa(addr, 64);
                if (str != null) strings.add(str);
            } else if ((insn & 0xFF800000) == 0x91000000) { // ADD Xd, Xn, #imm12
                int rd = insn & 0x1F;
                int rn = (insn >>> 5) & 0x1F;
                int imm = ((insn >>> 10) & 0xFFF) << (12 * ((insn >>> 22) & 1));
                if (rn != 31 && regKnown[rn]) {
                    long addr = regAddr[rn] + imm;
                    regAddr[rd] = addr;
                    regKnown[rd] = true;
                    String str = elf.readAsciiAtVa(addr, 64);
                    if (str != null) strings.add(str);
                } else {
                    regKnown[rd] = false;
                }
            } else if ((insn & 0x7C000000) == 0x14000000) { // B / BL
                int imm = insn & 0x3FFFFFF;
                if ((imm & (1 << 25)) != 0) imm -= (1 << 26);
                long dest = pc + imm * 4L;
                boolean isBl = (insn & 0x80000000) != 0;
                if (isBl || Math.abs(dest - startVa) > MAX_CASE_SCAN_BYTES) {
                    calls.add(dest);
                }
            }
        }
        return new ScanResult(strings, calls);
    }

    private static List<StoredEntry> findStoredArm64Libs(RandomAccessFile raf) throws IOException {
        long fileLen = raf.length();
        if (fileLen < 22) return Collections.emptyList();
        int searchLen = (int) Math.min(fileLen, 65557L);
        long searchStart = fileLen - searchLen;
        byte[] tail = new byte[searchLen];
        raf.seek(searchStart);
        raf.readFully(tail);

        int eocdPos = -1;
        for (int i = searchLen - 22; i >= 0; i--) {
            if (tail[i] == 0x50 && tail[i + 1] == 0x4B && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                int commentLen = (tail[i + 20] & 0xFF) | ((tail[i + 21] & 0xFF) << 8);
                if (i + 22 + commentLen == searchLen) {
                    eocdPos = i;
                    break;
                }
            }
        }
        if (eocdPos < 0) return Collections.emptyList();

        ByteBuffer eocd = ByteBuffer.wrap(tail, eocdPos, 22).slice().order(ByteOrder.LITTLE_ENDIAN);
        long cdSize = eocd.getInt(12) & 0xFFFFFFFFL;
        long cdOffset = eocd.getInt(16) & 0xFFFFFFFFL;

        // Handle ZIP64 EOCD if present.
        if ((cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) && eocdPos >= 20) {
            int locPos = eocdPos - 20;
            if (tail[locPos] == 0x50 && tail[locPos + 1] == 0x4B
                    && tail[locPos + 2] == 0x06 && tail[locPos + 3] == 0x07) {
                ByteBuffer loc = ByteBuffer.wrap(tail, locPos, 20).slice().order(ByteOrder.LITTLE_ENDIAN);
                long zip64EocdOff = loc.getLong(8);
                byte[] z64 = new byte[56];
                raf.seek(zip64EocdOff);
                raf.readFully(z64);
                ByteBuffer zbuf = ByteBuffer.wrap(z64).order(ByteOrder.LITTLE_ENDIAN);
                if (zbuf.getInt(0) == 0x06064B50) {
                    cdSize = zbuf.getLong(40);
                    cdOffset = zbuf.getLong(48);
                }
            }
        }
        if (cdOffset < 0 || cdSize <= 0 || cdOffset + cdSize > fileLen || cdSize > 32L * 1024L * 1024L) {
            return Collections.emptyList();
        }

        byte[] cdBytes = new byte[(int) cdSize];
        raf.seek(cdOffset);
        raf.readFully(cdBytes);
        ByteBuffer cd = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN);

        List<StoredEntry> out = new ArrayList<>();
        int pos = 0;
        while (pos + 46 <= cdBytes.length) {
            if (cd.getInt(pos) != 0x02014B50) break;
            int method = cd.getShort(pos + 10) & 0xFFFF;
            long compSize = cd.getInt(pos + 20) & 0xFFFFFFFFL;
            long uncompSize = cd.getInt(pos + 24) & 0xFFFFFFFFL;
            int nameLen = cd.getShort(pos + 28) & 0xFFFF;
            int extraLen = cd.getShort(pos + 30) & 0xFFFF;
            int commentLen = cd.getShort(pos + 32) & 0xFFFF;
            long localOff = cd.getInt(pos + 42) & 0xFFFFFFFFL;
            int nextPos = pos + 46 + nameLen + extraLen + commentLen;
            if (nextPos > cdBytes.length) break;

            if (method == 0 && nameLen > 0) {
                String name = new String(cdBytes, pos + 46, nameLen, StandardCharsets.UTF_8);
                if (name.startsWith("lib/arm64-v8a/") && name.endsWith(".so")) {
                    if (uncompSize == 0xFFFFFFFFL || compSize == 0xFFFFFFFFL || localOff == 0xFFFFFFFFL) {
                        long[] z64 = parseZip64Extra(cd, pos + 46 + nameLen, extraLen, uncompSize, compSize, localOff);
                        uncompSize = z64[0];
                        localOff = z64[2];
                    }
                    long dataOff = resolveLocalDataOffset(raf, localOff);
                    if (dataOff >= 0 && dataOff + uncompSize <= fileLen) {
                        String baseName = name.substring("lib/arm64-v8a/".length());
                        out.add(new StoredEntry(baseName, dataOff, uncompSize));
                    }
                }
            }
            pos = nextPos;
        }
        return out;
    }

    private static long[] parseZip64Extra(
            ByteBuffer cd, int extraStart, int extraLen, long uncompSize, long compSize, long localOff) {
        int pos = extraStart;
        int end = extraStart + extraLen;
        while (pos + 4 <= end) {
            int headerId = cd.getShort(pos) & 0xFFFF;
            int dataSize = cd.getShort(pos + 2) & 0xFFFF;
            pos += 4;
            if (headerId == 0x0001) {
                int cursor = pos;
                if (uncompSize == 0xFFFFFFFFL && cursor + 8 <= pos + dataSize) {
                    uncompSize = cd.getLong(cursor);
                    cursor += 8;
                }
                if (compSize == 0xFFFFFFFFL && cursor + 8 <= pos + dataSize) {
                    compSize = cd.getLong(cursor);
                    cursor += 8;
                }
                if (localOff == 0xFFFFFFFFL && cursor + 8 <= pos + dataSize) {
                    localOff = cd.getLong(cursor);
                }
                break;
            }
            pos += dataSize;
        }
        return new long[]{uncompSize, compSize, localOff};
    }

    private static long resolveLocalDataOffset(RandomAccessFile raf, long localOff) throws IOException {
        if (localOff < 0 || localOff + 30 > raf.length()) return -1;
        byte[] lfh = new byte[30];
        raf.seek(localOff);
        raf.readFully(lfh);
        ByteBuffer buf = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN);
        if (buf.getInt(0) != 0x04034B50) return -1;
        int nameLen = buf.getShort(26) & 0xFFFF;
        int extraLen = buf.getShort(28) & 0xFFFF;
        return localOff + 30L + nameLen + extraLen;
    }

    private static String readNullTerminated(byte[] data, int offset) {
        int end = offset;
        while (end < data.length && data[end] != 0) end++;
        return new String(data, offset, end - offset, StandardCharsets.UTF_8);
    }

    private record StoredEntry(String baseName, long dataOffset, long size) {}
    private record Segment(long vaddr, long offset, long filesz, int flags) {}
    private record SwitchTable(int minSelector, long[] targets) {}
    private record ScanResult(Set<String> strings, List<Long> calls) {}

    private static final class SliceReader {
        private final RandomAccessFile raf;
        private final long baseOffset;
        final long length;

        SliceReader(RandomAccessFile raf, long baseOffset, long length) {
            this.raf = raf;
            this.baseOffset = baseOffset;
            this.length = length;
        }

        byte[] readBytes(long offset, int count) throws IOException {
            if (offset < 0 || count < 0 || offset + count > length) {
                throw new IOException("Slice out of bounds: off=" + offset + ", count=" + count);
            }
            byte[] out = new byte[count];
            raf.seek(baseOffset + offset);
            raf.readFully(out);
            return out;
        }

        ByteBuffer readBuffer(long offset, int count) throws IOException {
            return ByteBuffer.wrap(readBytes(offset, count)).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private static final class ElfView {
        private final SliceReader reader;
        private final List<Segment> segments;

        ElfView(SliceReader reader, List<Segment> segments) {
            this.reader = reader;
            this.segments = segments;
        }

        long vaToOffset(long va) {
            for (Segment seg : segments) {
                if (va >= seg.vaddr && va < seg.vaddr + seg.filesz) {
                    return seg.offset + (va - seg.vaddr);
                }
            }
            return -1;
        }

        boolean isExecutableVa(long va) {
            for (Segment seg : segments) {
                if (va >= seg.vaddr && va < seg.vaddr + seg.filesz) {
                    return (seg.flags & 1) != 0; // PF_X
                }
            }
            return false;
        }

        ByteBuffer readAtVa(long va, int count) throws IOException {
            long off = vaToOffset(va);
            if (off < 0) throw new IOException("Unmapped VA: 0x" + Long.toHexString(va));
            int available = (int) Math.min(count, reader.length - off);
            if (available <= 0) throw new IOException("Empty read at VA: 0x" + Long.toHexString(va));
            return reader.readBuffer(off, available);
        }

        String readAsciiAtVa(long va, int maxLen) throws IOException {
            long off = vaToOffset(va);
            if (off < 0 || off >= reader.length) return null;
            int len = (int) Math.min(maxLen, reader.length - off);
            byte[] bytes = reader.readBytes(off, len);
            int end = 0;
            while (end < bytes.length && bytes[end] != 0) {
                int ch = bytes[end] & 0xFF;
                if (ch < 32 || ch >= 127) return null;
                end++;
            }
            if (end == 0 || end == bytes.length) return null;
            return new String(bytes, 0, end, StandardCharsets.US_ASCII);
        }
    }
}
