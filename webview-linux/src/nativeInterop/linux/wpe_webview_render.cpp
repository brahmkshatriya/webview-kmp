#include "wpe_webview_internal.hpp"

#ifndef KTN_WPE_PIXEL_ONLY
#include <poll.h>
#include <unistd.h>
#endif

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
constexpr guint64 kDrmFormatModInvalid = 0x00ffffffffffffffULL;

void clear_gl_errors() {
    while (glGetError() != GL_NO_ERROR) {}
}

void wait_for_rendering_fence(EGLDisplay egl_display, WPEBuffer *buffer) {
    if (!wpe_buffer_take_rendering_fence || !buffer) return;
    const int fence_fd = wpe_buffer_take_rendering_fence(buffer);
    if (fence_fd < 0) return;

    auto create_sync = reinterpret_cast<PFNEGLCREATESYNCKHRPROC>(
        eglGetProcAddress("eglCreateSyncKHR")
    );
    auto wait_sync = reinterpret_cast<PFNEGLWAITSYNCKHRPROC>(
        eglGetProcAddress("eglWaitSyncKHR")
    );
    auto destroy_sync = reinterpret_cast<PFNEGLDESTROYSYNCKHRPROC>(
        eglGetProcAddress("eglDestroySyncKHR")
    );
    if (
        egl_display != EGL_NO_DISPLAY &&
        create_sync &&
        wait_sync &&
        destroy_sync &&
        ktn::wpe::has_egl_extension(egl_display, "EGL_ANDROID_native_fence_sync")
    ) {
        const EGLint sync_attribs[] = {
            EGL_SYNC_NATIVE_FENCE_FD_ANDROID,
            fence_fd,
            EGL_NONE,
        };
        EGLSyncKHR sync = create_sync(egl_display, EGL_SYNC_NATIVE_FENCE_ANDROID, sync_attribs);
        if (sync != EGL_NO_SYNC_KHR) {
            wait_sync(egl_display, sync, 0);
            destroy_sync(egl_display, sync);
            return;
        }
    }

    struct pollfd pfd = {fence_fd, POLLIN, 0};
    poll(&pfd, 1, 1000);
    close(fence_fd);
}

bool bind_texture_to_read_framebuffer(KtnWpeWebView *view) {
    glBindFramebuffer(GL_READ_FRAMEBUFFER, view->framebuffer);
    glFramebufferTexture2D(
        GL_READ_FRAMEBUFFER,
        GL_COLOR_ATTACHMENT0,
        GL_TEXTURE_2D,
        view->texture,
        0
    );
    return glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
}

