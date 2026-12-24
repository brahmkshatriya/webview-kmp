#include "wpe_webview_internal.hpp"

#include <cstdio>

namespace {

using ktn::webview_bridge::JsonObjectBuilder;
using ktn::webview_bridge::kNavigationAllow;
using ktn::webview_bridge::kNavigationOpenExternal;

struct JavaScriptRequest {
    KtnWpeJavaScriptCallback callback = nullptr;
    void *user_data = nullptr;
};

void append_header_json(const char *name, const char *value, gpointer user_data) {
    if (!name || !name[0] || !user_data) return;
    auto *builder = static_cast<JsonObjectBuilder *>(user_data);
    builder->add_string(name, value ? value : "");
}

void on_javascript_finished(
    GObject *source,
    GAsyncResult *result,
    gpointer data
) {
    auto *request = static_cast<JavaScriptRequest *>(data);
    if (!request) return;

    GError *error = nullptr;
    JSCValue *value = webkit_web_view_evaluate_javascript_finish(
        WEBKIT_WEB_VIEW(source),
        result,
        &error
    );
    if (error) {
        if (request->callback) request->callback(request->user_data, 0, error->message);
        g_error_free(error);
        delete request;
        return;
    }

    char *serialized = nullptr;
    if (value && !jsc_value_is_undefined(value)) {
        serialized = jsc_value_to_json(value, 0);
        if (!serialized) serialized = jsc_value_to_string(value);
    }
    if (request->callback) request->callback(request->user_data, 1, serialized);
    g_free(serialized);
    if (value) g_object_unref(value);
    delete request;
}

} // namespace

namespace ktn::wpe {

void load_uri_now(
    KtnWpeWebView *view,
    const std::string &uri,
    const std::vector<std::pair<std::string, std::string>> &headers
) {
    if (!view || !view->web_view || uri.empty()) return;
    if (headers.empty()) {
        webkit_web_view_load_uri(view->web_view, uri.c_str());
        return;
    }
    WebKitURIRequest *request = webkit_uri_request_new(uri.c_str());
    SoupMessageHeaders *req_headers = webkit_uri_request_get_http_headers(request);
    for (const auto &entry : headers) {
        if (!entry.first.empty()) {
            soup_message_headers_replace(req_headers, entry.first.c_str(), entry.second.c_str());
        }
    }
    webkit_web_view_load_request(view->web_view, request);
    g_object_unref(request);
}

void on_load_changed(
    WebKitWebView *web_view,
    WebKitLoadEvent event,
    void *data
) {
    auto *view = static_cast<KtnWpeWebView *>(data);
    if (!view) return;
    if (event == WEBKIT_LOAD_STARTED) view->error[0] = '\0';
    if (!view->debug) return;
    const char *state = "unknown";
    switch (event) {
        case WEBKIT_LOAD_STARTED: state = "started"; break;
        case WEBKIT_LOAD_REDIRECTED: state = "redirected"; break;
        case WEBKIT_LOAD_COMMITTED: state = "committed"; break;
        case WEBKIT_LOAD_FINISHED: state = "finished"; break;
    }
    std::fprintf(
        stderr,
        "webview-kmp WPE: load %s: %s\n",
        state,
        webkit_web_view_get_uri(web_view)
    );
}

gboolean on_load_failed(
    WebKitWebView *,
    WebKitLoadEvent,
    const char *uri,
    GError *error,
    void *data
) {
    auto *view = static_cast<KtnWpeWebView *>(data);
    if (view) {
        std::snprintf(
            view->error,
            sizeof(view->error),
            "%s",
            error && error->message ? error->message : "WPE WebKit navigation failed"
        );
    }
    if (view && view->debug) {
        std::fprintf(
            stderr,
            "webview-kmp WPE: load failed: %s: %s\n",
            uri ? uri : "(unknown URI)",
            error ? error->message : "unknown error"
        );
    }
    return FALSE;
}

gboolean on_decide_policy(
    WebKitWebView *,
    WebKitPolicyDecision *decision,
    WebKitPolicyDecisionType type,
    gpointer data
) {
    auto *view = static_cast<KtnWpeWebView *>(data);
    if (
        !view ||
        !view->navigation_callback ||
        type != WEBKIT_POLICY_DECISION_TYPE_NAVIGATION_ACTION
    ) {
        return FALSE;
    }

    auto *navigation = WEBKIT_NAVIGATION_POLICY_DECISION(decision);
    WebKitNavigationAction *action =
        webkit_navigation_policy_decision_get_navigation_action(navigation);
    WebKitURIRequest *request = action ? webkit_navigation_action_get_request(action) : nullptr;
    const char *url = request ? webkit_uri_request_get_uri(request) : nullptr;
    if (!url || !url[0]) return FALSE;

    const char *method = request ? webkit_uri_request_get_http_method(request) : nullptr;
    const char *frame_name = action ? webkit_navigation_action_get_frame_name(action) : nullptr;
    JsonObjectBuilder header_builder;
    SoupMessageHeaders *req_headers =
        request ? webkit_uri_request_get_http_headers(request) : nullptr;
    if (req_headers) {
        soup_message_headers_foreach(req_headers, append_header_json, &header_builder);
    }
    const std::string headers_json = header_builder.finish();

    const int result = view->navigation_callback(
        view->navigation_user_data,
        url,
        method && method[0] ? method : "GET",
        !frame_name || !frame_name[0],
        action && webkit_navigation_action_is_redirect(action),
        action && webkit_navigation_action_is_user_gesture(action),
        headers_json.c_str()
    );
    if (result == kNavigationAllow) {
        webkit_policy_decision_use(decision);
        return TRUE;
    }
    if (result == kNavigationOpenExternal) {
        GError *error = nullptr;
        if (!g_app_info_launch_default_for_uri(url, nullptr, &error) && view->debug) {
            std::fprintf(
                stderr,
                "webview-kmp WPE: could not open URL externally: %s\n",
                error ? error->message : "unknown error"
            );
        }
        g_clear_error(&error);
    }
    webkit_policy_decision_ignore(decision);
    return TRUE;
}

void on_script_message(
    WebKitUserContentManager *,
    JSCValue *value,
    gpointer data
) {
    auto *view = static_cast<KtnWpeWebView *>(data);
    if (!view || !view->message_callback || !value) return;
    char *text = jsc_value_to_string(value);
    view->message_callback(view->message_user_data, text ? text : "");
    g_free(text);
}

} // namespace ktn::wpe

