#include "webview2_internal.hpp"

#include <cmath>

namespace {

using ktn::webview2::ComHandlerBase;
using ktn::webview2::State;
using ktn::webview2::hresult_text;
using ktn::webview2::state_of;
using ktn::webview_bridge::blit_rgba32_pixels;
using ktn::webview_bridge::compose_key_to_ascii_lower;
using ktn::webview_bridge::kMouseButtonMiddle;
using ktn::webview_bridge::kMouseButtonRight;
namespace compose_key = ktn::webview_bridge::compose_key;

bool decode_png(State &state, IStream *stream) {
    LARGE_INTEGER start{};
    if (FAILED(stream->Seek(start, STREAM_SEEK_SET, nullptr))) return false;

    IWICImagingFactory *factory = nullptr;
    IWICBitmapDecoder *decoder = nullptr;
    IWICBitmapFrameDecode *source = nullptr;
    IWICFormatConverter *converter = nullptr;
    HRESULT result = CoCreateInstance(
        CLSID_WICImagingFactory,
        nullptr,
        CLSCTX_INPROC_SERVER,
        IID_PPV_ARGS(&factory)
    );
    if (SUCCEEDED(result)) {
        result = factory->CreateDecoderFromStream(
            stream,
            nullptr,
            WICDecodeMetadataCacheOnLoad,
            &decoder
        );
    }
    if (SUCCEEDED(result)) result = decoder->GetFrame(0, &source);
    if (SUCCEEDED(result)) result = factory->CreateFormatConverter(&converter);
    if (SUCCEEDED(result)) {
        result = converter->Initialize(
            source,
            GUID_WICPixelFormat32bppPBGRA,
            WICBitmapDitherTypeNone,
            nullptr,
            0.0,
            WICBitmapPaletteTypeCustom
        );
    }

    UINT width = 0;
    UINT height = 0;
    if (SUCCEEDED(result)) result = converter->GetSize(&width, &height);
    const UINT stride = width * 4;
    std::vector<unsigned char> pixels;
    if (SUCCEEDED(result) && width && height) {
        pixels.resize(static_cast<size_t>(stride) * height);
        result = converter->CopyPixels(
            nullptr,
            stride,
            static_cast<UINT>(pixels.size()),
            pixels.data()
        );
    }
    if (SUCCEEDED(result) && !state.closed) {
        state.frame = std::move(pixels);
        state.frame_width = static_cast<int>(width);
        state.frame_height = static_cast<int>(height);
        state.frame_stride = static_cast<int>(stride);
        state.frame_ready = true;
    }

    if (converter) converter->Release();
    if (source) source->Release();
    if (decoder) decoder->Release();
    if (factory) factory->Release();
    return SUCCEEDED(result);
}

class CapturePreviewHandler final
    : public ComHandlerBase<ICoreWebView2CapturePreviewCompletedHandler> {
public:
    CapturePreviewHandler(std::shared_ptr<State> state, IStream *stream)
        : state_(std::move(state)), stream_(stream) {
        stream_->AddRef();
    }

    ~CapturePreviewHandler() override {
        stream_->Release();
    }

    HRESULT STDMETHODCALLTYPE Invoke(HRESULT error_code) override {
        auto state = state_;
        if (!state || state->closed) return S_OK;
        if (SUCCEEDED(error_code)) {
            if (!decode_png(*state, stream_)) {
                state->set_error("Could not decode the WebView2 preview");
            }
        } else {
            state->set_error(hresult_text("CapturePreview", error_code));
        }
        state->capture_in_flight = false;
        state->notify();
        return S_OK;
    }

private:
    std::shared_ptr<State> state_;
    IStream *stream_;
};

HWND find_input_window(HWND parent) {
    if (!parent) return nullptr;
    HWND child = GetWindow(parent, GW_CHILD);
    if (!child) return parent;
    while (HWND nested = GetWindow(child, GW_CHILD)) child = nested;
    return child;
}

HWND input_window_of(KtnWebView2 *view) {
    const auto state = state_of(view);
    if (!state || state->closed) return nullptr;
    HWND host = state->active_host_hwnd();
    if (!host) return nullptr;
    return find_input_window(host);
}

WPARAM mouse_modifiers(unsigned int modifiers, unsigned int pressed_buttons) {
    WPARAM result = pressed_buttons;
    if (modifiers & 1u) result |= MK_CONTROL;
    if (modifiers & 2u) result |= MK_SHIFT;
    return result;
}

bool is_printable_key(long long key) {
    if (compose_key_to_ascii_lower(key) != 0) return true;
    switch (key) {
        case 27: // '-'
        case 24: // '='
        case 43: // ','
        case 47: // '.'
        case 44: // '/'
        case 41: // ';'
        case 39: // '\''
        case 42: // '\\'
        case 33: // '['
        case 30: // ']'
        case 50: // '`'
            return true;
        default:
            return false;
    }
}

UINT virtual_key(long long key) {
    if (const char ascii = compose_key_to_ascii_lower(key)) {
        if (ascii >= 'a' && ascii <= 'z') return static_cast<UINT>(ascii - 'a' + 'A');
        if (ascii == ' ') return VK_SPACE;
        return static_cast<UINT>(ascii);
    }
    switch (key) {
        case compose_key::kReturn: return VK_RETURN;
        case compose_key::kTab: return VK_TAB;
        case compose_key::kBackspace: return VK_BACK;
        case compose_key::kEscape: return VK_ESCAPE;
        case compose_key::kDelete: return VK_DELETE;
        case compose_key::kArrowLeft: return VK_LEFT;
        case compose_key::kArrowRight: return VK_RIGHT;
        case compose_key::kArrowDown: return VK_DOWN;
        case compose_key::kArrowUp: return VK_UP;
        case compose_key::kHome: return VK_HOME;
        case compose_key::kEnd: return VK_END;
        case compose_key::kPageUp: return VK_PRIOR;
        case compose_key::kPageDown: return VK_NEXT;
        case compose_key::kShiftLeft: return VK_LSHIFT;
        case compose_key::kShiftRight: return VK_RSHIFT;
        case compose_key::kControlLeft: return VK_LCONTROL;
        case compose_key::kControlRight: return VK_RCONTROL;
        case compose_key::kAltLeft: return VK_LMENU;
        case compose_key::kAltRight: return VK_RMENU;
        case compose_key::kMetaLeft: return VK_LWIN;
        case compose_key::kMetaRight: return VK_RWIN;
        case 27: return VK_OEM_MINUS;
        case 24: return VK_OEM_PLUS;
        case 43: return VK_OEM_COMMA;
        case 47: return VK_OEM_PERIOD;
        case 44: return VK_OEM_2;
        case 41: return VK_OEM_1;
        case 39: return VK_OEM_7;
        case 42: return VK_OEM_5;
        case 33: return VK_OEM_4;
        case 30: return VK_OEM_6;
        case 50: return VK_OEM_3;
        default: return 0;
    }
}

} // namespace