bool import_dmabuf_to_texture(KtnWpeWebView *view) {
    if (!view || !view->buffer || !ktn::wpe::is_dma_buf_buffer(view->buffer)) return false;
    if (
        !wpe_buffer_dma_buf_get_format ||
        !wpe_buffer_dma_buf_get_n_planes ||
        !wpe_buffer_dma_buf_get_fd ||
        !wpe_buffer_dma_buf_get_offset ||
        !wpe_buffer_dma_buf_get_stride ||
        !wpe_buffer_dma_buf_get_modifier
    ) {
        return false;
    }

    const EGLDisplay egl_display = eglGetCurrentDisplay();
    if (!ktn::wpe::supports_dmabuf_egl_import(egl_display)) return false;

    auto create_image = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(
        eglGetProcAddress("eglCreateImageKHR")
    );
    auto destroy_image = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
        eglGetProcAddress("eglDestroyImageKHR")
    );
    auto target_texture = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(
        eglGetProcAddress("glEGLImageTargetTexture2DOES")
    );
    if (!create_image || !destroy_image || !target_texture) return false;

    auto *dmabuf = reinterpret_cast<WPEBufferDMABuf *>(view->buffer);
    const int width = wpe_buffer_get_width(view->buffer);
    const int height = wpe_buffer_get_height(view->buffer);
    const guint32 fourcc = wpe_buffer_dma_buf_get_format(dmabuf);
    const guint32 n_planes = wpe_buffer_dma_buf_get_n_planes(dmabuf);
    const guint64 modifier = wpe_buffer_dma_buf_get_modifier(dmabuf);
    if (width <= 0 || height <= 0 || n_planes == 0 || n_planes > 4) return false;

    static const EGLint kFdAttr[4] = {
        EGL_DMA_BUF_PLANE0_FD_EXT,
        EGL_DMA_BUF_PLANE1_FD_EXT,
        EGL_DMA_BUF_PLANE2_FD_EXT,
        EGL_DMA_BUF_PLANE3_FD_EXT,
    };
    static const EGLint kOffsetAttr[4] = {
        EGL_DMA_BUF_PLANE0_OFFSET_EXT,
        EGL_DMA_BUF_PLANE1_OFFSET_EXT,
        EGL_DMA_BUF_PLANE2_OFFSET_EXT,
        EGL_DMA_BUF_PLANE3_OFFSET_EXT,
    };
    static const EGLint kPitchAttr[4] = {
        EGL_DMA_BUF_PLANE0_PITCH_EXT,
        EGL_DMA_BUF_PLANE1_PITCH_EXT,
        EGL_DMA_BUF_PLANE2_PITCH_EXT,
        EGL_DMA_BUF_PLANE3_PITCH_EXT,
    };
    static const EGLint kModLoAttr[4] = {
        EGL_DMA_BUF_PLANE0_MODIFIER_LO_EXT,
        EGL_DMA_BUF_PLANE1_MODIFIER_LO_EXT,
        EGL_DMA_BUF_PLANE2_MODIFIER_LO_EXT,
        EGL_DMA_BUF_PLANE3_MODIFIER_LO_EXT,
    };
    static const EGLint kModHiAttr[4] = {
        EGL_DMA_BUF_PLANE0_MODIFIER_HI_EXT,
        EGL_DMA_BUF_PLANE1_MODIFIER_HI_EXT,
        EGL_DMA_BUF_PLANE2_MODIFIER_HI_EXT,
        EGL_DMA_BUF_PLANE3_MODIFIER_HI_EXT,
    };

    const bool pass_modifier =
        modifier != kDrmFormatModInvalid &&
        ktn::wpe::has_egl_extension(egl_display, "EGL_EXT_image_dma_buf_import_modifiers");
    EGLint attribs[6 + 4 * 10 + 1];
    int count = 0;
    attribs[count++] = EGL_WIDTH;
    attribs[count++] = width;
    attribs[count++] = EGL_HEIGHT;
    attribs[count++] = height;
    attribs[count++] = EGL_LINUX_DRM_FOURCC_EXT;
    attribs[count++] = static_cast<EGLint>(fourcc);
    for (guint32 plane = 0; plane < n_planes; ++plane) {
        const int fd = wpe_buffer_dma_buf_get_fd(dmabuf, plane);
        if (fd < 0) return false;
        attribs[count++] = kFdAttr[plane];
        attribs[count++] = fd;
        attribs[count++] = kOffsetAttr[plane];
        attribs[count++] = static_cast<EGLint>(wpe_buffer_dma_buf_get_offset(dmabuf, plane));
        attribs[count++] = kPitchAttr[plane];
        attribs[count++] = static_cast<EGLint>(wpe_buffer_dma_buf_get_stride(dmabuf, plane));
        if (pass_modifier) {
            attribs[count++] = kModLoAttr[plane];
            attribs[count++] = static_cast<EGLint>(modifier & 0xffffffffu);
            attribs[count++] = kModHiAttr[plane];
            attribs[count++] = static_cast<EGLint>(modifier >> 32);
        }
    }
    attribs[count++] = EGL_NONE;

    wait_for_rendering_fence(egl_display, view->buffer);
    EGLImageKHR image = create_image(
        egl_display,
        EGL_NO_CONTEXT,
        EGL_LINUX_DMA_BUF_EXT,
        nullptr,
        attribs
    );
    if (image == EGL_NO_IMAGE_KHR) {
        if (view->debug) {
            std::fprintf(
                stderr,
                "webview-kmp WPE: eglCreateImageKHR DMA-BUF import failed (EGL error %#x)\n",
                eglGetError()
            );
        }
        return false;
    }

    clear_gl_errors();
    glBindTexture(GL_TEXTURE_2D, view->texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    target_texture(GL_TEXTURE_2D, image);
    glBindTexture(GL_TEXTURE_2D, 0);

    const bool fbo_ok = bind_texture_to_read_framebuffer(view);
    const GLenum gl_error = glGetError();
    if (!fbo_ok || gl_error != GL_NO_ERROR) {
        if (view->debug) {
            std::fprintf(
                stderr,
                "webview-kmp WPE: EGLImage GL texture/FBO bind failed (fbo=%d gl=%#x)\n",
                fbo_ok ? 1 : 0,
                gl_error
            );
        }
        destroy_image(egl_display, image);
        return false;
    }

    ktn::wpe::destroy_egl_image(view);
    view->egl_display = egl_display;
    view->egl_image = image;
    view->texture_width = width;
    view->texture_height = height;
    view->texture_ready = true;
    if (view->debug && !view->reported_upload_path) {
        std::fprintf(
            stderr,
            "webview-kmp WPE: using zero-copy EGLImage DMA-BUF import (%dx%d, planes=%u)\n",
            width,
            height,
            n_planes
        );
        view->reported_upload_path = true;
    }
    return true;
}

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
    if (import_dmabuf_to_texture(view)) return true;

    ImportedPixels imported;
    if (!import_buffer_pixels(view, imported)) return false;

    ktn::wpe::destroy_egl_image(view);
    clear_gl_errors();
    glBindTexture(GL_TEXTURE_2D, view->texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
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
    if (!bind_texture_to_read_framebuffer(view)) {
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
    if (view->debug && !view->reported_upload_path) {
        std::fprintf(
            stderr,
            "webview-kmp WPE: using pixel buffer upload (%dx%d)\n",
            imported.width,
            imported.height
        );
        view->reported_upload_path = true;
    }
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
            const char *kind = ktn::wpe::is_dma_buf_buffer(buffer)
                ? "DMA-BUF"
                : (ktn::wpe::is_shm_buffer(buffer) ? "shared-memory" : "unknown");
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
bool has_egl_extension(EGLDisplay display, const char *extension) {
    if (display == EGL_NO_DISPLAY || !extension || !extension[0]) return false;
    const char *extensions = eglQueryString(display, EGL_EXTENSIONS);
    if (!extensions) return false;
    const std::size_t ext_len = std::strlen(extension);
    const char *cursor = extensions;
    while ((cursor = std::strstr(cursor, extension)) != nullptr) {
        const bool start_ok = cursor == extensions || cursor[-1] == ' ';
        const char end_ch = cursor[ext_len];
        const bool end_ok = end_ch == '\0' || end_ch == ' ';
        if (start_ok && end_ok) return true;
        cursor += ext_len;
    }
    return false;
}

bool has_gl_extension(const char *extension) {
    if (!extension || !extension[0]) return false;
    GLint count = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &count);
    for (GLint index = 0; index < count; ++index) {
        const auto *name = reinterpret_cast<const char *>(glGetStringi(GL_EXTENSIONS, index));
        if (name && std::strcmp(name, extension) == 0) return true;
    }
    return false;
}

bool supports_dmabuf_egl_import(EGLDisplay display) {
    if (display == EGL_NO_DISPLAY) return false;
    if (!has_egl_extension(display, "EGL_EXT_image_dma_buf_import")) return false;
    if (!has_gl_extension("GL_OES_EGL_image")) return false;
    return eglGetProcAddress("eglCreateImageKHR") != nullptr &&
        eglGetProcAddress("eglDestroyImageKHR") != nullptr &&
        eglGetProcAddress("glEGLImageTargetTexture2DOES") != nullptr;
}

void destroy_egl_image(KtnWpeWebView *view) {
    if (!view || view->egl_image == EGL_NO_IMAGE_KHR) return;
    const EGLDisplay display = view->egl_display != EGL_NO_DISPLAY
        ? view->egl_display
        : eglGetCurrentDisplay();
    auto destroy_image = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(
        eglGetProcAddress("eglDestroyImageKHR")
    );
    if (display != EGL_NO_DISPLAY && destroy_image) {
        destroy_image(display, view->egl_image);
    }
    view->egl_image = EGL_NO_IMAGE_KHR;
}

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
