#include "wpe_webview_internal.hpp"

#include <cstdio>

namespace {

WPEDRMDevice *no_drm_device(WPEDisplay *) {
    return nullptr;
}

WPEBufferFormats *no_buffer_formats(WPEDisplay *) {
    return nullptr;
}

gpointer no_egl_display(WPEDisplay *, GError **) {
    return nullptr;
}

void force_shm_display(WPEDisplay *display) {
    if (!display) return;
    WPEDisplayClass *display_class = WPE_DISPLAY_GET_CLASS(display);
    display_class->get_drm_device = no_drm_device;
    display_class->get_preferred_buffer_formats = no_buffer_formats;
    display_class->get_egl_display = no_egl_display;
}

#ifndef KTN_WPE_PIXEL_ONLY
const char *current_drm_device(EGLDisplay display) {
    auto query_display = reinterpret_cast<PFNEGLQUERYDISPLAYATTRIBEXTPROC>(
        eglGetProcAddress("eglQueryDisplayAttribEXT")
    );
    auto query_device = reinterpret_cast<PFNEGLQUERYDEVICESTRINGEXTPROC>(
        eglGetProcAddress("eglQueryDeviceStringEXT")
    );
    if (!query_display || !query_device) return nullptr;

    EGLAttrib device_attribute = 0;
    if (!query_display(display, EGL_DEVICE_EXT, &device_attribute) || !device_attribute) {
        return nullptr;
    }
    auto device = reinterpret_cast<EGLDeviceEXT>(device_attribute);
    const char *render_node = query_device(device, EGL_DRM_RENDER_NODE_FILE_EXT);
    if (render_node && render_node[0]) return render_node;
    const char *primary_node = query_device(device, EGL_DRM_DEVICE_FILE_EXT);
    return primary_node && primary_node[0] ? primary_node : nullptr;
}
#endif

bool init_display(KtnWpeWebView *view) {
    GError *display_error = nullptr;
#ifndef KTN_WPE_PIXEL_ONLY
    const EGLDisplay egl_display = eglGetCurrentDisplay();
    if (egl_display == EGL_NO_DISPLAY) {
        ktn::wpe::set_error(view, "WPE WebKit requires an EGL-backed SDL OpenGL context");
        return false;
    }
    view->egl_display = egl_display;
    const bool dmabuf_supported = ktn::wpe::supports_dmabuf_egl_import(egl_display);
    const char *drm_device = dmabuf_supported ? current_drm_device(egl_display) : nullptr;
    const bool has_device_factory = wpe_display_headless_new_for_device != nullptr;
    view->display = (drm_device && has_device_factory)
        ? wpe_display_headless_new_for_device(drm_device, &display_error)
        : wpe_display_headless_new();
    if (!dmabuf_supported) {
        force_shm_display(view->display);
        if (view->debug) {
            std::fprintf(
                stderr,
                "webview-kmp WPE: EGL DMA-BUF import unavailable; forcing shared-memory buffers\n"
            );
        }
    } else if (drm_device && view->debug) {
        std::fprintf(stderr, "webview-kmp WPE: using EGL DRM device %s\n", drm_device);
    }
#else
    view->display = wpe_display_headless_new();
    force_shm_display(view->display);
#endif
    if (!view->display || !wpe_display_connect(view->display, &display_error)) {
        ktn::wpe::set_error(
            view,
            display_error ? display_error->message : "Could not create the headless WPE display"
        );
        g_clear_error(&display_error);
        return false;
    }
    return true;
}

void init_network_session(
    KtnWpeWebView *view,
    int ephemeral_profile,
    const char *data_directory,
    const char *cache_directory
) {
    if (ephemeral_profile) {
        view->owned_network_session = webkit_network_session_new_ephemeral();
        return;
    }
    if (data_directory && data_directory[0]) {
        view->owned_network_session = webkit_network_session_new(
            data_directory,
            cache_directory && cache_directory[0] ? cache_directory : nullptr
        );
    }
}

WebKitWebView *create_webkit_view(KtnWpeWebView *view) {
    if (view->owned_network_session) {
        return WEBKIT_WEB_VIEW(g_object_new(
            WEBKIT_TYPE_WEB_VIEW,
            "display", view->display,
            "network-session", view->owned_network_session,
            nullptr
        ));
    }
    return WEBKIT_WEB_VIEW(g_object_new(
        WEBKIT_TYPE_WEB_VIEW,
        "display", view->display,
        nullptr
    ));
}

void configure_settings(
    KtnWpeWebView *view,
    int java_script_enabled,
    const char *user_agent,
    int media_playback_requires_user_gesture
) {
    WebKitSettings *settings = webkit_web_view_get_settings(view->web_view);
    webkit_settings_set_enable_javascript(settings, java_script_enabled != 0);
    webkit_settings_set_enable_media(settings, TRUE);
    webkit_settings_set_enable_mediasource(settings, TRUE);
    webkit_settings_set_enable_media_capabilities(settings, TRUE);
    webkit_settings_set_enable_webgl(settings, TRUE);
    webkit_settings_set_media_playback_allows_inline(settings, TRUE);
    webkit_settings_set_media_playback_requires_user_gesture(
        settings,
        media_playback_requires_user_gesture != 0
    );
    webkit_settings_set_enable_site_specific_quirks(settings, TRUE);
    if (user_agent && user_agent[0]) webkit_settings_set_user_agent(settings, user_agent);
    webkit_settings_set_enable_write_console_messages_to_stdout(settings, view->debug);
    if (view->debug) {
        std::fprintf(
            stderr,
            "webview-kmp WPE: user agent: %s\n",
            webkit_settings_get_user_agent(settings)
        );
    }
}

void attach_view_signals(KtnWpeWebView *view) {
    g_object_set_data(G_OBJECT(view->wpe_view), "webview-kmp-wpe", view);
#ifndef KTN_WPE_PIXEL_ONLY
    WPEViewClass *view_class = WPE_VIEW_GET_CLASS(view->wpe_view);
    view_class->set_cursor_from_name = ktn::wpe::set_cursor_from_name;
    view_class->set_cursor_from_bytes = ktn::wpe::set_cursor_from_bytes;
#endif
    g_signal_connect(
        view->wpe_view,
        "buffer-rendered",
        G_CALLBACK(ktn::wpe::on_buffer_rendered),
        view
    );
    g_signal_connect(
        view->wpe_view,
        "buffer-released",
        G_CALLBACK(ktn::wpe::on_buffer_released),
        view
    );
    g_signal_connect(view->web_view, "load-changed", G_CALLBACK(ktn::wpe::on_load_changed), view);
    g_signal_connect(view->web_view, "load-failed", G_CALLBACK(ktn::wpe::on_load_failed), view);
    g_signal_connect(view->web_view, "decide-policy", G_CALLBACK(ktn::wpe::on_decide_policy), view);

    WebKitUserContentManager *content_manager =
        webkit_web_view_get_user_content_manager(view->web_view);
    if (!content_manager) return;
    g_signal_connect(
        content_manager,
        "script-message-received::webviewKmp",
        G_CALLBACK(ktn::wpe::on_script_message),
        view
    );
    webkit_user_content_manager_register_script_message_handler(
        content_manager,
        "webviewKmp",
        nullptr
    );
}

} // namespace

