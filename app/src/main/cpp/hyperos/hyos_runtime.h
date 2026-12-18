#pragma once

#include "../core/elf_resolver.h"
#include <stddef.h>
#include <stdint.h>

namespace unihook::native::hyos {

// Process check for HyperOS native spawner (/system_ext/bin/hyos_spawner).
bool IsHyosSpawner();

// Resolved global offsets inside libapp_launcher.so needed by HyperOS C APIs.
struct RuntimeLayout {
    uintptr_t runtime_slot_rva = 0;
    uintptr_t runtime_state_rva = 0;
    uintptr_t string_vtable_rva = 0;
    uintptr_t string_vtable_words[5]{};
};

// Dynamically resolves Runtime global slot (via App::on_attach -> content_resolver_new)
// and RString vtable (via destructor_vec -> 0xf header) from libapp_launcher.so.
bool ResolveRuntimeLayout(const elf::ElfImage &launcher_elf, const elf::MiniDebugTable &debug,
                          RuntimeLayout &out, elf::Error &error);
bool ValidateLoadedRuntimeLayout(const elf::ImageIdentity &identity, uintptr_t launcher_base,
                                 const RuntimeLayout &layout, elf::Error &error);

// Verified HyperOS abi_stable FFI structs (aarch64).
struct RString {
    char *data;
    size_t length;
    size_t capacity;
    const void *vtable;
};

struct OptionRString {
    uint64_t tag; // 0 = Some, 1 = None
    RString value;
};

struct OptionStrSlice {
    uint64_t tag; // 0 = Some, 1 = None
    const char *data;
    size_t length;
};

struct UriNewResult {
    uint64_t status; // (status & 1) == 0 => Ok
    void *uri;
};

struct ContentResolverCallResult {
    uint8_t tag; // 0 = Ok, 1 = Err
    uint8_t padding[7];
    union {
        struct {
            uint8_t some_tag; // 0 = Some(bundle), 1 = None
            uint8_t pad[7];
            void *bundle;
        } ok;
        struct {
            uint64_t code;
            RString message;
        } err;
    };
};

struct TaskStackResult {
    uint8_t tag; // 0 = Ok, 1 = Err
    uint8_t padding[7];
    union {
        void *value;
        RString error;
    };
};

static_assert(sizeof(RString) == 32);
static_assert(sizeof(OptionRString) == 40);
static_assert(sizeof(OptionStrSlice) == 24);
static_assert(sizeof(UriNewResult) == 16);
static_assert(sizeof(ContentResolverCallResult) == 48);
static_assert(sizeof(TaskStackResult) == 40);

// Rust alloc::string::String inside Option<String> with niche capacity == UINT64_MAX.
struct RustOptionString {
    uint64_t capacity;
    const char *data;
    uint64_t length;
};

// Reusable C API wrapper for HyperOS Intent / Bundle / ComponentName / Uri construction.
class IntentApi {
  public:
    bool resolve(void *dl_handle, const void *string_vtable);
    bool isReady() const { return ready_; }

    void *createIntent() const { return intent_default_(); }
    void dropIntent(void *intent) const {
        if (intent) intent_drop_(intent);
    }
    void setFlags(void *intent, uint32_t flags) const { intent_set_flags_(intent, flags); }

    bool setComponent(void *intent, const char *pkg, const char *cls) const;
    bool setDataUri(void *intent, const char *uri_text) const;
    bool setPackageDataUri(void *intent, const char *package_name) const;
    bool setSingleStringExtra(void *intent, const char *key, const char *value) const;

    bool readBundleBoolean(void *bundle, const char *key, bool &out_value) const;
    void dropBundle(void *bundle) const {
        if (bundle) bundle_drop_(bundle);
    }

  private:
    bool makeOwnedRString(const char *text, RString &out) const;

    void *(*intent_default_)() = nullptr;
    void (*intent_drop_)(void *) = nullptr;
    void (*intent_set_component_)(void *, void *) = nullptr;
    void (*intent_set_data_)(void *, void *) = nullptr;
    void (*intent_set_extras_)(void *, void *) = nullptr;
    void (*intent_set_flags_)(void *, uint32_t) = nullptr;
    void *(*component_name_new_)(const char *, size_t, const char *, size_t) = nullptr;
    UriNewResult (*uri_new_)(const char *, size_t) = nullptr;
    UriNewResult (*uri_from_parts_)(const char *, size_t, const char *, size_t,
                                    const OptionStrSlice *) = nullptr;
    void *(*bundle_default_)() = nullptr;
    void (*bundle_drop_)(void *) = nullptr;
    void (*bundle_insert_string_)(void *, RString *, OptionRString *) = nullptr;
    uint32_t (*bundle_get_boolean_)(void *, const char *, size_t) = nullptr;
    const void *string_vtable_ = nullptr;
    bool ready_ = false;
};

// Reusable C API wrapper for HyperOS MotionEvent inspection.
class MotionApi {
  public:
    bool resolve(void *dl_handle);
    bool isReady() const { return ready_; }

