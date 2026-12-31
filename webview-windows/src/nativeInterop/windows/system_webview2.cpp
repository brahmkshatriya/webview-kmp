#include "webview2_internal.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cwchar>
#include <unordered_map>

#ifndef WM_DPICHANGED_AFTERPARENT
#define WM_DPICHANGED_AFTERPARENT 0x02E3
#endif

#ifdef KTN_WEBVIEW2_EMBEDDED_LOADER
namespace ktn::webview2 {
extern const wchar_t kEmbeddedWebView2LoaderTag[];
extern const std::uint8_t kEmbeddedWebView2LoaderBytes[];
extern const std::size_t kEmbeddedWebView2LoaderSize;
} // namespace ktn::webview2
#endif

namespace {

using ktn::webview_bridge::kProfileModeDefault;
using ktn::webview_bridge::kProfileModeEphemeral;

thread_local std::string runtime_status;

std::wstring local_app_data_dir() {
    wchar_t buffer[MAX_PATH]{};
    const DWORD size = GetEnvironmentVariableW(L"LOCALAPPDATA", buffer, MAX_PATH);
    if (size == 0 || size >= MAX_PATH) return {};
    return std::wstring(buffer, size);
}

#ifdef KTN_WEBVIEW2_EMBEDDED_LOADER
std::wstring embedded_loader_base_dir() {
    std::wstring base = local_app_data_dir();
    if (!base.empty()) return base;
    wchar_t temp[MAX_PATH]{};
    const DWORD length = GetTempPathW(MAX_PATH, temp);
    if (length == 0 || length >= MAX_PATH) return {};
    std::wstring result(temp, length);
    while (!result.empty() && (result.back() == L'\\' || result.back() == L'/')) {
        result.pop_back();
    }
    return result;
}

bool write_all_bytes(HANDLE file, const std::uint8_t *bytes, std::size_t size) {
    std::size_t written_total = 0;
    while (written_total < size) {
        const std::size_t remaining = size - written_total;
        const DWORD chunk = remaining > 0x40000000u
            ? 0x40000000u
            : static_cast<DWORD>(remaining);
        DWORD written = 0;
        if (!WriteFile(file, bytes + written_total, chunk, &written, nullptr) || written == 0) {
            return false;
        }
        written_total += written;
    }
    return true;
}

struct SrwLockGuard {
    SRWLOCK &lock;
    explicit SrwLockGuard(SRWLOCK &value) : lock(value) { AcquireSRWLockExclusive(&lock); }
    ~SrwLockGuard() { ReleaseSRWLockExclusive(&lock); }
};

HMODULE extract_and_load_embedded_webview2_loader() {
    static SRWLOCK extract_lock = SRWLOCK_INIT;
    SrwLockGuard guard(extract_lock);

    const std::wstring base = embedded_loader_base_dir();
    if (base.empty()) return nullptr;

    std::wstring dir = base + L"\\WebViewKmp";
    CreateDirectoryW(dir.c_str(), nullptr);
    dir += L"\\Runtime";
    CreateDirectoryW(dir.c_str(), nullptr);
    dir += L"\\";
    dir += ktn::webview2::kEmbeddedWebView2LoaderTag;
    CreateDirectoryW(dir.c_str(), nullptr);

    const std::wstring target = dir + L"\\WebView2Loader.dll";
    WIN32_FILE_ATTRIBUTE_DATA attrs{};
    if (GetFileAttributesExW(target.c_str(), GetFileExInfoStandard, &attrs) &&
        !(attrs.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY)) {
        const std::uint64_t existing_size =
            (static_cast<std::uint64_t>(attrs.nFileSizeHigh) << 32) | attrs.nFileSizeLow;
        if (existing_size == ktn::webview2::kEmbeddedWebView2LoaderSize) {
            if (HMODULE loaded = LoadLibraryW(target.c_str())) return loaded;
        }
    }

    static std::atomic<unsigned long> temp_serial{0};
    const std::wstring temp_path =
        target + L"." + std::to_wstring(GetCurrentProcessId()) + L"." +
        std::to_wstring(++temp_serial) + L".tmp";
    HANDLE file = CreateFileW(
        temp_path.c_str(),
        GENERIC_WRITE,
        0,
        nullptr,
        CREATE_ALWAYS,
        FILE_ATTRIBUTE_NORMAL,
        nullptr
    );
    if (file == INVALID_HANDLE_VALUE) return nullptr;

    const bool ok = write_all_bytes(
        file,
        ktn::webview2::kEmbeddedWebView2LoaderBytes,
        ktn::webview2::kEmbeddedWebView2LoaderSize
    );
    CloseHandle(file);
    if (!ok) {
        DeleteFileW(temp_path.c_str());
        return nullptr;
    }

    if (!MoveFileExW(temp_path.c_str(), target.c_str(), MOVEFILE_WRITE_THROUGH)) {
        // Another process may have extracted the same content-addressed DLL concurrently.
        if (HMODULE loaded = LoadLibraryW(target.c_str())) {
            DeleteFileW(temp_path.c_str());
            return loaded;
        }
        if (!MoveFileExW(
                temp_path.c_str(),
                target.c_str(),
                MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
            DeleteFileW(temp_path.c_str());
            return nullptr;
        }
    }
    return LoadLibraryW(target.c_str());
}
#endif

void delete_subdirectory_shell(const std::wstring &child) {
    // WebView2 profile contents can be nested deeply. Defer recursive cleanup
    // to the shell so read-only attributes and nested directories are handled.
    SHFILEOPSTRUCTW operation{};
    std::wstring source = child;
    source.push_back(L'\0');
    source.push_back(L'\0');
    operation.wFunc = FO_DELETE;
    operation.pFrom = source.c_str();
    operation.fFlags = FOF_NO_UI;
    SHFileOperationW(&operation);
}

std::wstring sanitize_profile_name(const char *profile_name) {
    std::wstring name = ktn::webview2::utf8_to_wide(profile_name);
    if (name.empty()) return L"default";
    for (wchar_t &character : name) {
        const bool valid =
            (character >= L'a' && character <= L'z') ||
            (character >= L'A' && character <= L'Z') ||
            (character >= L'0' && character <= L'9') ||
            character == L'.' || character == L'_' || character == L'-';
        if (!valid) character = L'_';
    }
    return name;
}

std::wstring ensure_default_user_data_folder() {
    const std::wstring local_app_data = local_app_data_dir();
    if (local_app_data.empty()) return L"WebViewKmpWebView2";
    const std::wstring parent = local_app_data + L"\\WebViewKmp";
    CreateDirectoryW(parent.c_str(), nullptr);
    const std::wstring folder = parent + L"\\WebView2";
    CreateDirectoryW(folder.c_str(), nullptr);
    return folder;
}

std::wstring ensure_ephemeral_folder() {
    const std::wstring parent = ktn::webview2::ephemeral_parent_folder_path();
    CreateDirectoryW(parent.c_str(), nullptr);
    static std::atomic<unsigned long> serial{0};
    const std::wstring folder =
        parent + L"\\Ephemeral-" + std::to_wstring(GetCurrentProcessId()) + L"-" +
        std::to_wstring(++serial);
    CreateDirectoryW(folder.c_str(), nullptr);
    return folder;
}

std::wstring ensure_persistent_profile_folder(const char *profile_name) {
    const std::wstring local_app_data = local_app_data_dir();
    std::wstring parent = local_app_data.empty() ? L"." : local_app_data;
    parent += L"\\WebViewKmp";
    CreateDirectoryW(parent.c_str(), nullptr);
    parent += L"\\Profiles";
    CreateDirectoryW(parent.c_str(), nullptr);

    const std::wstring folder = ktn::webview2::persistent_profile_folder_path(profile_name);
    CreateDirectoryW(folder.c_str(), nullptr);
    return folder;
}

constexpr const wchar_t *kContainerClassName = L"KtnWebView2Container";
constexpr const wchar_t *kOffscreenHostClassName = L"KtnWebView2OffscreenHost";
constexpr UINT_PTR kParentSubclassId = static_cast<UINT_PTR>(0x4B544E57u);

bool rect_equals(const RECT &a, const RECT &b) {
    return a.left == b.left && a.top == b.top && a.right == b.right && a.bottom == b.bottom;
}

bool is_own_webview_window(HWND hwnd) {
    if (!hwnd) return false;
    wchar_t class_name[64]{};
    const int length = GetClassNameW(hwnd, class_name, 64);
    if (length <= 0) return false;
    return std::wcscmp(class_name, kContainerClassName) == 0 ||
        std::wcscmp(class_name, kOffscreenHostClassName) == 0;
}

bool is_sdl_window(HWND hwnd) {
    if (!hwnd) return false;
    wchar_t class_name[64]{};
    const int length = GetClassNameW(hwnd, class_name, 64);
    return length > 0 && std::wcscmp(class_name, L"SDL_app") == 0;
}

bool is_valid_top_level_host(HWND hwnd, DWORD thread_id) {
    if (!hwnd || !IsWindow(hwnd)) return false;
    if (GetWindowThreadProcessId(hwnd, nullptr) != thread_id) return false;
    const LONG_PTR style = GetWindowLongPtrW(hwnd, GWL_STYLE);
    if ((style & WS_CHILD) != 0) return false;
    const LONG_PTR ex_style = GetWindowLongPtrW(hwnd, GWL_EXSTYLE);
    if ((ex_style & WS_EX_TOOLWINDOW) != 0) return false;
    return !is_own_webview_window(hwnd);
}

struct ThreadHostSearch {
    DWORD thread_id = 0;
    HWND visible_sdl = nullptr;
    HWND any_sdl = nullptr;
    HWND visible_other = nullptr;
};

BOOL CALLBACK enum_thread_host_windows(HWND hwnd, LPARAM lparam) {
    auto *search = reinterpret_cast<ThreadHostSearch *>(lparam);
    if (!search || !is_valid_top_level_host(hwnd, search->thread_id)) return TRUE;
    const bool visible = IsWindowVisible(hwnd) != FALSE;
    if (is_sdl_window(hwnd)) {
        if (visible && !search->visible_sdl) {
            search->visible_sdl = hwnd;
            return FALSE;
        }
        if (!search->any_sdl) search->any_sdl = hwnd;
        return TRUE;
    }
    if (visible && !search->visible_other) {
        search->visible_other = hwnd;
    }
    return TRUE;
}

LRESULT CALLBACK container_window_proc(HWND hwnd, UINT message, WPARAM w_param, LPARAM l_param) {
    if (message == WM_ERASEBKGND) {
        return 1;
    }
    if (message == WM_SETFOCUS) {
        auto *state = reinterpret_cast<ktn::webview2::State *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
        if (state && !state->closed && state->controller) {
            state->controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);
        }
        return 0;
    }
    if (message == WM_DPICHANGED_AFTERPARENT) {
        auto *state = reinterpret_cast<ktn::webview2::State *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
        if (state && !state->closed) {
            state->applied_embedded_state = false;
            state->apply_bounds();
            if (state->controller) {
                state->controller->NotifyParentWindowPositionChanged();
            }
        }
        return 0;
    }
    return DefWindowProcW(hwnd, message, w_param, l_param);
}

void ensure_window_classes_registered() {
    static SRWLOCK class_lock = SRWLOCK_INIT;
    static bool registered = false;
    AcquireSRWLockExclusive(&class_lock);
    if (!registered) {
        HINSTANCE instance = GetModuleHandleW(nullptr);
        WNDCLASSEXW container_class{};
        container_class.cbSize = sizeof(container_class);
        container_class.lpfnWndProc = &container_window_proc;
        container_class.hInstance = instance;
        container_class.lpszClassName = kContainerClassName;
        RegisterClassExW(&container_class);

        WNDCLASSEXW offscreen_class{};
        offscreen_class.cbSize = sizeof(offscreen_class);
        offscreen_class.lpfnWndProc = &DefWindowProcW;
        offscreen_class.hInstance = instance;
        offscreen_class.lpszClassName = kOffscreenHostClassName;
        RegisterClassExW(&offscreen_class);
        registered = true;
    }
    ReleaseSRWLockExclusive(&class_lock);
}

HWND create_offscreen_host_window() {
    ensure_window_classes_registered();
    return CreateWindowExW(
        WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE,
        kOffscreenHostClassName,
        L"WebView KMP WebView2",
        WS_POPUP,
        -32000,
        -32000,
        1,
        1,
        nullptr,
        nullptr,
        GetModuleHandleW(nullptr),
        nullptr
    );
}

HWND create_embedded_container_window(HWND parent, ktn::webview2::State *state) {
    ensure_window_classes_registered();
    HWND child = CreateWindowExW(
        0,
        kContainerClassName,
        L"",
        WS_CHILD | WS_CLIPCHILDREN | WS_CLIPSIBLINGS,
        0,
        0,
        0,
        0,
        parent,
        nullptr,
        GetModuleHandleW(nullptr),
        nullptr
    );
    if (child) {
        SetWindowLongPtrW(child, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(state));
    }
    return child;
}

void restore_focus_to_parent(HWND parent, HWND embedded_host) {
    if (!parent || !embedded_host || !IsWindow(parent)) return;
    HWND focused = GetFocus();
    if (focused && (focused == embedded_host || IsChild(embedded_host, focused))) {
        SetFocus(parent);
    }
}

struct ParentHostSubclass {
    HWND parent = nullptr;
    std::vector<std::weak_ptr<ktn::webview2::State>> views;
};

SRWLOCK g_parent_subclasses_lock = SRWLOCK_INIT;
std::unordered_map<HWND, ParentHostSubclass *> g_parent_subclasses;

std::vector<std::shared_ptr<ktn::webview2::State>> snapshot_attached_views(ParentHostSubclass *entry) {
    std::vector<std::shared_ptr<ktn::webview2::State>> active;
    if (!entry) return active;
    AcquireSRWLockExclusive(&g_parent_subclasses_lock);
    active.reserve(entry->views.size());
    auto it = entry->views.begin();
    while (it != entry->views.end()) {
        if (auto locked = it->lock(); locked && !locked->closed) {
            active.push_back(std::move(locked));
            ++it;
        } else {
            it = entry->views.erase(it);
        }
    }
    ReleaseSRWLockExclusive(&g_parent_subclasses_lock);
    return active;
}

LRESULT CALLBACK parent_host_subclass_proc(
    HWND hwnd,
    UINT message,
    WPARAM w_param,
    LPARAM l_param,
    UINT_PTR subclass_id,
    DWORD_PTR ref_data
) {
    auto *entry = reinterpret_cast<ParentHostSubclass *>(ref_data);
    if (!entry) return DefSubclassProc(hwnd, message, w_param, l_param);

    if (message == WM_LBUTTONDOWN ||
        message == WM_RBUTTONDOWN ||
        message == WM_MBUTTONDOWN ||
        message == WM_NCLBUTTONDOWN) {
        const auto active = snapshot_attached_views(entry);
        HWND focused = GetFocus();
        if (focused && focused != hwnd) {
            for (const auto &view : active) {
                if (view->embedded_host &&
                    (focused == view->embedded_host || IsChild(view->embedded_host, focused))) {
                    SetFocus(hwnd);
                    break;
                }
            }
        }
        return DefSubclassProc(hwnd, message, w_param, l_param);
    }

    if (message == WM_MOVE || message == WM_MOVING || message == WM_WINDOWPOSCHANGED) {
        const LRESULT result = DefSubclassProc(hwnd, message, w_param, l_param);
        for (const auto &view : snapshot_attached_views(entry)) {
            if (view->embedded && view->controller) {
                view->controller->NotifyParentWindowPositionChanged();
            }
        }
        return result;
    }

    if (message == WM_SIZE) {
        const LRESULT result = DefSubclassProc(hwnd, message, w_param, l_param);
        const bool minimized = (w_param == SIZE_MINIMIZED);
        for (const auto &view : snapshot_attached_views(entry)) {
            if (!view->embedded) continue;
            view->parent_minimized = minimized;
            view->sync_embedded_visibility();
            if (!minimized && view->controller) {
                view->controller->NotifyParentWindowPositionChanged();
            }
        }
        return result;
    }

    if (message == WM_SHOWWINDOW) {
        const LRESULT result = DefSubclassProc(hwnd, message, w_param, l_param);
        const bool hidden = (w_param == FALSE);
        for (const auto &view : snapshot_attached_views(entry)) {
            if (!view->embedded) continue;
            view->parent_hidden = hidden;
            view->sync_embedded_visibility();
        }
        return result;
    }

    if (message == WM_NCDESTROY) {
        const auto active = snapshot_attached_views(entry);
        AcquireSRWLockExclusive(&g_parent_subclasses_lock);
        g_parent_subclasses.erase(hwnd);
        ReleaseSRWLockExclusive(&g_parent_subclasses_lock);
        for (const auto &view : active) {
            view->detach_embedded_host(false);
        }
        RemoveWindowSubclass(hwnd, &parent_host_subclass_proc, subclass_id);
        delete entry;
        return DefSubclassProc(hwnd, message, w_param, l_param);
    }

    return DefSubclassProc(hwnd, message, w_param, l_param);
}

void register_parent_subclass(HWND parent, const std::shared_ptr<ktn::webview2::State> &state) {
    if (!parent || !state || !IsWindow(parent)) return;
    const LONG_PTR style = GetWindowLongPtrW(parent, GWL_STYLE);
    if ((style & WS_CLIPCHILDREN) == 0) {
        SetWindowLongPtrW(parent, GWL_STYLE, style | WS_CLIPCHILDREN);
    }

    ParentHostSubclass *entry = nullptr;
    bool needs_install = false;
    AcquireSRWLockExclusive(&g_parent_subclasses_lock);
    auto found = g_parent_subclasses.find(parent);
    if (found == g_parent_subclasses.end()) {
        entry = new ParentHostSubclass();
        entry->parent = parent;
        g_parent_subclasses.emplace(parent, entry);
        needs_install = true;
    } else {
        entry = found->second;
    }
    const bool already_present = std::any_of(
        entry->views.begin(),
        entry->views.end(),
        [&state](const std::weak_ptr<ktn::webview2::State> &existing) {
            auto locked = existing.lock();
            return locked && locked.get() == state.get();
        }
    );
    if (!already_present) {
        entry->views.push_back(state);
    }
    ReleaseSRWLockExclusive(&g_parent_subclasses_lock);

    if (needs_install &&
        !SetWindowSubclass(parent, &parent_host_subclass_proc, kParentSubclassId, reinterpret_cast<DWORD_PTR>(entry))) {
        AcquireSRWLockExclusive(&g_parent_subclasses_lock);
        g_parent_subclasses.erase(parent);
        ReleaseSRWLockExclusive(&g_parent_subclasses_lock);
        delete entry;
    }
}

void unregister_parent_subclass(HWND parent, const ktn::webview2::State *state) {
    if (!parent || !state) return;
    ParentHostSubclass *to_remove = nullptr;
    AcquireSRWLockExclusive(&g_parent_subclasses_lock);
    auto found = g_parent_subclasses.find(parent);
    if (found != g_parent_subclasses.end()) {
        ParentHostSubclass *entry = found->second;
        auto it = entry->views.begin();
        while (it != entry->views.end()) {
            auto locked = it->lock();
            if (!locked || locked.get() == state) {
                it = entry->views.erase(it);
            } else {
                ++it;
            }
        }
        if (entry->views.empty()) {
            g_parent_subclasses.erase(found);
            to_remove = entry;
        }
    }
    ReleaseSRWLockExclusive(&g_parent_subclasses_lock);

    if (to_remove) {
        if (IsWindow(parent)) {
            RemoveWindowSubclass(parent, &parent_host_subclass_proc, kParentSubclassId);
        }
        delete to_remove;
    }
}

} // namespace

