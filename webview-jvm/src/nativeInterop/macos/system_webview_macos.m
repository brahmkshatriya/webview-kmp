#import "system_webview_macos.h"

#import <AppKit/AppKit.h>
#import <CoreGraphics/CoreGraphics.h>
#import <Foundation/Foundation.h>
#import <WebKit/WebKit.h>

#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

@class KtnMacosWebViewDelegate;

struct KtnMacosWebView {
    pthread_mutex_t lock;
    WKWebView *webView;
    NSWindow *hostWindow;
    WKWebsiteDataStore *dataStore;
    KtnMacosWebViewDelegate *delegate;

    KtnMacosStateCallback stateCallback;
    void *stateUserData;
    KtnMacosNavigationCallback navigationCallback;
    void *navigationUserData;
    KtnMacosMessageCallback messageCallback;
    void *messageUserData;

    char *url;
    char *title;
    char *error;
    int isLoading;
    float progress;
    int canGoBack;
    int canGoForward;
    int closed;

    uint8_t *framePixels;
    int frameWidth;
    int frameHeight;
    int frameStride;
    int frameReady;
    int captureInFlight;
    int logicalWidth;
    int logicalHeight;
    float scale;
};

static char *ktn_strdup_nsstring(NSString *value) {
    if (!value) return NULL;
    const char *utf8 = value.UTF8String;
    return utf8 ? strdup(utf8) : NULL;
}

static void ktn_set_cstr(char **slot, NSString *value) {
    free(*slot);
    *slot = ktn_strdup_nsstring(value);
}

static void ktn_run_main(dispatch_block_t block) {
    if ([NSThread isMainThread]) {
        block();
    } else {
        dispatch_async(dispatch_get_main_queue(), block);
    }
}

static NSUUID *ktn_profile_uuid(NSString *name) {
    NSData *bytes = [name dataUsingEncoding:NSUTF8StringEncoding];
    const uint8_t *raw = (const uint8_t *)bytes.bytes;
    NSUInteger length = bytes.length;
    uint64_t high = 0xcbf29ce484222325ULL;
    uint64_t low = 0x84222325cbf29ce4ULL;
    for (NSUInteger i = 0; i < length; ++i) {
        uint64_t value = raw[i];
        high = (high ^ value) * 0x100000001b3ULL;
        low = (low ^ (value + i)) * 0x100000001b3ULL;
    }
    high = (high & 0xffffffffffff0fffULL) | 0x0000000000008000ULL;
    low = (low & 0x3fffffffffffffffULL) | 0x8000000000000000ULL;
    NSString *hex = [NSString stringWithFormat:@"%016llx%016llx", high, low];
    NSString *uuid = [NSString stringWithFormat:@"%@-%@-%@-%@-%@",
                      [hex substringWithRange:NSMakeRange(0, 8)],
                      [hex substringWithRange:NSMakeRange(8, 4)],
                      [hex substringWithRange:NSMakeRange(12, 4)],
                      [hex substringWithRange:NSMakeRange(16, 4)],
                      [hex substringWithRange:NSMakeRange(20, 12)]];
    return [[NSUUID alloc] initWithUUIDString:uuid];
}

static NSString *ktn_json_from_object(id object) {
    if (!object || object == [NSNull null]) return @"null";
    if ([object isKindOfClass:[NSString class]] || [object isKindOfClass:[NSNumber class]]) {
        NSData *wrapped = [NSJSONSerialization dataWithJSONObject:@[object] options:0 error:nil];
        if (wrapped.length >= 2) {
            NSString *arrayText = [[NSString alloc] initWithData:wrapped encoding:NSUTF8StringEncoding];
            if (arrayText.length >= 2) {
                return [arrayText substringWithRange:NSMakeRange(1, arrayText.length - 2)];
            }
        }
    }
    if ([NSJSONSerialization isValidJSONObject:object]) {
        NSData *data = [NSJSONSerialization dataWithJSONObject:object options:0 error:nil];
        if (data) return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
    }
    NSString *fallback = [object description];
    return ktn_json_from_object(fallback ?: @"");
}

static NSString *ktn_bridge_script(void) {
    return @"(() => {"
           "const nativeBridge = window.webkit?.messageHandlers?.webviewKmp;"
           "if (!nativeBridge) return;"
           "window.webviewKmp = window.webviewKmp || {};"
           "window.webviewKmp.postMessage = data => nativeBridge.postMessage(String(data));"
           "})();";
}

static void ktn_refresh_state_locked(KtnMacosWebView *view, NSString *errorOverride, int keepError) {
    WKWebView *webView = view->webView;
    if (!webView) return;
    NSString *url = webView.URL.absoluteString;
    NSString *title = webView.title;
    int loading = webView.loading ? 1 : 0;
    float progress = (float)webView.estimatedProgress;
    if (progress < 0.0f) progress = 0.0f;
    if (progress > 1.0f) progress = 1.0f;
    int back = webView.canGoBack ? 1 : 0;
    int forward = webView.canGoForward ? 1 : 0;

    KtnMacosStateCallback callback = NULL;
    void *userData = NULL;
    pthread_mutex_lock(&view->lock);
    if (!view->closed) {
        if (url.length > 0) ktn_set_cstr(&view->url, url);
        ktn_set_cstr(&view->title, title);
        view->isLoading = loading;
        view->progress = progress;
        view->canGoBack = back;
        view->canGoForward = forward;
        if (!keepError) ktn_set_cstr(&view->error, errorOverride);
        callback = view->stateCallback;
        userData = view->stateUserData;
    }
    pthread_mutex_unlock(&view->lock);
    if (callback) callback(userData);
}