    int32_t getActionMasked(void *ev) const { return get_action_masked_(ev); }
    int64_t getDownTime(void *ev) const { return get_down_time_(ev); }
    int64_t getEventTime(void *ev) const { return get_event_time_(ev); }
    size_t getPointerCount(void *ev) const { return get_pointer_count_(ev); }
    float getX(void *ev) const { return get_x_(ev); }
    float getY(void *ev) const { return get_y_(ev); }

  private:
    int32_t (*get_action_masked_)(void *) = nullptr;
    int64_t (*get_down_time_)(void *) = nullptr;
    int64_t (*get_event_time_)(void *) = nullptr;
    size_t (*get_pointer_count_)(void *) = nullptr;
    float (*get_x_)(void *) = nullptr;
    float (*get_y_)(void *) = nullptr;
    bool ready_ = false;
};

// Reusable C API wrapper for HyperOS ContentResolver::call queries.
class ContentResolverApi {
  public:
    bool resolve(void *dl_handle, uintptr_t launcher_base, const RuntimeLayout &layout);
    bool isReady() const { return ready_; }

    // Calls ContentProvider.call(authority, method, null, null) and returns the owned Bundle*
    // (caller must drop via intent_api.dropBundle), or nullptr on failure.
    void *callBundle(const char *authority, const char *method) const;

    // Calls ContentProvider.call(authority, method, null, null) and reads a boolean extra.
    // Returns false if runtime is uninitialized, call fails, or key is absent.
    bool queryBoolean(const IntentApi &intent_api, const char *authority, const char *method,
                      const char *key, bool &out_value) const;

    // Reads a Settings.Secure string key into out_buf (null-terminated).
    // Returns false if runtime is uninitialized, symbol missing, key absent, or value overflows.
    bool querySecureString(const char *key, char *out_buf, size_t buf_cap) const;

  private:
    void *(*resolver_new_)(void **) = nullptr;
    void (*resolver_delete_)(void *) = nullptr;
    ContentResolverCallResult (*resolver_call_)(void *, const char *, size_t, const char *, size_t,
                                                const OptionStrSlice *, void *) = nullptr;
    OptionRString (*secure_get_string_)(void *, const char *, size_t) = nullptr;
    void **runtime_slot_ = nullptr;
    const uint32_t *runtime_state_ = nullptr;
    bool ready_ = false;
};

// Reusable C API wrapper for HyperOS TaskStackBuilder Activity launching.
class TaskStackApi {
  public:
    bool resolve(void *dl_handle, uintptr_t launcher_base, const RuntimeLayout &layout);
    bool isReady() const { return ready_; }

    // Launches intent via TaskStackBuilder.addNextIntentWithParentStack + startUis.
    // Consumes intent ownership on success (and drops it on failure if not consumed).
    bool startWithParentStack(const IntentApi &intent_api, void *intent) const;

  private:
    void *(*create_)() = nullptr;
    void (*drop_)(void *) = nullptr;
    TaskStackResult (*add_next_with_parent_)(void *, void *) = nullptr;
    TaskStackResult (*start_uis_)(void *, void **, void *) = nullptr;
    void **runtime_slot_ = nullptr;
    const uint32_t *runtime_state_ = nullptr;
    bool ready_ = false;
};

// Reusable C API wrapper for HyperOS haptic feedback (linear motor / standard vibrator).
class HapticApi {
  public:
    bool resolve(void *dl_handle, uintptr_t launcher_base, const RuntimeLayout &layout);
    bool isReady() const { return ready_; }

    void performLongPress() const;

  private:
    bool (*do_support_haptic_)(const char *, size_t) = nullptr;
    bool (*is_support_linear_motor_)() = nullptr;
    void (*perform_ext_haptic_)(void **, int32_t) = nullptr;
    bool (*perform_haptic_with_ime_)(void **, int32_t, int32_t, int32_t) = nullptr;
    void *(*resolver_new_)(void **) = nullptr;
    void (*resolver_delete_)(void *) = nullptr;
    bool (*is_haptic_disabled_)(void *) = nullptr;
    void **runtime_slot_ = nullptr;
    const uint32_t *runtime_state_ = nullptr;
    bool ready_ = false;
};

} // namespace unihook::native::hyos
