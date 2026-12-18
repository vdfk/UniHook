#include "hyos_runtime.h"

#ifdef __ANDROID__
#include <android/log.h>
#endif
#include <dlfcn.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

namespace unihook::native::hyos {
namespace {

constexpr char kLogTag[] = "UniHookHyos";

template <typename Fn> bool ResolveSymbol(Fn &out, void *handle, const char *name) {
    out = reinterpret_cast<Fn>(dlsym(handle, name));
    if (!out) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "missing HyperOS symbol: %s", name);
#else
        fprintf(stderr, "[%s] missing HyperOS symbol: %s\n", kLogTag, name);
#endif
    }
    return out != nullptr;
}

void DropOwnedRString(RString &str) {
    if (!str.data || !str.vtable) return;
    uintptr_t drop_addr = 0;
    memcpy(&drop_addr, reinterpret_cast<const uint8_t *>(str.vtable) + 24, sizeof(drop_addr));
    if (drop_addr) {
        reinterpret_cast<void (*)(RString *)>(drop_addr)(&str);
    }
}

} // namespace

bool IsHyosSpawner() {
    char exe[256]{};
    const ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    return n > 0 && strcmp(exe, "/system_ext/bin/hyos_spawner") == 0;
}

bool ResolveRuntimeLayout(const elf::ElfImage &launcher_elf, const elf::MiniDebugTable &debug,
                          RuntimeLayout &out, elf::Error &error) {
    out = {};

    // 1. Resolve RString vtable via destructor_vec + header flags 0xf at slot 3.
    elf::Symbol vec_drop{};
    if (!debug.findUniqueByParts({"14destructor_vechE"}, vec_drop, error, "RString destructor")) {
        return false;
    }
    const auto str_tables = elf::aarch64::FindVtables(launcher_elf, {vec_drop.rva}, 3, 0xf);
    if (str_tables.size() != 1) {
        return elf::Fail(error, "RString vtable: %zu candidates", str_tables.size());
    }
    out.string_vtable_rva = *str_tables.begin();
    if (!elf::ExtractVtable(launcher_elf, out.string_vtable_rva, out.string_vtable_words, 0xf, 2,
                            error)) {
        return false;
    }

    // 2. Resolve Runtime global slot via App::on_attach -> atomic state check + content_resolver_new.
    constexpr std::string_view kSuffix = "Application9on_attach";
    std::vector<elf::Symbol> attach_fns;
    for (const auto &sym : debug.elf.symbols) {
        if (sym.type == STT_FUNC && sym.name.find("12app_launcher3app") != std::string_view::npos &&
            sym.name.size() >= kSuffix.size() &&
            sym.name.substr(sym.name.size() - kSuffix.size()) == kSuffix) {
            attach_fns.push_back(sym);
        }
    }
    if (attach_fns.size() != 1) {
        return elf::Fail(error, "App::on_attach: %zu candidates", attach_fns.size());
    }
    const elf::Symbol &attach = attach_fns[0];
    if (!attach.size || (attach.size % 4) != 0 ||
        !launcher_elf.at(attach.rva, attach.size, PF_R | PF_X).size) {
        return elf::Fail(error, "invalid App::on_attach range");
    }

    std::set<uintptr_t> candidates;
    unsigned confirmations = 0;
    const size_t count = attach.size / 4;
    for (size_t i = 0; i + 8 <= count; ++i) {
        const uintptr_t pc = attach.rva + i * 4;
        const uint32_t w0 = launcher_elf.instruction(pc);
        const uint32_t w1 = launcher_elf.instruction(pc + 4);
        const uint32_t w2 = launcher_elf.instruction(pc + 8);
        const uint32_t w3 = launcher_elf.instruction(pc + 12);
        const uint32_t w4 = launcher_elf.instruction(pc + 16);
        const uint32_t w5 = launcher_elf.instruction(pc + 20);
        uintptr_t state = 0, slot = 0;
        if (!elf::aarch64::AddressPair(w0, w1, pc, 8, state) || w2 != 0x88dffd08u ||
            (w3 & 0xff00001fu) != 0x35000008u ||
            !elf::aarch64::AddressPair(w4, w5, pc + 16, 0, slot) || state != slot + 8) {
            continue;
        }
        size_t call_idx = 6;
        const uint32_t w6 = launcher_elf.instruction(pc + 24);
        if ((w6 & 0xffe0ffe0u) == 0xaa0003e0u && (w6 & 31u) != 0u) ++call_idx;
        if (!elf::aarch64::ImportCall(launcher_elf, pc + call_idx * 4, "content_resolver_new")) {
            continue;
        }
        if ((slot % 8) != 0 || !launcher_elf.contains(slot, 12, PF_R | PF_W, PF_X)) {
            return elf::Fail(error, "Runtime slot outside writable data segments");
        }
        candidates.insert(slot);
        ++confirmations;
    }
    if (confirmations < 2 || candidates.size() != 1) {
        return elf::Fail(error, "Runtime slot confirmation failed (%u confirms, %zu candidates)",
                         confirmations, candidates.size());
    }
    out.runtime_slot_rva = *candidates.begin();
    out.runtime_state_rva = out.runtime_slot_rva + 8;
    return true;
}