namespace ktn::webview2 {

void request_capture(const std::shared_ptr<State> &state) {
    if (!state || !state->webview || state->capture_in_flight || state->closed) return;
    const ULONGLONG now = GetTickCount64();
    if (now - state->last_capture < 32) return;
    state->last_capture = now;

    IStream *stream = nullptr;
    HRESULT result = CreateStreamOnHGlobal(nullptr, TRUE, &stream);
    if (FAILED(result) || !stream) {
        state->set_error(hresult_text("CreateStreamOnHGlobal", result));
        return;
    }
    state->capture_in_flight = true;
    auto *handler = new CapturePreviewHandler(state, stream);
    result = state->webview->CapturePreview(
        COREWEBVIEW2_CAPTURE_PREVIEW_IMAGE_FORMAT_PNG,
        stream,
        handler
    );
    handler->Release();
    stream->Release();
    if (FAILED(result)) {
        state->capture_in_flight = false;
        state->set_error(hresult_text("CapturePreview", result));
    }
}

} // namespace ktn::webview2

extern "C" {

int ktn_webview2_render_pixels(
    KtnWebView2 *view,
    void *pixels,
    int width,
    int height,
    int stride
) {
    const auto state = state_of(view);
    if (!state || state->closed || state->embedded || !pixels || width <= 0 || height <= 0 || stride < width * 4) {
        return 0;
    }
    state->width = width > 0 ? width : 1;
    state->height = height > 0 ? height : 1;
    state->apply_bounds();
    ktn::webview2::request_capture(state);
    if (!state->frame_ready || state->frame_width <= 0 || state->frame_height <= 0) return 0;

    blit_rgba32_pixels(
        state->frame.data(),
        state->frame_width,
        state->frame_height,
        static_cast<std::size_t>(state->frame_stride),
        static_cast<unsigned char *>(pixels),
        width,
        height,
        static_cast<std::size_t>(stride)
    );
    state->frame_ready = false;
    return 1;
}

void ktn_webview2_set_focused(KtnWebView2 *view, int focused) {
    const auto state = state_of(view);
    if (!state || state->closed) return;
    if (focused) {
        if (state->controller) {
            state->controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);
        }
        return;
    }
    if (state->embedded && state->parent_window && state->embedded_host && IsWindow(state->parent_window)) {
        HWND current_focus = GetFocus();
        if (current_focus && (current_focus == state->embedded_host || IsChild(state->embedded_host, current_focus))) {
            SetFocus(state->parent_window);
        }
    }
}