namespace ktn::webview2 {

std::wstring utf8_to_wide(const char *value) {
    if (!value || !*value) return {};
    const int size = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value, -1, nullptr, 0);
    if (size <= 1) return {};
    std::wstring result(static_cast<size_t>(size), L'\0');
    if (MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value, -1, result.data(), size) <= 0) {
        return {};
    }
    result.resize(static_cast<size_t>(size - 1));
    return result;
}

std::string wide_to_utf8(const wchar_t *value) {
    if (!value || !*value) return {};
    const int size = WideCharToMultiByte(CP_UTF8, 0, value, -1, nullptr, 0, nullptr, nullptr);
    if (size <= 1) return {};
    std::string result(static_cast<size_t>(size), '\0');
    if (WideCharToMultiByte(CP_UTF8, 0, value, -1, result.data(), size, nullptr, nullptr) <= 0) {
        return {};
    }
    result.resize(static_cast<size_t>(size - 1));
    return result;
}

std::string hresult_text(const char *operation, HRESULT result) {
    char buffer[128]{};
    std::snprintf(
        buffer,
        sizeof(buffer),
        "%s failed (HRESULT 0x%08lx)",
        operation,
        static_cast<unsigned long>(result)
    );
    return buffer;
}

HMODULE load_webview2_loader() {
    HMODULE self = nullptr;
    const BOOL resolved = GetModuleHandleExW(
        GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
        reinterpret_cast<LPCWSTR>(&load_webview2_loader),
        &self
    );
    if (resolved && self) {
        wchar_t path[MAX_PATH]{};
        const DWORD length = GetModuleFileNameW(self, path, MAX_PATH);
        if (length > 0 && length < MAX_PATH) {
            std::wstring sibling(path, length);
            const size_t slash = sibling.find_last_of(L"\\/");
            if (slash != std::wstring::npos) {
                sibling.resize(slash + 1);
                sibling += L"WebView2Loader.dll";
                if (HMODULE loaded = LoadLibraryW(sibling.c_str())) return loaded;
            }
        }
    }
    if (HMODULE loaded = LoadLibraryW(L"WebView2Loader.dll")) return loaded;
#ifdef KTN_WEBVIEW2_EMBEDDED_LOADER
    return extract_and_load_embedded_webview2_loader();
#else
    return nullptr;
#endif
}

