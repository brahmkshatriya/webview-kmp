#include "wpe_webview_internal.hpp"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

namespace {

using ktn::webview_bridge::blit_rgba32_pixels;

struct ImportedPixels {
    const unsigned char *data = nullptr;
    int width = 0;
    int height = 0;
    std::size_t stride = 0;
};

bool import_buffer_pixels(KtnWpeWebView *view, ImportedPixels &out) {
    if (!view || !view->buffer) return false;
    GError *error = nullptr;
    GBytes *bytes = wpe_buffer_import_to_pixels(view->buffer, &error);
    if (!bytes) {
        ktn::wpe::set_error(
            view,
            error ? error->message : "Could not read pixels from the WPE buffer"
        );
        g_clear_error(&error);
        return false;
    }

    std::size_t byte_count = 0;
    const auto *pixels = static_cast<const unsigned char *>(
        g_bytes_get_data(bytes, &byte_count)
    );
    const int width = wpe_buffer_get_width(view->buffer);
    const int height = wpe_buffer_get_height(view->buffer);
    const std::size_t stride = height > 0 ? byte_count / static_cast<std::size_t>(height) : 0;
    if (!pixels || width <= 0 || height <= 0 || stride < static_cast<std::size_t>(width) * 4) {
        ktn::wpe::set_error(view, "WPE returned an invalid pixel buffer");
        return false;
    }

    out.data = pixels;
    out.width = width;
    out.height = height;
    out.stride = stride;
    return true;
}

void update_view_geometry(KtnWpeWebView *view, int width, int height, float device_scale) {
    if (width <= 0 || height <= 0) return;
    const float safe_scale = std::clamp(device_scale, 0.05f, 5.0f);
    const int logical_width = std::max(1, static_cast<int>(std::lround(width / safe_scale)));
    const int logical_height = std::max(1, static_cast<int>(std::lround(height / safe_scale)));
    const bool unchanged =
        view->width == width &&
        view->height == height &&
        view->logical_width == logical_width &&
        view->logical_height == logical_height &&
        std::fabs(view->scale - safe_scale) <= 0.001f;
    if (unchanged) return;

    view->width = width;
    view->height = height;
    view->logical_width = logical_width;
    view->logical_height = logical_height;
    view->scale = safe_scale;
    view->pixels_dirty = true;
    WPEToplevel *toplevel = wpe_view_get_toplevel(view->wpe_view);
    if (toplevel) {
        wpe_toplevel_scale_changed(toplevel, safe_scale);
        wpe_toplevel_resize(toplevel, logical_width, logical_height);
    } else {
        wpe_view_resized(view->wpe_view, logical_width, logical_height);
    }
}

void step_view(KtnWpeWebView *view, int width, int height, float device_scale) {
    if (!view || !view->web_view) return;
    update_view_geometry(view, width, height, device_scale);

    if (!view->pending_uri.empty()) {
        const std::string uri = std::move(view->pending_uri);
        const std::vector<std::pair<std::string, std::string>> headers =
            std::move(view->pending_headers);
        view->pending_uri.clear();
        view->pending_headers.clear();
        ktn::wpe::load_uri_now(view, uri, headers);
    }

    for (int iteration = 0; iteration < 64; ++iteration) {
        if (!g_main_context_iteration(nullptr, FALSE)) break;
    }
}

#ifndef KTN_WPE_PIXEL_ONLY
SDL_SystemCursor cursor_type_from_name(const char *name) {
    if (!std::strcmp(name, "pointer")) return SDL_SYSTEM_CURSOR_POINTER;
    if (!std::strcmp(name, "text") || !std::strcmp(name, "vertical-text")) {
        return SDL_SYSTEM_CURSOR_TEXT;
    }
    if (!std::strcmp(name, "crosshair") || !std::strcmp(name, "cell")) {
        return SDL_SYSTEM_CURSOR_CROSSHAIR;
    }
    if (!std::strcmp(name, "wait")) return SDL_SYSTEM_CURSOR_WAIT;
    if (!std::strcmp(name, "progress")) return SDL_SYSTEM_CURSOR_PROGRESS;
    if (!std::strcmp(name, "not-allowed") || !std::strcmp(name, "no-drop")) {
        return SDL_SYSTEM_CURSOR_NOT_ALLOWED;
    }
    if (
        !std::strcmp(name, "e-resize") || !std::strcmp(name, "w-resize") ||
        !std::strcmp(name, "ew-resize") || !std::strcmp(name, "col-resize")
    ) return SDL_SYSTEM_CURSOR_EW_RESIZE;
    if (
        !std::strcmp(name, "n-resize") || !std::strcmp(name, "s-resize") ||
        !std::strcmp(name, "ns-resize") || !std::strcmp(name, "row-resize")
    ) return SDL_SYSTEM_CURSOR_NS_RESIZE;
    if (
        !std::strcmp(name, "ne-resize") || !std::strcmp(name, "sw-resize") ||
        !std::strcmp(name, "nesw-resize")
    ) return SDL_SYSTEM_CURSOR_NESW_RESIZE;
    if (
        !std::strcmp(name, "nw-resize") || !std::strcmp(name, "se-resize") ||
        !std::strcmp(name, "nwse-resize")
    ) return SDL_SYSTEM_CURSOR_NWSE_RESIZE;
    if (
        !std::strcmp(name, "move") || !std::strcmp(name, "all-scroll") ||
        !std::strcmp(name, "grab") || !std::strcmp(name, "grabbing")
    ) return SDL_SYSTEM_CURSOR_MOVE;
    return SDL_SYSTEM_CURSOR_DEFAULT;
}

bool import_buffer_to_texture(KtnWpeWebView *view) {
    if (!view) return false;
    if (view->texture_ready) return true;

    ImportedPixels imported;
    if (!import_buffer_pixels(view, imported)) return false;

    glBindTexture(GL_TEXTURE_2D, view->texture);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, static_cast<GLint>(imported.stride / 4));
    glTexImage2D(
        GL_TEXTURE_2D,
        0,
        GL_RGB8,
        imported.width,
        imported.height,
        0,
        GL_BGRA,
        GL_UNSIGNED_BYTE,
        imported.data
    );
    glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, view->framebuffer);
    glFramebufferTexture2D(
        GL_READ_FRAMEBUFFER,
        GL_COLOR_ATTACHMENT0,
        GL_TEXTURE_2D,
        view->texture,
        0
    );
    if (glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        ktn::wpe::set_error(view, "Could not create the WPE source framebuffer");
        return false;
    }
    const GLenum gl_error = glGetError();
    if (gl_error != GL_NO_ERROR) {
        char message[128];
        std::snprintf(
            message,
            sizeof(message),
            "Could not upload WPE pixels (OpenGL error %#x)",
            gl_error
        );
        ktn::wpe::set_error(view, message);
        return false;
    }
    view->texture_width = imported.width;
    view->texture_height = imported.height;
    view->texture_ready = true;
    return true;
}
#endif

} // namespace

