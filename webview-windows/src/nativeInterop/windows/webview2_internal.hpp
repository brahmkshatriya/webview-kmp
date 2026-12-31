#ifndef KTNATIVE_WEBVIEW2_INTERNAL_HPP
#define KTNATIVE_WEBVIEW2_INTERNAL_HPP

#include "system_webview2.h"
#include "ktn_webview_bridge_common.hpp"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <commctrl.h>
#include <objbase.h>
#include <shellapi.h>
#include <wincodec.h>
#include <WebView2.h>

#include <atomic>
#include <memory>
#include <string>
#include <vector>

namespace ktn::webview2 {

using CreateEnvironmentFn = decltype(&CreateCoreWebView2EnvironmentWithOptions);
using RuntimeVersionFn = decltype(&GetAvailableCoreWebView2BrowserVersionString);

template <typename T>
inline void release_com(T *&value) {
    if (!value) return;
    value->Release();
    value = nullptr;
}

template <typename Interface>
inline const IID &handler_iid();

#define KTN_HANDLER_IID(type) \
    template <> inline const IID &handler_iid<type>() { return IID_##type; }

KTN_HANDLER_IID(ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler)
KTN_HANDLER_IID(ICoreWebView2CreateCoreWebView2ControllerCompletedHandler)
KTN_HANDLER_IID(ICoreWebView2NavigationStartingEventHandler)
KTN_HANDLER_IID(ICoreWebView2NavigationCompletedEventHandler)
KTN_HANDLER_IID(ICoreWebView2SourceChangedEventHandler)
KTN_HANDLER_IID(ICoreWebView2HistoryChangedEventHandler)
KTN_HANDLER_IID(ICoreWebView2DocumentTitleChangedEventHandler)
KTN_HANDLER_IID(ICoreWebView2ExecuteScriptCompletedHandler)
KTN_HANDLER_IID(ICoreWebView2CapturePreviewCompletedHandler)
KTN_HANDLER_IID(ICoreWebView2GetCookiesCompletedHandler)
KTN_HANDLER_IID(ICoreWebView2ClearBrowsingDataCompletedHandler)
KTN_HANDLER_IID(ICoreWebView2AddScriptToExecuteOnDocumentCreatedCompletedHandler)
KTN_HANDLER_IID(ICoreWebView2WebMessageReceivedEventHandler)

#undef KTN_HANDLER_IID

template <typename Interface>
class ComHandlerBase : public Interface {
public:
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **object) override {
        if (!object) return E_POINTER;
        *object = nullptr;
        if (IsEqualIID(iid, IID_IUnknown) || IsEqualIID(iid, handler_iid<Interface>())) {
            *object = static_cast<Interface *>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override { return ++references_; }

    ULONG STDMETHODCALLTYPE Release() override {
        const ULONG remaining = --references_;
        if (remaining == 0) delete this;
        return remaining;
    }

protected:
    virtual ~ComHandlerBase() = default;

private:
    std::atomic<ULONG> references_{1};
};

struct State : std::enable_shared_from_this<State> {
    HWND host = nullptr;
    HWND parent_window = nullptr;
    HWND embedded_host = nullptr;
    HMODULE loader = nullptr;
    ICoreWebView2Environment *environment = nullptr;
    ICoreWebView2Controller *controller = nullptr;
    ICoreWebView2 *webview = nullptr;
    KtnWebView2StateCallback state_callback = nullptr;
    void *user_data = nullptr;
    KtnWebView2NavigationCallback navigation_callback = nullptr;
    void *navigation_user_data = nullptr;
    KtnWebView2MessageCallback message_callback = nullptr;
    void *message_user_data = nullptr;
    bool closed = false;
    bool ready = false;
    bool loading = false;
    bool com_initialized = false;
    bool javascript_enabled = true;
    bool embedded = false;
    bool embedded_visible = false;
    bool parent_minimized = false;
    bool parent_hidden = false;
    int embedded_left = 0;
    int embedded_top = 0;
    int embedded_width = 0;
    int embedded_height = 0;
    int embedded_content_x = 0;
    int embedded_content_y = 0;
    int embedded_content_w = 0;
    int embedded_content_h = 0;
    int embedded_root_w = 0;
    int embedded_root_h = 0;
    bool applied_embedded_state = false;
    RECT applied_host_rect{};
    RECT applied_controller_bounds{};
    bool applied_host_visible = false;
    bool applied_controller_visible = false;
    int applied_offscreen_width = 0;
    int applied_offscreen_height = 0;
    bool offscreen_host_shown = false;
    unsigned int pressed_buttons = 0;
    int width = 1;
    int height = 1;
    std::vector<unsigned char> frame;
    int frame_width = 0;
    int frame_height = 0;
    int frame_stride = 0;
    bool frame_ready = false;
    bool capture_in_flight = false;
    ULONGLONG last_capture = 0;
    float progress = 0.0f;
    bool can_go_back = false;
    bool can_go_forward = false;
    std::wstring user_agent;
    std::wstring user_data_folder;
    bool delete_user_data_on_close = false;
    std::string url;
    std::string title;
    std::string error;

    EventRegistrationToken navigation_starting{};
    EventRegistrationToken navigation_completed{};
    EventRegistrationToken source_changed{};
    EventRegistrationToken history_changed{};
    EventRegistrationToken title_changed{};
    EventRegistrationToken web_message_received{};
    bool has_navigation_starting = false;
    bool has_navigation_completed = false;
    bool has_source_changed = false;
    bool has_history_changed = false;
    bool has_title_changed = false;
    bool has_web_message_received = false;

    ~State();

    HWND active_host_hwnd() const { return embedded_host ? embedded_host : host; }
    void notify();
    void set_error(const std::string &message);
    void refresh();
    void apply_bounds();
    void sync_embedded_visibility();
    bool attach_embedded_host(HWND parent);
    void detach_embedded_host(bool restore_offscreen_host);
    void remove_handlers();
    void close();
};

template <typename Interface, typename Args>
class StateEventHandler final : public ComHandlerBase<Interface> {
public:
    using Callback = void (*)(State &, ICoreWebView2 *, Args *);
    StateEventHandler(const std::weak_ptr<State> &state, Callback callback)
        : state_(state), callback_(callback) {}

    HRESULT STDMETHODCALLTYPE Invoke(ICoreWebView2 *sender, Args *args) override {
        if (auto state = state_.lock(); state && !state->closed) {
            callback_(*state, sender, args);
        }
        return S_OK;
    }

private:
    std::weak_ptr<State> state_;
    Callback callback_;
};

std::wstring utf8_to_wide(const char *value);
std::string wide_to_utf8(const wchar_t *value);
std::string hresult_text(const char *operation, HRESULT result);
HMODULE load_webview2_loader();
void fail_operation(const std::shared_ptr<State> &state, const char *name, HRESULT result);
std::shared_ptr<State> state_of(KtnWebView2 *view);
std::shared_ptr<State> active_state_of(KtnWebView2 *view);

void delete_directory_recursive(const std::wstring &folder);
std::wstring default_user_data_folder_path();
std::wstring ephemeral_parent_folder_path();
std::wstring persistent_profile_folder_path(const char *profile_name);
std::wstring profile_user_data_folder(
    int profile_mode,
    const char *profile_name,
    bool *delete_on_close
);

HRESULT start_environment_creation(
    CreateEnvironmentFn create_environment,
    const std::shared_ptr<State> &state
);
void request_capture(const std::shared_ptr<State> &state);

} // namespace ktn::webview2

struct KtnWebView2 {
    std::shared_ptr<ktn::webview2::State> state;
};

#endif
