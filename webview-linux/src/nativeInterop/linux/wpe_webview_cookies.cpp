#include "wpe_webview_internal.hpp"

namespace {

using ktn::webview_bridge::CookieJsonEntry;
using ktn::webview_bridge::append_cookie_json;

struct CookieRequest {
    KtnWpeCookieCallback callback = nullptr;
    void *user_data = nullptr;
    SoupCookie *cookie = nullptr;
};

WebKitCookieManager *cookie_manager_of(KtnWpeWebView *view) {
    if (!view || !view->web_view) return nullptr;
    WebKitNetworkSession *session = webkit_web_view_get_network_session(view->web_view);
    return session ? webkit_network_session_get_cookie_manager(session) : nullptr;
}

void finish_cookie_mutation(CookieRequest *request, gboolean ok, GError *error) {
    if (request->callback) {
        request->callback(
            request->user_data,
            ok && !error ? 1 : 0,
            error ? error->message : nullptr
        );
    }
    if (error) g_error_free(error);
    if (request->cookie) soup_cookie_free(request->cookie);
    delete request;
}

void on_get_cookies_finished(
    GObject *source,
    GAsyncResult *result,
    gpointer data
) {
    auto *request = static_cast<CookieRequest *>(data);
    if (!request) return;
    GError *error = nullptr;
    GList *cookies = webkit_cookie_manager_get_cookies_finish(
        WEBKIT_COOKIE_MANAGER(source),
        result,
        &error
    );
    if (error) {
        if (request->callback) request->callback(request->user_data, 0, error->message);
        g_error_free(error);
        delete request;
        return;
    }

    std::string json = "[";
    bool first = true;
    for (GList *node = cookies; node; node = node->next) {
        auto *cookie = static_cast<SoupCookie *>(node->data);
        if (!cookie) continue;
        GDateTime *expires = soup_cookie_get_expires(cookie);
        CookieJsonEntry entry;
        entry.name = soup_cookie_get_name(cookie);
        entry.value = soup_cookie_get_value(cookie);
        entry.domain = soup_cookie_get_domain(cookie);
        entry.path = soup_cookie_get_path(cookie);
        entry.expires_at_millis = expires
            ? static_cast<long long>(g_date_time_to_unix(expires)) * 1000LL
            : -1LL;
        entry.secure = soup_cookie_get_secure(cookie) != FALSE;
        entry.http_only = soup_cookie_get_http_only(cookie) != FALSE;
        entry.same_site = static_cast<int>(soup_cookie_get_same_site_policy(cookie));
        append_cookie_json(json, first, entry);
    }
    json += ']';
    if (request->callback) request->callback(request->user_data, 1, json.c_str());
    if (cookies) g_list_free_full(cookies, reinterpret_cast<GDestroyNotify>(soup_cookie_free));
    delete request;
}

void on_add_cookie_finished(
    GObject *source,
    GAsyncResult *result,
    gpointer data
) {
    auto *request = static_cast<CookieRequest *>(data);
    if (!request) return;
    GError *error = nullptr;
    const gboolean ok = webkit_cookie_manager_add_cookie_finish(
        WEBKIT_COOKIE_MANAGER(source),
        result,
        &error
    );
    finish_cookie_mutation(request, ok, error);
}

void on_delete_cookie_finished(
    GObject *source,
    GAsyncResult *result,
    gpointer data
) {
    auto *request = static_cast<CookieRequest *>(data);
    if (!request) return;
    GError *error = nullptr;
    const gboolean ok = webkit_cookie_manager_delete_cookie_finish(
        WEBKIT_COOKIE_MANAGER(source),
        result,
        &error
    );
    finish_cookie_mutation(request, ok, error);
}

void on_clear_cookies_finished(
    GObject *source,
    GAsyncResult *result,
    gpointer data
) {
    auto *request = static_cast<CookieRequest *>(data);
    if (!request) return;
    GError *error = nullptr;
    const gboolean ok = webkit_cookie_manager_replace_cookies_finish(
        WEBKIT_COOKIE_MANAGER(source),
        result,
        &error
    );
    finish_cookie_mutation(request, ok, error);
}

} // namespace