static NSEventModifierFlags ktn_modifier_flags(unsigned int modifiers) {
    NSEventModifierFlags flags = 0;
    if (modifiers & 1u) flags |= NSEventModifierFlagControl;
    if (modifiers & 2u) flags |= NSEventModifierFlagShift;
    if (modifiers & 4u) flags |= NSEventModifierFlagOption;
    if (modifiers & 8u) flags |= NSEventModifierFlagCommand;
    return flags;
}

static BOOL ktn_cookie_matches_url(NSHTTPCookie *cookie, NSURL *url) {
    NSString *host = url.host.lowercaseString;
    if (!host.length) return NO;
    NSString *domain = cookie.domain.lowercaseString;
    while ([domain hasPrefix:@"."]) domain = [domain substringFromIndex:1];
    if (![host isEqualToString:domain] && ![host hasSuffix:[@"." stringByAppendingString:domain]]) {
        return NO;
    }
    if (cookie.isSecure && ![url.scheme.lowercaseString isEqualToString:@"https"]) return NO;
    NSString *reqPath = url.path.length > 0 ? url.path : @"/";
    NSString *cookiePath = cookie.path.length > 0 ? cookie.path : @"/";
    return [reqPath hasPrefix:cookiePath];
}

@interface KtnMacosWebViewDelegate : NSObject <WKNavigationDelegate, WKScriptMessageHandler>
@property(nonatomic, assign) KtnMacosWebView *owner;
@end

@implementation KtnMacosWebViewDelegate

- (void)userContentController:(WKUserContentController *)userContentController
      didReceiveScriptMessage:(WKScriptMessage *)message {
    (void)userContentController;
    KtnMacosWebView *view = self.owner;
    if (!view) return;
    KtnMacosMessageCallback callback = NULL;
    void *userData = NULL;
    pthread_mutex_lock(&view->lock);
    if (!view->closed) {
        callback = view->messageCallback;
        userData = view->messageUserData;
    }
    pthread_mutex_unlock(&view->lock);
    if (callback) {
        NSString *text = [NSString stringWithFormat:@"%@", message.body ?: @""];
        callback(userData, text.UTF8String ?: "");
    }
}

- (void)webView:(WKWebView *)webView
    decidePolicyForNavigationAction:(WKNavigationAction *)navigationAction
                    decisionHandler:(void (^)(WKNavigationActionPolicy))decisionHandler {
    (void)webView;
    KtnMacosWebView *view = self.owner;
    if (!view) {
        decisionHandler(WKNavigationActionPolicyAllow);
        return;
    }
    KtnMacosNavigationCallback callback = NULL;
    void *userData = NULL;
    pthread_mutex_lock(&view->lock);
    if (!view->closed) {
        callback = view->navigationCallback;
        userData = view->navigationUserData;
    }
    pthread_mutex_unlock(&view->lock);
    if (!callback) {
        decisionHandler(WKNavigationActionPolicyAllow);
        return;
    }
    NSString *url = navigationAction.request.URL.absoluteString ?: @"";
    NSString *method = navigationAction.request.HTTPMethod ?: @"GET";
    int isMain = (!navigationAction.targetFrame || navigationAction.targetFrame.isMainFrame) ? 1 : 0;
    NSDictionary *headers = navigationAction.request.allHTTPHeaderFields ?: @{};
    NSString *headersJson = ktn_json_from_object(headers);
    int decision = callback(
        userData,
        url.UTF8String ?: "",
        method.UTF8String ?: "GET",
        isMain,
        headersJson.UTF8String ?: "{}"
    );
    if (decision == 1) {
        decisionHandler(WKNavigationActionPolicyCancel);
    } else if (decision == 2) {
        NSURL *target = [NSURL URLWithString:url];
        if (target) [[NSWorkspace sharedWorkspace] openURL:target];
        decisionHandler(WKNavigationActionPolicyCancel);
    } else {
        decisionHandler(WKNavigationActionPolicyAllow);
    }
}

- (void)webView:(WKWebView *)webView didStartProvisionalNavigation:(WKNavigation *)navigation {
    (void)webView;
    (void)navigation;
    if (self.owner) ktn_refresh_state_locked(self.owner, nil, 0);
}

- (void)webView:(WKWebView *)webView didReceiveServerRedirectForProvisionalNavigation:(WKNavigation *)navigation {
    (void)webView;
    (void)navigation;
    if (self.owner) ktn_refresh_state_locked(self.owner, nil, 0);
}

