package com.vdfk.unihook.hook.edge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class NativeCrxSelectorResolverTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void formatsStandardJniSymbolNames() {
        assertEquals("Java_J_N_VO", NativeCrxSelectorResolver.jniSymbolName("J.N", "VO"));
        assertEquals("Java_com_example_my_1pkg_do_1work",
                NativeCrxSelectorResolver.jniSymbolName("com.example.my_pkg", "do_work"));
    }

    @Test
    public void resolvesShiftedCrxSelectorFromElf64SwitchTable() throws IOException {
        File elf = temp.newFile("libchrome_sel1.so");
        writeFile(elf, buildSyntheticArm64Elf(/* crxCaseIndex= */ 1, /* minSelector= */ 0, /* useStub= */ false));
        assertEquals(1, NativeCrxSelectorResolver.resolveFromElf(elf, "Java_J_N_VO"));
    }

    @Test
    public void resolvesCrxSelectorThroughStubFromStoredApkEntry() throws IOException {
        byte[] elfBytes = buildSyntheticArm64Elf(/* crxCaseIndex= */ 0, /* minSelector= */ 0, /* useStub= */ true);
        File apk = temp.newFile("edge_synthetic.apk");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            ZipEntry entry = new ZipEntry("lib/arm64-v8a/libchrome.so");
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(elfBytes.length);
            entry.setCompressedSize(elfBytes.length);
            CRC32 crc = new CRC32();
            crc.update(elfBytes);
            entry.setCrc(crc.getValue());
            zip.putNextEntry(entry);
            zip.write(elfBytes);
            zip.closeEntry();
        }
        assertEquals(0, NativeCrxSelectorResolver.resolveFromApk(apk, "Java_J_N_VO"));
    }

    @Test
    public void resolvesSelectorWithNonZeroMinimumBase() throws IOException {
        File elf = temp.newFile("libchrome_min3.so");
        writeFile(elf, buildSyntheticArm64Elf(/* crxCaseIndex= */ 2, /* minSelector= */ 3, /* useStub= */ false));
        assertEquals(5, NativeCrxSelectorResolver.resolveFromElf(elf, "Java_J_N_VO"));
    }

    @Test
    public void failsLoudlyWhenNoCaseMatchesCrx() throws IOException {
        File elf = temp.newFile("libchrome_missing.so");
        writeFile(elf, buildSyntheticArm64Elf(/* crxCaseIndex= */ -1, /* minSelector= */ 0, /* useStub= */ false));
        assertThrows(IllegalStateException.class,
                () -> NativeCrxSelectorResolver.resolveFromElf(elf, "Java_J_N_VO"));
    }

    private static void writeFile(File file, byte[] bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    /**
     * Synthesizes a valid little-endian AArch64 ELF64 image with a 3-entry switch table inside Java_J_N_VO.
     * Layout:
     *   0x0000: ELF64 header (64B) + 2 PT_LOAD program headers (112B) + 3 section headers (192B)
     *   0x0200: .dynstr
     *   0x0300: .dynsym (2 entries: null + Java_J_N_VO)
     *   0x1000: .rodata (jump table @ 0x1000, ".crx\0" @ 0x1040, "other\0" @ 0x1060)
     *   0x2000: .text (Java_J_N_VO @ 0x2000, size 0x180)
     */
    private static byte[] buildSyntheticArm64Elf(int crxCaseIndex, int minSelector, boolean useStub) {
        final int totalSize = 0x2400;
        byte[] image = new byte[totalSize];
        ByteBuffer buf = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);

        final int phoff = 0x40;
        final int shoff = 0x100;
        final int dynstrOff = 0x200;
        final int dynsymOff = 0x300;
        final int rodataOff = 0x1000;
        final int jumpTableVa = 0x1000;
        final int crxStrVa = 0x1040;
        final int otherStrVa = 0x1060;
        final int textOff = 0x2000;
        final int funcVa = 0x2000;
        final int funcSize = 0x180;

        // ELF64 header
        buf.put(0, (byte) 0x7F);
        buf.put(1, (byte) 'E');
        buf.put(2, (byte) 'L');
        buf.put(3, (byte) 'F');
        buf.put(4, (byte) 2); // ELFCLASS64
        buf.put(5, (byte) 1); // ELFDATA2LSB
        buf.put(6, (byte) 1); // EV_CURRENT
        buf.putShort(16, (short) 3); // ET_DYN
        buf.putShort(18, (short) 183); // EM_AARCH64
        buf.putInt(20, 1);
        buf.putLong(32, phoff);
        buf.putLong(40, shoff);
        buf.putShort(52, (short) 64);
        buf.putShort(54, (short) 56);
        buf.putShort(56, (short) 2); // phnum
        buf.putShort(58, (short) 64);
        buf.putShort(60, (short) 3); // shnum (null, .dynsym, .dynstr)
        buf.putShort(62, (short) 0);

        // PT_LOAD #0: PF_R [0x0000 .. 0x2000)
        putPhdr(buf, phoff, 1, 4, 0, 0, 0x2000);
        // PT_LOAD #1: PF_R|PF_X [0x2000 .. 0x2400)
        putPhdr(buf, phoff + 56, 1, 5, textOff, textOff, 0x400);

        // Section #1: SHT_DYNSYM (type=11), linked to section #2 (.dynstr)
        putShdr(buf, shoff + 64, 11, dynsymOff, 48, 2);
        // Section #2: SHT_STRTAB (type=3)
        putShdr(buf, shoff + 128, 3, dynstrOff, 64, 0);

        // .dynstr: "\0Java_J_N_VO\0"
        byte[] symName = "Java_J_N_VO".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(symName, 0, image, dynstrOff + 1, symName.length);

        // .dynsym entry #1
        int symPos = dynsymOff + 24;
        buf.putInt(symPos, 1); // st_name
        buf.put(symPos + 4, (byte) 0x12); // STB_GLOBAL | STT_FUNC
        buf.putLong(symPos + 8, funcVa);
        buf.putLong(symPos + 16, funcSize);

        // .rodata strings
        System.arraycopy(".crx\0".getBytes(StandardCharsets.US_ASCII), 0, image, crxStrVa, 5);
        System.arraycopy("other\0".getBytes(StandardCharsets.US_ASCII), 0, image, otherStrVa, 6);

        // Build Java_J_N_VO prologue & switch dispatch at 0x2000
        int pc = funcVa;
        if (minSelector > 0) {
            buf.putInt(pc, encodeSubImm32(8, 2, minSelector));
            pc += 4;
            buf.putInt(pc, encodeCmpImm32(8, 2)); // valid 0..2
            pc += 4;
        } else {
            buf.putInt(pc, encodeCmpImm32(2, 2)); // valid 0..2
            pc += 4;
        }
        buf.putInt(pc, encodeBHi(pc, funcVa + funcSize - 4));
        pc += 4;
        buf.putInt(pc, encodeAdrp(9, pc, jumpTableVa));
        pc += 4;
        buf.putInt(pc, encodeAddImm64(9, 9, jumpTableVa & 0xFFF));
        pc += 4;
        int adrBaseVa = pc;
        buf.putInt(pc, encodeAdr(10, pc, adrBaseVa));
        pc += 4;
        buf.putInt(pc, encodeLdrsw(11, 9, 8));
        pc += 4;
        buf.putInt(pc, encodeAddReg64(10, 10, 11));
        pc += 4;
        buf.putInt(pc, encodeBr(10));
        pc += 4;

        // Place 3 cases (optionally with an initial stub for case 0)
        int[] caseTargets = new int[3];
        int bodyBase = funcVa + 0x80;
        for (int i = 0; i < 3; i++) {
            int bodyVa = bodyBase + i * 0x20;
            if (useStub && i == 0) {
                int stubVa = pc;
                buf.putInt(stubVa, 0xD503249F); // BTI j
                buf.putInt(stubVa + 4, encodeB(stubVa + 4, bodyVa));
                caseTargets[i] = stubVa;
                pc += 8;
            } else {
                caseTargets[i] = bodyVa;
            }
            int strVa = (i == crxCaseIndex) ? crxStrVa : otherStrVa;
            buf.putInt(bodyVa, encodeAdrp(1, bodyVa, strVa));
            buf.putInt(bodyVa + 4, encodeAddImm64(1, 1, strVa & 0xFFF));
            buf.putInt(bodyVa + 8, 0xD65F03C0); // RET
        }
        buf.putInt(funcVa + funcSize - 4, 0xD65F03C0); // default RET

        // Fill jump table int32 offsets relative to adrBaseVa
        for (int i = 0; i < 3; i++) {
            buf.putInt(rodataOff + i * 4, caseTargets[i] - adrBaseVa);
        }
        return image;
    }

    private static void putPhdr(ByteBuffer buf, int off, int type, int flags, long offset, long vaddr, long filesz) {
        buf.putInt(off, type);
        buf.putInt(off + 4, flags);
        buf.putLong(off + 8, offset);
        buf.putLong(off + 16, vaddr);
        buf.putLong(off + 24, vaddr);
        buf.putLong(off + 32, filesz);
        buf.putLong(off + 40, filesz);
        buf.putLong(off + 48, 0x1000);
    }

    private static void putShdr(ByteBuffer buf, int off, int type, long offset, long size, int link) {
        buf.putInt(off + 4, type);
        buf.putLong(off + 16, offset);
        buf.putLong(off + 24, offset);
        buf.putLong(off + 32, size);
        buf.putInt(off + 40, link);
    }

    private static int encodeSubImm32(int rd, int rn, int imm12) {
        return 0x51000000 | ((imm12 & 0xFFF) << 10) | ((rn & 0x1F) << 5) | (rd & 0x1F);
    }

    private static int encodeCmpImm32(int rn, int imm12) {
        return 0x7100001F | ((imm12 & 0xFFF) << 10) | ((rn & 0x1F) << 5);
    }

    private static int encodeBHi(int pc, int target) {
        int imm19 = (target - pc) >> 2;
        return 0x54000008 | ((imm19 & 0x7FFFF) << 5);
    }

    private static int encodeB(int pc, int target) {
        int imm26 = (target - pc) >> 2;
        return 0x14000000 | (imm26 & 0x3FFFFFF);
    }

    private static int encodeAdrp(int rd, int pc, int target) {
        int pages = ((target & ~0xFFF) - (pc & ~0xFFF)) >> 12;
        return 0x90000000 | ((pages & 0x3) << 29) | (((pages >>> 2) & 0x7FFFF) << 5) | (rd & 0x1F);
    }

    private static int encodeAdr(int rd, int pc, int target) {
        int delta = target - pc;
        return 0x10000000 | ((delta & 0x3) << 29) | (((delta >>> 2) & 0x7FFFF) << 5) | (rd & 0x1F);
    }

    private static int encodeAddImm64(int rd, int rn, int imm12) {
        return 0x91000000 | ((imm12 & 0xFFF) << 10) | ((rn & 0x1F) << 5) | (rd & 0x1F);
    }

    private static int encodeLdrsw(int rt, int rn, int rm) {
        return 0xB8A07800 | ((rm & 0x1F) << 16) | ((rn & 0x1F) << 5) | (rt & 0x1F);
    }

    private static int encodeAddReg64(int rd, int rn, int rm) {
        return 0x8B000000 | ((rm & 0x1F) << 16) | ((rn & 0x1F) << 5) | (rd & 0x1F);
    }

    private static int encodeBr(int rn) {
        return 0xD61F0000 | ((rn & 0x1F) << 5);
    }
}