namespace ktn::wpe {

void release_buffer(KtnWpeWebView *view) {
    if (!view || !view->buffer) return;
    g_object_unref(view->buffer);
    view->buffer = nullptr;
}

void on_buffer_rendered(WPEView *, WPEBuffer *buffer, void *data) {
    auto *view = static_cast<KtnWpeWebView *>(data);
    if (!view || !buffer) return;
    const int image_width = wpe_buffer_get_width(buffer);
    const int image_height = wpe_buffer_get_height(buffer);
    if (!view->reported_buffer) {
        if (view->debug) {
            const char *kind = WPE_IS_BUFFER_DMA_BUF(buffer)
                ? "DMA-BUF"
                : (WPE_IS_BUFFER_SHM(buffer) ? "shared-memory" : "unknown");
            std::fprintf(
                stderr,
                "webview-kmp WPE: received %s buffer %dx%d\n",
                kind,
                image_width,
                image_height
            );
        }
        view->reported_buffer = true;
    }
    if (
        view->debug &&
        (view->debug_width != view->width || view->debug_height != view->height)
    ) {
        std::fprintf(
            stderr,
            "webview-kmp WPE: exported image %dx%d for %dx%d\n",
            image_width,
            image_height,
            view->width,
            view->height
        );
        view->debug_width = view->width;
        view->debug_height = view->height;
    }
    release_buffer(view);
    view->buffer = WPE_BUFFER(g_object_ref(buffer));
#ifndef KTN_WPE_PIXEL_ONLY
    view->texture_ready = false;
#endif
    view->pixels_dirty = true;
}

void on_buffer_released(WPEView *, WPEBuffer *buffer, void *data) {
    auto *view = static_cast<KtnWpeWebView *>(data);
    if (view && view->buffer == buffer) release_buffer(view);
}

#ifndef KTN_WPE_PIXEL_ONLY
SDL_Cursor *system_cursor(SDL_SystemCursor type) {
    static SDL_Cursor *cursors[SDL_SYSTEM_CURSOR_COUNT] = {};
    if (!cursors[type]) cursors[type] = SDL_CreateSystemCursor(type);
    return cursors[type];
}

void set_cursor_from_name(WPEView *wpe_view, const char *name) {
    auto *view = static_cast<KtnWpeWebView *>(
        g_object_get_data(G_OBJECT(wpe_view), "webview-kmp-wpe")
    );
    if (!view || !name) return;
    if (view->custom_cursor) {
        SDL_DestroyCursor(view->custom_cursor);
        view->custom_cursor = nullptr;
    }
    if (!std::strcmp(name, "none")) {
        SDL_HideCursor();
        return;
    }
    SDL_ShowCursor();
    if (SDL_Cursor *cursor = system_cursor(cursor_type_from_name(name))) {
        SDL_SetCursor(cursor);
    }
}

void set_cursor_from_bytes(
    WPEView *wpe_view,
    GBytes *bytes,
    unsigned int width,
    unsigned int height,
    unsigned int stride,
    unsigned int hotspot_x,
    unsigned int hotspot_y
) {
    auto *view = static_cast<KtnWpeWebView *>(
        g_object_get_data(G_OBJECT(wpe_view), "webview-kmp-wpe")
    );
    if (!view || !bytes || !width || !height) return;
    std::size_t byte_count = 0;
    const void *pixels = g_bytes_get_data(bytes, &byte_count);
    if (!pixels || byte_count < static_cast<std::size_t>(height) * stride) return;
    SDL_Surface *surface = SDL_CreateSurfaceFrom(
        static_cast<int>(width),
        static_cast<int>(height),
        SDL_PIXELFORMAT_ARGB8888,
        const_cast<void *>(pixels),
        static_cast<int>(stride)
    );
    if (!surface) return;
    SDL_Cursor *cursor = SDL_CreateColorCursor(
        surface,
        static_cast<int>(hotspot_x),
        static_cast<int>(hotspot_y)
    );
    SDL_DestroySurface(surface);
    if (!cursor) return;
    if (view->custom_cursor) SDL_DestroyCursor(view->custom_cursor);
    view->custom_cursor = cursor;
    SDL_ShowCursor();
    SDL_SetCursor(cursor);
}
#endif

} // namespace ktn::wpe