- (void)webView:(WKWebView *)webView didCommitNavigation:(WKNavigation *)navigation {
    (void)webView;
    (void)navigation;
    if (self.owner) ktn_refresh_state_locked(self.owner, nil, 0);
}

- (void)webView:(WKWebView *)webView didFinishNavigation:(WKNavigation *)navigation {
    (void)webView;
    (void)navigation;
    if (self.owner) ktn_refresh_state_locked(self.owner, nil, 0);
}

- (void)webView:(WKWebView *)webView didFailNavigation:(WKNavigation *)navigation withError:(NSError *)error {
    (void)webView;
    (void)navigation;
    if (self.owner) ktn_refresh_state_locked(self.owner, error.localizedDescription, 0);
}

- (void)webView:(WKWebView *)webView didFailProvisionalNavigation:(WKNavigation *)navigation withError:(NSError *)error {
    (void)webView;
    (void)navigation;
    if (self.owner) ktn_refresh_state_locked(self.owner, error.localizedDescription, 0);
}

@end

static void ktn_request_snapshot_on_main(KtnMacosWebView *view, int width, int height, float scale) {
    pthread_mutex_lock(&view->lock);
    if (view->closed || !view->webView || view->captureInFlight) {
        pthread_mutex_unlock(&view->lock);
        return;
    }
    view->captureInFlight = 1;
    WKWebView *webView = view->webView;
    NSWindow *window = view->hostWindow;
    pthread_mutex_unlock(&view->lock);

    float safeScale = scale > 0.05f ? scale : 1.0f;
    int logicalW = (int)lroundf((float)width / safeScale);
    int logicalH = (int)lroundf((float)height / safeScale);
    if (logicalW < 1) logicalW = 1;
    if (logicalH < 1) logicalH = 1;

    if (view->logicalWidth != logicalW || view->logicalHeight != logicalH || fabsf(view->scale - safeScale) > 0.001f) {
        view->logicalWidth = logicalW;
        view->logicalHeight = logicalH;
        view->scale = safeScale;
        [window setContentSize:NSMakeSize(logicalW, logicalH)];
        [webView setFrame:NSMakeRect(0, 0, logicalW, logicalH)];
    }

    WKSnapshotConfiguration *config = [[WKSnapshotConfiguration alloc] init];
    config.rect = NSMakeRect(0, 0, logicalW, logicalH);
    config.snapshotWidth = @(width);
    [webView takeSnapshotWithConfiguration:config completionHandler:^(NSImage *snapshotImage, NSError *error) {
        (void)error;
        if (snapshotImage) {
            NSRect rect = NSMakeRect(0, 0, width, height);
            CGImageRef cgImage = [snapshotImage CGImageForProposedRect:&rect context:nil hints:nil];
            if (cgImage) {
                int stride = width * 4;
                size_t byteSize = (size_t)stride * (size_t)height;
                uint8_t *buffer = (uint8_t *)malloc(byteSize);
                if (buffer) {
                    CGColorSpaceRef colorSpace = CGColorSpaceCreateDeviceRGB();
                    CGBitmapInfo bitmapInfo = kCGBitmapByteOrder32Little | kCGImageAlphaPremultipliedFirst;
                    CGContextRef ctx = CGBitmapContextCreate(
                        buffer, (size_t)width, (size_t)height, 8, (size_t)stride, colorSpace, bitmapInfo
                    );
                    if (ctx) {
                        CGContextDrawImage(ctx, CGRectMake(0, 0, width, height), cgImage);
                        CGContextRelease(ctx);
                        pthread_mutex_lock(&view->lock);
                        if (!view->closed) {
                            free(view->framePixels);
                            view->framePixels = buffer;
                            view->frameWidth = width;
                            view->frameHeight = height;
                            view->frameStride = stride;
                            view->frameReady = 1;
                            buffer = NULL;
                        }
                        pthread_mutex_unlock(&view->lock);
                    }
                    CGColorSpaceRelease(colorSpace);
                    free(buffer);
                }
            }
        }
        pthread_mutex_lock(&view->lock);
        view->captureInFlight = 0;
        pthread_mutex_unlock(&view->lock);
    }];
}

int ktn_macos_webview_supports_persistent_profiles(void) {
    NSOperatingSystemVersion version = [NSProcessInfo processInfo].operatingSystemVersion;
    return version.majorVersion >= 14 ? 1 : 0;
}

