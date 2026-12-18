#pragma once

#include "../../core/dart_aot.h"
#include <stdint.h>

namespace unihook::miuihome {

// TriggerType bitmask constants from nav_app_config_load_helper::convert_to_int.
constexpr int64_t kTriggerNavLongPress = 0x2;
constexpr int64_t kTriggerNavDoubleClick = 0x4;
constexpr int64_t kTriggerGestureLineMask = kTriggerNavLongPress | kTriggerNavDoubleClick;

// Dynamically resolved Dart layout for mutual unlocking of NavLongPress <-> NavDoubleClick
// XiaoAi gesture-line shortcut options and runtime VoiceService routing.
struct GestureLineXiaoAiLayout {
    uint32_t config_item_cid = 0;
    uint32_t config_entity_type_offset = 0;  // tagged offset to ConfigItem.entityType (String)
    uint32_t config_trigger_type_offset = 0; // tagged offset to ConfigItem.triggerType (unboxed i64)
    int32_t launch_setting_stack_offset = 0; // negative offset in launchXiaoAi FP to effectiveSetting
    uint32_t pp_double_click_start_from = 0; // PP offset to "double_click_full_screen_gesture_line"
    uint32_t pp_empty_string = 0;            // PP offset to ""
};

inline bool IsMutualXiaoAiEntity(const native::dart::DartHeapReader &reader, uintptr_t str_ptr) {
    return reader.readOneByteStringEquals(str_ptr, "VoiceAssistant") ||
           reader.readOneByteStringEquals(str_ptr, "VoiceAssistantScreenRecognizer") ||
           reader.readOneByteStringEquals(str_ptr, "VoiceAssistantVoiceInput");
}

// Expands ConfigItem.triggerType (unboxed int64 bitmask, zero GC write barrier) so XiaoAi's
// text input, screen recognition, and voice input entities are all selectable for both
// NavLongPress and NavDoubleClick in MiuiHome settings.
inline bool TryUnlockXiaoAiConfigItem(const native::dart::DartHeapReader &reader,
                                      uintptr_t config_item_ptr,
                                      const GestureLineXiaoAiLayout &layout) {
    if (!layout.config_item_cid || !layout.config_entity_type_offset ||
        !layout.config_trigger_type_offset) {
        return false;
    }
    if (reader.readCid(config_item_ptr) != layout.config_item_cid) return false;

    const uintptr_t entity_type =
        reader.readCompressedField(config_item_ptr, layout.config_entity_type_offset);
    if (!IsMutualXiaoAiEntity(reader, entity_type)) return false;

    const int64_t mask =
        reader.readInt64Field(config_item_ptr, layout.config_trigger_type_offset);
    if ((mask & kTriggerGestureLineMask) == 0 ||
        (mask & kTriggerGestureLineMask) == kTriggerGestureLineMask) {
        return false;
    }

    native::dart::DartHeapReader::writeInt64FieldUnchecked(
        config_item_ptr, layout.config_trigger_type_offset, mask | kTriggerGestureLineMask);
    return true;
}

// Allows NavLongPress and NavDoubleClick to simultaneously hold the same XiaoAi action
// (e.g. both set to VoiceAssistantScreenRecognizer) without triggering a conflict reset dialog.
inline bool ShouldSuppressGestureLineConflict(const native::dart::DartHeapReader &reader,
                                              uintptr_t key_ptr, uintptr_t value_ptr) {
    const bool is_gesture_line_key =
        reader.readOneByteStringEquals(key_ptr, "NavLongPress") ||
        reader.readOneByteStringEquals(key_ptr, "NavDoubleClick");
    return is_gesture_line_key && IsMutualXiaoAiEntity(reader, value_ptr);
}

// Adjusts VoiceService launch parameters at GestureLineSettingsUtils._startXiaoaiVoiceService entry
// for the two cross-gesture XiaoAi combinations that VoiceService otherwise misroutes:
//   1. NavLongPress + VoiceAssistant (text input):
//      VoiceService intercepts startFrom="long_press_fullscreen_gesture_line" as PTT voice record;
//      rewriting startFrom to "double_click_full_screen_gesture_line" routes to keyboard input.
//   2. NavDoubleClick + VoiceAssistantVoiceInput (voice input):
//      KeyboardPullUpHelper intercepts startFrom="double_click_..." or functionKey="wake_up_voice_assist"
//      as keyboard input; clearing both routes ACTION_ASSIST to standard XiaoAi voice listening.
//   (NavDoubleClick + VoiceAssistantScreenRecognizer already routes cleanly natively.)
inline bool TryRewriteXiaoAiVoiceLaunch(const native::dart::DartHeapReader &reader,
                                        uint64_t *regs, const GestureLineXiaoAiLayout &layout) {
    if (!regs || !regs[29] || !regs[27] || layout.launch_setting_stack_offset >= 0 ||
        !layout.pp_double_click_start_from || !layout.pp_empty_string) {
        return false;
    }

    const uintptr_t trigger_type = static_cast<uintptr_t>(regs[1]);
    const uintptr_t dart_fp = static_cast<uintptr_t>(regs[29]);
    const uintptr_t dart_pp = static_cast<uintptr_t>(regs[27]);
    const uintptr_t effective_setting = native::dart::DartHeapReader::loadUnaligned<uintptr_t>(
        dart_fp + layout.launch_setting_stack_offset);

    if (reader.readOneByteStringEquals(trigger_type, "NavLongPress") &&
        reader.readOneByteStringEquals(effective_setting, "VoiceAssistant")) {
        const uintptr_t dc_start_from = native::dart::DartHeapReader::loadUnaligned<uintptr_t>(
            dart_pp + layout.pp_double_click_start_from);
        if (!reader.readOneByteStringEquals(dc_start_from,
                                            "double_click_full_screen_gesture_line")) {
            return false;
        }
        regs[2] = dc_start_from;
        return true;
    }

    if (reader.readOneByteStringEquals(trigger_type, "NavDoubleClick") &&
        reader.readOneByteStringEquals(effective_setting, "VoiceAssistantVoiceInput")) {
        const uintptr_t empty_str = native::dart::DartHeapReader::loadUnaligned<uintptr_t>(
            dart_pp + layout.pp_empty_string);
        if (!reader.readOneByteStringEquals(empty_str, "")) return false;
        regs[2] = empty_str;
        regs[3] = empty_str;
        return true;
    }

    return false;
}

} // namespace unihook::miuihome
