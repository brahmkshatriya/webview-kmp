#include "webview2_internal.hpp"

namespace {

using ktn::webview2::ComHandlerBase;
using ktn::webview2::State;
using ktn::webview2::active_state_of;
using ktn::webview2::hresult_text;
using ktn::webview2::state_of;
using ktn::webview2::utf8_to_wide;
using ktn::webview2::wide_to_utf8;
using ktn::webview_bridge::CookieJsonEntry;
using ktn::webview_bridge::append_cookie_json;

HRESULT cookie_manager_of(
    const std::shared_ptr<State> &state,
    ICoreWebView2CookieManager **manager
) {
    if (!manager) return E_POINTER;
    *manager = nullptr;
    if (!state || !state->webview || state->closed) return E_FAIL;
    ICoreWebView2_2 *webview2 = nullptr;
    HRESULT result = state->webview->QueryInterface(
        IID_ICoreWebView2_2,
        reinterpret_cast<void **>(&webview2)
    );
    if (SUCCEEDED(result) && webview2) {
        result = webview2->get_CookieManager(manager);
        webview2->Release();
    }
    return result;
}

void report_cookie_result(
    KtnWebView2CookieCallback callback,
    void *user_data,
    const char *operation,
    HRESULT result
) {
    if (FAILED(result)) {
        const std::string error = hresult_text(operation, result);
        callback(user_data, 0, error.c_str());
        return;
    }
    callback(user_data, 1, nullptr);
}

void serialize_cookie_item(
    ICoreWebView2Cookie *cookie,
    std::string &json,
    bool &first
) {
    LPWSTR name = nullptr;
    LPWSTR value = nullptr;
    LPWSTR domain = nullptr;
    LPWSTR path = nullptr;
    double expires = 0.0;
    BOOL is_http_only = FALSE;
    BOOL is_secure = FALSE;
    BOOL is_session = FALSE;
    COREWEBVIEW2_COOKIE_SAME_SITE_KIND same_site = COREWEBVIEW2_COOKIE_SAME_SITE_KIND_NONE;

    cookie->get_Name(&name);
    cookie->get_Value(&value);
    cookie->get_Domain(&domain);
    cookie->get_Path(&path);
    cookie->get_Expires(&expires);
    cookie->get_IsHttpOnly(&is_http_only);
    cookie->get_IsSecure(&is_secure);
    cookie->get_IsSession(&is_session);
    cookie->get_SameSite(&same_site);

    const std::string name_utf8 = wide_to_utf8(name);
    const std::string value_utf8 = wide_to_utf8(value);
    const std::string domain_utf8 = wide_to_utf8(domain);
    const std::string path_utf8 = wide_to_utf8(path);

    if (name) CoTaskMemFree(name);
    if (value) CoTaskMemFree(value);
    if (domain) CoTaskMemFree(domain);
    if (path) CoTaskMemFree(path);

    CookieJsonEntry entry;
    entry.name = name_utf8.c_str();
    entry.value = value_utf8.c_str();
    entry.domain = domain_utf8.c_str();
    entry.path = path_utf8.c_str();
    entry.expires_at_millis = is_session ? -1LL : static_cast<long long>(expires * 1000.0);
    entry.secure = is_secure != FALSE;
    entry.http_only = is_http_only != FALSE;
    entry.same_site = static_cast<int>(same_site);
    append_cookie_json(json, first, entry);
}

class GetCookiesHandler final
    : public ComHandlerBase<ICoreWebView2GetCookiesCompletedHandler> {
public:
    GetCookiesHandler(KtnWebView2CookieCallback callback, void *user_data)
        : callback_(callback), user_data_(user_data) {}

    HRESULT STDMETHODCALLTYPE Invoke(
        HRESULT error_code,
        ICoreWebView2CookieList *result
    ) override {
        if (!callback_) return S_OK;
        if (FAILED(error_code) || !result) {
            const std::string error = hresult_text("GetCookies", error_code);
            callback_(user_data_, 0, error.c_str());
            finish();
            return S_OK;
        }

        UINT count = 0;
        const HRESULT count_result = result->get_Count(&count);
        if (FAILED(count_result)) {
            const std::string error = hresult_text("CookieList.get_Count", count_result);
            callback_(user_data_, 0, error.c_str());
            finish();
            return S_OK;
        }

        std::string json = "[";
        bool first = true;
        for (UINT index = 0; index < count; ++index) {
            ICoreWebView2Cookie *cookie = nullptr;
            if (FAILED(result->GetValueAtIndex(index, &cookie)) || !cookie) continue;
            serialize_cookie_item(cookie, json, first);
            cookie->Release();
        }
        json += ']';
        callback_(user_data_, 1, json.c_str());
        finish();
        return S_OK;
    }

private:
    void finish() {
        callback_ = nullptr;
        user_data_ = nullptr;
    }

    KtnWebView2CookieCallback callback_;
    void *user_data_;
};

class ClearBrowsingDataHandler final
    : public ComHandlerBase<ICoreWebView2ClearBrowsingDataCompletedHandler> {
public:
    ClearBrowsingDataHandler(KtnWebView2CookieCallback callback, void *user_data)
        : callback_(callback), user_data_(user_data) {}

    HRESULT STDMETHODCALLTYPE Invoke(HRESULT error_code) override {
        if (!callback_) return S_OK;
        report_cookie_result(callback_, user_data_, "ClearBrowsingDataAll", error_code);
        callback_ = nullptr;
        user_data_ = nullptr;
        return S_OK;
    }

private:
    KtnWebView2CookieCallback callback_;
    void *user_data_;
};

ICoreWebView2Profile2 *query_profile2(const std::shared_ptr<State> &state) {
    ICoreWebView2_13 *webview13 = nullptr;
    HRESULT result = state->webview->QueryInterface(
        IID_ICoreWebView2_13,
        reinterpret_cast<void **>(&webview13)
    );
    if (FAILED(result) || !webview13) return nullptr;

    ICoreWebView2Profile *profile = nullptr;
    result = webview13->get_Profile(&profile);
    webview13->Release();
    if (FAILED(result) || !profile) {
        if (profile) profile->Release();
        return nullptr;
    }

    ICoreWebView2Profile2 *profile2 = nullptr;
    result = profile->QueryInterface(
        IID_ICoreWebView2Profile2,
        reinterpret_cast<void **>(&profile2)
    );
    profile->Release();
    if (FAILED(result) || !profile2) {
        if (profile2) profile2->Release();
        return nullptr;
    }
    return profile2;
}

} // namespace

