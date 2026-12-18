#pragma once

#include "native_api.h"
#include "native_hook_backend.h"

namespace unihook::native {

struct FlutterAppSpec {
    const char *log_tag = "UniHookFlutter";
    const char *package_name = nullptr;
    const char *feature_key = nullptr;
    void (*on_dart_loaded)(const LoadedLibraryInfo &dart, const char *dart_path) = nullptr;
};

// Probes the process-local abstract Unix domain socket bound by Java NativeFeatureBridge
// (@com.vdfk.unihook.native.<feature_key>.<pid>) and authenticates PID/UID via SO_PEERCRED.
bool IsNativeFeatureEnabled(const char *feature_key);

// Initializes a standard Android Flutter app hook lifecycle:
// - waits for libapp.so via LSPosed NativeOnModuleLoaded (or runs immediately if already loaded)
// - verifies target process name & Java-armed feature enablement signal
// - resolves the loaded libapp.so image info and invokes spec->on_dart_loaded once per process.
NativeOnModuleLoaded InitFlutterAppHost(const FlutterAppSpec *spec);

} // namespace unihook::native