void fail_operation(const std::shared_ptr<State> &state, const char *name, HRESULT result) {
    if (state && FAILED(result)) state->set_error(hresult_text(name, result));
}

std::shared_ptr<State> state_of(KtnWebView2 *view) {
    return view ? view->state : nullptr;
}

std::shared_ptr<State> active_state_of(KtnWebView2 *view) {
    auto state = state_of(view);
    if (!state || !state->webview || state->closed) return nullptr;
    return state;
}

void delete_directory_recursive(const std::wstring &folder) {
    if (folder.empty()) return;
    WIN32_FIND_DATAW find_data{};
    const std::wstring pattern = folder + L"\\*";
    HANDLE find = FindFirstFileW(pattern.c_str(), &find_data);
    if (find != INVALID_HANDLE_VALUE) {
        do {
            const wchar_t *name = find_data.cFileName;
            if (!std::wcscmp(name, L".") || !std::wcscmp(name, L"..")) continue;
            const std::wstring child = folder + L"\\" + name;
            if (find_data.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
                delete_subdirectory_shell(child);
            } else {
                SetFileAttributesW(child.c_str(), FILE_ATTRIBUTE_NORMAL);
                DeleteFileW(child.c_str());
            }
        } while (FindNextFileW(find, &find_data));
        FindClose(find);
    }
    RemoveDirectoryW(folder.c_str());
}

