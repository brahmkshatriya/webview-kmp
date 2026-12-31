#include "webview2_internal.hpp"

namespace {

using ktn::webview2::ComHandlerBase;
using ktn::webview2::State;
using ktn::webview2::StateEventHandler;
using ktn::webview2::active_state_of;
using ktn::webview2::fail_operation;
using ktn::webview2::hresult_text;
using ktn::webview2::state_of;
using ktn::webview2::utf8_to_wide;
using ktn::webview2::wide_to_utf8;
using ktn::webview_bridge::JsonObjectBuilder;
using ktn::webview_bridge::kNavigationAllow;
using ktn::webview_bridge::kNavigationOpenExternal;

class ExecuteScriptHandler final
    : public ComHandlerBase<ICoreWebView2ExecuteScriptCompletedHandler> {
public:
    ExecuteScriptHandler(KtnWebView2JavaScriptCallback callback, void *user_data)
        : callback_(callback), user_data_(user_data) {}

    HRESULT STDMETHODCALLTYPE Invoke(HRESULT error_code, LPCWSTR result) override {
        if (!callback_) return S_OK;
        if (FAILED(error_code)) {
            const std::string error = hresult_text("ExecuteScript", error_code);
            callback_(user_data_, 0, error.c_str());
        } else {
            const std::string value = wide_to_utf8(result);
            callback_(user_data_, 1, value.c_str());
        }
        callback_ = nullptr;
        user_data_ = nullptr;
        return S_OK;
    }

private:
    KtnWebView2JavaScriptCallback callback_;
    void *user_data_;
};

class AddScriptHandler final
    : public ComHandlerBase<ICoreWebView2AddScriptToExecuteOnDocumentCreatedCompletedHandler> {
public:
    HRESULT STDMETHODCALLTYPE Invoke(HRESULT, LPCWSTR) override { return S_OK; }
};

std::string serialize_request_headers(ICoreWebView2HttpRequestHeaders *headers) {
    if (!headers) return "{}";
    ICoreWebView2HttpHeadersCollectionIterator *iterator = nullptr;
    if (FAILED(headers->GetIterator(&iterator)) || !iterator) return "{}";

    JsonObjectBuilder builder;
    BOOL has_current = FALSE;
    while (SUCCEEDED(iterator->get_HasCurrentHeader(&has_current)) && has_current) {
        LPWSTR name = nullptr;
        LPWSTR value = nullptr;
        if (SUCCEEDED(iterator->GetCurrentHeader(&name, &value))) {
            builder.add_string(wide_to_utf8(name), wide_to_utf8(value));
        }
        if (name) CoTaskMemFree(name);
        if (value) CoTaskMemFree(value);
        BOOL has_next = FALSE;
        if (FAILED(iterator->MoveNext(&has_next)) || !has_next) break;
    }
    iterator->Release();
    return builder.finish();
}

void open_uri_externally(const std::string &utf8_uri) {
    const std::wstring external_uri = utf8_to_wide(utf8_uri.c_str());
    if (external_uri.empty()) return;
    ShellExecuteW(
        nullptr,
        L"open",
        external_uri.c_str(),
        nullptr,
        nullptr,
        SW_SHOWNORMAL
    );
}

bool evaluate_navigation_policy(
    State &state,
    ICoreWebView2NavigationStartingEventArgs *args
) {
    if (!args || !state.navigation_callback) return true;

    LPWSTR uri = nullptr;
    BOOL redirected = FALSE;
    BOOL user_initiated = FALSE;
    ICoreWebView2HttpRequestHeaders *request_headers = nullptr;
    args->get_Uri(&uri);
    args->get_IsRedirected(&redirected);
    args->get_IsUserInitiated(&user_initiated);
    args->get_RequestHeaders(&request_headers);

    const std::string utf8_uri = wide_to_utf8(uri);
    if (uri) CoTaskMemFree(uri);
    const std::string headers_json = serialize_request_headers(request_headers);
    if (request_headers) request_headers->Release();

    const int decision = state.navigation_callback(
        state.navigation_user_data,
        utf8_uri.c_str(),
        redirected != FALSE,
        user_initiated != FALSE,
        headers_json.c_str()
    );
    if (decision == kNavigationAllow) return true;

    args->put_Cancel(TRUE);
    if (decision == kNavigationOpenExternal) open_uri_externally(utf8_uri);
    return false;
}

void on_navigation_starting(
    State &state,
    ICoreWebView2 *,
    ICoreWebView2NavigationStartingEventArgs *args
) {
    if (!evaluate_navigation_policy(state, args)) return;
    state.loading = true;
    state.progress = 0.0f;
    state.error.clear();
    state.refresh();
    state.notify();
}

void on_navigation_completed(
    State &state,
    ICoreWebView2 *,
    ICoreWebView2NavigationCompletedEventArgs *args
) {
    state.loading = false;
    state.progress = 1.0f;
    BOOL success = FALSE;
    if (args && SUCCEEDED(args->get_IsSuccess(&success)) && !success) {
        COREWEBVIEW2_WEB_ERROR_STATUS status = COREWEBVIEW2_WEB_ERROR_STATUS_UNKNOWN;
        args->get_WebErrorStatus(&status);
        state.error = "WebView2 navigation failed (status " +
            std::to_string(static_cast<int>(status)) + ")";
    } else {
        state.error.clear();
    }
    state.refresh();
    state.notify();
}

template <typename Args>
void on_state_changed(State &state, ICoreWebView2 *, Args *) {
    state.refresh();
    state.notify();
}

void on_web_message_received(
    State &state,
    ICoreWebView2 *,
    ICoreWebView2WebMessageReceivedEventArgs *args
) {
    if (!args || !state.message_callback) return;
    LPWSTR message = nullptr;
    if (FAILED(args->TryGetWebMessageAsString(&message)) || !message) return;
    const std::string utf8 = wide_to_utf8(message);
    CoTaskMemFree(message);
    state.message_callback(state.message_user_data, utf8.c_str());
}

template <typename Interface, typename Args, typename RegisterFn>
void attach_event_handler(
    const std::weak_ptr<State> &weak,
    typename StateEventHandler<Interface, Args>::Callback callback,
    RegisterFn register_fn,
    EventRegistrationToken *token,
    bool *registered
) {
    auto *handler = new StateEventHandler<Interface, Args>(weak, callback);
    if (SUCCEEDED(register_fn(handler, token))) *registered = true;
    handler->Release();
}

void configure_webview_settings(State &state) {
    ICoreWebView2Settings *settings = nullptr;
    if (FAILED(state.webview->get_Settings(&settings)) || !settings) return;
    settings->put_IsScriptEnabled(state.javascript_enabled ? TRUE : FALSE);
    if (!state.user_agent.empty()) {
        ICoreWebView2Settings2 *settings2 = nullptr;
        const HRESULT qi = settings->QueryInterface(
            IID_ICoreWebView2Settings2,
            reinterpret_cast<void **>(&settings2)
        );
        if (SUCCEEDED(qi) && settings2) {
            settings2->put_UserAgent(state.user_agent.c_str());
            settings2->Release();
        }
    }
    settings->Release();
}

void register_webview_handlers(const std::shared_ptr<State> &state) {
    auto weak = std::weak_ptr<State>(state);
    ICoreWebView2 *webview = state->webview;

    attach_event_handler<
        ICoreWebView2NavigationStartingEventHandler,
        ICoreWebView2NavigationStartingEventArgs
    >(
        weak,
        &on_navigation_starting,
        [webview](auto *handler, EventRegistrationToken *token) {
            return webview->add_NavigationStarting(handler, token);
        },
        &state->navigation_starting,
        &state->has_navigation_starting
    );

    attach_event_handler<
        ICoreWebView2NavigationCompletedEventHandler,
        ICoreWebView2NavigationCompletedEventArgs
    >(
        weak,
        &on_navigation_completed,
        [webview](auto *handler, EventRegistrationToken *token) {
            return webview->add_NavigationCompleted(handler, token);
        },
        &state->navigation_completed,
        &state->has_navigation_completed
    );

    attach_event_handler<
        ICoreWebView2SourceChangedEventHandler,
        ICoreWebView2SourceChangedEventArgs
    >(
        weak,
        &on_state_changed<ICoreWebView2SourceChangedEventArgs>,
        [webview](auto *handler, EventRegistrationToken *token) {
            return webview->add_SourceChanged(handler, token);
        },
        &state->source_changed,
        &state->has_source_changed
    );

    attach_event_handler<ICoreWebView2HistoryChangedEventHandler, IUnknown>(
        weak,
        &on_state_changed<IUnknown>,
        [webview](auto *handler, EventRegistrationToken *token) {
            return webview->add_HistoryChanged(handler, token);
        },
        &state->history_changed,
        &state->has_history_changed
    );

    attach_event_handler<ICoreWebView2DocumentTitleChangedEventHandler, IUnknown>(
        weak,
        &on_state_changed<IUnknown>,
        [webview](auto *handler, EventRegistrationToken *token) {
            return webview->add_DocumentTitleChanged(handler, token);
        },
        &state->title_changed,
        &state->has_title_changed
    );

    attach_event_handler<
        ICoreWebView2WebMessageReceivedEventHandler,
        ICoreWebView2WebMessageReceivedEventArgs
    >(
        weak,
        &on_web_message_received,
        [webview](auto *handler, EventRegistrationToken *token) {
            return webview->add_WebMessageReceived(handler, token);
        },
        &state->web_message_received,
        &state->has_web_message_received
    );
}

class ControllerCompletedHandler final
    : public ComHandlerBase<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler> {
public:
    explicit ControllerCompletedHandler(std::shared_ptr<State> state)
        : state_(std::move(state)) {}

    HRESULT STDMETHODCALLTYPE Invoke(
        HRESULT error_code,
        ICoreWebView2Controller *controller
    ) override {
        auto state = std::move(state_);
        if (!state || state->closed) return S_OK;
        if (FAILED(error_code) || !controller) {
            state->set_error(hresult_text("CreateCoreWebView2Controller", error_code));
            return S_OK;
        }

        controller->AddRef();
        state->controller = controller;
        if (HWND target_host = state->active_host_hwnd(); target_host && IsWindow(target_host)) {
            HWND current_parent = nullptr;
            if (FAILED(controller->get_ParentWindow(&current_parent)) || current_parent != target_host) {
                controller->put_ParentWindow(target_host);
            }
        }
        const HRESULT result = controller->get_CoreWebView2(&state->webview);
        if (FAILED(result) || !state->webview) {
            state->set_error(hresult_text("get_CoreWebView2", result));
            return S_OK;
        }

        configure_webview_settings(*state);
        register_webview_handlers(state);

        state->applied_embedded_state = false;
        state->applied_host_visible = false;
        state->applied_offscreen_width = 0;
        state->applied_offscreen_height = 0;
        state->applied_controller_visible = false;
        state->apply_bounds();
        state->ready = true;
        state->loading = false;
        state->progress = 1.0f;
        state->refresh();
        state->notify();
        return S_OK;
    }

private:
    std::shared_ptr<State> state_;
};

class EnvironmentCompletedHandler final
    : public ComHandlerBase<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler> {
public:
    explicit EnvironmentCompletedHandler(std::shared_ptr<State> state)
        : state_(std::move(state)) {}

    HRESULT STDMETHODCALLTYPE Invoke(
        HRESULT error_code,
        ICoreWebView2Environment *environment
    ) override {
        auto state = std::move(state_);
        if (!state || state->closed) return S_OK;
        if (FAILED(error_code) || !environment) {
            state->set_error(hresult_text("CreateCoreWebView2EnvironmentWithOptions", error_code));
            return S_OK;
        }

        environment->AddRef();
        state->environment = environment;
        HWND target_host = state->active_host_hwnd();
        if (!target_host) {
            state->set_error("WebView2 host window is unavailable");
            return S_OK;
        }
        auto *handler = new ControllerCompletedHandler(state);
        const HRESULT result = environment->CreateCoreWebView2Controller(target_host, handler);
        handler->Release();
        if (FAILED(result)) state->set_error(hresult_text("CreateCoreWebView2Controller", result));
        return S_OK;
    }

private:
    std::shared_ptr<State> state_;
};

std::wstring build_wide_headers(
    const char *const *header_names,
    const char *const *header_values,
    int header_count
) {
    std::wstring wide_headers;
    for (int index = 0; index < header_count; ++index) {
        const char *name = header_names ? header_names[index] : nullptr;
        const char *value = header_values ? header_values[index] : nullptr;
        if (!name || !*name || !value) continue;
        const std::wstring wide_name = utf8_to_wide(name);
        if (wide_name.empty()) continue;
        wide_headers += wide_name;
        wide_headers += L": ";
        wide_headers += utf8_to_wide(value);
        wide_headers += L"\r\n";
    }
    return wide_headers;
}

} // namespace