KtnMacosWebView *ktn_macos_webview_create(
    int javascript_enabled,
    const char *user_agent,
    int media_playback_requires_user_gesture,
    int profile_mode,
    const char *profile_name,
    KtnMacosStateCallback state_callback,
    void *user_data
) {
    KtnMacosWebView *view = (KtnMacosWebView *)calloc(1, sizeof(KtnMacosWebView));
    if (!view) return NULL;
    pthread_mutex_init(&view->lock, NULL);
    view->stateCallback = state_callback;
    view->stateUserData = user_data;
    view->scale = 1.0f;

    NSString *uaCopy = user_agent && user_agent[0] ? [NSString stringWithUTF8String:user_agent] : nil;
    NSString *profileCopy = profile_name && profile_name[0] ? [NSString stringWithUTF8String:profile_name] : nil;

    ktn_run_main(^{
        pthread_mutex_lock(&view->lock);
        int isClosed = view->closed;
        pthread_mutex_unlock(&view->lock);
        if (isClosed) return;

        WKWebsiteDataStore *store = nil;
        if (profile_mode == 1) {
            store = [WKWebsiteDataStore nonPersistentDataStore];
        } else if (profile_mode == 2 && profileCopy.length > 0) {
            if (@available(macOS 14.0, *)) {
                store = [WKWebsiteDataStore dataStoreForIdentifier:ktn_profile_uuid(profileCopy)];
            } else {
                store = [WKWebsiteDataStore defaultDataStore];
            }
        } else {
            store = [WKWebsiteDataStore defaultDataStore];
        }

        WKWebViewConfiguration *config = [[WKWebViewConfiguration alloc] init];
        config.websiteDataStore = store;
        config.defaultWebpagePreferences.allowsContentJavaScript = javascript_enabled != 0;
        config.mediaTypesRequiringUserActionForPlayback =
            media_playback_requires_user_gesture ? WKAudiovisualMediaTypeAll : WKAudiovisualMediaTypeNone;

        KtnMacosWebViewDelegate *delegate = [[KtnMacosWebViewDelegate alloc] init];
        delegate.owner = view;
        [config.userContentController addScriptMessageHandler:delegate name:@"webviewKmp"];
        WKUserScript *bridge = [[WKUserScript alloc] initWithSource:ktn_bridge_script()
                                                      injectionTime:WKUserScriptInjectionTimeAtDocumentStart
                                                   forMainFrameOnly:NO];
        [config.userContentController addUserScript:bridge];

        NSRect initialFrame = NSMakeRect(0, 0, 800, 600);
        NSWindow *window = [[NSWindow alloc] initWithContentRect:NSMakeRect(-32000, -32000, 800, 600)
                                                       styleMask:NSWindowStyleMaskBorderless
                                                         backing:NSBackingStoreBuffered
                                                           defer:NO];
        window.releasedWhenClosed = NO;
        WKWebView *webView = [[WKWebView alloc] initWithFrame:initialFrame configuration:config];
        webView.navigationDelegate = delegate;
        if (uaCopy.length > 0) webView.customUserAgent = uaCopy;
        window.contentView = webView;

        pthread_mutex_lock(&view->lock);
        if (!view->closed) {
            view->dataStore = store;
            view->delegate = delegate;
            view->hostWindow = window;
            view->webView = webView;
            view->logicalWidth = 800;
            view->logicalHeight = 600;
        }
        pthread_mutex_unlock(&view->lock);
        ktn_refresh_state_locked(view, nil, 1);
    });
    return view;
}

void ktn_macos_webview_destroy(KtnMacosWebView *view) {
    if (!view) return;
    pthread_mutex_lock(&view->lock);
    if (view->closed) {
        pthread_mutex_unlock(&view->lock);
        return;
    }
    view->closed = 1;
    view->stateCallback = NULL;
    view->navigationCallback = NULL;
    view->messageCallback = NULL;
    pthread_mutex_unlock(&view->lock);

    ktn_run_main(^{
        if (view->delegate) view->delegate.owner = NULL;
        if (view->webView) {
            [view->webView.configuration.userContentController removeScriptMessageHandlerForName:@"webviewKmp"];
            view->webView.navigationDelegate = nil;
            [view->webView stopLoading];
            view->webView = nil;
        }
        if (view->hostWindow) {
            [view->hostWindow close];
            view->hostWindow = nil;
        }
        view->delegate = nil;
        view->dataStore = nil;

        pthread_mutex_lock(&view->lock);
        free(view->url);
        free(view->title);
        free(view->error);
        free(view->framePixels);
        pthread_mutex_unlock(&view->lock);
        pthread_mutex_destroy(&view->lock);
        free(view);
    });
}

const char *ktn_macos_webview_url(KtnMacosWebView *view) {
    if (!view) return NULL;
    pthread_mutex_lock(&view->lock);
    const char *res = view->url;
    pthread_mutex_unlock(&view->lock);
    return res;
}

const char *ktn_macos_webview_title(KtnMacosWebView *view) {
    if (!view) return NULL;
    pthread_mutex_lock(&view->lock);
    const char *res = view->title;
    pthread_mutex_unlock(&view->lock);
    return res;
}

const char *ktn_macos_webview_error(KtnMacosWebView *view) {
    if (!view) return NULL;
    pthread_mutex_lock(&view->lock);
    const char *res = view->error;
    pthread_mutex_unlock(&view->lock);
    return res;
}

int ktn_macos_webview_is_loading(KtnMacosWebView *view) {
    if (!view) return 0;
    pthread_mutex_lock(&view->lock);
    int res = view->isLoading;
    pthread_mutex_unlock(&view->lock);
    return res;
}