std::wstring default_user_data_folder_path() {
    const std::wstring local_app_data = local_app_data_dir();
    if (local_app_data.empty()) return L"WebViewKmpWebView2";
    return local_app_data + L"\\WebViewKmp\\WebView2";
}

std::wstring ephemeral_parent_folder_path() {
    wchar_t base[MAX_PATH]{};
    const DWORD size = GetTempPathW(MAX_PATH, base);
    std::wstring parent = size > 0 && size < MAX_PATH ? std::wstring(base) : L".";
    if (!parent.empty() && parent.back() != L'\\') parent += L'\\';
    return parent + L"WebViewKmp";
}

std::wstring persistent_profile_folder_path(const char *profile_name) {
    const std::wstring local_app_data = local_app_data_dir();
    std::wstring parent = local_app_data.empty() ? L"." : local_app_data;
    parent += L"\\WebViewKmp\\Profiles";
    return parent + L"\\" + sanitize_profile_name(profile_name);
}

std::wstring profile_user_data_folder(
    int profile_mode,
    const char *profile_name,
    bool *delete_on_close
) {
    if (delete_on_close) *delete_on_close = false;
    if (profile_mode == kProfileModeDefault) return ensure_default_user_data_folder();
    if (profile_mode == kProfileModeEphemeral) {
        if (delete_on_close) *delete_on_close = true;
        return ensure_ephemeral_folder();
    }
    return ensure_persistent_profile_folder(profile_name);
}