namespace ktn::webview2 {

HRESULT start_environment_creation(
    CreateEnvironmentFn create_environment,
    const std::shared_ptr<State> &state
) {
    auto *handler = new EnvironmentCompletedHandler(state);
    const HRESULT create_result = create_environment(
        nullptr,
        state->user_data_folder.c_str(),
        nullptr,
        handler
    );
    handler->Release();
    return create_result;
}

} // namespace ktn::webview2

extern "C" {

void ktn_webview2_navigate(KtnWebView2 *view, const char *url) {
    const auto state = active_state_of(view);
    if (!state) return;
    const std::wstring wide = utf8_to_wide(url);
    if (wide.empty()) return;
    fail_operation(state, "Navigate", state->webview->Navigate(wide.c_str()));
}

void ktn_webview2_navigate_with_headers(
    KtnWebView2 *view,
    const char *url,
    const char *const *header_names,
    const char *const *header_values,
    int header_count
) {
    if (header_count <= 0) {
        ktn_webview2_navigate(view, url);
        return;
    }
    const auto state = active_state_of(view);
    if (!state || !state->environment) return;
    const std::wstring wide_url = utf8_to_wide(url);
    if (wide_url.empty()) return;

    const std::wstring wide_headers = build_wide_headers(header_names, header_values, header_count);
    if (wide_headers.empty()) {
        ktn_webview2_navigate(view, url);
        return;
    }

    ICoreWebView2Environment2 *env2 = nullptr;
    HRESULT result = state->environment->QueryInterface(
        IID_ICoreWebView2Environment2,
        reinterpret_cast<void **>(&env2)
    );
    if (FAILED(result) || !env2) {
        fail_operation(state, "QueryInterface(ICoreWebView2Environment2)", result);
        return;
    }

    ICoreWebView2_2 *webview2 = nullptr;
    result = state->webview->QueryInterface(
        IID_ICoreWebView2_2,
        reinterpret_cast<void **>(&webview2)
    );
    if (FAILED(result) || !webview2) {
        env2->Release();
        fail_operation(state, "QueryInterface(ICoreWebView2_2)", result);
        return;
    }

    ICoreWebView2WebResourceRequest *request = nullptr;
    result = env2->CreateWebResourceRequest(
        wide_url.c_str(),
        L"GET",
        nullptr,
        wide_headers.c_str(),
        &request
    );
    if (SUCCEEDED(result) && request) {
        result = webview2->NavigateWithWebResourceRequest(request);
        fail_operation(state, "NavigateWithWebResourceRequest", result);
    } else {
        fail_operation(state, "CreateWebResourceRequest", result);
    }
    if (request) request->Release();
    webview2->Release();
    env2->Release();
}

void ktn_webview2_navigate_html(KtnWebView2 *view, const char *html) {
    const auto state = active_state_of(view);
    if (!state) return;
    const std::wstring wide = utf8_to_wide(html);
    fail_operation(state, "NavigateToString", state->webview->NavigateToString(wide.c_str()));
}

void ktn_webview2_reload(KtnWebView2 *view) {
    const auto state = active_state_of(view);
    if (!state) return;
    fail_operation(state, "Reload", state->webview->Reload());
}

void ktn_webview2_stop(KtnWebView2 *view) {
    const auto state = active_state_of(view);
    if (!state) return;
    fail_operation(state, "Stop", state->webview->Stop());
}

void ktn_webview2_go_back(KtnWebView2 *view) {
    const auto state = active_state_of(view);
    if (!state || !state->can_go_back) return;
    fail_operation(state, "GoBack", state->webview->GoBack());
}

void ktn_webview2_go_forward(KtnWebView2 *view) {
    const auto state = active_state_of(view);
    if (!state || !state->can_go_forward) return;
    fail_operation(state, "GoForward", state->webview->GoForward());
}

void ktn_webview2_evaluate_javascript(
    KtnWebView2 *view,
    const char *script,
    KtnWebView2JavaScriptCallback callback,
    void *user_data
) {
    if (!callback) return;
    const auto state = active_state_of(view);
    if (!state) {
        callback(user_data, 0, "WebView2 is not ready");
        return;
    }
    const std::wstring wide = utf8_to_wide(script);
    auto *handler = new ExecuteScriptHandler(callback, user_data);
    const HRESULT result = state->webview->ExecuteScript(wide.c_str(), handler);
    if (FAILED(result)) {
        const std::string error = hresult_text("ExecuteScript", result);
        callback(user_data, 0, error.c_str());
    }
    handler->Release();
}

void ktn_webview2_set_navigation_callback(
    KtnWebView2 *view,
    KtnWebView2NavigationCallback callback,
    void *user_data
) {
    const auto state = state_of(view);
    if (!state) return;
    state->navigation_callback = callback;
    state->navigation_user_data = user_data;
}

void ktn_webview2_add_user_script(KtnWebView2 *view, const char *script) {
    const auto state = active_state_of(view);
    if (!state || !script || !*script) return;
    const std::wstring wide = utf8_to_wide(script);
    auto *handler = new AddScriptHandler();
    state->webview->AddScriptToExecuteOnDocumentCreated(wide.c_str(), handler);
    handler->Release();
}

void ktn_webview2_set_message_callback(
    KtnWebView2 *view,
    KtnWebView2MessageCallback callback,
    void *user_data
) {
    const auto state = state_of(view);
    if (!state) return;
    state->message_callback = callback;
    state->message_user_data = user_data;
}

void ktn_webview2_post_message(KtnWebView2 *view, const char *data) {
    const auto state = active_state_of(view);
    if (!state || !data) return;
    const std::wstring wide = utf8_to_wide(data);
    state->webview->PostWebMessageAsString(wide.c_str());
}

} // extern "C"
