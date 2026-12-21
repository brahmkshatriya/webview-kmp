#ifndef WEBVIEW_KMP_SYSTEM_WEBVIEW_MACOS_H
#define WEBVIEW_KMP_SYSTEM_WEBVIEW_MACOS_H

#ifdef __cplusplus
extern "C" {
#endif

typedef struct KtnMacosWebView KtnMacosWebView;

typedef void (*KtnMacosStateCallback)(void *user_data);
typedef void (*KtnMacosJavaScriptCallback)(void *user_data, int success, const char *value);
typedef void (*KtnMacosCookieCallback)(void *user_data, int success, const char *value);
typedef void (*KtnMacosMessageCallback)(void *user_data, const char *data);
typedef int (*KtnMacosNavigationCallback)(
    void *user_data,
    const char *url,
    const char *method,
    int is_main_frame,
    const char *headers_json
);

int ktn_macos_webview_supports_persistent_profiles(void);

KtnMacosWebView *ktn_macos_webview_create(
    int javascript_enabled,
    const char *user_agent,
    int media_playback_requires_user_gesture,
    int profile_mode,
    const char *profile_name,
    KtnMacosStateCallback state_callback,
    void *user_data
);
void ktn_macos_webview_destroy(KtnMacosWebView *view);

const char *ktn_macos_webview_url(KtnMacosWebView *view);
const char *ktn_macos_webview_title(KtnMacosWebView *view);
const char *ktn_macos_webview_error(KtnMacosWebView *view);
int ktn_macos_webview_is_loading(KtnMacosWebView *view);
float ktn_macos_webview_progress(KtnMacosWebView *view);
int ktn_macos_webview_can_go_back(KtnMacosWebView *view);
int ktn_macos_webview_can_go_forward(KtnMacosWebView *view);

int ktn_macos_webview_render_pixels(
    KtnMacosWebView *view,
    void *pixels,
    int width,
    int height,
    int stride,
    float device_scale
);

void ktn_macos_webview_load_url(KtnMacosWebView *view, const char *url);
void ktn_macos_webview_load_url_with_headers(
    KtnMacosWebView *view,
    const char *url,
    const char *const *header_names,
    const char *const *header_values,
    int header_count
);
void ktn_macos_webview_load_html(KtnMacosWebView *view, const char *html, const char *base_url);
void ktn_macos_webview_reload(KtnMacosWebView *view);
void ktn_macos_webview_stop(KtnMacosWebView *view);
void ktn_macos_webview_go_back(KtnMacosWebView *view);
void ktn_macos_webview_go_forward(KtnMacosWebView *view);

void ktn_macos_webview_evaluate_javascript(
    KtnMacosWebView *view,
    const char *script,
    KtnMacosJavaScriptCallback callback,
    void *user_data
);
void ktn_macos_webview_add_user_script(
    KtnMacosWebView *view,
    const char *source,
    int injection_time,
    int main_frame_only
);
void ktn_macos_webview_set_navigation_callback(
    KtnMacosWebView *view,
    KtnMacosNavigationCallback callback,
    void *user_data
);
void ktn_macos_webview_set_message_callback(
    KtnMacosWebView *view,
    KtnMacosMessageCallback callback,
    void *user_data
);
void ktn_macos_webview_post_message(KtnMacosWebView *view, const char *data);

void ktn_macos_webview_get_cookies(
    KtnMacosWebView *view,
    const char *url,
    KtnMacosCookieCallback callback,
    void *user_data
);
void ktn_macos_webview_set_cookie(
    KtnMacosWebView *view,
    const char *name,
    const char *value,
    const char *domain,
    const char *path,
    long long expires_at_millis,
    int secure,
    int http_only,
    int same_site,
    KtnMacosCookieCallback callback,
    void *user_data
);
void ktn_macos_webview_delete_cookie(
    KtnMacosWebView *view,
    const char *url,
    const char *name,
    const char *domain,
    const char *path,
    KtnMacosCookieCallback callback,
    void *user_data
);
void ktn_macos_webview_clear_cookies(
    KtnMacosWebView *view,
    KtnMacosCookieCallback callback,
    void *user_data
);

void ktn_macos_webview_set_focused(KtnMacosWebView *view, int focused);
void ktn_macos_webview_pointer_motion(
    KtnMacosWebView *view,
    int x,
    int y,
    unsigned int time,
    unsigned int modifiers
);
void ktn_macos_webview_pointer_button(
    KtnMacosWebView *view,
    int x,
    int y,
    unsigned int time,
    unsigned int button,
    int pressed,
    unsigned int modifiers
);
void ktn_macos_webview_scroll(
    KtnMacosWebView *view,
    int x,
    int y,
    unsigned int time,
    double delta_x,
    double delta_y,
    unsigned int modifiers
);
void ktn_macos_webview_key(
    KtnMacosWebView *view,
    long long compose_key,
    unsigned int code_point,
    int pressed,
    unsigned int modifiers
);

#ifdef __cplusplus
}
#endif

#endif