State::~State() {
    close();
    if (loader) FreeLibrary(loader);
    if (com_initialized) CoUninitialize();
}

void State::notify() {
    if (!closed && state_callback) state_callback(user_data);
}

void State::set_error(const std::string &message) {
    error = message;
    notify();
}

void State::refresh() {
    if (!webview) return;
    LPWSTR source = nullptr;
    if (SUCCEEDED(webview->get_Source(&source)) && source) {
        url = wide_to_utf8(source);
        CoTaskMemFree(source);
    }
    LPWSTR current_title = nullptr;
    if (SUCCEEDED(webview->get_DocumentTitle(&current_title)) && current_title) {
        title = wide_to_utf8(current_title);
        CoTaskMemFree(current_title);
    }
    BOOL back = FALSE;
    BOOL forward = FALSE;
    if (SUCCEEDED(webview->get_CanGoBack(&back))) can_go_back = back != FALSE;
    if (SUCCEEDED(webview->get_CanGoForward(&forward))) can_go_forward = forward != FALSE;
}

void State::apply_bounds() {
    if (embedded && embedded_host && parent_window && IsWindow(parent_window)) {
        RECT client_rect{};
        GetClientRect(parent_window, &client_rect);
        const double scale_x = (embedded_root_w > 0 && client_rect.right > 0)
            ? static_cast<double>(client_rect.right) / static_cast<double>(embedded_root_w)
            : 1.0;
        const double scale_y = (embedded_root_h > 0 && client_rect.bottom > 0)
            ? static_cast<double>(client_rect.bottom) / static_cast<double>(embedded_root_h)
            : 1.0;

        const int host_x = static_cast<int>(std::lround(embedded_left * scale_x));
        const int host_y = static_cast<int>(std::lround(embedded_top * scale_y));
        const int host_w = std::max(0, static_cast<int>(std::lround(embedded_width * scale_x)));
        const int host_h = std::max(0, static_cast<int>(std::lround(embedded_height * scale_y)));
        const int ctrl_x = static_cast<int>(std::lround(embedded_content_x * scale_x));
        const int ctrl_y = static_cast<int>(std::lround(embedded_content_y * scale_y));
        const int ctrl_w = std::max(0, static_cast<int>(std::lround(embedded_content_w * scale_x)));
        const int ctrl_h = std::max(0, static_cast<int>(std::lround(embedded_content_h * scale_y)));

        const RECT host_rect{host_x, host_y, host_x + host_w, host_y + host_h};
        const RECT ctrl_bounds{ctrl_x, ctrl_y, ctrl_x + ctrl_w, ctrl_y + ctrl_h};
        const bool has_area = host_w > 0 && host_h > 0;
        const bool should_show =
            embedded_visible && !parent_minimized && !parent_hidden && has_area && controller != nullptr;

        if (controller && !should_show &&
            (!applied_embedded_state || applied_controller_visible)) {
            controller->put_IsVisible(FALSE);
            applied_controller_visible = false;
        }

        bool geometry_or_visibility_changed = false;
        if (!applied_embedded_state ||
            !rect_equals(applied_host_rect, host_rect) ||
            applied_host_visible != should_show) {
            UINT flags = SWP_NOACTIVATE;
            HWND insert_after = nullptr;
            if (should_show) {
                flags |= SWP_SHOWWINDOW;
                insert_after = HWND_TOP;
            } else {
                flags |= SWP_HIDEWINDOW | SWP_NOZORDER;
            }
            SetWindowPos(embedded_host, insert_after, host_x, host_y, host_w, host_h, flags);
            applied_host_rect = host_rect;
            applied_host_visible = should_show;
            geometry_or_visibility_changed = true;
        }

        if (controller &&
            (!applied_embedded_state || !rect_equals(applied_controller_bounds, ctrl_bounds))) {
            controller->put_Bounds(ctrl_bounds);
            applied_controller_bounds = ctrl_bounds;
        }

        if (controller && should_show &&
            (!applied_embedded_state || !applied_controller_visible)) {
            controller->put_IsVisible(TRUE);
            applied_controller_visible = true;
            geometry_or_visibility_changed = true;
        }

        if (controller && should_show && geometry_or_visibility_changed) {
            controller->NotifyParentWindowPositionChanged();
        }
        if (controller) {
            applied_embedded_state = true;
        }
        return;
    }

    const int safe_width = width > 0 ? width : 1;
    const int safe_height = height > 0 ? height : 1;
    if (!host) {
        host = create_offscreen_host_window();
    }
    if (host && (!offscreen_host_shown ||
                 applied_offscreen_width != safe_width ||
                 applied_offscreen_height != safe_height)) {
        SetWindowPos(
            host,
            nullptr,
            -32000,
            -32000,
            safe_width,
            safe_height,
            SWP_NOACTIVATE | SWP_NOZORDER | SWP_SHOWWINDOW
        );
        offscreen_host_shown = true;
    }
    if (!controller) return;
    if (applied_offscreen_width != safe_width || applied_offscreen_height != safe_height) {
        RECT bounds{0, 0, safe_width, safe_height};
        controller->put_Bounds(bounds);
        applied_offscreen_width = safe_width;
        applied_offscreen_height = safe_height;
    }
    if (!applied_controller_visible) {
        controller->put_IsVisible(TRUE);
        applied_controller_visible = true;
    }
}

