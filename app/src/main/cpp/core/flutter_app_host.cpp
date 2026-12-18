#include "flutter_app_host.h"
#include "process_util.h"

#include <android/log.h>
#include <atomic>
#include <errno.h>
#include <pthread.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

namespace unihook::native {
namespace {

constexpr char kDartLib[] = "libapp.so";
constexpr char kSignalSocketPrefix[] = "com.vdfk.unihook.native.";

std::atomic<const FlutterAppSpec *> g_active_spec{nullptr};
std::atomic<bool> g_install_attempted{false};
std::atomic<bool> g_atfork_registered{false};

void TryHandleDartLoaded(const char *loaded_name = nullptr) {
    const FlutterAppSpec *spec = g_active_spec.load(std::memory_order_acquire);
    if (!spec || !spec->package_name || !spec->feature_key || !spec->on_dart_loaded) return;
    if (!IsProcessName(spec->package_name)) return;
    if (g_install_attempted.exchange(true, std::memory_order_acq_rel)) return;

    const char *tag = spec->log_tag ? spec->log_tag : "UniHookFlutter";
    if (!IsNativeFeatureEnabled(spec->feature_key)) {
        __android_log_print(ANDROID_LOG_INFO, tag, "feature %s disabled; skipping native hook",
                            spec->feature_key);
        return;
    }

    LoadedLibraryInfo dart{};
    if (!NativeHookBackend::FindLoadedLibrary(kDartLib, dart) || !dart.base) {
        __android_log_print(ANDROID_LOG_WARN, tag, "loaded %s not found via dl_iterate_phdr",
                            kDartLib);
        g_install_attempted.store(false, std::memory_order_release);
        return;
    }

    const char *dart_path =
        (strchr(dart.path, '/') != nullptr || !loaded_name || strchr(loaded_name, '/') == nullptr)
            ? dart.path
            : loaded_name;
    spec->on_dart_loaded(dart, dart_path);
}

void OnModuleLoaded(const char *name, void *) {
    if (!name) return;
    const char *base = strrchr(name, '/');
    base = base ? base + 1 : name;
    if (strcmp(base, kDartLib) == 0) {
        TryHandleDartLoaded(name);
    }
}

void AfterFork() { g_install_attempted.store(false, std::memory_order_release); }

} // namespace

bool IsNativeFeatureEnabled(const char *feature_key) {
    if (!feature_key || !feature_key[0]) return false;
    const pid_t self_pid = getpid();
    const uid_t self_uid = getuid();
    const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;

    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    const int name_len = snprintf(addr.sun_path + 1, sizeof(addr.sun_path) - 1, "%s%s.%d",
                                  kSignalSocketPrefix, feature_key, static_cast<int>(self_pid));
    if (name_len <= 0 || static_cast<size_t>(name_len) >= sizeof(addr.sun_path) - 1) {
        close(fd);
        return false;
    }

    const socklen_t addr_len =
        static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + static_cast<size_t>(name_len));
    if (connect(fd, reinterpret_cast<const sockaddr *>(&addr), addr_len) != 0) {
        close(fd);
        return false;
    }

    ucred cred{};
    socklen_t cred_len = sizeof(cred);
    const bool authenticated = getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &cred_len) == 0 &&
                               cred_len == sizeof(cred) && cred.pid == self_pid &&
                               cred.uid == self_uid;
    close(fd);
    return authenticated;
}

NativeOnModuleLoaded InitFlutterAppHost(const FlutterAppSpec *spec) {
    if (!spec || !spec->package_name || !spec->feature_key || !spec->on_dart_loaded) {
        return nullptr;
    }
    const char *tag = spec->log_tag ? spec->log_tag : "UniHookFlutter";
    g_active_spec.store(spec, std::memory_order_release);
    if (!g_atfork_registered.exchange(true, std::memory_order_acq_rel)) {
        pthread_atfork(nullptr, nullptr, AfterFork);
    }
    __android_log_print(ANDROID_LOG_INFO, tag, "native_init pid=%d uid=%d target=%s feature=%s",
                        getpid(), getuid(), spec->package_name, spec->feature_key);
    LoadedLibraryInfo dart{};
    if (NativeHookBackend::FindLoadedLibrary(kDartLib, dart) && dart.base) {
        TryHandleDartLoaded();
    }
    return OnModuleLoaded;
}

} // namespace unihook::native