float ktn_macos_webview_progress(KtnMacosWebView *view) {
    if (!view) return 0.0f;
    pthread_mutex_lock(&view->lock);
    float res = view->progress;
    pthread_mutex_unlock(&view->lock);
    return res;
}

int ktn_macos_webview_can_go_back(KtnMacosWebView *view) {
    if (!view) return 0;
    pthread_mutex_lock(&view->lock);
    int res = view->canGoBack;
    pthread_mutex_unlock(&view->lock);
    return res;
}

int ktn_macos_webview_can_go_forward(KtnMacosWebView *view) {
    if (!view) return 0;
    pthread_mutex_lock(&view->lock);
    int res = view->canGoForward;
    pthread_mutex_unlock(&view->lock);
    return res;
}

int ktn_macos_webview_render_pixels(
    KtnMacosWebView *view,
    void *pixels,
    int width,
    int height,
    int stride,
    float device_scale
) {
    if (!view || !pixels || width <= 0 || height <= 0 || stride < width * 4) return 0;
    ktn_run_main(^{
        ktn_request_snapshot_on_main(view, width, height, device_scale);
    });

    pthread_mutex_lock(&view->lock);
    if (view->closed || !view->frameReady || !view->framePixels || view->frameWidth <= 0 || view->frameHeight <= 0) {
        pthread_mutex_unlock(&view->lock);
        return 0;
    }
    uint8_t *dst = (uint8_t *)pixels;
    int fw = view->frameWidth;
    int fh = view->frameHeight;
    int fs = view->frameStride;
    if (fw == width && fh == height) {
        for (int row = 0; row < height; ++row) {
            memcpy(dst + (size_t)row * (size_t)stride, view->framePixels + (size_t)row * (size_t)fs, (size_t)width * 4);
        }
    } else {
        for (int row = 0; row < height; ++row) {
            int sy = row * fh / height;
            if (sy >= fh) sy = fh - 1;
            const uint8_t *srcRow = view->framePixels + (size_t)sy * (size_t)fs;
            uint8_t *dstRow = dst + (size_t)row * (size_t)stride;
            for (int col = 0; col < width; ++col) {
                int sx = col * fw / width;
                if (sx >= fw) sx = fw - 1;
                memcpy(dstRow + (size_t)col * 4, srcRow + (size_t)sx * 4, 4);
            }
        }
    }
    view->frameReady = 0;
    pthread_mutex_unlock(&view->lock);
    return 1;
}

void ktn_macos_webview_load_url(KtnMacosWebView *view, const char *url) {
    if (!view || !url || !url[0]) return;
    NSString *urlStr = [NSString stringWithUTF8String:url];
    ktn_run_main(^{
        if (view->closed || !view->webView) return;
        NSURL *nsUrl = [NSURL URLWithString:urlStr];
        if (!nsUrl) return;
        [view->webView loadRequest:[NSURLRequest requestWithURL:nsUrl]];
    });
}

void ktn_macos_webview_load_url_with_headers(
    KtnMacosWebView *view,
    const char *url,
    const char *const *header_names,
    const char *const *header_values,
    int header_count
) {
    if (!view || !url || !url[0]) return;
    NSString *urlStr = [NSString stringWithUTF8String:url];
    NSMutableDictionary<NSString *, NSString *> *headers = [NSMutableDictionary dictionary];
    for (int i = 0; i < header_count; ++i) {
        if (header_names && header_names[i] && header_values && header_values[i]) {
            NSString *k = [NSString stringWithUTF8String:header_names[i]];
            NSString *v = [NSString stringWithUTF8String:header_values[i]];
            if (k && v) headers[k] = v;
        }
    }
    ktn_run_main(^{
        if (view->closed || !view->webView) return;
        NSURL *nsUrl = [NSURL URLWithString:urlStr];
        if (!nsUrl) return;
        NSMutableURLRequest *req = [NSMutableURLRequest requestWithURL:nsUrl];
        for (NSString *k in headers) {
            [req setValue:headers[k] forHTTPHeaderField:k];
        }
        [view->webView loadRequest:req];
    });
}

void ktn_macos_webview_load_html(KtnMacosWebView *view, const char *html, const char *base_url) {
    if (!view || !html) return;
    NSString *htmlStr = [NSString stringWithUTF8String:html];
    NSString *baseStr = base_url && base_url[0] ? [NSString stringWithUTF8String:base_url] : nil;
    ktn_run_main(^{
        if (view->closed || !view->webView) return;
        NSURL *base = baseStr ? [NSURL URLWithString:baseStr] : nil;
        [view->webView loadHTMLString:htmlStr baseURL:base];
    });
}

void ktn_macos_webview_reload(KtnMacosWebView *view) {
    if (!view) return;
    ktn_run_main(^{
        if (!view->closed && view->webView) [view->webView reload];
    });
}

void ktn_macos_webview_stop(KtnMacosWebView *view) {
    if (!view) return;
    ktn_run_main(^{
        if (!view->closed && view->webView) {
            [view->webView stopLoading];
            ktn_refresh_state_locked(view, nil, 1);
        }
    });
}