bool ValidateLoadedRuntimeLayout(const elf::ImageIdentity &identity, uintptr_t launcher_base,
                                 const RuntimeLayout &layout, elf::Error &error) {
    if (!elf::RangeInIdentity(identity, layout.runtime_slot_rva, 12, PF_R | PF_W)) {
        return elf::Fail(error, "mapped Runtime slot outside RW segment");
    }
    return elf::ValidateLoadedVtable(identity, launcher_base, layout.string_vtable_rva,
                                     layout.string_vtable_words, error);
}

bool IntentApi::resolve(void *dl_handle, const void *string_vtable) {
    ready_ = false;
    string_vtable_ = string_vtable;
    if (!dl_handle || !string_vtable) return false;
    ready_ = ResolveSymbol(intent_default_, dl_handle, "Intent_default") &&
             ResolveSymbol(intent_drop_, dl_handle, "Intent_drop") &&
             ResolveSymbol(intent_set_component_, dl_handle, "Intent_set_component") &&
             ResolveSymbol(intent_set_data_, dl_handle, "Intent_set_data") &&
             ResolveSymbol(intent_set_extras_, dl_handle, "Intent_set_extras") &&
             ResolveSymbol(intent_set_flags_, dl_handle, "Intent_set_flags") &&
             ResolveSymbol(component_name_new_, dl_handle, "ComponentName_new") &&
             ResolveSymbol(uri_new_, dl_handle, "Uri_new") &&
             ResolveSymbol(uri_from_parts_, dl_handle, "Uri_from_parts") &&
             ResolveSymbol(bundle_default_, dl_handle, "Bundle_default") &&
             ResolveSymbol(bundle_drop_, dl_handle, "Bundle_drop") &&
             ResolveSymbol(bundle_insert_string_, dl_handle, "Bundle_insert_string") &&
             ResolveSymbol(bundle_get_boolean_, dl_handle, "Bundle_get_boolean");
    return ready_;
}

bool IntentApi::makeOwnedRString(const char *text, RString &out) const {
    if (!text || !string_vtable_) return false;
    const size_t len = strlen(text);
    char *buf = static_cast<char *>(malloc(len ? len : 1));
    if (!buf) return false;
    if (len) memcpy(buf, text, len);
    out = {buf, len, len, string_vtable_};
    return true;
}

bool IntentApi::setComponent(void *intent, const char *pkg, const char *cls) const {
    if (!ready_ || !intent || !pkg || !cls) return false;
    void *component = component_name_new_(pkg, strlen(pkg), cls, strlen(cls));
    if (!component) return false;
    intent_set_component_(intent, component); // consumes component
    return true;
}

bool IntentApi::setDataUri(void *intent, const char *uri_text) const {
    if (!ready_ || !intent || !uri_text) return false;
    const UriNewResult res = uri_new_(uri_text, strlen(uri_text));
    if ((res.status & 1u) != 0 || !res.uri) return false;
    intent_set_data_(intent, res.uri); // consumes uri
    return true;
}

