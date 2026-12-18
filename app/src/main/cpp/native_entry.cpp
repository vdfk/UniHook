#include "apps/casiowac/casiowac_hook.h"
#include "core/native_api.h"
#include "core/native_hook_backend.h"
#include "core/process_util.h"
#include "hyperos/hyos_runtime.h"
#include "hyperos/miuihome/miuihome_hook.h"

extern "C" __attribute__((visibility("default"), used)) NativeOnModuleLoaded
native_init(const NativeAPIEntries *entries) {
    if (!unihook::native::NativeHookBackend::Initialize(entries)) {
        return nullptr;
    }
    if (unihook::native::hyos::IsHyosSpawner()) {
        return unihook::miuihome::Init();
    }
    if (unihook::native::IsProcessName("com.casio.wac_app")) {
        return unihook::casiowac::Init();
    }
    return nullptr;
}