void ktn_macos_webview_go_back(KtnMacosWebView *view) {
    if (!view) return;
    ktn_run_main(^{
        if (!view->closed && view->webView && view->webView.canGoBack) [view->webView goBack];
    });
}

void ktn_macos_webview_go_forward(KtnMacosWebView *view) {
    if (!view) return;
    ktn_run_main(^{
        if (!view->closed && view->webView && view->webView.canGoForward) [view->webView goForward];
    });
}

void ktn_macos_webview_evaluate_javascript(
    KtnMacosWebView *view,
    const char *script,
    KtnMacosJavaScriptCallback callback,
    void *user_data
) {
    if (!callback) return;
    if (!view || !script) {
        callback(user_data, 0, "WKWebView is not ready");
        return;
    }
    NSString *scriptStr = [NSString stringWithUTF8String:script];
    ktn_run_main(^{
        if (view->closed || !view->webView) {
            callback(user_data, 0, "WKWebView is closed");
            return;
        }
        [view->webView evaluateJavaScript:scriptStr completionHandler:^(id result, NSError *error) {
            if (error) {
                callback(user_data, 0, error.localizedDescription.UTF8String ?: "JavaScript evaluation failed");
            } else if (!result) {
                callback(user_data, 1, NULL);
            } else {
                NSString *json = ktn_json_from_object(result);
                callback(user_data, 1, json.UTF8String);
            }
        }];
    });
}

void ktn_macos_webview_add_user_script(
    KtnMacosWebView *view,
    const char *source,
    int injection_time,
    int main_frame_only
) {
    if (!view || !source || !source[0]) return;
    NSString *srcStr = [NSString stringWithUTF8String:source];
    ktn_run_main(^{
        if (view->closed || !view->webView) return;
        WKUserScript *script = [[WKUserScript alloc]
            initWithSource:srcStr
             injectionTime:(injection_time == 0
                                ? WKUserScriptInjectionTimeAtDocumentStart
                                : WKUserScriptInjectionTimeAtDocumentEnd)
          forMainFrameOnly:(main_frame_only != 0)];
        [view->webView.configuration.userContentController addUserScript:script];
    });
}

void ktn_macos_webview_set_navigation_callback(
    KtnMacosWebView *view,
    KtnMacosNavigationCallback callback,
    void *user_data
) {
    if (!view) return;
    pthread_mutex_lock(&view->lock);
    view->navigationCallback = callback;
    view->navigationUserData = user_data;
    pthread_mutex_unlock(&view->lock);
}

void ktn_macos_webview_set_message_callback(
    KtnMacosWebView *view,
    KtnMacosMessageCallback callback,
    void *user_data
) {
    if (!view) return;
    pthread_mutex_lock(&view->lock);
    view->messageCallback = callback;
    view->messageUserData = user_data;
    pthread_mutex_unlock(&view->lock);
}

void ktn_macos_webview_post_message(KtnMacosWebView *view, const char *data) {
    if (!view || !data) return;
    NSString *quoted = ktn_json_from_object([NSString stringWithUTF8String:data] ?: @"");
    NSString *script = [NSString stringWithFormat:
        @"(() => {"
        "const event = new MessageEvent('message', { data: %@ });"
        "if (window.webviewKmp && typeof window.webviewKmp.onmessage === 'function') window.webviewKmp.onmessage(event);"
        "window.dispatchEvent(new MessageEvent('webview-kmp-message', { data: %@ }));"
        "})();", quoted, quoted];
    ktn_run_main(^{
        if (!view->closed && view->webView) [view->webView evaluateJavaScript:script completionHandler:nil];
    });
}

