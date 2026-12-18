#pragma once

#include "../../core/elf_resolver.h"
#include <stddef.h>
#include <stdint.h>

namespace unihook::casiowac {

constexpr size_t kGuestAddWatchSiteCount = 2;

struct GuestAddWatchSite {
    uintptr_t return_rva = 0;
    uint32_t tbz_word = 0;
    uintptr_t dialog_block_rva = 0;
    uintptr_t move_in_rva = 0;
};

struct TabBarGuestSite {
    uintptr_t return_rva = 0;
    uint32_t first_word = 0;
};

struct ConnectStateLabelSite {
    uintptr_t return_rva = 0;
    uint32_t tbnz_word = 0;
    uintptr_t user_field_off = 0;
};

// Dynamically resolved Dart AOT hook targets for CASIO WATCHES (com.casio.wac_app) libapp.so.
struct CasioWacProfile {
    native::elf::ImageIdentity dart_identity{};
    native::elf::HookTarget is_guest{};
    native::elf::HookTarget is_connecting{};
    GuestAddWatchSite sites[kGuestAddWatchSiteCount]{};
    TabBarGuestSite tab_bar_init{};
    ConnectStateLabelSite connect_state_label{};
    uintptr_t get_instance_rva = 0;
    uintptr_t nav_of_rva = 0;
    uintptr_t move_in_rva = 0;
    uintptr_t nav_push_rva = 0;
    uintptr_t login_dialog_rva = 0;
    uintptr_t track_action_rva = 0;
};

// Resolves DBRepositoryManager::isGuest, both add-watch UI gate return addresses, and
// _TabNavigationBarState::initState's isGuest() return address from an in-memory AArch64 ELF image.
bool ResolveCasioWacProfileFromBytes(native::elf::ByteSpan bytes, CasioWacProfile &out,
                                     native::elf::Error &error);

// Resolves the profile from an on-disk ELF or APK entry ("apk_path!/lib/arm64-v8a/libapp.so").
bool ResolveCasioWacProfile(const char *dart_path, CasioWacProfile &out, native::elf::Error &error);

// Validates the resolved profile against the live mapped libapp.so image.
bool ValidateLoadedCasioWacProfile(const CasioWacProfile &profile,
                                   const native::elf::LoadedImage &loaded_dart,
                                   native::elf::Error &error);

// Returns true iff return_addr equals one of the allowlisted guest-watch isGuest() return PCs.
bool MatchesAddWatchReturnAddress(const CasioWacProfile &profile, uintptr_t dart_base,
                                  uintptr_t return_addr);

} // namespace unihook::casiowac