void State::sync_embedded_visibility() {
    if (!embedded) return;
    apply_bounds();
}

bool State::attach_embedded_host(HWND parent) {
    if (closed || !parent || !IsWindow(parent)) return false;
    if (embedded && parent_window == parent && embedded_host && IsWindow(embedded_host)) {
        return true;
    }
    if (embedded || embedded_host || parent_window) {
        detach_embedded_host(false);
    }
    HWND child = create_embedded_container_window(parent, this);
    if (!child) return false;

    embedded_host = child;
    parent_window = parent;
    embedded = true;
    parent_minimized = IsIconic(parent) != FALSE;
    parent_hidden = !IsWindowVisible(parent);
    applied_embedded_state = false;
    applied_host_visible = false;
    applied_controller_visible = false;
    register_parent_subclass(parent, shared_from_this());

    if (host && offscreen_host_shown) {
        ShowWindow(host, SW_HIDE);
        offscreen_host_shown = false;
    }
    if (controller) {
        controller->put_ParentWindow(embedded_host);
        apply_bounds();
        controller->NotifyParentWindowPositionChanged();
    } else {
        apply_bounds();
    }
    return true;
}

void State::detach_embedded_host(bool restore_offscreen_host) {
    if (!embedded && !embedded_host && !parent_window) return;
    HWND prev_parent = parent_window;
    HWND prev_embedded = embedded_host;

    restore_focus_to_parent(prev_parent, prev_embedded);
    unregister_parent_subclass(prev_parent, this);

    parent_window = nullptr;
    embedded = false;
    applied_embedded_state = false;
    applied_host_visible = false;

    if (controller) {
        controller->put_IsVisible(FALSE);
        applied_controller_visible = false;
        if (restore_offscreen_host && !closed) {
            if (!host) host = create_offscreen_host_window();
            if (host) {
                controller->put_ParentWindow(host);
            }
        }
    }

    if (prev_embedded) {
        SetWindowLongPtrW(prev_embedded, GWLP_USERDATA, 0);
        embedded_host = nullptr;
        DestroyWindow(prev_embedded);
    }
}