void ktn_webview2_pointer_motion(
    KtnWebView2 *view,
    int x,
    int y,
    unsigned int,
    unsigned int modifiers
) {
    const auto state = state_of(view);
    if (!state || state->closed || state->embedded) return;
    HWND input = input_window_of(view);
    if (!input) return;
    PostMessageW(input, WM_MOUSEMOVE, mouse_modifiers(modifiers, state->pressed_buttons), MAKELPARAM(x, y));
}

void ktn_webview2_pointer_button(
    KtnWebView2 *view,
    int x,
    int y,
    unsigned int,
    unsigned int button,
    int pressed,
    unsigned int modifiers
) {
    const auto state = state_of(view);
    if (!state || state->closed || state->embedded) return;
    HWND input = input_window_of(view);
    if (!input) return;
    const unsigned int button_flag = button == kMouseButtonRight
        ? MK_RBUTTON
        : (button == kMouseButtonMiddle ? MK_MBUTTON : MK_LBUTTON);
    if (pressed) {
        state->pressed_buttons |= button_flag;
    } else {
        state->pressed_buttons &= ~button_flag;
    }
    const UINT down = button == kMouseButtonRight
        ? WM_RBUTTONDOWN
        : (button == kMouseButtonMiddle ? WM_MBUTTONDOWN : WM_LBUTTONDOWN);
    const UINT up = button == kMouseButtonRight
        ? WM_RBUTTONUP
        : (button == kMouseButtonMiddle ? WM_MBUTTONUP : WM_LBUTTONUP);
    PostMessageW(
        input,
        pressed ? down : up,
        mouse_modifiers(modifiers, state->pressed_buttons),
        MAKELPARAM(x, y)
    );
}

void ktn_webview2_scroll(
    KtnWebView2 *view,
    int x,
    int y,
    unsigned int,
    double delta_x,
    double delta_y,
    unsigned int modifiers
) {
    const auto state = state_of(view);
    if (!state || state->closed || state->embedded) return;
    HWND input = input_window_of(view);
    if (!input) return;
    POINT point{x, y};
    ClientToScreen(input, &point);
    if (delta_y != 0.0) {
        const int wheel = static_cast<int>(std::lround(-delta_y * WHEEL_DELTA));
        PostMessageW(
            input,
            WM_MOUSEWHEEL,
            MAKEWPARAM(mouse_modifiers(modifiers, state->pressed_buttons), static_cast<WORD>(wheel)),
            MAKELPARAM(point.x, point.y)
        );
    }
    if (delta_x != 0.0) {
        const int wheel = static_cast<int>(std::lround(delta_x * WHEEL_DELTA));
        PostMessageW(
            input,
            WM_MOUSEHWHEEL,
            MAKEWPARAM(mouse_modifiers(modifiers, state->pressed_buttons), static_cast<WORD>(wheel)),
            MAKELPARAM(point.x, point.y)
        );
    }
}

void ktn_webview2_key(
    KtnWebView2 *view,
    long long compose_key,
    unsigned int code_point,
    int pressed,
    unsigned int modifiers
) {
    const auto state = state_of(view);
    if (!state || state->closed || state->embedded) return;
    HWND input = input_window_of(view);
    if (!input) return;

    // SDL emits a physical key event (code_point == 0) followed by SDL_TEXTINPUT (code_point != 0).
    // Posting WM_KEYDOWN for printable keys lets TranslateMessage synthesize a second WM_CHAR.
    // Treat Ctrl+Alt as AltGr text input rather than a command shortcut.
    const bool control_shortcut = (modifiers & 1u) != 0 && (modifiers & 4u) == 0;
    const bool alt_shortcut = (modifiers & 4u) != 0 && (modifiers & 1u) == 0;
    const bool meta_shortcut = (modifiers & 8u) != 0;
    const bool has_command_modifier = control_shortcut || alt_shortcut || meta_shortcut;
    if (code_point && !has_command_modifier) {
        if (pressed) {
            PostMessageW(input, WM_CHAR, static_cast<WPARAM>(code_point), 1);
        }
        return;
    }
    if (!code_point && is_printable_key(compose_key) && !has_command_modifier) {
        return;
    }

    const UINT key = virtual_key(compose_key);
    if (!key) return;
    PostMessageW(input, pressed ? WM_KEYDOWN : WM_KEYUP, key, 1);
}

} // extern "C"
