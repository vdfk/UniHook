#pragma once

#include "elf_resolver.h"
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace unihook::native::dart {

// Common AArch64 unscaled load/store opcodes used in Dart AOT codegen.
constexpr uint32_t kLdurW = 0xb8400000u;
constexpr uint32_t kLdurX = 0xf8400000u;
constexpr uint32_t kSturW = 0xb8000000u;
constexpr uint32_t kSturX = 0xf8000000u;

// Verified Dart AOT VM ABI constants dynamically confirmed against libapp.so.
struct DartVmAbi {
    uint32_t one_byte_string_cid = 0;
    uint32_t string_length_offset = 0;
    uint32_t string_data_offset = 0;
    uint32_t closure_entry_offset = 0;
};

// Lightweight view over a Dart AOT function inside an ElfImage.
struct DartMethod {
    const elf::ElfImage &elf;
    elf::Symbol symbol{};

    uint32_t operator[](size_t index) const {
        return index < count() ? elf.instruction(symbol.rva + index * 4) : 0;
    }

    size_t count() const { return symbol.size / 4; }

    bool valid() const {
        return symbol.size != 0 && (symbol.size % 4) == 0 &&
               elf.at(symbol.rva, symbol.size, PF_R | PF_X).size != 0;
    }

    // Standard Dart AOT frame prologue: stp x29, x30, [x15, #-16]! ; mov x29, x15
    bool hasStandardFrame() const {
        return count() >= 2 && (*this)[0] == 0xa9bf79fdu && (*this)[1] == 0xaa0f03fdu;
    }
};

// Validates Dart AOT snapshot header (_kDartSnapshotData or _kDartVmSnapshotData) for
// "arm64 android compressed-pointers" magic and feature flags.
bool ValidateDartSnapshotHeader(const elf::ElfImage &dart_elf, elf::Error &error);

// Validates Dart AOT snapshot header ("arm64 android compressed-pointers") and dynamically
// extracts OneByteString CID, string length/data offsets, and Closure entry-point offset.
bool ResolveDartVmAbi(const elf::ElfImage &dart_elf, const elf::MiniDebugTable &debug,
                      DartVmAbi &out, elf::Error &error);

// Resolves a unique Dart function by exact debug symbol name, optionally requiring a standard frame.
bool ResolveDartMethod(const elf::ElfImage &dart_elf, const elf::MiniDebugTable &debug,
                       const char *name, DartMethod &out, elf::Error &error, size_t min_size = 0,
                       bool require_standard_frame = false);

// Decodes a Dart allocation stub (movz x2, #lo; movk x2, #hi, lsl #16; b Alloc) into its class ID.
uint32_t FindAllocationCid(const elf::ElfImage &dart_elf, uintptr_t stub_rva);

// Finds the unique tagged Dart object field offset (offset % 4 == 3) loaded by LDUR/STUR in method.
bool FindUniqueTaggedOffset(const DartMethod &method, uint32_t opcode, unsigned target_reg,
                            unsigned base_reg, uint32_t &out_offset, elf::Error &error,
                            const char *label, size_t max_instructions = SIZE_MAX);

// Lock-free, allocation-free reader for Dart AOT compressed-pointer heap objects.
// Must ONLY be used synchronously on the owning Dart UI thread inside an observer callback.
class DartHeapReader {
  public:
    DartHeapReader(uintptr_t heap_base, uintptr_t null_object, const DartVmAbi &abi)
        : heap_base_(heap_base), null_object_(null_object), abi_(abi) {}

    bool isObject(uintptr_t value) const {
        return value > 0x100000000ull && (value & 1u) != 0 &&
               static_cast<uint32_t>(value) != static_cast<uint32_t>(null_object_);
    }

    template <typename T> static T loadUnaligned(uintptr_t addr) {
        T val{};
        memcpy(&val, reinterpret_cast<const void *>(addr), sizeof(val));
        return val;
    }

    uintptr_t readCompressedField(uintptr_t object_ptr, uint32_t tagged_offset) const {
        if (!isObject(object_ptr)) return null_object_;
        return heap_base_ + loadUnaligned<uint32_t>(object_ptr + tagged_offset);
    }

    // Matches Dart AOT's inline generational write-barrier check:
    //   ldurb w16, [parent, #-1]
    //   ldurb w17, [value,  #-1]
    //   tst   (w17 & (w16 >> 2)), (x28 >> 32)
    static bool needsWriteBarrier(uintptr_t parent_ptr, uintptr_t value_ptr,
                                  uint64_t barrier_mask) {
        const uint8_t p_hdr = loadUnaligned<uint8_t>(parent_ptr - 1);
        const uint8_t v_hdr = loadUnaligned<uint8_t>(value_ptr - 1);
        return ((static_cast<uint64_t>(v_hdr) & (static_cast<uint64_t>(p_hdr) >> 2)) &
                barrier_mask) != 0;
    }

    static void writeCompressedFieldUnchecked(uintptr_t parent_ptr, uint32_t tagged_offset,
                                              uintptr_t value_ptr) {
        const uint32_t compressed = static_cast<uint32_t>(value_ptr);
        memcpy(reinterpret_cast<void *>(parent_ptr + tagged_offset), &compressed,
               sizeof(compressed));
    }

    // Reads a Dart _GrowableList's SMI length (+0xb) and backing _List element at index (+0xf + 4*i).
    bool readGrowableListLength(uintptr_t list_ptr, uint32_t &out_len) const {
        if (!isObject(list_ptr)) return false;
        const uint32_t smi = loadUnaligned<uint32_t>(list_ptr + 0xbu);
        if ((smi & 1u) != 0) return false;
        out_len = smi >> 1;
        return true;
    }

    uintptr_t readGrowableListElement(uintptr_t list_ptr, uint32_t index) const {
        uint32_t len = 0;
        if (!readGrowableListLength(list_ptr, len) || index >= len) return null_object_;
        const uintptr_t data = readCompressedField(list_ptr, 0xfu);
        if (!isObject(data)) return null_object_;
        return readCompressedField(data, 0xfu + index * 4u);
    }

    int64_t readInt64Field(uintptr_t object_ptr, uint32_t tagged_offset) const {
        return loadUnaligned<int64_t>(object_ptr + tagged_offset);
    }

    static void writeInt64FieldUnchecked(uintptr_t object_ptr, uint32_t tagged_offset,
                                         int64_t value) {
        memcpy(reinterpret_cast<void *>(object_ptr + tagged_offset), &value, sizeof(value));
    }

    bool readOneByteStringEquals(uintptr_t string_ptr, const char *expected) const {
        if (!expected || readCid(string_ptr) != abi_.one_byte_string_cid) return false;
        const uint32_t tagged_len = loadUnaligned<uint32_t>(string_ptr + abi_.string_length_offset);
        if ((tagged_len & 1u) != 0) return false;
        const size_t len = tagged_len >> 1;
        const size_t expected_len = strlen(expected);
        if (len != expected_len) return false;
        if (len == 0) return true;
        return memcmp(reinterpret_cast<const void *>(string_ptr + abi_.string_data_offset),
                      expected, len) == 0;
    }

    uintptr_t readClosureEntryPoint(uintptr_t closure_ptr) const {
        if (!isObject(closure_ptr)) return 0;
        return loadUnaligned<uintptr_t>(closure_ptr + abi_.closure_entry_offset);
    }

    uint32_t readCid(uintptr_t object_ptr) const {
        if (!isObject(object_ptr)) return 0;
        const uint64_t header = loadUnaligned<uint64_t>(object_ptr - 1);
        return static_cast<uint32_t>((header >> 12) & 0xfffffu);
    }

    // Reads a valid Android package name from a Dart OneByteString into out[256].
    bool readPackageName(uintptr_t string_ptr, char (&out)[256]) const {
        if (readCid(string_ptr) != abi_.one_byte_string_cid) return false;
        const uint32_t tagged_len = loadUnaligned<uint32_t>(string_ptr + abi_.string_length_offset);
        if ((tagged_len & 1u) != 0) return false;
        const uint32_t len = tagged_len >> 1;
        if (len == 0 || len >= sizeof(out)) return false;
        for (uint32_t i = 0; i < len; ++i) {
            const char c = loadUnaligned<char>(string_ptr + abi_.string_data_offset + i);
            const bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                            (c >= '0' && c <= '9') || c == '.' || c == '_';
            if (!ok) return false;
            out[i] = c;
        }
        out[len] = '\0';
        return true;
    }

  private:
    uintptr_t heap_base_;
    uintptr_t null_object_;
    DartVmAbi abi_;
};

} // namespace unihook::native::dart