bool IntentApi::setPackageDataUri(void *intent, const char *package_name) const {
    if (!ready_ || !intent || !package_name) return false;
    const size_t pkg_len = strlen(package_name);
    if (pkg_len == 0 || pkg_len > 240) return false;
    char uri_buf[264]{};
    const int n = snprintf(uri_buf, sizeof(uri_buf), "package:%s", package_name);
    if (n <= 8 || static_cast<size_t>(n) >= sizeof(uri_buf)) return false;
    return setDataUri(intent, uri_buf);
}

bool IntentApi::setSingleStringExtra(void *intent, const char *key, const char *value) const {
    if (!ready_ || !intent || !key || !value) return false;
    void *bundle = bundle_default_();
    if (!bundle) return false;
    RString rkey{};
    OptionRString rval{};
    rval.tag = 0; // Some
    if (!makeOwnedRString(key, rkey)) {
        bundle_drop_(bundle);
        return false;
    }
    if (!makeOwnedRString(value, rval.value)) {
        free(rkey.data);
        bundle_drop_(bundle);
        return false;
    }
    bundle_insert_string_(bundle, &rkey, &rval); // consumes rkey and rval
    intent_set_extras_(intent, bundle);          // consumes bundle
    return true;
}

bool IntentApi::readBundleBoolean(void *bundle, const char *key, bool &out_value) const {
    if (!ready_ || !bundle || !key) return false;
    const uint32_t packed = bundle_get_boolean_(bundle, key, strlen(key));
    if ((packed & 1u) != 0) return false; // Option::None
    out_value = ((packed >> 8) & 1u) != 0;
    return true;
}

bool MotionApi::resolve(void *dl_handle) {
    ready_ = false;
    if (!dl_handle) return false;
    ready_ = ResolveSymbol(get_action_masked_, dl_handle, "input_MotionEvent_getActionMasked") &&
             ResolveSymbol(get_down_time_, dl_handle, "input_MotionEvent_getDownTime") &&
             ResolveSymbol(get_event_time_, dl_handle, "input_MotionEvent_getEventTime") &&
             ResolveSymbol(get_pointer_count_, dl_handle, "input_MotionEvent_getPointerCount") &&
             ResolveSymbol(get_x_, dl_handle, "input_MotionEvent_getX") &&
             ResolveSymbol(get_y_, dl_handle, "input_MotionEvent_getY");
    return ready_;
}

bool ContentResolverApi::resolve(void *dl_handle, uintptr_t launcher_base,
                                 const RuntimeLayout &layout) {
    ready_ = false;
    if (!dl_handle || !launcher_base || !layout.runtime_slot_rva || !layout.runtime_state_rva) {
        return false;
    }
    runtime_slot_ = reinterpret_cast<void **>(launcher_base + layout.runtime_slot_rva);
    runtime_state_ = reinterpret_cast<const uint32_t *>(launcher_base + layout.runtime_state_rva);
    ready_ = ResolveSymbol(resolver_new_, dl_handle, "content_resolver_new") &&
             ResolveSymbol(resolver_delete_, dl_handle, "content_resolver_delete") &&
             ResolveSymbol(resolver_call_, dl_handle, "content_resolver_operation_call");
    secure_get_string_ = reinterpret_cast<decltype(secure_get_string_)>(
        dlsym(dl_handle, "settings_secure_get_string"));
    return ready_;
}

void *ContentResolverApi::callBundle(const char *authority, const char *method) const {
    if (!ready_ || !authority || !method) return nullptr;
    const uint32_t state = __atomic_load_n(runtime_state_, __ATOMIC_ACQUIRE);
    void *rt = __atomic_load_n(runtime_slot_, __ATOMIC_ACQUIRE);
    if (state != 0u || rt == nullptr) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "ContentResolver runtime not ready: state=%u slot=%p", state, rt);
#endif
        return nullptr;
    }

    void *resolver = resolver_new_(runtime_slot_);
    if (!resolver) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "content_resolver_new returned null");