void State::remove_handlers() {
    if (!webview) return;
    if (has_navigation_starting) webview->remove_NavigationStarting(navigation_starting);
    if (has_navigation_completed) webview->remove_NavigationCompleted(navigation_completed);
    if (has_source_changed) webview->remove_SourceChanged(source_changed);
    if (has_history_changed) webview->remove_HistoryChanged(history_changed);
    if (has_title_changed) webview->remove_DocumentTitleChanged(title_changed);
    if (has_web_message_received) webview->remove_WebMessageReceived(web_message_received);
    has_navigation_starting = false;
    has_navigation_completed = false;
    has_source_changed = false;
    has_history_changed = false;
    has_title_changed = false;
    has_web_message_received = false;
}

void State::close() {
    if (closed && !webview && !controller && !environment && !embedded_host && !host) return;
    closed = true;
    state_callback = nullptr;
    user_data = nullptr;
    remove_handlers();
    HWND prev_parent = parent_window;
    HWND prev_embedded = embedded_host;
    restore_focus_to_parent(prev_parent, prev_embedded);
    unregister_parent_subclass(prev_parent, this);
    parent_window = nullptr;
    embedded = false;
    applied_embedded_state = false;
    applied_host_visible = false;
    if (controller) controller->Close();
    release_com(webview);
    release_com(controller);
    release_com(environment);
    if (delete_user_data_on_close && !user_data_folder.empty()) {
        delete_directory_recursive(user_data_folder);
    }
    if (prev_embedded) {
        SetWindowLongPtrW(prev_embedded, GWLP_USERDATA, 0);
        embedded_host = nullptr;
        DestroyWindow(prev_embedded);
    }
    if (host) {
        DestroyWindow(host);
        host = nullptr;
    }
    ready = false;
    loading = false;
    capture_in_flight = false;
    frame_ready = false;
    offscreen_host_shown = false;
    applied_host_visible = false;
    applied_controller_visible = false;
    applied_offscreen_width = 0;
    applied_offscreen_height = 0;
}

} // namespace ktn::webview2

using namespace ktn::webview2;

