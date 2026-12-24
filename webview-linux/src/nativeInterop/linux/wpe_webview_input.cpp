#include "wpe_webview_internal.hpp"

#include <cstdio>

namespace {

using ktn::webview_bridge::compose_key_to_ascii_lower;
namespace compose_key = ktn::webview_bridge::compose_key;

bool is_printable_key(long long key) {
    return compose_key_to_ascii_lower(key) != 0;
}

unsigned int translate_keysym(long long key, unsigned int code_point) {
    if (code_point) {
        return code_point <= 0xff ? code_point : 0x01000000u | code_point;
    }
    if (const char ascii = compose_key_to_ascii_lower(key)) {
        return static_cast<unsigned int>(ascii);
    }
    switch (key) {
        case compose_key::kReturn: return 0xff0d;
        case compose_key::kTab: return 0xff09;
        case compose_key::kBackspace: return 0xff08;
        case compose_key::kEscape: return 0xff1b;
        case compose_key::kDelete: return 0xffff;
        case compose_key::kArrowLeft: return 0xff51;
        case compose_key::kArrowRight: return 0xff53;
        case compose_key::kArrowDown: return 0xff54;
        case compose_key::kArrowUp: return 0xff52;
        case compose_key::kHome: return 0xff50;
        case compose_key::kEnd: return 0xff57;
        case compose_key::kPageUp: return 0xff55;
        case compose_key::kPageDown: return 0xff56;
        case compose_key::kControlLeft:
        case compose_key::kControlRight: return 0xffe3;
        case compose_key::kShiftLeft:
        case compose_key::kShiftRight: return 0xffe1;
        case compose_key::kAltLeft:
        case compose_key::kAltRight: return 0xffe9;
        case compose_key::kMetaRight:
        case compose_key::kMetaLeft: return 0xffeb;
        default: return 0;
    }
}

void apply_clipboard_text(KtnWpeWebView *view, const char *text) {
    if (!view || !view->display || !text) return;
    WPEClipboard *clipboard = wpe_display_get_clipboard(view->display);
    if (!clipboard) return;
    WPEClipboardContent *content = wpe_clipboard_content_new();
    wpe_clipboard_content_set_text(content, text);
    wpe_clipboard_set_content(clipboard, content);
    wpe_clipboard_content_unref(content);
}

#ifndef KTN_WPE_PIXEL_ONLY
void sync_system_clipboard_to_wpe(KtnWpeWebView *view) {
    if (!view || !view->display) return;
    char *text = SDL_GetClipboardText();
    if (!text) return;
    apply_clipboard_text(view, text);
    SDL_free(text);
}
#endif

} // namespace

extern "C" {

void ktn_wpe_webview_set_focused(KtnWpeWebView *view, int focused) {
    if (!view || !view->wpe_view) return;
    if (focused) wpe_view_focus_in(view->wpe_view);
    else wpe_view_focus_out(view->wpe_view);
}

void ktn_wpe_webview_pointer_motion(
    KtnWpeWebView *view,
    int x,
    int y,
    unsigned int time,
    unsigned int modifiers
) {
    if (!view || !view->wpe_view) return;
    WPEEvent *event = wpe_event_pointer_move_new(
        WPE_EVENT_POINTER_MOVE,
        view->wpe_view,
        WPE_INPUT_SOURCE_MOUSE,
        time,
        static_cast<WPEModifiers>(modifiers),
        x / view->scale,
        y / view->scale,
        0,
        0
    );
    if (!event) return;
    wpe_view_event(view->wpe_view, event);
    wpe_event_unref(event);
}

void ktn_wpe_webview_pointer_button(
    KtnWpeWebView *view,
    int x,
    int y,
    unsigned int time,
    unsigned int button,
    int pressed,
    unsigned int modifiers
) {
    if (!view || !view->wpe_view) return;
    const unsigned int button_modifier = button >= 1 && button <= 5 ? 1u << (7 + button) : 0;
    WPEEvent *event = wpe_event_pointer_button_new(
        pressed ? WPE_EVENT_POINTER_DOWN : WPE_EVENT_POINTER_UP,
        view->wpe_view,
        WPE_INPUT_SOURCE_MOUSE,
        time,
        static_cast<WPEModifiers>(modifiers | button_modifier),
        button,
        x / view->scale,
        y / view->scale,
        pressed ? 1 : 0
    );
    if (!event) return;
    wpe_view_event(view->wpe_view, event);
    wpe_event_unref(event);
}

void ktn_wpe_webview_scroll(
    KtnWpeWebView *view,
    int x,
    int y,
    unsigned int time,
    double delta_x,
    double delta_y,
    unsigned int modifiers
) {
    if (!view || !view->wpe_view) return;
    WPEEvent *event = wpe_event_scroll_new(
        view->wpe_view,
        WPE_INPUT_SOURCE_TOUCHPAD,
        time,
        static_cast<WPEModifiers>(modifiers),
        -delta_x,
        -delta_y,
        TRUE,
        FALSE,
        x / view->scale,
        y / view->scale
    );
    if (!event) return;
    if (view->debug) {
        std::fprintf(
            stderr,
            "webview-kmp WPE: scroll %.1f, %.1f at %d, %d\n",
            -delta_x,
            -delta_y,
            x,
            y
        );
    }
    wpe_view_event(view->wpe_view, event);
    wpe_event_unref(event);
}

void ktn_wpe_webview_key(
    KtnWpeWebView *view,
    long long compose_key,
    unsigned int code_point,
    int pressed,
    unsigned int modifiers
) {
    if (!view || !view->wpe_view) return;

    // SDL emits a physical key event followed by SDL_TEXTINPUT for printable input. The latter
    // is already keyboard-layout and IME translated, so forwarding both inserts each character
    // twice. Keep physical printable events only for Ctrl/Meta shortcuts; committed text arrives
    // separately with a non-zero code point. Ctrl+Alt is treated as AltGr text input.
    const bool control_shortcut =
        (modifiers & WPE_MODIFIER_KEYBOARD_CONTROL) &&
        !(modifiers & WPE_MODIFIER_KEYBOARD_ALT);
    const bool meta_shortcut = modifiers & WPE_MODIFIER_KEYBOARD_META;

#ifndef KTN_WPE_PIXEL_ONLY
    // The offscreen backend uses a headless WPE display, so WebKit's clipboard is not connected
    // to the SDL window's desktop clipboard. Populate the WPE clipboard immediately before a
    // paste shortcut and then let WebKit process Ctrl+V normally.
    if (pressed && control_shortcut && compose_key == compose_key::kKeyV) {
        sync_system_clipboard_to_wpe(view);
    }
#endif

    if (
        !code_point &&
        is_printable_key(compose_key) &&
        !control_shortcut &&
        !meta_shortcut
    ) {
        return;
    }

    const unsigned int keysym = translate_keysym(compose_key, code_point);
    if (!keysym) return;
    WPEEvent *event = wpe_event_keyboard_new(
        pressed ? WPE_EVENT_KEYBOARD_KEY_DOWN : WPE_EVENT_KEYBOARD_KEY_UP,
        view->wpe_view,
        WPE_INPUT_SOURCE_KEYBOARD,
        0,
        static_cast<WPEModifiers>(modifiers),
        0,
        keysym
    );
    if (!event) return;
    wpe_view_event(view->wpe_view, event);
    wpe_event_unref(event);
}

void ktn_wpe_webview_set_clipboard_text(KtnWpeWebView *view, const char *text) {
    apply_clipboard_text(view, text);
}

} // extern "C"
