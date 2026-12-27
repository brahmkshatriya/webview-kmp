#define KTN_WPE_DYNAMIC_API_IMPL
#include "wpe_webview_internal.hpp"

#include <dlfcn.h>

#include <atomic>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace {

constexpr const char *kDisabledMessage = "WPE WebKit disabled by WEBVIEW_KMP_DISABLE_WPE";
constexpr const char *kDefaultCandidates[] = {
    "libWPEWebKit-2.0.so.1",
    "libWPEWebKit-2.0.so.2",
    "libWPEWebKit-2.0.so",
};
constexpr const char *kCompanionLibraries[] = {
    "libsoup-3.0.so.0",
    "libgio-2.0.so.0",
    "libgobject-2.0.so.0",
    "libglib-2.0.so.0",
};

std::once_flag g_load_once;
std::atomic<bool> g_loaded{false};
ktn::wpe::WpeApi g_api{};
std::string g_status;

bool is_disabled_by_env() {
    const char *value = std::getenv("WEBVIEW_KMP_DISABLE_WPE");
    if (!value || !value[0]) return false;
    return std::strcmp(value, "1") == 0 ||
        std::strcmp(value, "true") == 0 ||
        std::strcmp(value, "TRUE") == 0 ||
        std::strcmp(value, "yes") == 0 ||
        std::strcmp(value, "YES") == 0;
}

bool is_missing_library_error(const std::string &error) {
    return error.find("No such file or directory") != std::string::npos ||
        error.find("cannot open shared object file") != std::string::npos;
}

void close_handles(std::vector<void *> &handles) {
    for (auto it = handles.rbegin(); it != handles.rend(); ++it) {
        if (*it) dlclose(*it);
    }
    handles.clear();
}

void *open_wpe_library(std::string &error_out) {
    std::vector<const char *> candidates;
    const char *override_path = std::getenv("WEBVIEW_KMP_WPE_LIBRARY");
    if (override_path && override_path[0]) {
        candidates.push_back(override_path);
    } else {
        for (const char *candidate : kDefaultCandidates) {
            candidates.push_back(candidate);
        }
    }

    std::string primary_name = candidates.front();
    std::string best_error;
    for (const char *candidate : candidates) {
        dlerror();
        void *handle = dlopen(candidate, RTLD_NOW | RTLD_LOCAL);
        if (handle) return handle;

        const char *raw_error = dlerror();
        std::string current = raw_error ? raw_error : "unknown dlopen failure";
        if (best_error.empty() || (is_missing_library_error(best_error) && !is_missing_library_error(current))) {
            primary_name = candidate;
            best_error = std::move(current);
        }
    }

    error_out = "WPE WebKit runtime (" + primary_name + ") could not be loaded: " + best_error;
    return nullptr;
}

void *resolve_symbol(
    void *wpe_handle,
    std::vector<void *> &companion_handles,
    bool &companions_opened,
    const char *name
) {
    if (void *sym = dlsym(wpe_handle, name)) return sym;
    if (!companions_opened) {
        companions_opened = true;
        for (const char *lib_name : kCompanionLibraries) {
            if (void *handle = dlopen(lib_name, RTLD_NOW | RTLD_LOCAL)) {
                companion_handles.push_back(handle);
            }
        }
    }
    for (void *handle : companion_handles) {
        if (void *sym = dlsym(handle, name)) return sym;
    }
    return nullptr;
}

void load_runtime_once() {
    std::string load_error;
    void *wpe_handle = open_wpe_library(load_error);
    if (!wpe_handle) {
        g_status = std::move(load_error);
        return;
    }

    std::vector<void *> companion_handles;
    bool companions_opened = false;
    ktn::wpe::WpeApi loaded{};

#define KTN_WPE_RESOLVE_REQUIRED(name) \
    do { \
        void *raw = resolve_symbol(wpe_handle, companion_handles, companions_opened, #name); \
        if (!raw) { \
            g_status = "WPE WebKit runtime is missing required symbol: " #name; \
            close_handles(companion_handles); \
            dlclose(wpe_handle); \
            return; \
        } \
        loaded.name = reinterpret_cast<decltype(loaded.name)>(raw); \
    } while (0);

    KTN_WPE_REQUIRED_SYMBOLS(KTN_WPE_RESOLVE_REQUIRED)
#undef KTN_WPE_RESOLVE_REQUIRED

#define KTN_WPE_RESOLVE_OPTIONAL(name) \
    do { \
        void *raw = resolve_symbol(wpe_handle, companion_handles, companions_opened, #name); \
        loaded.name = reinterpret_cast<decltype(loaded.name)>(raw); \
    } while (0);

    KTN_WPE_OPTIONAL_SYMBOLS(KTN_WPE_RESOLVE_OPTIONAL)
#undef KTN_WPE_RESOLVE_OPTIONAL

    g_api = loaded;
    g_status.clear();
    g_loaded.store(true, std::memory_order_release);
}

bool is_instance_of(gpointer ptr, GType type) {
    if (!ptr) return false;
    auto *inst = reinterpret_cast<GTypeInstance *>(ptr);
    if (inst->g_class && inst->g_class->g_type == type) return true;
    return g_api.g_type_check_instance_is_a(inst, type) != FALSE;
}

} // namespace

namespace ktn::wpe {

bool ensure_runtime_loaded() {
    if (is_disabled_by_env()) return false;
    std::call_once(g_load_once, load_runtime_once);
    return g_loaded.load(std::memory_order_acquire);
}

bool is_runtime_loaded() {
    return g_loaded.load(std::memory_order_acquire);
}

const char *runtime_status() {
    if (is_disabled_by_env()) return kDisabledMessage;
    std::call_once(g_load_once, load_runtime_once);
    return g_loaded.load(std::memory_order_acquire) ? nullptr : g_status.c_str();
}

const WpeApi &api() {
    return g_api;
}

bool is_dma_buf_buffer(gpointer ptr) {
    return g_loaded.load(std::memory_order_acquire) &&
        is_instance_of(ptr, g_api.wpe_buffer_dma_buf_get_type());
}

bool is_shm_buffer(gpointer ptr) {
    return g_loaded.load(std::memory_order_acquire) &&
        is_instance_of(ptr, g_api.wpe_buffer_shm_get_type());
}

} // namespace ktn::wpe

extern "C" {

int ktn_wpe_webview_runtime_available(void) {
    return ktn::wpe::ensure_runtime_loaded() ? 1 : 0;
}

const char *ktn_wpe_webview_runtime_status(void) {
    return ktn::wpe::runtime_status();
}

} // extern "C"