extern "C" {

int ktn_webview2_runtime_available(void) {
    runtime_status.clear();
    HMODULE loader = load_webview2_loader();
    if (!loader) {
        runtime_status = "WebView2Loader.dll was not found";
        return 0;
    }
    auto version_fn = reinterpret_cast<RuntimeVersionFn>(
        GetProcAddress(loader, "GetAvailableCoreWebView2BrowserVersionString")
    );
    if (!version_fn) {
        runtime_status = "WebView2Loader.dll does not export the runtime version API";
        FreeLibrary(loader);
        return 0;
    }
    LPWSTR version = nullptr;
    const HRESULT result = version_fn(nullptr, &version);
    if (FAILED(result) || !version || !*version) {
        runtime_status = hresult_text("WebView2 Runtime detection", result);
        if (version) CoTaskMemFree(version);
        FreeLibrary(loader);
        return 0;
    }
    runtime_status = "WebView2 Runtime " + wide_to_utf8(version);
    CoTaskMemFree(version);
    FreeLibrary(loader);
    return 1;
}

const char *ktn_webview2_runtime_status(void) {
    if (runtime_status.empty()) ktn_webview2_runtime_available();
    return runtime_status.c_str();
}

void ktn_webview2_pump_events(void) {
    MSG msg{};
    while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
}

void *ktn_webview2_find_host_window(void) {
    const DWORD tid = GetCurrentThreadId();
    if (HWND active = GetActiveWindow()) {
        HWND root = GetAncestor(active, GA_ROOT);
        if (is_valid_top_level_host(root, tid) && (is_sdl_window(root) || IsWindowVisible(root))) {
            return root;
        }
    }
    if (HWND focused = GetFocus()) {
        HWND root = GetAncestor(focused, GA_ROOT);
        if (is_valid_top_level_host(root, tid) && (is_sdl_window(root) || IsWindowVisible(root))) {
            return root;
        }
    }
    ThreadHostSearch search{};
    search.thread_id = tid;
    EnumThreadWindows(tid, &enum_thread_host_windows, reinterpret_cast<LPARAM>(&search));
    if (search.visible_sdl) return search.visible_sdl;
    if (search.any_sdl) return search.any_sdl;
    return search.visible_other;
}

KtnWebView2 *ktn_webview2_create(
    int javascript_enabled,
    const char *user_agent,
    int profile_mode,
    const char *profile_name,
    KtnWebView2StateCallback state_callback,
    void *user_data
) {
    return ktn_webview2_create_in_host(
        javascript_enabled,
        user_agent,
        profile_mode,
        profile_name,
        nullptr,
        state_callback,
        user_data
    );
}

KtnWebView2 *ktn_webview2_create_in_host(
    int javascript_enabled,
    const char *user_agent,
    int profile_mode,
    const char *profile_name,
    void *parent_hwnd,
    KtnWebView2StateCallback state_callback,
    void *user_data
) {
    auto result = std::make_unique<KtnWebView2>();
    auto state = std::make_shared<State>();
    result->state = state;
    state->javascript_enabled = javascript_enabled != 0;
    state->user_agent = utf8_to_wide(user_agent);
    state->user_data_folder = profile_user_data_folder(
        profile_mode,
        profile_name,
        &state->delete_user_data_on_close
    );
    state->state_callback = state_callback;
    state->user_data = user_data;

    const HRESULT com_result = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    if (SUCCEEDED(com_result)) {
        state->com_initialized = true;
    } else if (com_result == RPC_E_CHANGED_MODE) {
        state->error = "WebView2 requires the UI thread to use a single-threaded COM apartment";
        return result.release();
    } else {
        state->error = hresult_text("CoInitializeEx", com_result);
        return result.release();
    }

    HWND parent = static_cast<HWND>(parent_hwnd);
    if (parent && IsWindow(parent)) {
        if (!state->attach_embedded_host(parent)) {
            state->error = hresult_text(
                "CreateWindowExW",
                HRESULT_FROM_WIN32(GetLastError())
            );
            return result.release();
        }
    } else {
        state->host = create_offscreen_host_window();
        if (!state->host) {
            state->error = hresult_text(
                "CreateWindowExW",
                HRESULT_FROM_WIN32(GetLastError())
            );
            return result.release();
        }
    }

    state->loader = load_webview2_loader();
    if (!state->loader) {
        state->error = "WebView2Loader.dll was not found";
        return result.release();
    }
    auto create_environment = reinterpret_cast<CreateEnvironmentFn>(
        GetProcAddress(state->loader, "CreateCoreWebView2EnvironmentWithOptions")
    );
    if (!create_environment) {
        state->error = "WebView2Loader.dll does not export CreateCoreWebView2EnvironmentWithOptions";
        return result.release();
    }

    const HRESULT create_result = start_environment_creation(create_environment, state);
    if (FAILED(create_result)) {
        state->error = hresult_text("CreateCoreWebView2EnvironmentWithOptions", create_result);
    }
    return result.release();
}

int ktn_webview2_attach_native_host(
    KtnWebView2 *view,
    void *parent_hwnd
) {
    const auto state = state_of(view);
    if (!state || state->closed) return 0;
    return state->attach_embedded_host(static_cast<HWND>(parent_hwnd)) ? 1 : 0;
}

void ktn_webview2_set_native_bounds(
    KtnWebView2 *view,
    int left,
    int top,
    int width,
    int height,
    int content_offset_x,
    int content_offset_y,
    int content_width,
    int content_height,
    int root_width,
    int root_height,
    int visible
) {
    const auto state = state_of(view);
    if (!state || state->closed) return;
    state->embedded_left = left;
    state->embedded_top = top;
    state->embedded_width = width;
    state->embedded_height = height;
    state->embedded_content_x = content_offset_x;
    state->embedded_content_y = content_offset_y;
    state->embedded_content_w = content_width;
    state->embedded_content_h = content_height;
    state->embedded_root_w = root_width;
    state->embedded_root_h = root_height;
    state->embedded_visible = visible != 0;
    if (state->embedded) {
        state->apply_bounds();
    }
}

void ktn_webview2_detach_native_host(KtnWebView2 *view) {
    const auto state = state_of(view);
    if (!state) return;
    state->detach_embedded_host(true);
}

void ktn_webview2_destroy(KtnWebView2 *view) {
    if (!view) return;
    if (view->state) view->state->close();
    view->state.reset();
    delete view;
}

int ktn_webview2_is_ready(KtnWebView2 *view) {
    const auto state = state_of(view);
    return state && state->ready && !state->closed ? 1 : 0;
}

int ktn_webview2_is_loading(KtnWebView2 *view) {
    const auto state = state_of(view);
    return state && state->loading ? 1 : 0;
}

float ktn_webview2_progress(KtnWebView2 *view) {
    const auto state = state_of(view);
    return state ? state->progress : 0.0f;
}

int ktn_webview2_can_go_back(KtnWebView2 *view) {
    const auto state = state_of(view);
    return state && state->can_go_back ? 1 : 0;
}

int ktn_webview2_can_go_forward(KtnWebView2 *view) {
    const auto state = state_of(view);
    return state && state->can_go_forward ? 1 : 0;
}

const char *ktn_webview2_url(KtnWebView2 *view) {
    const auto state = state_of(view);
    return state ? state->url.c_str() : "";
}

const char *ktn_webview2_title(KtnWebView2 *view) {
    const auto state = state_of(view);
    return state ? state->title.c_str() : "";
}

const char *ktn_webview2_error(KtnWebView2 *view) {
    const auto state = state_of(view);
    return state ? state->error.c_str() : "";
}

void ktn_webview2_delete_profile(
    int profile_mode,
    const char *profile_name
) {
    if (profile_mode == kProfileModeDefault) {
        delete_directory_recursive(default_user_data_folder_path());
        return;
    }
    if (profile_mode == kProfileModeEphemeral) {
        const std::wstring parent = ephemeral_parent_folder_path();
        WIN32_FIND_DATAW find_data{};
        const std::wstring pattern = parent + L"\\Ephemeral-*";
        HANDLE find = FindFirstFileW(pattern.c_str(), &find_data);
        if (find == INVALID_HANDLE_VALUE) return;
        do {
            if (!(find_data.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY)) continue;
            const wchar_t *name = find_data.cFileName;
            if (!std::wcscmp(name, L".") || !std::wcscmp(name, L"..")) continue;
            delete_directory_recursive(parent + L"\\" + name);
        } while (FindNextFileW(find, &find_data));
        FindClose(find);
        return;
    }
    delete_directory_recursive(persistent_profile_folder_path(profile_name));
}

} // extern "C"
