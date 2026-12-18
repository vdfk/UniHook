#pragma once

#include "../../core/dart_aot.h"
#include <stdint.h>

namespace unihook::miuihome {

// Dynamically resolved layout for expanding the Recents card header settings-click Listener
// from just the app icon to the full single-task [icon + spacing + app name] Row.
struct HeaderExpandLayout {
    uint32_t row_cid = 0;
    uint32_t flexible_cid = 0;
    uint32_t semantics_cid = 0;
    uint32_t listener_cid = 0;
    int32_t list_stack_offset = 0; // negative offset from Dart FP (x29) to outerRow.children List
};

// Re-parents MiuiHome's own freshly allocated icon Listener around the single-task inner Row:
//
//   Before: Flexible.child -> innerRow([Semantics(Listener(iconContent)), SizedBox, Flexible(Text)])
//   After:  Flexible.child -> Listener(innerRow([Semantics(iconContent), SizedBox, Flexible(Text)]))
//
// Zero allocations; skips safely if any CID/structure check fails or if any write would require
// a Dart generational GC write barrier.
inline bool TryExpandTaskHeaderListener(const native::dart::DartHeapReader &reader,
                                        uintptr_t dart_fp, uint64_t barrier_mask,
                                        const HeaderExpandLayout &layout) {
    if (!dart_fp || layout.list_stack_offset >= 0 || !layout.row_cid || !layout.flexible_cid ||
        !layout.semantics_cid || !layout.listener_cid) {
        return false;
    }

    const uintptr_t outer_list =
        native::dart::DartHeapReader::loadUnaligned<uintptr_t>(dart_fp + layout.list_stack_offset);
    uint32_t outer_len = 0;
    if (!reader.readGrowableListLength(outer_list, outer_len) || outer_len == 0) {
        return false;
    }

    // outerRow.children[0] must be Flexible -> innerRow.
    const uintptr_t flexible = reader.readGrowableListElement(outer_list, 0);
    if (reader.readCid(flexible) != layout.flexible_cid) return false;

    const uintptr_t inner_row = reader.readCompressedField(flexible, 0xbu);
    if (reader.readCid(inner_row) != layout.row_cid) return false;

    // Single-task innerRow has exactly 3 children: [iconWidget, SizedBox, Flexible(Text)].
    const uintptr_t inner_list = reader.readCompressedField(inner_row, 0xbu);
    uint32_t inner_len = 0;
    if (!reader.readGrowableListLength(inner_list, inner_len) || inner_len != 3) {
        return false;
    }

    // iconWidget = Semantics(child: Listener(child: iconContent)).
    const uintptr_t semantics = reader.readGrowableListElement(inner_list, 0);
    if (reader.readCid(semantics) != layout.semantics_cid) return false;

    const uintptr_t listener = reader.readCompressedField(semantics, 0xbu);
    if (reader.readCid(listener) != layout.listener_cid) return false;

    const uintptr_t icon_content = reader.readCompressedField(listener, 0xbu);
    if (!reader.isObject(icon_content)) return false;

    // Ensure none of the 3 pointer writes cross an old-gen -> new-gen GC write barrier.
    if (native::dart::DartHeapReader::needsWriteBarrier(semantics, icon_content, barrier_mask) ||
        native::dart::DartHeapReader::needsWriteBarrier(listener, inner_row, barrier_mask) ||
        native::dart::DartHeapReader::needsWriteBarrier(flexible, listener, barrier_mask)) {
        return false;
    }

    native::dart::DartHeapReader::writeCompressedFieldUnchecked(semantics, 0xbu, icon_content);
    native::dart::DartHeapReader::writeCompressedFieldUnchecked(listener, 0xbu, inner_row);
    native::dart::DartHeapReader::writeCompressedFieldUnchecked(flexible, 0xbu, listener);
    return true;
}

} // namespace unihook::miuihome