extern "C" {

void ktn_wpe_webview_load_uri(KtnWpeWebView *view, const char *uri) {
    if (!view || !view->web_view || !uri || !uri[0]) return;
    view->error[0] = '\0';
    view->pending_headers.clear();
    if (view->width <= 1 || view->height <= 1) {
        view->pending_uri = uri;
    } else {
        view->pending_uri.clear();
        webkit_web_view_load_uri(view->web_view, uri);
    }
}

void ktn_wpe_webview_load_uri_with_headers(
    KtnWpeWebView *view,
    const char *uri,
    const char *const *header_names,
    const char *const *header_values,
    int header_count
) {
    if (!view || !view->web_view || !uri || !uri[0]) return;
    std::vector<std::pair<std::string, std::string>> headers;
    for (int index = 0; index < header_count; ++index) {
        const char *name = header_names ? header_names[index] : nullptr;
        const char *value = header_values ? header_values[index] : nullptr;
        if (name && name[0] && value) headers.emplace_back(name, value);
    }
    if (headers.empty()) {
        ktn_wpe_webview_load_uri(view, uri);
        return;
    }
    view->error[0] = '\0';
    if (view->width <= 1 || view->height <= 1) {
        view->pending_uri = uri;
        view->pending_headers = std::move(headers);
    } else {
        view->pending_uri.clear();
        view->pending_headers.clear();
        ktn::wpe::load_uri_now(view, uri, headers);
    }
}

void ktn_wpe_webview_load_html(
    KtnWpeWebView *view,
    const char *html,
    const char *base_uri
) {
    if (!view || !view->web_view || !html) return;
    view->error[0] = '\0';
    view->pending_uri.clear();
    view->pending_headers.clear();
    webkit_web_view_load_html(
        view->web_view,
        html,
        base_uri && base_uri[0] ? base_uri : nullptr
    );
}

void ktn_wpe_webview_stop(KtnWpeWebView *view) {
    if (view && view->web_view) webkit_web_view_stop_loading(view->web_view);
}

void ktn_wpe_webview_go_back(KtnWpeWebView *view) {
    if (view && view->web_view && webkit_web_view_can_go_back(view->web_view)) {
        webkit_web_view_go_back(view->web_view);
    }
}

void ktn_wpe_webview_go_forward(KtnWpeWebView *view) {
    if (view && view->web_view && webkit_web_view_can_go_forward(view->web_view)) {
        webkit_web_view_go_forward(view->web_view);
    }
}

void ktn_wpe_webview_reload(KtnWpeWebView *view) {
    if (view && view->web_view) webkit_web_view_reload(view->web_view);
}

int ktn_wpe_webview_can_go_back(KtnWpeWebView *view) {
    return view && view->web_view && webkit_web_view_can_go_back(view->web_view);
}

int ktn_wpe_webview_can_go_forward(KtnWpeWebView *view) {
    return view && view->web_view && webkit_web_view_can_go_forward(view->web_view);
}

void ktn_wpe_webview_evaluate_javascript(
    KtnWpeWebView *view,
    const char *script,
    KtnWpeJavaScriptCallback callback,
    void *user_data
) {
    if (!callback) return;
    if (!view || !view->web_view || !script) {
        callback(user_data, 0, "WPE WebKit is not ready");
        return;
    }
    auto *request = new JavaScriptRequest();
    request->callback = callback;
    request->user_data = user_data;
    webkit_web_view_evaluate_javascript(
        view->web_view,
        script,
        -1,
        nullptr,
        nullptr,
        nullptr,
        on_javascript_finished,
        request
    );
}

void ktn_wpe_webview_set_navigation_callback(
    KtnWpeWebView *view,
    KtnWpeNavigationCallback callback,
    void *user_data
) {
    if (!view) return;
    view->navigation_callback = callback;
    view->navigation_user_data = user_data;
}

void ktn_wpe_webview_add_user_script(
    KtnWpeWebView *view,
    const char *source,
    int injection_time,
    int main_frame_only
) {
    if (!view || !view->web_view || !source || !source[0]) return;
    WebKitUserContentManager *manager = webkit_web_view_get_user_content_manager(view->web_view);
    if (!manager) return;
    WebKitUserScript *script = webkit_user_script_new(
        source,
        main_frame_only
            ? WEBKIT_USER_CONTENT_INJECT_TOP_FRAME
            : WEBKIT_USER_CONTENT_INJECT_ALL_FRAMES,
        injection_time == 0
            ? WEBKIT_USER_SCRIPT_INJECT_AT_DOCUMENT_START
            : WEBKIT_USER_SCRIPT_INJECT_AT_DOCUMENT_END,
        nullptr,
        nullptr
    );
    if (!script) return;
    webkit_user_content_manager_add_script(manager, script);
    webkit_user_script_unref(script);
}

void ktn_wpe_webview_set_message_callback(
    KtnWpeWebView *view,
    KtnWpeMessageCallback callback,
    void *user_data
) {
    if (!view) return;
    view->message_callback = callback;
    view->message_user_data = user_data;
}

} // extern "C"
