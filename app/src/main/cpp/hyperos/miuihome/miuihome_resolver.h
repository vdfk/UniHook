#pragma once

#include "../../core/dart_aot.h"
#include "../../core/elf_resolver.h"
#include "../hyos_runtime.h"
#include "gesture_line_xiaoai.h"
#include "header_tap_expander.h"

namespace unihook::miuihome {

enum DartHookSlot : size_t {
    kDartSlotMenuDown = 0,
    kDartSlotMenuUp = 1,
    kDartSlotMenuClick = 2,
    kDartSlotHeaderLayout = 3,
    kDartSlotConfigItemDecode = 4,
    kDartSlotShortcutConflict = 5,
    kDartSlotStartXiaoAiService = 6,
    kDartHookCount = 7,
};

// Dynamically resolved Dart field offsets needed to identify the Recents App Info MenuItemButton
// and extract its target Task (packageName, taskId, userId).
struct MenuDartLayout {
    uint32_t menu_state_cid = 0;
    uint32_t menu_widget = 0;
    uint32_t menu_on_pressed = 0;
    uint32_t closure_context = 0;
    uint32_t context_state = 0;
    uint32_t state_controller = 0;
    uint32_t controller_task = 0;
    uint32_t model_info = 0;
    uint32_t info_key = 0;
    uint32_t task_id = 0;
    uint32_t user_id = 0;
    uint32_t key_intent = 0;
    uint32_t intent_component = 0;
    uint32_t intent_package = 0;
    uint32_t component_package = 0;
    uint32_t info_top_activity = 0;
    uint32_t top_package = 0;
};

// Dynamically resolved hooks and runtime layout for HyperOS 4 MiuiHome (libapp_launcher.so + libapp.so).
struct MiuiHomeProfile {
    native::elf::ImageIdentity launcher_identity{};
    native::elf::ImageIdentity dart_identity{};
    native::hyos::RuntimeLayout runtime{};
    native::elf::HookTarget dispatch_motion{};
    native::elf::HookTarget read_nav_long_press_va{};
    native::dart::DartVmAbi dart_abi{};
    native::elf::HookTarget dart_hooks[kDartHookCount]{};
    MenuDartLayout dart_layout{};
    HeaderExpandLayout header_expand{};
    GestureLineXiaoAiLayout gesture_line{};
};

// Resolves all Rust + Dart symbols, offsets, and image identities directly from on-disk ELF/APK paths.
bool ResolveMiuiHomeProfile(const char *launcher_path, const char *dart_path,
                            MiuiHomeProfile &out, native::elf::Error &error);

// Verifies the resolved profile against the live mapped libapp_launcher.so and libapp.so images.
bool ValidateLoadedMiuiHomeProfile(const MiuiHomeProfile &profile,
                                   const native::elf::LoadedImage &loaded_launcher,
                                   const native::elf::LoadedImage &loaded_dart,
                                   native::elf::Error &error);

} // namespace unihook::miuihome