#endif
        return nullptr;
    }

    const OptionStrSlice none_arg{1, nullptr, 0};
    ContentResolverCallResult res = resolver_call_(resolver, authority, strlen(authority), method,
                                                   strlen(method), &none_arg, nullptr);
    resolver_delete_(resolver);

    if ((res.tag & 1u) != 0) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "ContentResolver.call(%s, %s) err: code=%llu msg=%.*s", authority,
                            method, static_cast<unsigned long long>(res.err.code),
                            res.err.message.data ? static_cast<int>(res.err.message.length) : 0,
                            res.err.message.data ? res.err.message.data : "");
#endif
        DropOwnedRString(res.err.message);
        return nullptr;
    }
    if ((res.ok.some_tag & 1u) != 0 || !res.ok.bundle) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "ContentResolver.call(%s, %s) returned empty bundle (some_tag=%u)",
                            authority, method, static_cast<unsigned>(res.ok.some_tag));
#endif
        return nullptr;
    }
    return res.ok.bundle;
}

bool ContentResolverApi::queryBoolean(const IntentApi &intent_api, const char *authority,
                                      const char *method, const char *key, bool &out_value) const {
    if (!intent_api.isReady() || !key) return false;
    void *bundle = callBundle(authority, method);
    if (!bundle) return false;
    const bool found = intent_api.readBundleBoolean(bundle, key, out_value);
    intent_api.dropBundle(bundle);
    return found;
}

bool ContentResolverApi::querySecureString(const char *key, char *out_buf, size_t buf_cap) const {
    if (!ready_ || !secure_get_string_ || !key || !out_buf || buf_cap == 0) return false;
    out_buf[0] = '\0';
    const uint32_t state = __atomic_load_n(runtime_state_, __ATOMIC_ACQUIRE);
    void *rt = __atomic_load_n(runtime_slot_, __ATOMIC_ACQUIRE);
    if (state != 0u || rt == nullptr) return false;

    void *resolver = resolver_new_(runtime_slot_);
    if (!resolver) return false;

    OptionRString res = secure_get_string_(resolver, key, strlen(key));
    resolver_delete_(resolver);

    if ((res.tag & 1u) != 0) return false; // Option::None
    const size_t len = res.value.length;
    bool copied = false;
    if (len < buf_cap && (len == 0 || res.value.data != nullptr)) {
        if (len > 0) memcpy(out_buf, res.value.data, len);
        out_buf[len] = '\0';
        copied = true;
    }
    DropOwnedRString(res.value);
    return copied;
}

bool TaskStackApi::resolve(void *dl_handle, uintptr_t launcher_base, const RuntimeLayout &layout) {
    ready_ = false;
    if (!dl_handle || !launcher_base || !layout.runtime_slot_rva || !layout.runtime_state_rva) {
        return false;
    }
    runtime_slot_ = reinterpret_cast<void **>(launcher_base + layout.runtime_slot_rva);
    runtime_state_ = reinterpret_cast<const uint32_t *>(launcher_base + layout.runtime_state_rva);
    ready_ = ResolveSymbol(create_, dl_handle, "TaskStackBuilder_create") &&
             ResolveSymbol(drop_, dl_handle, "TaskStackBuilder_drop") &&
             ResolveSymbol(add_next_with_parent_, dl_handle,
                           "TaskStackBuilder_add_next_intent_with_parent_stack") &&
             ResolveSymbol(start_uis_, dl_handle, "TaskStackBuilder_start_uis");
    return ready_;
}

bool TaskStackApi::startWithParentStack(const IntentApi &intent_api, void *intent) const {
    if (!ready_ || !intent) return false;
    const uint32_t state = __atomic_load_n(runtime_state_, __ATOMIC_ACQUIRE);
    void *rt = __atomic_load_n(runtime_slot_, __ATOMIC_ACQUIRE);
    if (state != 0u || rt == nullptr) {
        intent_api.dropIntent(intent);
        return false;
    }

    void *builder = create_();
    if (!builder) {
        intent_api.dropIntent(intent);
        return false;
    }

    // add_next_intent_with_parent_stack consumes intent ownership.
    TaskStackResult add_res = add_next_with_parent_(builder, intent);
    if ((add_res.tag & 1u) != 0) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "TaskStackBuilder.addNextIntentWithParentStack failed: %.*s",
                            add_res.error.data ? static_cast<int>(add_res.error.length) : 0,
                            add_res.error.data ? add_res.error.data : "");
