package com.vdfk.unihook.hook.edge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class DexNativeBridgeResolver {
    private static final String INT = "I";
    private static final String OBJECT = "Ljava/lang/Object;";
    private static final String VOID = "V";

    private DexNativeBridgeResolver() {
    }

    static ArrayList<Candidate> findCandidates(Iterable<String> apkPaths) throws IOException {
        HashMap<String, MutableCandidate> candidates = new HashMap<>();
        for (String apkPath : apkPaths) {
            try (ZipInputStream zip = new ZipInputStream(new java.io.FileInputStream(apkPath))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName();
                    if (!name.startsWith("classes") || !name.endsWith(".dex")) {
                        continue;
                    }
                    new Dex(readAll(zip)).collectCandidates(candidates);
                }
            }
        }

        ArrayList<Candidate> out = new ArrayList<>();
        for (MutableCandidate candidate : candidates.values()) {
            out.add(candidate.freeze());
        }
        Collections.sort(out, (left, right) -> {
            int bySelectorCount = right.selectorCount() - left.selectorCount();
            if (bySelectorCount != 0) {
                return bySelectorCount;
            }
            return right.invokeCount - left.invokeCount;
        });
        return out;
    }

    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int read;
        while ((read = input.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String classNameFromDescriptor(String descriptor) {
        if (descriptor.length() >= 2 && descriptor.charAt(0) == 'L'
                && descriptor.charAt(descriptor.length() - 1) == ';') {
            return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
        }
        return descriptor.replace('/', '.');
    }

    private static String key(String classDescriptor, String methodName) {
        return classDescriptor + "->" + methodName;
    }

    static final class Candidate {
        final String className;
        final String methodName;
        final int invokeCount;
        private final ArrayList<Integer> selectors;

        Candidate(String className, String methodName, int invokeCount, ArrayList<Integer> selectors) {
            this.className = className;
            this.methodName = methodName;
            this.invokeCount = invokeCount;
            this.selectors = selectors;
        }

        int selectorCount() {
            return selectors.size();
        }

        String describe() {
            return className + "." + methodName
                    + "(int,Object), invokes=" + invokeCount
                    + ", selectorCount=" + selectorCount();
        }

        String selectorSummary() {
            int limit = Math.min(selectors.size(), 24);
            StringBuilder builder = new StringBuilder("[");
            for (int i = 0; i < limit; i++) {
                if (i > 0) {
                    builder.append(',');
                }
                builder.append(selectors.get(i));
            }
            if (selectors.size() > limit) {
                builder.append(",...");
            }
            return builder.append(']').toString();
        }
    }

    private static final class MutableCandidate {
        final String classDescriptor;
        final String methodName;
        int invokeCount;
        final HashSet<Integer> selectors = new HashSet<>();

        MutableCandidate(String classDescriptor, String methodName) {
            this.classDescriptor = classDescriptor;
            this.methodName = methodName;
        }

        Candidate freeze() {
            ArrayList<Integer> sortedSelectors = new ArrayList<>(selectors);
            Collections.sort(sortedSelectors);
            return new Candidate(
                    classNameFromDescriptor(classDescriptor),
                    methodName,
                    invokeCount,
                    sortedSelectors);
        }
    }

    private static final class Dex {
        private final byte[] data;
        private final String[] strings;
        private final String[] types;
        private final Proto[] protos;
        private final MethodRef[] methods;
        private final int classDefsSize;
        private final int classDefsOff;

        Dex(byte[] data) {
            this.data = data;
            int stringIdsSize = readInt(56);
            int stringIdsOff = readInt(60);
            int typeIdsSize = readInt(64);
            int typeIdsOff = readInt(68);
            int protoIdsSize = readInt(72);
            int protoIdsOff = readInt(76);
            int methodIdsSize = readInt(88);
            int methodIdsOff = readInt(92);
            classDefsSize = readInt(96);
            classDefsOff = readInt(100);

            strings = readStrings(stringIdsSize, stringIdsOff);
            types = readTypes(typeIdsSize, typeIdsOff);
            protos = readProtos(protoIdsSize, protoIdsOff);
            methods = readMethods(methodIdsSize, methodIdsOff);
        }

        void collectCandidates(Map<String, MutableCandidate> out) {
            HashSet<Integer> matchingMethodIndexes = new HashSet<>();
            for (int i = 0; i < methods.length; i++) {
                MethodRef method = methods[i];
                if (protoMatches(protos[method.protoIdx], VOID, new String[]{INT, OBJECT})) {
                    matchingMethodIndexes.add(i);
                }
            }
            if (matchingMethodIndexes.isEmpty()) {
                return;
            }

            for (int codeOff : codeOffsets()) {
                collectInvokes(codeOff, matchingMethodIndexes, out);
            }
        }

        private ArrayList<Integer> codeOffsets() {
            ArrayList<Integer> offsets = new ArrayList<>();
            for (int i = 0; i < classDefsSize; i++) {
                int off = classDefsOff + i * 32;
                int classDataOff = readInt(off + 24);
                if (classDataOff == 0) {
                    continue;
                }
                int[] cursor = {classDataOff};
                int staticFields = readUleb(cursor);
                int instanceFields = readUleb(cursor);
                int directMethods = readUleb(cursor);
                int virtualMethods = readUleb(cursor);
                for (int f = 0; f < staticFields + instanceFields; f++) {
                    readUleb(cursor);
                    readUleb(cursor);
                }
                collectCodeOffsetsInMethods(cursor, directMethods, offsets);
                collectCodeOffsetsInMethods(cursor, virtualMethods, offsets);
            }
            return offsets;
        }

        private void collectCodeOffsetsInMethods(int[] cursor, int count, ArrayList<Integer> offsets) {
            int methodIdx = 0;
            for (int i = 0; i < count; i++) {
                methodIdx += readUleb(cursor);
                readUleb(cursor);
                int codeOff = readUleb(cursor);
                if (codeOff != 0) {
                    offsets.add(codeOff);
                }
            }
        }

        private void collectInvokes(
                int codeOff,
                HashSet<Integer> matchingMethodIndexes,
                Map<String, MutableCandidate> out) {
            int insnsSize = readInt(codeOff + 12);
            int insnsOff = codeOff + 16;
            for (int i = 0; i < insnsSize; i++) {
                int unit = readUshort(insnsOff + i * 2);
                int op = unit & 0xFF;
                if (op != 0x71 && op != 0x77) {
                    continue;
                }
                if (i + 2 >= insnsSize) {
                    continue;
                }
                int methodIdx = readUshort(insnsOff + (i + 1) * 2);
                if (!matchingMethodIndexes.contains(methodIdx)) {
                    continue;
                }

                MethodRef method = methods[methodIdx];
                String classDescriptor = types[method.classIdx];
                String methodName = strings[method.nameIdx];
                MutableCandidate candidate = out.get(key(classDescriptor, methodName));
                if (candidate == null) {
                    candidate = new MutableCandidate(classDescriptor, methodName);
                    out.put(key(classDescriptor, methodName), candidate);
                }
                candidate.invokeCount++;

                int firstArgRegister = op == 0x71
                        ? readUshort(insnsOff + (i + 2) * 2) & 0x0F
                        : readUshort(insnsOff + (i + 2) * 2);
                Integer selector = findConstBefore(insnsOff, i, firstArgRegister);
                if (selector != null) {
                    candidate.selectors.add(selector);
                }
            }
        }

        private Integer findConstBefore(int insnsOff, int insnIndex, int register) {
            for (int i = insnIndex - 1; i >= 0; i--) {
                int unit = readUshort(insnsOff + i * 2);
                int op = unit & 0xFF;
                if (op == 0x12) {
                    int target = (unit >> 8) & 0x0F;
                    if (target == register) {
                        int literal = (unit >> 12) & 0x0F;
                        if ((literal & 0x08) != 0) {
                            literal |= ~0x0F;
                        }
                        return literal;
                    }
                } else if (op == 0x13 && i + 1 < insnIndex) {
                    int target = (unit >> 8) & 0xFF;
                    if (target == register) {
                        return (int) (short) readUshort(insnsOff + (i + 1) * 2);
                    }
                } else if (op == 0x14 && i + 2 < insnIndex) {
                    int target = (unit >> 8) & 0xFF;
                    if (target == register) {
                        return readUshort(insnsOff + (i + 1) * 2)
                                | (readUshort(insnsOff + (i + 2) * 2) << 16);
                    }
                } else if (op == 0x01) {
                    int target = (unit >> 8) & 0x0F;
                    if (target == register) {
                        register = (unit >> 12) & 0x0F;
                    }
                } else if (op == 0x02 && i + 1 < insnIndex) {
                    int target = (unit >> 8) & 0xFF;
                    if (target == register) {
                        register = readUshort(insnsOff + (i + 1) * 2);
                    }
                }
            }
            return null;
        }

        private boolean protoMatches(Proto proto, String returnType, String[] params) {
            if (!returnType.equals(types[proto.returnTypeIdx])) {
                return false;
            }
            if (proto.paramTypeIdxs.length != params.length) {
                return false;
            }
            for (int i = 0; i < params.length; i++) {
                if (!params[i].equals(types[proto.paramTypeIdxs[i]])) {
                    return false;
                }
            }
            return true;
        }

        private String[] readStrings(int size, int off) {
            String[] out = new String[size];
            for (int i = 0; i < size; i++) {
                int stringDataOff = readInt(off + i * 4);
                int[] cursor = {stringDataOff};
                readUleb(cursor);
                int start = cursor[0];
                int end = start;
                while (data[end] != 0) {
                    end++;
                }
                out[i] = new String(data, start, end - start, java.nio.charset.StandardCharsets.UTF_8);
            }
            return out;
        }

        private String[] readTypes(int size, int off) {
            String[] out = new String[size];
            for (int i = 0; i < size; i++) {
                out[i] = strings[readInt(off + i * 4)];
            }
            return out;
        }

        private Proto[] readProtos(int size, int off) {
            Proto[] out = new Proto[size];
            for (int i = 0; i < size; i++) {
                int itemOff = off + i * 12;
                int returnTypeIdx = readInt(itemOff + 4);
                int paramsOff = readInt(itemOff + 8);
                int[] params = readTypeList(paramsOff);
                out[i] = new Proto(returnTypeIdx, params);
            }
            return out;
        }

        private int[] readTypeList(int off) {
            if (off == 0) {
                return new int[0];
            }
            int size = readInt(off);
            int[] out = new int[size];
            for (int i = 0; i < size; i++) {
                out[i] = readUshort(off + 4 + i * 2);
            }
            return out;
        }

        private MethodRef[] readMethods(int size, int off) {
            MethodRef[] out = new MethodRef[size];
            for (int i = 0; i < size; i++) {
                int itemOff = off + i * 8;
                out[i] = new MethodRef(
                        readUshort(itemOff),
                        readUshort(itemOff + 2),
                        readInt(itemOff + 4));
            }
            return out;
        }

        private int readInt(int off) {
            return (data[off] & 0xFF)
                    | ((data[off + 1] & 0xFF) << 8)
                    | ((data[off + 2] & 0xFF) << 16)
                    | ((data[off + 3] & 0xFF) << 24);
        }

        private int readUshort(int off) {
            return (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8);
        }

        private int readUleb(int[] cursor) {
            int result = 0;
            int shift = 0;
            while (true) {
                int value = data[cursor[0]++] & 0xFF;
                result |= (value & 0x7F) << shift;
                if ((value & 0x80) == 0) {
                    return result;
                }
                shift += 7;
            }
        }
    }

    private static final class Proto {
        final int returnTypeIdx;
        final int[] paramTypeIdxs;

        Proto(int returnTypeIdx, int[] paramTypeIdxs) {
            this.returnTypeIdx = returnTypeIdx;
            this.paramTypeIdxs = paramTypeIdxs;
        }
    }

    private static final class MethodRef {
        final int classIdx;
        final int protoIdx;
        final int nameIdx;

        MethodRef(int classIdx, int protoIdx, int nameIdx) {
            this.classIdx = classIdx;
            this.protoIdx = protoIdx;
            this.nameIdx = nameIdx;
        }
    }
}