extern "C" {

int ktn_wpe_webview_render(
    KtnWpeWebView *view,
    int framebuffer,
    int width,
    int height,
    float device_scale
) {
#ifdef KTN_WPE_PIXEL_ONLY
    (void)view;
    (void)framebuffer;
    (void)width;
    (void)height;
    (void)device_scale;
    return 0;
#else
    if (!view || !view->web_view || width <= 0 || height <= 0) return 0;
    step_view(view, width, height, device_scale);
    if (!import_buffer_to_texture(view)) {
        glBindFramebuffer(GL_FRAMEBUFFER, static_cast<GLuint>(framebuffer));
        glViewport(0, 0, width, height);
        glDisable(GL_SCISSOR_TEST);
        glClearColor(1, 1, 1, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        return 1;
    }

    // The SDL host uses an OpenGL 3.3 core-profile context, so legacy fixed-function drawing
    // (glBegin/glEnd) is invalid. Copy the uploaded WPE texture through framebuffer blitting,
    // which is core-profile safe. The source texture uses RGB8 so XRGB buffers acquire alpha 1.
    glBindFramebuffer(GL_READ_FRAMEBUFFER, view->framebuffer);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, static_cast<GLuint>(framebuffer));
    glDisable(GL_SCISSOR_TEST);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glBlitFramebuffer(
        0,
        0,
        view->texture_width,
        view->texture_height,
        0,
        height,
        width,
        0,
        GL_COLOR_BUFFER_BIT,
        GL_LINEAR
    );
    const GLenum draw_error = glGetError();
    if (draw_error != GL_NO_ERROR) {
        char message[128];
        std::snprintf(
            message,
            sizeof(message),
            "Could not draw WPE pixels (OpenGL error %#x)",
            draw_error
        );
        ktn::wpe::set_error(view, message);
        return 0;
    }
    return 1;
#endif
}

int ktn_wpe_webview_render_pixels(
    KtnWpeWebView *view,
    void *pixels,
    int width,
    int height,
    int stride,
    float device_scale
) {
    if (!view || !view->web_view) return 0;
    step_view(view, width, height, device_scale);
    if (!pixels || width <= 0 || height <= 0 || stride < width * 4 || !view->buffer) {
        return 0;
    }
    if (
        !view->pixels_dirty &&
        view->last_pixel_width == width &&
        view->last_pixel_height == height
    ) {
        return 0;
    }

    ImportedPixels imported;
    if (!import_buffer_pixels(view, imported)) return 0;

    blit_rgba32_pixels(
        imported.data,
        imported.width,
        imported.height,
        imported.stride,
        static_cast<unsigned char *>(pixels),
        width,
        height,
        static_cast<std::size_t>(stride)
    );
    view->pixels_dirty = false;
    view->last_pixel_width = width;
    view->last_pixel_height = height;
    return 1;
}

} // extern "C"