#endif
        DropOwnedRString(add_res.error);
        drop_(builder);
        return false;
    }

    TaskStackResult start_res = start_uis_(builder, runtime_slot_, nullptr);
    drop_(builder);
    if ((start_res.tag & 1u) != 0) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, kLogTag,
                            "TaskStackBuilder.startUis failed: %.*s",
                            start_res.error.data ? static_cast<int>(start_res.error.length) : 0,
                            start_res.error.data ? start_res.error.data : "");
#endif
        DropOwnedRString(start_res.error);
        return false;
    }
    return true;
}

bool HapticApi::resolve(void *dl_handle, uintptr_t launcher_base, const RuntimeLayout &layout) {
    ready_ = false;
    if (!dl_handle || !launcher_base || !layout.runtime_slot_rva || !layout.runtime_state_rva) {
        return false;
    }
    runtime_slot_ = reinterpret_cast<void **>(launcher_base + layout.runtime_slot_rva);
    runtime_state_ = reinterpret_cast<const uint32_t *>(launcher_base + layout.runtime_state_rva);
    // Optional capability/fallback symbols — resolve what's present.
    do_support_haptic_ =
        reinterpret_cast<decltype(do_support_haptic_)>(dlsym(dl_handle, "HapticFeedback_do_support_haptic"));
    is_support_linear_motor_ = reinterpret_cast<decltype(is_support_linear_motor_)>(
        dlsym(dl_handle, "HapticFeedback_is_support_linear_motor_vibrate"));
    perform_ext_haptic_ = reinterpret_cast<decltype(perform_ext_haptic_)>(
        dlsym(dl_handle, "HapticFeedback_perform_ext_haptic_feedback"));
    perform_haptic_with_ime_ = reinterpret_cast<decltype(perform_haptic_with_ime_)>(
        dlsym(dl_handle, "HapticFeedback_perform_haptic_feedback_with_ime"));
    resolver_new_ =
        reinterpret_cast<decltype(resolver_new_)>(dlsym(dl_handle, "content_resolver_new"));
    resolver_delete_ =
        reinterpret_cast<decltype(resolver_delete_)>(dlsym(dl_handle, "content_resolver_delete"));
    is_haptic_disabled_ = reinterpret_cast<decltype(is_haptic_disabled_)>(
        dlsym(dl_handle, "miui_settings_system_is_haptic_feedback_disabled"));
    ready_ = (perform_ext_haptic_ != nullptr) || (perform_haptic_with_ime_ != nullptr);
    return ready_;
}

void HapticApi::performLongPress() const {
    if (!ready_) return;
    const uint32_t state = __atomic_load_n(runtime_state_, __ATOMIC_ACQUIRE);
    void *rt = __atomic_load_n(runtime_slot_, __ATOMIC_ACQUIRE);
    if (state != 0u || rt == nullptr) return;

    if (resolver_new_ && resolver_delete_ && is_haptic_disabled_) {
        void *cr = resolver_new_(runtime_slot_);
        if (cr) {
            const bool disabled = is_haptic_disabled_(cr);
            resolver_delete_(cr);
            if (disabled) return;
        }
    }

    // Prefer HyperOS 2.0 / linear motor long-press feedback (effect 0 = LONG_PRESS);
    // fall back to standard HapticFeedbackConstants.LONG_PRESS (0).
    constexpr char kHapticV2[] = "2.0";
    const bool ext_supported =
        (do_support_haptic_ && do_support_haptic_(kHapticV2, sizeof(kHapticV2) - 1)) ||
        (is_support_linear_motor_ && is_support_linear_motor_());
    if (perform_ext_haptic_ && ext_supported) {
        perform_ext_haptic_(runtime_slot_, 0);
    } else if (perform_haptic_with_ime_) {
        perform_haptic_with_ime_(runtime_slot_, 0, 0, 0);
    } else if (perform_ext_haptic_) {
        perform_ext_haptic_(runtime_slot_, 0);
    }
}

} // namespace unihook::native::hyos
