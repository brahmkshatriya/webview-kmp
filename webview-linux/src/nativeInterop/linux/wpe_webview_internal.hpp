#ifndef KTNATIVE_WPE_WEBVIEW_INTERNAL_HPP
#define KTNATIVE_WPE_WEBVIEW_INTERNAL_HPP

#ifndef KTN_WPE_PIXEL_ONLY
#ifndef GL_GLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES
#endif
#endif

#include "system_webview_wpe.h"
#include "ktn_webview_bridge_common.hpp"

#ifndef KTN_WPE_PIXEL_ONLY
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GL/gl.h>
#include <GL/glext.h>
#include <SDL3/SDL.h>
#endif

#ifndef G_DISABLE_CAST_CHECKS
#define G_DISABLE_CAST_CHECKS
#endif

#include <gio/gio.h>
#include <glib-object.h>
#include <glib.h>
#include <wpe/wpe-platform.h>
#include <wpe/headless/wpe-headless.h>
#include <wpe/WPEBufferDMABuf.h>
#include <wpe/WPEBufferSHM.h>
#include <wpe/WPEEvent.h>
#include <wpe/webkit.h>

#include "wpe_dynamic_api.hpp"

#include <string>
#include <utility>
#include <vector>

struct KtnWpeWebView {
    WPEDisplay *display = nullptr;
    WPEView *wpe_view = nullptr;
    WebKitWebView *web_view = nullptr;
    WebKitNetworkSession *owned_network_session = nullptr;
    KtnWpeNavigationCallback navigation_callback = nullptr;
    void *navigation_user_data = nullptr;
    KtnWpeMessageCallback message_callback = nullptr;
    void *message_user_data = nullptr;
    WPEBuffer *buffer = nullptr;
#ifndef KTN_WPE_PIXEL_ONLY
    EGLDisplay egl_display = EGL_NO_DISPLAY;
    EGLImageKHR egl_image = EGL_NO_IMAGE_KHR;
    GLuint texture = 0;
    GLuint framebuffer = 0;
    int texture_width = 0;
    int texture_height = 0;
    SDL_Cursor *custom_cursor = nullptr;
    bool texture_ready = false;
    bool reported_upload_path = false;
#endif
    bool pixels_dirty = false;
    int last_pixel_width = 0;
    int last_pixel_height = 0;
    bool reported_buffer = false;
    int width = 1;
    int height = 1;
    int logical_width = 1;
    int logical_height = 1;
    float scale = 1.0f;
    bool debug = false;
    int debug_width = 0;
    int debug_height = 0;
    std::string pending_uri;
    std::vector<std::pair<std::string, std::string>> pending_headers;
    char error[512] = {};
};

namespace ktn::wpe {

void set_error(KtnWpeWebView *view, const char *message);
void release_buffer(KtnWpeWebView *view);
void load_uri_now(
    KtnWpeWebView *view,
    const std::string &uri,
    const std::vector<std::pair<std::string, std::string>> &headers
);

void on_buffer_rendered(WPEView *wpe_view, WPEBuffer *buffer, void *data);
void on_buffer_released(WPEView *wpe_view, WPEBuffer *buffer, void *data);
void on_load_changed(WebKitWebView *web_view, WebKitLoadEvent event, void *data);
gboolean on_load_failed(
    WebKitWebView *web_view,
    WebKitLoadEvent event,
    const char *uri,
    GError *error,
    void *data
);
gboolean on_decide_policy(
    WebKitWebView *web_view,
    WebKitPolicyDecision *decision,
    WebKitPolicyDecisionType type,
    gpointer data
);
void on_script_message(
    WebKitUserContentManager *manager,
    JSCValue *value,
    gpointer data
);

#ifndef KTN_WPE_PIXEL_ONLY
bool has_egl_extension(EGLDisplay display, const char *extension);
bool supports_dmabuf_egl_import(EGLDisplay display);
void destroy_egl_image(KtnWpeWebView *view);
SDL_Cursor *system_cursor(SDL_SystemCursor type);
void set_cursor_from_name(WPEView *wpe_view, const char *name);
void set_cursor_from_bytes(
    WPEView *wpe_view,
    GBytes *bytes,
    unsigned int width,
    unsigned int height,
    unsigned int stride,
    unsigned int hotspot_x,
    unsigned int hotspot_y
);
#endif

} // namespace ktn::wpe

#endif