void ktn_macos_webview_get_cookies(
    KtnMacosWebView *view,
    const char *url,
    KtnMacosCookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    if (!view || !url) {
        callback(user_data, 0, "Invalid cookie URL");
        return;
    }
    NSString *urlStr = [NSString stringWithUTF8String:url];
    ktn_run_main(^{
        if (view->closed || !view->dataStore) {
            callback(user_data, 0, "WKWebView cookie store is unavailable");
            return;
        }
        NSURL *target = [NSURL URLWithString:urlStr];
        if (!target) {
            callback(user_data, 0, "Invalid URL");
            return;
        }
        [view->dataStore.httpCookieStore getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
            NSMutableArray *items = [NSMutableArray array];
            for (NSHTTPCookie *cookie in cookies) {
                if (!ktn_cookie_matches_url(cookie, target)) continue;
                long long expires = cookie.expiresDate
                    ? (long long)(cookie.expiresDate.timeIntervalSince1970 * 1000.0)
                    : -1LL;
                [items addObject:@{
                    @"name": cookie.name ?: @"",
                    @"value": cookie.value ?: @"",
                    @"domain": cookie.domain ?: @"",
                    @"path": cookie.path ?: @"/",
                    @"expiresAtMillis": @(expires),
                    @"secure": @(cookie.isSecure),
                    @"httpOnly": @(cookie.isHTTPOnly),
                }];
            }
            NSString *json = ktn_json_from_object(items);
            callback(user_data, 1, json.UTF8String ?: "[]");
        }];
    });
}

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
) {
    if (!callback) return;
    if (!view || !name || !value || !domain) {
        callback(user_data, 0, "Invalid macOS cookie");
        return;
    }
    NSMutableDictionary *props = [NSMutableDictionary dictionaryWithDictionary:@{
        NSHTTPCookieName: [NSString stringWithUTF8String:name],
        NSHTTPCookieValue: [NSString stringWithUTF8String:value],
        NSHTTPCookieDomain: [NSString stringWithUTF8String:domain],
        NSHTTPCookiePath: (path && path[0]) ? [NSString stringWithUTF8String:path] : @"/",
    }];
    if (expires_at_millis >= 0) {
        props[NSHTTPCookieExpires] = [NSDate dateWithTimeIntervalSince1970:(double)expires_at_millis / 1000.0];
    }
    if (secure == 1) props[NSHTTPCookieSecure] = @"TRUE";
    if (http_only == 1) props[@"HttpOnly"] = @"TRUE";
    if (same_site == 0) props[@"SameSite"] = @"None";
    else if (same_site == 1) props[@"SameSite"] = @"Lax";
    else if (same_site == 2) props[@"SameSite"] = @"Strict";

    NSHTTPCookie *cookie = [NSHTTPCookie cookieWithProperties:props];
    if (!cookie) {
        callback(user_data, 0, "Apple WebKit rejected cookie");
        return;
    }
    ktn_run_main(^{
        if (view->closed || !view->dataStore) {
            callback(user_data, 0, "WKWebView cookie store is unavailable");
            return;
        }
        [view->dataStore.httpCookieStore setCookie:cookie completionHandler:^{
            callback(user_data, 1, NULL);
        }];
    });
}

void ktn_macos_webview_delete_cookie(
    KtnMacosWebView *view,
    const char *url,
    const char *name,
    const char *domain,
    const char *path,
    KtnMacosCookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    if (!view || !url || !name) {
        callback(user_data, 0, "Invalid cookie deletion");
        return;
    }
    NSString *urlStr = [NSString stringWithUTF8String:url];
    NSString *nameStr = [NSString stringWithUTF8String:name];
    NSString *domainStr = domain && domain[0] ? [NSString stringWithUTF8String:domain] : nil;
    NSString *pathStr = path && path[0] ? [NSString stringWithUTF8String:path] : nil;
    ktn_run_main(^{
        if (view->closed || !view->dataStore) {
            callback(user_data, 0, "WKWebView cookie store is unavailable");
            return;
        }
        NSURL *target = [NSURL URLWithString:urlStr];
        if (!target) {
            callback(user_data, 0, "Invalid URL");
            return;
        }
        WKHTTPCookieStore *store = view->dataStore.httpCookieStore;
        [store getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
            NSHTTPCookie *found = nil;
            for (NSHTTPCookie *c in cookies) {
                if (![c.name isEqualToString:nameStr]) continue;
                if (!ktn_cookie_matches_url(c, target)) continue;
                if (domainStr && ![c.domain isEqualToString:domainStr]) continue;
                if (pathStr && ![c.path isEqualToString:pathStr]) continue;
                found = c;
                break;
            }
            if (!found) {
                callback(user_data, 1, NULL);
                return;
            }
            [store deleteCookie:found completionHandler:^{
                callback(user_data, 1, NULL);
            }];
        }];
    });
}

void ktn_macos_webview_clear_cookies(
    KtnMacosWebView *view,
    KtnMacosCookieCallback callback,
    void *user_data
) {
    if (!callback) return;
    if (!view) {
        callback(user_data, 0, "WKWebView is unavailable");
        return;
    }
    ktn_run_main(^{
        if (view->closed || !view->dataStore) {
            callback(user_data, 0, "WKWebView cookie store is unavailable");
            return;
        }
        WKHTTPCookieStore *store = view->dataStore.httpCookieStore;
        [store getAllCookies:^(NSArray<NSHTTPCookie *> *cookies) {
            if (cookies.count == 0) {
                callback(user_data, 1, NULL);
                return;
            }
            dispatch_group_t group = dispatch_group_create();
            for (NSHTTPCookie *cookie in cookies) {
                dispatch_group_enter(group);
                [store deleteCookie:cookie completionHandler:^{
                    dispatch_group_leave(group);
                }];
            }
            dispatch_group_notify(group, dispatch_get_main_queue(), ^{
                callback(user_data, 1, NULL);
            });
        }];
    });
}

void ktn_macos_webview_set_focused(KtnMacosWebView *view, int focused) {
    if (!view) return;
    ktn_run_main(^{
        if (view->closed || !view->hostWindow || !view->webView) return;
        [view->hostWindow makeFirstResponder:(focused ? view->webView : nil)];
    });
}

