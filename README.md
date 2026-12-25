# webview-kmp

[![Maven Central](https://img.shields.io/maven-central/v/dev.brahmkshatriya.webview/webview-compose.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/dev.brahmkshatriya.webview/webview-compose)

A Kotlin Multiplatform WebView for Compose.

It uses the browser engine already available on each platform. It does not bundle Chromium, WebKit, Firefox, or another browser engine into your app.

## Add it to your project

For most apps, add only `webview-compose` to `commonMain`:

```kotlin
kotlin {
    sourceSets.commonMain.dependencies {
        implementation("dev.brahmkshatriya.webview:webview-compose:<version>")
    }
}
```

You do not need to add each platform implementation yourself. Gradle selects the implementations needed by your targets.

## Quick start

For a simple page:

```kotlin
WebView(
    url = "https://example.com",
    modifier = Modifier.fillMaxSize(),
)
```

Use a controller when you need navigation, state, JavaScript, cookies, profiles, or messaging:

```kotlin
@Composable
fun Browser() {
    val controller = rememberWebViewController(
        config = WebViewConfig(
            initialUrl = "https://example.com",
        ),
    )

    WebView(
        controller = controller,
        modifier = Modifier.fillMaxSize(),
    )
}
```

`rememberWebViewController` closes the WebView automatically when it leaves the composition.

## Everyday API

Navigation:

```kotlin
controller.loadUrl("https://example.com")
controller.reload()
controller.stopLoading()
controller.goBack()
controller.goForward()
```

Load HTML:

```kotlin
controller.loadHtml(
    html = "<h1>Hello</h1>",
    baseUrl = "https://example.com",
)
```

Read state in Compose:

```kotlin
val state by controller.collectState()

Text(state.title.orEmpty())

if (state.isLoading) {
    LinearProgressIndicator(progress = { state.progress })
}
```

The state also includes the current URL and back/forward availability.

## JavaScript

From a coroutine:

```kotlin
when (val result = controller.evaluateJavaScript("document.title")) {
    is JavaScriptResult.Value -> println(result.json)
    is JavaScriptResult.Error -> println(result.message)
}
```

Useful navigation helpers:

```kotlin
controller.loadUrl("https://example.com/login")

val callbackUrl = controller.awaitUrl {
    it.startsWith("https://example.com/callback")
}

controller.awaitLoaded()
```

For event-style handling, collect `controller.events`.

## Profiles

Profiles let you choose how browser data is shared and persisted:

```kotlin
WebViewConfig(
    profile = WebViewProfile.Default,
)
```

Available modes:

```kotlin
WebViewProfile.Default
WebViewProfile.Ephemeral
WebViewProfile.Persistent("account-a")
```

- `Default` uses the backend's normal app-owned browser session.
- `Ephemeral` keeps the session isolated and disposable.
- `Persistent(name)` gives you a stable isolated profile for that name.

Named persistent profiles are supported by WPE WebKit, Linux Chromium/Firefox, Windows WebView2, Android WebView when AndroidX WebKit multi-profile support is available, and Apple WKWebView on iOS 17+ / macOS 14+.

## Cookies

Use the cookie jar attached to the controller's profile:

```kotlin
controller.cookies.set(
    url = "https://example.com",
    cookie = WebViewCookie(
        name = "session",
        value = "value",
        secure = true,
        httpOnly = true,
    ),
)

val cookies = controller.cookies.get("https://example.com")
controller.cookies.clear()
```

If your app requires cookie access, request it when creating the controller:

```kotlin
val controller = rememberWebViewController(
    requiredCapabilities = setOf(WebViewCapability.Cookies),
)
```

Android may not expose all cookie metadata when reading cookies, so some fields can be `null`. The Web (WasmJS) iframe backend does not provide native cookie access.

## Web messaging

On supported native backends, page JavaScript can send a string to the app:

```javascript
window.webviewKmp.postMessage("ready")
```

Receive it in Kotlin:

```kotlin
controller.messages.collect { message ->
    println(message.data)
}
```

Send a message back:

```kotlin
controller.postMessage("refresh")
```

The page can receive app messages through `window.webviewKmp.onmessage` or the `webview-kmp-message` window event.

## Navigation interception

Use a navigation handler for callback URLs, custom schemes, or links that should leave the WebView:

```kotlin
val controller = rememberWebViewController(
    config = WebViewConfig(
        initialUrl = loginUrl,
        navigationHandler = WebViewNavigationHandler { request ->
            when {
                request.url.startsWith(callbackUrl) ->
                    WebViewNavigationDecision.Cancel

                request.url.startsWith("mailto:") ->
                    WebViewNavigationDecision.OpenExternally

                else ->
                    WebViewNavigationDecision.Allow
            }
        },
    ),
    requiredCapabilities = setOf(
        WebViewCapability.NavigationInterception,
    ),
)
```

Navigation interception is currently provided by Android WebView, WKWebView, WPE WebKit, and WebView2.

## User scripts

Install JavaScript that should run on each page:

```kotlin
val controller = rememberWebViewController(
    config = WebViewConfig(
        initialUrl = "https://example.com",
        userScripts = listOf(
            WebViewUserScript(
                source = "window.myApp = { ready: true }",
                injectionTime = WebViewUserScriptInjectionTime.DocumentStart,
            ),
        ),
    ),
)
```

Request `WebViewCapability.UserScripts` when this is required.

## Other configuration

Custom user agent:

```kotlin
WebViewConfig(
    userAgent = UserAgent.Custom("MyApp"),
)
```

Disable JavaScript:

```kotlin
WebViewConfig(
    javaScript = JavaScriptMode.Disabled,
)
```

Custom navigation headers can be set on initial load (`WebViewConfig.initialHeaders` or `WebView(url = ..., headers = ...)`) and per navigation via `controller.loadUrl(...)`:

```kotlin
val controller = rememberWebViewController(
    config = WebViewConfig(
        initialUrl = "https://example.com",
        initialHeaders = mapOf("Authorization" to "Bearer <token>"),
    ),
)

controller.loadUrl(
    url = "https://example.com/account",
    headers = mapOf("X-App-Version" to "1"),
)
```

Header names and values are validated by `validateWebViewRequestHeaders` (no blank names, `:`, control characters, or `\r`/`\n`/`\u0000`). Setting non-empty `initialHeaders` automatically adds `WebViewCapability.CustomRequestHeaders` to `requiredCapabilities` during backend selection. Incoming request headers are also exposed on `WebViewNavigationRequest.headers` when provided by the backend.

Custom request headers are supported on Android WebView, Apple WKWebView (iOS and macOS), Windows WebView2, and Linux (WPE WebKit, Chromium, and Firefox). The Web (WasmJS) iframe backend rejects custom request headers.

When a feature is mandatory, list it in `requiredCapabilities`. The library will avoid selecting a backend that cannot provide it.

## Platform support

| Platform | Backend |
| --- | --- |
| Android | Android WebView |
| iOS | WKWebView |
| macOS | WKWebView |
| Windows | Microsoft Edge WebView2 |
| Linux | WPE WebKit by default; Chromium/Firefox are optional |
| JVM (Desktop) | System engine via JNA (WPE WebKit on Linux, WebView2 on Windows, WKWebView on macOS) |
| Web (WasmJS) | iframe |

### Linux

`WebViewBackendId.System` means WPE WebKit on Linux.

To prefer an installed browser:

```kotlin
val controller = rememberWebViewController(
    order = listOf(
        WebViewBackendId.Chromium,
        WebViewBackendId.Firefox,
    ),
)
```

Common Chromium- and Firefox-based installations are detected automatically.

For unusual locations:

```shell
WEBVIEW_KMP_CHROMIUM_EXECUTABLE=/path/to/chromium
WEBVIEW_KMP_FIREFOX_EXECUTABLE=/path/to/firefox
```

Chromium/Firefox backends use webview-kmp-owned profiles and do not reuse or modify the user's normal browser profile.

### Windows

Windows uses the installed Edge WebView2 Runtime.

The lightweight `WebView2Loader.dll` shim is embedded inside `webview-windows` and extracted automatically on demand if no copy is placed beside the executable. The Windows Maven artifact also publishes the standalone loader under the `webview2-loader` classifier if you prefer to bundle it beside your binary directly.

When building this repository, this helper copies the loader and license into one directory:

```shell
./gradlew copyWindowsWebView2Loader
```

### Apple

iOS and macOS use the system WKWebView. Named persistent profiles require iOS 17+ or macOS 14+. Ephemeral profiles use WebKit's non-persistent data store.

### Web (WasmJS)

The Web (`wasmJs`) target uses an iframe (`webview-web`), so normal browser same-origin restrictions apply. Custom request headers, cross-origin page contents, native cookies, and arbitrary cross-origin script injection are not available. JS-only targets are not published; use `wasmJs`.

## Feature overview

The common API includes:

- URL and HTML loading;
- reload, stop, back, and forward;
- state and progress;
- JavaScript evaluation;
- navigation await helpers and events;
- custom user agents;
- custom request headers where supported;
- cookies where supported;
- default, ephemeral, and named persistent profiles where supported;
- navigation interception where supported;
- document user scripts where supported;
- app/page messaging where supported;
- Linux backend selection.

Not yet exposed as public cross-platform APIs:

- downloads;
- file pickers;
- permission requests;
- new-window / popup handling.

## Advanced: core API only

Most apps should use `webview-compose`.

If you are building your own UI integration, use `webview-core` plus the platform modules you need:

```text
webview-core
webview-android
webview-ios
webview-jvm
webview-web
webview-linux
webview-macos
webview-windows
```

## Status

Linux Chromium and Firefox have runtime integration tests. WPE WebKit is compile/link tested in this library. Android, Web (WasmJs), Windows, iOS, and macOS compile successfully; broader real-device coverage is still ongoing on some platforms.