extern "C" {

void ktn_wpe_webview_get_cookies(
    KtnWpeWebView *view,
    const char *uri,
    KtnWpeCookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    WebKitCookieManager *manager = cookie_manager_of(view);
    if (!manager || !uri) {
        callback(user_data, 0, "WPE WebKit cookie manager is not ready");
        return;
    }
    auto *request = new CookieRequest();
    request->callback = callback;
    request->user_data = user_data;
    webkit_cookie_manager_get_cookies(
        manager,
        uri,
        nullptr,
        on_get_cookies_finished,
        request
    );
}

void ktn_wpe_webview_set_cookie(
    KtnWpeWebView *view,
    const char *name,
    const char *value,
    const char *domain,
    const char *path,
    long long expires_at_millis,
    int secure,
    int http_only,
    int same_site,
    KtnWpeCookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    WebKitCookieManager *manager = cookie_manager_of(view);
    if (!manager || !name || !value || !domain) {
        callback(user_data, 0, "Invalid WPE WebKit cookie");
        return;
    }
    SoupCookie *cookie = soup_cookie_new(
        name,
        value,
        domain,
        path && path[0] ? path : "/",
        -1
    );
    if (!cookie) {
        callback(user_data, 0, "Could not create WPE WebKit cookie");
        return;
    }
    if (expires_at_millis >= 0) {
        GDateTime *expires = g_date_time_new_from_unix_utc(expires_at_millis / 1000LL);
        if (expires) {
            soup_cookie_set_expires(cookie, expires);
            g_date_time_unref(expires);
        }
    }
    if (secure >= 0) soup_cookie_set_secure(cookie, secure != 0);
    if (http_only >= 0) soup_cookie_set_http_only(cookie, http_only != 0);
    if (same_site >= 0 && same_site <= 2) {
        soup_cookie_set_same_site_policy(cookie, static_cast<SoupSameSitePolicy>(same_site));
    }
    auto *request = new CookieRequest();
    request->callback = callback;
    request->user_data = user_data;
    request->cookie = cookie;
    webkit_cookie_manager_add_cookie(
        manager,
        cookie,
        nullptr,
        on_add_cookie_finished,
        request
    );
}

void ktn_wpe_webview_delete_cookie(
    KtnWpeWebView *view,
    const char *name,
    const char *value,
    const char *domain,
    const char *path,
    KtnWpeCookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    WebKitCookieManager *manager = cookie_manager_of(view);
    if (!manager || !name || !domain) {
        callback(user_data, 0, "Invalid WPE WebKit cookie deletion");
        return;
    }
    SoupCookie *cookie = soup_cookie_new(
        name,
        value ? value : "",
        domain,
        path && path[0] ? path : "/",
        -1
    );
    if (!cookie) {
        callback(user_data, 0, "Could not create WPE WebKit cookie deletion");
        return;
    }
    auto *request = new CookieRequest();
    request->callback = callback;
    request->user_data = user_data;
    request->cookie = cookie;
    webkit_cookie_manager_delete_cookie(
        manager,
        cookie,
        nullptr,
        on_delete_cookie_finished,
        request
    );
}

void ktn_wpe_webview_clear_cookies(
    KtnWpeWebView *view,
    KtnWpeCookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    WebKitCookieManager *manager = cookie_manager_of(view);
    if (!manager) {
        callback(user_data, 0, "WPE WebKit cookie manager is not ready");
        return;
    }
    auto *request = new CookieRequest();
    request->callback = callback;
    request->user_data = user_data;
    webkit_cookie_manager_replace_cookies(
        manager,
        nullptr,
        nullptr,
        on_clear_cookies_finished,
        request
    );
}

} // extern "C"