void ktn_macos_webview_pointer_motion(
    KtnMacosWebView *view,
    int x,
    int y,
    unsigned int time,
    unsigned int modifiers
) {
    (void)time;
    if (!view) return;
    ktn_run_main(^{
        if (view->closed || !view->hostWindow || !view->webView) return;
        CGFloat lx = (CGFloat)x / view->scale;
        CGFloat ly = (CGFloat)view->logicalHeight - ((CGFloat)y / view->scale);
        NSEvent *event = [NSEvent mouseEventWithType:NSEventTypeMouseMoved
                                            location:NSMakePoint(lx, ly)
                                       modifierFlags:ktn_modifier_flags(modifiers)
                                           timestamp:NSProcessInfo.processInfo.systemUptime
                                        windowNumber:view->hostWindow.windowNumber
                                             context:nil
                                         eventNumber:0
                                          clickCount:0
                                            pressure:0.0f];
        if (event) [view->webView mouseMoved:event];
    });
}

void ktn_macos_webview_pointer_button(
    KtnMacosWebView *view,
    int x,
    int y,
    unsigned int time,
    unsigned int button,
    int pressed,
    unsigned int modifiers
) {
    (void)time;
    if (!view) return;
    ktn_run_main(^{
        if (view->closed || !view->hostWindow || !view->webView) return;
        CGFloat lx = (CGFloat)x / view->scale;
        CGFloat ly = (CGFloat)view->logicalHeight - ((CGFloat)y / view->scale);
        NSEventType type;
        if (button == 3) type = pressed ? NSEventTypeRightMouseDown : NSEventTypeRightMouseUp;
        else if (button == 2) type = pressed ? NSEventTypeOtherMouseDown : NSEventTypeOtherMouseUp;
        else type = pressed ? NSEventTypeLeftMouseDown : NSEventTypeLeftMouseUp;
        NSEvent *event = [NSEvent mouseEventWithType:type
                                            location:NSMakePoint(lx, ly)
                                       modifierFlags:ktn_modifier_flags(modifiers)
                                           timestamp:NSProcessInfo.processInfo.systemUptime
                                        windowNumber:view->hostWindow.windowNumber
                                             context:nil
                                         eventNumber:0
                                          clickCount:1
                                            pressure:pressed ? 1.0f : 0.0f];
        if (!event) return;
        if (button == 3) {
            if (pressed) [view->webView rightMouseDown:event];
            else [view->webView rightMouseUp:event];
        } else if (button == 2) {
            if (pressed) [view->webView otherMouseDown:event];
            else [view->webView otherMouseUp:event];
        } else {
            if (pressed) [view->webView mouseDown:event];
            else [view->webView mouseUp:event];
        }
    });
}

void ktn_macos_webview_scroll(
    KtnMacosWebView *view,
    int x,
    int y,
    unsigned int time,
    double delta_x,
    double delta_y,
    unsigned int modifiers
) {
    (void)time;
    (void)x;
    (void)y;
    (void)modifiers;
    if (!view) return;
    ktn_run_main(^{
        if (view->closed || !view->webView) return;
        NSString *script = [NSString stringWithFormat:@"window.scrollBy(%f, %f);", delta_x * 40.0, delta_y * 40.0];
        [view->webView evaluateJavaScript:script completionHandler:nil];
    });
}

void ktn_macos_webview_key(
    KtnMacosWebView *view,
    long long compose_key,
    unsigned int code_point,
    int pressed,
    unsigned int modifiers
) {
    if (!view) return;
    ktn_run_main(^{
        if (view->closed || !view->hostWindow || !view->webView) return;
        NSString *chars = @"";
        if (code_point > 0 && code_point <= 0x10FFFF) {
            unichar ch = (unichar)code_point;
            chars = [NSString stringWithCharacters:&ch length:1];
        } else {
            unichar special = 0;
            switch (compose_key) {
                case 36: special = '\r'; break;
                case 48: special = '\t'; break;
                case 49: special = ' '; break;
                case 51: special = 0x7f; break;
                case 53: special = 0x1b; break;
                case 117: special = NSDeleteFunctionKey; break;
                case 123: special = NSLeftArrowFunctionKey; break;
                case 124: special = NSRightArrowFunctionKey; break;
                case 125: special = NSDownArrowFunctionKey; break;
                case 126: special = NSUpArrowFunctionKey; break;
                case 115: special = NSHomeFunctionKey; break;
                case 119: special = NSEndFunctionKey; break;
                case 116: special = NSPageUpFunctionKey; break;
                case 121: special = NSPageDownFunctionKey; break;
                default: break;
            }
            if (special) chars = [NSString stringWithCharacters:&special length:1];
        }
        NSEvent *event = [NSEvent keyEventWithType:(pressed ? NSEventTypeKeyDown : NSEventTypeKeyUp)
                                          location:NSZeroPoint
                                     modifierFlags:ktn_modifier_flags(modifiers)
                                         timestamp:NSProcessInfo.processInfo.systemUptime
                                      windowNumber:view->hostWindow.windowNumber
                                           context:nil
                                        characters:chars
                       charactersIgnoringModifiers:chars
                                         isARepeat:NO
                                           keyCode:(unsigned short)(compose_key >= 0 ? compose_key : 0)];
        if (!event) return;
        if (pressed) [view->webView keyDown:event];
        else [view->webView keyUp:event];
    });
}