extern "C" {

void ktn_webview2_get_cookies(
    KtnWebView2 *view,
    const char *url,
    KtnWebView2CookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    ICoreWebView2CookieManager *manager = nullptr;
    const HRESULT manager_result = cookie_manager_of(state_of(view), &manager);
    if (FAILED(manager_result) || !manager) {
        const std::string error = hresult_text("WebView2 CookieManager", manager_result);
        callback(user_data, 0, error.c_str());
        return;
    }
    const std::wstring wide_url = utf8_to_wide(url);
    auto *handler = new GetCookiesHandler(callback, user_data);
    const HRESULT result = manager->GetCookies(wide_url.c_str(), handler);
    if (FAILED(result)) {
        const std::string error = hresult_text("GetCookies", result);
        callback(user_data, 0, error.c_str());
    }
    handler->Release();
    manager->Release();
}

void ktn_webview2_set_cookie(
    KtnWebView2 *view,
    const char *name,
    const char *value,
    const char *domain,
    const char *path,
    long long expires_at_millis,
    int secure,
    int http_only,
    int same_site,
    KtnWebView2CookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    ICoreWebView2CookieManager *manager = nullptr;
    HRESULT result = cookie_manager_of(state_of(view), &manager);
    if (FAILED(result) || !manager) {
        const std::string error = hresult_text("WebView2 CookieManager", result);
        callback(user_data, 0, error.c_str());
        return;
    }

    const std::wstring wide_name = utf8_to_wide(name);
    const std::wstring wide_value = utf8_to_wide(value);
    const std::wstring wide_domain = utf8_to_wide(domain);
    const std::wstring wide_path = utf8_to_wide(path);
    ICoreWebView2Cookie *cookie = nullptr;
    result = manager->CreateCookie(
        wide_name.c_str(),
        wide_value.c_str(),
        wide_domain.c_str(),
        wide_path.empty() ? L"/" : wide_path.c_str(),
        &cookie
    );
    if (SUCCEEDED(result) && cookie) {
        if (expires_at_millis >= 0) {
            result = cookie->put_Expires(static_cast<double>(expires_at_millis) / 1000.0);
        }
        if (SUCCEEDED(result) && secure >= 0) {
            result = cookie->put_IsSecure(secure ? TRUE : FALSE);
        }
        if (SUCCEEDED(result) && http_only >= 0) {
            result = cookie->put_IsHttpOnly(http_only ? TRUE : FALSE);
        }
        if (SUCCEEDED(result) && same_site >= 0 && same_site <= 2) {
            result = cookie->put_SameSite(
                static_cast<COREWEBVIEW2_COOKIE_SAME_SITE_KIND>(same_site)
            );
        }
        if (SUCCEEDED(result)) result = manager->AddOrUpdateCookie(cookie);
    }
    if (cookie) cookie->Release();
    manager->Release();
    report_cookie_result(callback, user_data, "SetCookie", result);
}

void ktn_webview2_delete_cookie(
    KtnWebView2 *view,
    const char *url,
    const char *name,
    const char *domain,
    const char *path,
    KtnWebView2CookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    ICoreWebView2CookieManager *manager = nullptr;
    HRESULT result = cookie_manager_of(state_of(view), &manager);
    if (FAILED(result) || !manager) {
        const std::string error = hresult_text("WebView2 CookieManager", result);
        callback(user_data, 0, error.c_str());
        return;
    }

    const std::wstring wide_name = utf8_to_wide(name);
    if (domain && *domain && path && *path) {
        const std::wstring wide_domain = utf8_to_wide(domain);
        const std::wstring wide_path = utf8_to_wide(path);
        result = manager->DeleteCookiesWithDomainAndPath(
            wide_name.c_str(),
            wide_domain.c_str(),
            wide_path.c_str()
        );
    } else {
        const std::wstring wide_url = utf8_to_wide(url);
        result = manager->DeleteCookies(wide_name.c_str(), wide_url.c_str());
    }
    manager->Release();
    report_cookie_result(callback, user_data, "DeleteCookie", result);
}

void ktn_webview2_clear_cookies(
    KtnWebView2 *view,
    KtnWebView2CookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    ICoreWebView2CookieManager *manager = nullptr;
    HRESULT result = cookie_manager_of(state_of(view), &manager);
    if (SUCCEEDED(result) && manager) result = manager->DeleteAllCookies();
    if (manager) manager->Release();
    report_cookie_result(callback, user_data, "ClearCookies", result);
}

void ktn_webview2_clear_browsing_data(
    KtnWebView2 *view,
    KtnWebView2CookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    const auto state = active_state_of(view);
    if (!state) {
        const std::string error = hresult_text("ClearBrowsingData", E_FAIL);
        callback(user_data, 0, error.c_str());
        return;
    }

    ICoreWebView2Profile2 *profile2 = query_profile2(state);
    if (!profile2) {
        ktn_webview2_clear_cookies(view, callback, user_data);
        return;
    }

    auto *handler = new ClearBrowsingDataHandler(callback, user_data);
    const HRESULT result = profile2->ClearBrowsingDataAll(handler);
    handler->Release();
    profile2->Release();
    if (FAILED(result)) {
        const std::string error = hresult_text("ClearBrowsingDataAll", result);
        callback(user_data, 0, error.c_str());
    }
}

} // extern "C"