namespace ktn::wpe {

void set_error(KtnWpeWebView *view, const char *message) {
    if (!view || view->error[0]) return;
    std::snprintf(view->error, sizeof(view->error), "%s", message);
    if (view->debug) std::fprintf(stderr, "webview-kmp WPE: %s\n", message);
}

} // namespace ktn::wpe

extern "C" {

KtnWpeWebView *ktn_wpe_webview_create(
    const char *uri,
    int java_script_enabled,
    const char *user_agent,
    int media_playback_requires_user_gesture,
    int debug_logging,
    int ephemeral_profile,
    const char *data_directory,
    const char *cache_directory
) {
    auto *view = new KtnWpeWebView();
    view->debug = debug_logging != 0;
    if (!ktn::wpe::ensure_runtime_loaded()) {
        const char *status = ktn::wpe::runtime_status();
        ktn::wpe::set_error(
            view,
            status && status[0] ? status : "WPE WebKit runtime is not available"
        );
        return view;
    }
    if (!init_display(view)) return view;

    init_network_session(view, ephemeral_profile, data_directory, cache_directory);
    view->web_view = create_webkit_view(view);
    if (!view->web_view) {
        ktn::wpe::set_error(view, "Could not create the WPE WebKit web view");
        return view;
    }
    view->wpe_view = webkit_web_view_get_wpe_view(view->web_view);
    if (!view->wpe_view) {
        ktn::wpe::set_error(view, "WPE WebKit did not create a platform view");
        return view;
    }

    attach_view_signals(view);
    configure_settings(
        view,
        java_script_enabled,
        user_agent,
        media_playback_requires_user_gesture
    );

    wpe_view_set_visible(view->wpe_view, TRUE);
    wpe_view_map(view->wpe_view);
#ifndef KTN_WPE_PIXEL_ONLY
    glGenTextures(1, &view->texture);
    glGenFramebuffers(1, &view->framebuffer);
#endif
    if (uri && uri[0]) view->pending_uri = uri;
    return view;
}

void ktn_wpe_webview_destroy(KtnWpeWebView *view) {
    if (!view) return;
    if (!ktn::wpe::is_runtime_loaded()) {
        delete view;
        return;
    }
    if (view->wpe_view) {
        g_signal_handlers_disconnect_by_data(view->wpe_view, view);
        g_object_set_data(G_OBJECT(view->wpe_view), "webview-kmp-wpe", nullptr);
    }
#ifndef KTN_WPE_PIXEL_ONLY
    if (view->custom_cursor) {
        SDL_SetCursor(ktn::wpe::system_cursor(SDL_SYSTEM_CURSOR_DEFAULT));
        SDL_DestroyCursor(view->custom_cursor);
    }
#endif
    ktn::wpe::release_buffer(view);
#ifndef KTN_WPE_PIXEL_ONLY
    if (view->framebuffer) glDeleteFramebuffers(1, &view->framebuffer);
    if (view->texture) glDeleteTextures(1, &view->texture);
    ktn::wpe::destroy_egl_image(view);
#endif
    if (view->web_view) {
        WebKitUserContentManager *content_manager =
            webkit_web_view_get_user_content_manager(view->web_view);
        if (content_manager) {
            webkit_user_content_manager_unregister_script_message_handler(
                content_manager,
                "webviewKmp",
                nullptr
            );
            g_signal_handlers_disconnect_by_data(content_manager, view);
        }
        g_object_unref(view->web_view);
    }
    if (view->owned_network_session) g_object_unref(view->owned_network_session);
    if (view->display) g_object_unref(view->display);
    delete view;
}

const char *ktn_wpe_webview_error(KtnWpeWebView *view) {
    return view && view->error[0] ? view->error : nullptr;
}

const char *ktn_wpe_webview_url(KtnWpeWebView *view) {
    return view && view->web_view ? webkit_web_view_get_uri(view->web_view) : nullptr;
}

const char *ktn_wpe_webview_title(KtnWpeWebView *view) {
    return view && view->web_view ? webkit_web_view_get_title(view->web_view) : nullptr;
}

int ktn_wpe_webview_is_loading(KtnWpeWebView *view) {
    return view && view->web_view && webkit_web_view_is_loading(view->web_view);
}

float ktn_wpe_webview_progress(KtnWpeWebView *view) {
    return view && view->web_view
        ? static_cast<float>(webkit_web_view_get_estimated_load_progress(view->web_view))
        : 0.0f;
}

} // extern "C"
