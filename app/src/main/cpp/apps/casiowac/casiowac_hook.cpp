#include "casiowac_hook.h"
#include "../../core/flutter_app_host.h"
#include "../../core/native_hook_backend.h"
#include "casiowac_resolver.h"

#include <android/log.h>
#include <stdint.h>

extern "C" {
__attribute__((visibility("hidden"))) uintptr_t unihook_casiowac_return_addrs[3]{};
__attribute__((visibility("hidden"))) void *unihook_casiowac_is_guest_original = nullptr;
__attribute__((visibility("hidden"))) uintptr_t unihook_casiowac_connect_label_ret_addr = 0;
__attribute__((visibility("hidden"))) uintptr_t unihook_casiowac_connect_user_field_off = 0;
__attribute__((visibility("hidden"))) void *unihook_casiowac_is_connecting_original = nullptr;
void UniHookCasioWacIsGuestTrampoline();
void UniHookCasioWacIsConnectingTrampoline();
}

namespace unihook::casiowac {
namespace {

constexpr char kTag[] = "UniHookCasioWac";
constexpr char kFlutterRuntimeLib[] = "libflutter.so";

void OnDartLoaded(const native::LoadedLibraryInfo &dart, const char *dart_path) {
    CasioWacProfile profile{};
    native::elf::Error error{};
    if (!ResolveCasioWacProfile(dart_path, profile, error) ||
        !ValidateLoadedCasioWacProfile(profile, {dart.base, dart.phdr, dart.phnum}, error)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "profile resolution failed (%s): %s; hook disabled", dart_path,
                            error.message);
        return;
    }

    __atomic_store_n(&unihook_casiowac_return_addrs[0], dart.base + profile.sites[0].return_rva,
                     __ATOMIC_RELEASE);
    __atomic_store_n(&unihook_casiowac_return_addrs[1], dart.base + profile.sites[1].return_rva,
                     __ATOMIC_RELEASE);
    __atomic_store_n(&unihook_casiowac_return_addrs[2],
                     dart.base + profile.tab_bar_init.return_rva, __ATOMIC_RELEASE);
    __atomic_store_n(&unihook_casiowac_connect_label_ret_addr,
                     dart.base + profile.connect_state_label.return_rva, __ATOMIC_RELEASE);
    __atomic_store_n(&unihook_casiowac_connect_user_field_off,
                     profile.connect_state_label.user_field_off, __ATOMIC_RELEASE);

    void *target = reinterpret_cast<void *>(dart.base + profile.is_guest.rva);
    if (!native::NativeHookBackend::InstallInline(
            target, reinterpret_cast<void *>(UniHookCasioWacIsGuestTrampoline),
            &unihook_casiowac_is_guest_original, kFlutterRuntimeLib,
            /*require_madvise_guard=*/false)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "failed to install inline hook on DBRepositoryManager::isGuest (%p)",
                            target);
        return;
    }

    void *is_connecting_target = reinterpret_cast<void *>(dart.base + profile.is_connecting.rva);
    if (!native::NativeHookBackend::InstallInline(
            is_connecting_target,
            reinterpret_cast<void *>(UniHookCasioWacIsConnectingTrampoline),
            &unihook_casiowac_is_connecting_original, kFlutterRuntimeLib,
            /*require_madvise_guard=*/false)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "failed to install inline hook on DeviceExtension.isConnecting (%p)",
                            is_connecting_target);
        return;
    }

    __android_log_print(
        ANDROID_LOG_INFO, kTag,
        "CASIO WATCHES guest add-watch ready: dart=%p isGuest=%#lx ret0=%#lx ret1=%#lx "
        "tabBar=%#lx isConnecting=%#lx connectRet=%#lx userOff=%#lx moveIn=%#lx",
        reinterpret_cast<void *>(dart.base), static_cast<unsigned long>(profile.is_guest.rva),
        static_cast<unsigned long>(profile.sites[0].return_rva),
        static_cast<unsigned long>(profile.sites[1].return_rva),
        static_cast<unsigned long>(profile.tab_bar_init.return_rva),
        static_cast<unsigned long>(profile.is_connecting.rva),
        static_cast<unsigned long>(profile.connect_state_label.return_rva),
        static_cast<unsigned long>(profile.connect_state_label.user_field_off),
        static_cast<unsigned long>(profile.move_in_rva));
}

constexpr native::FlutterAppSpec kAppSpec{
    kTag,
    "com.casio.wac_app",
    "casio_wac_guest_add_watch",
    OnDartLoaded,
};

} // namespace

NativeOnModuleLoaded Init() { return native::InitFlutterAppHost(&kAppSpec); }

} // namespace unihook::casiowac
