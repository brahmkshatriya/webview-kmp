@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.brahmkshatriya.webview

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.viewinterop.InteropKeyEvent
import androidx.compose.ui.viewinterop.InteropPointerEvent
import androidx.compose.ui.viewinterop.InteropPointerEventType
import androidx.compose.ui.viewinterop.InteropRenderTarget
import androidx.compose.ui.viewinterop.NativeInteropView
import androidx.compose.ui.viewinterop.NativeView
import cnames.structs.KtnWebView2
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_add_user_script
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_attach_native_host
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_can_go_back
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_can_go_forward
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_clear_browsing_data
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_clear_cookies
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_create_in_host
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_delete_cookie
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_delete_profile
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_destroy
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_detach_native_host
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_error
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_evaluate_javascript
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_find_host_window
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_get_cookies
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_go_back
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_go_forward
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_is_loading
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_is_ready
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_key
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_navigate
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_navigate_html
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_navigate_with_headers
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_pointer_button
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_pointer_motion
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_post_message
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_progress
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_reload
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_render_pixels
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_runtime_available
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_runtime_status
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_scroll
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_set_cookie
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_set_focused
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_set_message_callback
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_set_native_bounds
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_set_navigation_callback
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_stop
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_title
import dev.brahmkshatriya.webview.internal.webview2.ktn_webview2_url
import kotlin.math.roundToInt
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException

/** Windows system WebView provider backed by the installed Evergreen WebView2 Runtime. */
public object SystemWebViewBackend : WebViewBackendProvider {
    override val id: WebViewBackendId = WebViewBackendId.System
    override val displayName: String = "Windows WebView2"
    override val capabilities: WebViewCapabilities =
        WebViewCapabilities.of(
            WebViewCapability.CustomRequestHeaders,
            WebViewCapability.CustomUserAgent,
            WebViewCapability.JavaScriptEvaluation,
            WebViewCapability.CrossOriginJavaScriptEvaluation,
            WebViewCapability.NavigationState,
            WebViewCapability.JavaScriptControl,
            WebViewCapability.Cookies,
            WebViewCapability.NavigationInterception,
            WebViewCapability.UserScripts,
            WebViewCapability.Profiles,
            WebViewCapability.WebMessaging,
        )

    override fun availability(): WebViewBackendAvailability =
        if (ktn_webview2_runtime_available() != 0) {
            WebViewBackendAvailability.Available
        } else {
            val reason =
                ktn_webview2_runtime_status()
                    ?.toKString()
                    ?.takeIf(String::isNotBlank)
                    ?: "The system WebView2 Runtime is unavailable"
            WebViewBackendAvailability.Unavailable(reason)
        }

    override fun create(config: WebViewConfig): WebViewController {
        require(config.mediaPlaybackRequiresUserGesture) {
            "Disabling the media-playback user-gesture requirement is not supported by the Windows WebView2 backend"
        }
        return SystemWebViewController(config)
    }

    override suspend fun clearData(profile: WebViewProfile): Unit = deleteProfile(profile)

    override suspend fun deleteProfile(profile: WebViewProfile) {
        val mode: Int
        val name: String?
        when (profile) {
            WebViewProfile.Default -> {
                mode = 0
                name = null
            }
            WebViewProfile.Ephemeral -> {
                mode = 1
                name = null
            }
            is WebViewProfile.Persistent -> {
                mode = 2
                name = profile.name
            }
        }
        ktn_webview2_delete_profile(mode, name)
    }
}

public fun platformBackendProviders(): List<WebViewBackendProvider> = listOf(SystemWebViewBackend)

/** Windows controller backed by the system-installed Microsoft Edge WebView2 Runtime. */
public class SystemWebViewController public constructor(
    private val config: WebViewConfig = WebViewConfig(),
) : WebViewController {
    private val mutableStates = MutableStateFlow(WebViewState())
    private val mutableMessages = MutableSharedFlow<WebViewMessage>(extraBufferCapacity = 64)
    private val pendingCommands = AtomicReference<List<PendingCommand>>(emptyList())
    private val pendingAborts = AtomicReference<Map<Long, () -> Unit>>(emptyMap())
    private val requestSeq = AtomicLong(0L)
    @Volatile
    private var nativeHandle: CPointer<KtnWebView2>? = null
    private var stateRef: StableRef<SystemWebViewController>? = null
    private var nativeHostAttached: Boolean = false
    private var lastNativeBounds: NativeHostBounds? = null
    private val closed = AtomicBoolean(false)
    private val initFailed = AtomicBoolean(false)

    private class NativeHostBounds(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val contentOffsetX: Int,
        val contentOffsetY: Int,
        val contentWidth: Int,
        val contentHeight: Int,
        val rootWidth: Int,
        val rootHeight: Int,
        val visible: Boolean,
    )

    private class PendingCommand(
        val execute: (CPointer<KtnWebView2>) -> Unit,
        val abort: () -> Unit = {},
    )

    internal val interopView: NativeInteropView =
        NativeInteropView(
            renderer = ::render,
            continuousRendering = true,
            pointerHandler = ::pointer,
            keyHandler = ::key,
            focusHandler = ::focus,
        )

    override val backendId: WebViewBackendId = WebViewBackendId.System
    override val capabilities: WebViewCapabilities = SystemWebViewBackend.capabilities
    override val states: StateFlow<WebViewState> = mutableStates
    override val messages: Flow<WebViewMessage> = mutableMessages
    override val state: WebViewState
        get() = mutableStates.value
    override val profile: WebViewProfile = config.profile
    override val cookies: WebViewCookieStore = WindowsCookieStore()

    init {
        enqueuePendingCommand(
            PendingCommand({ view -> ktn_webview2_add_user_script(view, windowsMessagingBridgeScript()) }),
        )
        config.userScripts.forEach { script ->
            enqueuePendingCommand(
                PendingCommand({ view -> ktn_webview2_add_user_script(view, windowsUserScriptSource(script)) }),
            )
        }
        config.initialUrl?.takeIf(String::isNotBlank)?.let { url ->
            val initialHeaders = config.initialHeaders.toMap()
            enqueuePendingCommand(PendingCommand({ view -> navigateNative(view, url, initialHeaders) }))
            mutableStates.value = WebViewState(url = url, isLoading = true, progress = 0f)
        }
    }

    override fun loadUrl(url: String, headers: Map<String, String>): Unit {
        checkOpen()
        require(url.isNotBlank()) { "URL must not be blank" }
        validateWebViewRequestHeaders(headers)
        val headerCopy = headers.toMap()
        mutableStates.value = state.copy(url = url, isLoading = true, progress = 0f, error = null)
        submit { view -> navigateNative(view, url, headerCopy) }
    }

    override fun loadHtml(html: String, baseUrl: String?): Unit {
        checkOpen()
        val content =
            baseUrl?.takeIf(String::isNotBlank)?.let { base ->
                "<base href=\"${escapeHtmlAttribute(base)}\">$html"
            } ?: html
        mutableStates.value =
            state.copy(url = baseUrl, isLoading = true, progress = 0f, error = null)
        submit { view -> ktn_webview2_navigate_html(view, content) }
    }

    override fun reload(): Unit {
        checkOpen()
        mutableStates.value = state.copy(isLoading = true, progress = 0f, error = null)
        submit { view -> ktn_webview2_reload(view) }
    }

    override fun stopLoading(): Unit {
        checkOpen()
        submit { view -> ktn_webview2_stop(view) }
    }

    override fun goBack(): Unit {
        checkOpen()
        submit { view -> ktn_webview2_go_back(view) }
    }

    override fun goForward(): Unit {
        checkOpen()
        submit { view -> ktn_webview2_go_forward(view) }
    }

    override fun evaluateJavaScript(
        script: String,
        callback: (JavaScriptResult) -> Unit,
    ): Unit {
        checkOpen()
        if (initFailed.load()) {
            callback(JavaScriptResult.Error("WebViewController is closed"))
            return
        }
        val id = requestSeq.incrementAndFetch()
        val request = JavaScriptCallback { result ->
            unregisterPendingAbort(id)
            callback(result)
        }
        registerPendingAbort(id) {
            request.complete(JavaScriptResult.Error("WebViewController is closed"))
        }
        if (closed.load() || initFailed.load()) {
            unregisterPendingAbort(id)?.invoke()
            return
        }
        submit(
            onAbort = { unregisterPendingAbort(id)?.invoke() },
        ) { view ->
            val callbackRef = StableRef.create(request)
            ktn_webview2_evaluate_javascript(
                view,
                script,
                staticCFunction(::onJavaScriptResult),
                callbackRef.asCPointer(),
            )
        }
    }

    override fun postMessage(data: String): Unit {
        checkOpen()
        submit { view -> ktn_webview2_post_message(view, data) }
    }

    private inner class WindowsCookieStore : WebViewCookieStore {
        override suspend fun get(url: String): List<WebViewCookie> {
            val text = awaitCookieCall { view, userData ->
                ktn_webview2_get_cookies(
                    view,
                    url,
                    staticCFunction(::onCookieResult),
                    userData,
                )
            } ?: return emptyList()
            return Json.parseToJsonElement(text).jsonArray.mapNotNull(::parseWindowsCookie)
        }

        override suspend fun set(url: String, cookie: WebViewCookie) {
            val domain = cookie.domain ?: cookieHost(url)
            awaitCookieCall { view, userData ->
                ktn_webview2_set_cookie(
                    view = view,
                    name = cookie.name,
                    value = cookie.value,
                    domain = domain,
                    path = cookie.path ?: "/",
                    expires_at_millis = cookie.expiresAtMillis ?: -1L,
                    secure = cookie.secure.toNativeBoolean(),
                    http_only = cookie.httpOnly.toNativeBoolean(),
                    same_site = cookie.sameSite.toNativeSameSite(),
                    callback = staticCFunction(::onCookieResult),
                    user_data = userData,
                )
            }
        }

        override suspend fun delete(url: String, cookie: WebViewCookie) {
            awaitCookieCall { view, userData ->
                ktn_webview2_delete_cookie(
                    view = view,
                    url = url,
                    name = cookie.name,
                    domain = cookie.domain,
                    path = cookie.path,
                    callback = staticCFunction(::onCookieResult),
                    user_data = userData,
                )
            }
        }

        override suspend fun clear() {
            awaitCookieCall { view, userData ->
                ktn_webview2_clear_cookies(
                    view,
                    staticCFunction(::onCookieResult),
                    userData,
                )
            }
        }
    }

    private suspend fun awaitCookieCall(
        call: (CPointer<KtnWebView2>, COpaquePointer?) -> Unit,
    ): String? = suspendCancellableCoroutine { continuation ->
        checkOpen()
        if (initFailed.load()) {
            if (continuation.isActive) {
                continuation.resumeWithException(IllegalStateException("WebViewController is closed"))
            }
            return@suspendCancellableCoroutine
        }
        val id = requestSeq.incrementAndFetch()
        val request = CookieContinuation(continuation) { unregisterPendingAbort(id) }
        registerPendingAbort(id) {
            request.resumeError(IllegalStateException("WebViewController is closed"))
        }
        continuation.invokeOnCancellation {
            unregisterPendingAbort(id)
        }
        if (closed.load() || initFailed.load()) {
            unregisterPendingAbort(id)?.invoke()
            return@suspendCancellableCoroutine
        }
        submit(
            onAbort = { unregisterPendingAbort(id)?.invoke() },
        ) { view ->
            val ref = StableRef.create(request)
            call(view, ref.asCPointer())
        }
    }

    override suspend fun clearData(): Unit {
        try {
            awaitCookieCall { view, userData ->
                ktn_webview2_clear_browsing_data(
                    view,
                    staticCFunction(::onCookieResult),
                    userData,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            try {
                cookies.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    override fun close(): Unit {
        if (!closed.compareAndSet(false, true)) return
        drainPendingCommands()
        failAllPending()
        destroyNative()
    }

    internal fun attachNativeHost(parentWindow: COpaquePointer): Boolean {
        if (closed.load() || initFailed.load()) return false
        val view = ensureHandle(parentWindow)
        val attached = ktn_webview2_attach_native_host(view, parentWindow) != 0
        nativeHostAttached = attached
        if (attached) {
            lastNativeBounds?.let { applyNativeBounds(view, it) }
        }
        return attached
    }

    internal fun updateNativeBounds(coordinates: LayoutCoordinates) {
        val root = coordinates.findRootCoordinates()
        val unclipped = root.localBoundingBoxOf(sourceCoordinates = coordinates, clipBounds = false)
        val clipped = root.localBoundingBoxOf(sourceCoordinates = coordinates, clipBounds = true)
        val left = clipped.left.roundToInt()
        val top = clipped.top.roundToInt()
        val width = (clipped.right.roundToInt() - left).coerceAtLeast(0)
        val height = (clipped.bottom.roundToInt() - top).coerceAtLeast(0)
        val unclippedLeft = unclipped.left.roundToInt()
        val unclippedTop = unclipped.top.roundToInt()
        val contentWidth = (unclipped.right.roundToInt() - unclippedLeft).coerceAtLeast(0)
        val contentHeight = (unclipped.bottom.roundToInt() - unclippedTop).coerceAtLeast(0)
        val bounds =
            NativeHostBounds(
                left = left,
                top = top,
                width = width,
                height = height,
                contentOffsetX = unclippedLeft - left,
                contentOffsetY = unclippedTop - top,
                contentWidth = contentWidth,
                contentHeight = contentHeight,
                rootWidth = root.size.width,
                rootHeight = root.size.height,
                visible = !clipped.isEmpty && width > 0 && height > 0,
            )
        lastNativeBounds = bounds
        if (closed.load() || initFailed.load() || !nativeHostAttached) return
        val view = nativeHandle ?: return
        applyNativeBounds(view, bounds)
    }

    internal fun detachNativeHost() {
        nativeHostAttached = false
        val view = nativeHandle ?: return
        ktn_webview2_detach_native_host(view)
    }

    private fun applyNativeBounds(view: CPointer<KtnWebView2>, bounds: NativeHostBounds) {
        ktn_webview2_set_native_bounds(
            view = view,
            left = bounds.left,
            top = bounds.top,
            width = bounds.width,
            height = bounds.height,
            content_offset_x = bounds.contentOffsetX,
            content_offset_y = bounds.contentOffsetY,
            content_width = bounds.contentWidth,
            content_height = bounds.contentHeight,
            root_width = bounds.rootWidth,
            root_height = bounds.rootHeight,
            visible = if (bounds.visible) 1 else 0,
        )
    }

    private fun ensureHandle(parentWindow: COpaquePointer? = null): CPointer<KtnWebView2> {
        checkOpen()
        check(!initFailed.load()) { "WebViewController is closed" }
        nativeHandle?.let { return it }

        val callbackRef = StableRef.create(this)
        stateRef = callbackRef
        val created =
            memScoped {
                val userAgent =
                    when (val configured = config.userAgent) {
                        UserAgent.Default -> null
                        is UserAgent.Custom -> configured.value.cstr.getPointer(this)
                    }
                val profileName =
                    (config.profile as? WebViewProfile.Persistent)?.name?.cstr?.getPointer(this)
                val profileMode =
                    when (config.profile) {
                        WebViewProfile.Default -> 0
                        WebViewProfile.Ephemeral -> 1
                        is WebViewProfile.Persistent -> 2
                    }
                ktn_webview2_create_in_host(
                    if (config.javaScript == JavaScriptMode.Enabled) 1 else 0,
                    userAgent,
                    profileMode,
                    profileName,
                    parentWindow,
                    staticCFunction(::onWebView2StateChanged),
                    callbackRef.asCPointer(),
                )
            }
        if (created == null) {
            callbackRef.dispose()
            stateRef = null
            initFailed.store(true)
            drainPendingCommands()
            failAllPending()
            error("Could not create the WebView2 bridge")
        }
        nativeHandle = created
        config.navigationHandler?.let {
            ktn_webview2_set_navigation_callback(
                created,
                staticCFunction(::onNavigationDecision),
                callbackRef.asCPointer(),
            )
        }
        ktn_webview2_set_message_callback(
            created,
            staticCFunction(::onWebMessage),
            callbackRef.asCPointer(),
        )
        refreshState()
        flushPendingIfReady()
        return created
    }

    private fun render(target: InteropRenderTarget): Boolean {
        if (closed.load() || initFailed.load()) return false
        val view = ensureHandle()
        return ktn_webview2_render_pixels(
            view,
            target.pixels,
            target.width,
            target.height,
            target.stride,
        ) != 0
    }

    private fun pointer(event: InteropPointerEvent): Boolean {
        if (closed.load() || initFailed.load()) return false
        val view = ensureHandle()
        when (event.type) {
            InteropPointerEventType.Move ->
                ktn_webview2_pointer_motion(
                    view,
                    event.x.toInt(),
                    event.y.toInt(),
                    event.timeMillis.toUInt(),
                    event.modifiers.toUInt(),
                )

            InteropPointerEventType.Button ->
                ktn_webview2_pointer_button(
                    view,
                    event.x.toInt(),
                    event.y.toInt(),
                    event.timeMillis.toUInt(),
                    event.button.toUInt(),
                    if (event.pressed) 1 else 0,
                    event.modifiers.toUInt(),
                )

            InteropPointerEventType.Scroll ->
                ktn_webview2_scroll(
                    view,
                    event.x.toInt(),
                    event.y.toInt(),
                    event.timeMillis.toUInt(),
                    event.scrollDeltaX.toDouble(),
                    event.scrollDeltaY.toDouble(),
                    event.modifiers.toUInt(),
                )
        }
        interopView.requestRender()
        return true
    }

    private fun key(event: InteropKeyEvent): Boolean {
        if (closed.load() || initFailed.load()) return false
        val view = ensureHandle()
        ktn_webview2_key(
            view,
            event.keyCode,
            event.codePoint.toUInt(),
            if (event.pressed) 1 else 0,
            event.modifiers.toUInt(),
        )
        interopView.requestRender()
        return true
    }

    private fun focus(focused: Boolean): Unit {
        if (closed.load() || initFailed.load()) return
        val view = ensureHandle()
        ktn_webview2_set_focused(view, if (focused) 1 else 0)
    }

    private fun destroyNative(): Unit {
        drainPendingCommands()
        failAllPending()
        nativeHostAttached = false
        val view = nativeHandle
        nativeHandle = null
        if (view != null) {
            ktn_webview2_set_navigation_callback(view, null, null)
            ktn_webview2_set_message_callback(view, null, null)
            ktn_webview2_destroy(view)
        }
        stateRef?.dispose()
        stateRef = null
    }

    internal fun nativeStateChanged(): Unit {
        if (closed.load()) return
        refreshState()
        flushPendingIfReady()
        if (!nativeHostAttached) {
            interopView.requestRender()
        }
    }

    internal fun decideNavigation(
        url: String,
        isRedirect: Boolean,
        isUserInitiated: Boolean,
        headers: Map<String, String> = emptyMap(),
    ): WebViewNavigationDecision =
        config.navigationHandler?.decide(
            WebViewNavigationRequest(
                url = url,
                method = "GET",
                isMainFrame = true,
                isRedirect = isRedirect,
                hasUserGesture = isUserInitiated,
                headers = headers,
            ),
        ) ?: WebViewNavigationDecision.Allow

    internal fun receiveMessage(data: String): Unit {
        mutableMessages.tryEmit(WebViewMessage(data = data, url = state.url))
    }

    private fun navigateNative(
        view: CPointer<KtnWebView2>,
        url: String,
        headers: Map<String, String>,
    ): Unit {
        if (headers.isEmpty()) {
            ktn_webview2_navigate(view, url)
            return
        }
        memScoped {
            val names = allocArray<CPointerVar<ByteVar>>(headers.size)
            val values = allocArray<CPointerVar<ByteVar>>(headers.size)
            headers.entries.forEachIndexed { index, (key, value) ->
                names[index] = key.cstr.getPointer(this)
                values[index] = value.cstr.getPointer(this)
            }
            ktn_webview2_navigate_with_headers(view, url, names, values, headers.size)
        }
    }

    private fun parseWindowsCookie(element: JsonElement): WebViewCookie? = runCatching {
        val item = element.jsonObject
        val expires = item["expiresAtMillis"]?.jsonPrimitive?.longOrNull
        WebViewCookie(
            name = item.getValue("name").jsonPrimitive.contentOrNull.orEmpty(),
            value = item.getValue("value").jsonPrimitive.contentOrNull.orEmpty(),
            domain = item["domain"]?.jsonPrimitive?.contentOrNull,
            path = item["path"]?.jsonPrimitive?.contentOrNull,
            expiresAtMillis = expires?.takeIf { it >= 0 },
            secure = item["secure"]?.jsonPrimitive?.booleanOrNull,
            httpOnly = item["httpOnly"]?.jsonPrimitive?.booleanOrNull,
            sameSite = when (item["sameSite"]?.jsonPrimitive?.intOrNull) {
                0 -> WebViewCookieSameSite.None
                1 -> WebViewCookieSameSite.Lax
                2 -> WebViewCookieSameSite.Strict
                else -> null
            },
        )
    }.getOrNull()

    private fun submit(onAbort: () -> Unit = {}, command: (CPointer<KtnWebView2>) -> Unit): Unit {
        if (closed.load() || initFailed.load()) {
            onAbort()
            return
        }
        val view = nativeHandle
        if (view != null && ktn_webview2_is_ready(view) != 0) {
            command(view)
        } else {
            enqueuePendingCommand(PendingCommand(command, onAbort))
            if (closed.load() || initFailed.load()) {
                drainPendingCommands()
            }
        }
    }

    private fun flushPendingIfReady(): Unit {
        val view = nativeHandle ?: return
        if (ktn_webview2_is_ready(view) == 0) return
        val commands = pendingCommands.exchange(emptyList())
        if (commands.isEmpty()) return
        commands.forEach { command -> command.execute(view) }
    }

    private fun enqueuePendingCommand(command: PendingCommand) {
        while (true) {
            val current = pendingCommands.load()
            if (pendingCommands.compareAndSet(current, current + command)) return
        }
    }

    private fun drainPendingCommands() {
        val drained = pendingCommands.exchange(emptyList())
        drained.forEach { it.abort() }
    }

    private fun registerPendingAbort(id: Long, abort: () -> Unit) {
        while (true) {
            val current = pendingAborts.load()
            if (pendingAborts.compareAndSet(current, current + (id to abort))) return
        }
    }

    private fun unregisterPendingAbort(id: Long): (() -> Unit)? {
        while (true) {
            val current = pendingAborts.load()
            val existing = current[id] ?: return null
            if (pendingAborts.compareAndSet(current, current - id)) return existing
        }
    }

    private fun failAllPending() {
        val drained = pendingAborts.exchange(emptyMap())
        drained.values.forEach { it.invoke() }
    }

    private fun refreshState(): Unit {
        val view = nativeHandle ?: return
        val previous = mutableStates.value
        val url = ktn_webview2_url(view)?.toKString()?.takeIf(String::isNotBlank)
        val title = ktn_webview2_title(view)?.toKString()?.takeIf(String::isNotBlank)
        val error = ktn_webview2_error(view)?.toKString()?.takeIf(String::isNotBlank)
        mutableStates.value =
            previous.copy(
                url = url ?: previous.url,
                title = title ?: previous.title,
                isLoading = ktn_webview2_is_loading(view) != 0,
                progress = ktn_webview2_progress(view).coerceIn(0f, 1f),
                canGoBack = ktn_webview2_can_go_back(view) != 0,
                canGoForward = ktn_webview2_can_go_forward(view) != 0,
                error = error,
            )
    }

    private fun checkOpen(): Unit = check(!closed.load()) { "WebViewController is closed" }
}

private class JavaScriptCallback(
    private val callback: (JavaScriptResult) -> Unit,
) {
    private val completed = AtomicBoolean(false)

    fun complete(result: JavaScriptResult) {
        if (completed.compareAndSet(false, true)) {
            callback(result)
        }
    }
}

private class CookieContinuation(
    private val continuation: CancellableContinuation<String?>,
    private val onFinish: () -> Unit,
) {
    private val completed = AtomicBoolean(false)

    fun resumeSuccess(value: String?) {
        if (completed.compareAndSet(false, true)) {
            onFinish()
            if (continuation.isActive) continuation.resume(value)
        }
    }

    fun resumeError(error: Throwable) {
        if (completed.compareAndSet(false, true)) {
            onFinish()
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }
}

private fun onWebView2StateChanged(userData: COpaquePointer?): Unit {
    userData?.asStableRef<SystemWebViewController>()?.get()?.nativeStateChanged()
}

private fun onNavigationDecision(
    userData: COpaquePointer?,
    url: CPointer<ByteVar>?,
    isRedirect: Int,
    isUserInitiated: Int,
    headersJson: CPointer<ByteVar>?,
): Int {
    val controller = userData?.asStableRef<SystemWebViewController>()?.get() ?: return 0
    val requestUrl = url?.toKString() ?: return 0
    val parsedHeaders = parseNavigationHeadersJson(headersJson?.toKString())
    return when (
        controller.decideNavigation(
            url = requestUrl,
            isRedirect = isRedirect != 0,
            isUserInitiated = isUserInitiated != 0,
            headers = parsedHeaders,
        )
    ) {
        WebViewNavigationDecision.Allow -> 0
        WebViewNavigationDecision.Cancel -> 1
        WebViewNavigationDecision.OpenExternally -> 2
    }
}

private fun parseNavigationHeadersJson(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
        Json.parseToJsonElement(raw).jsonObject.mapNotNull { (key, value) ->
            val content = value.jsonPrimitive.contentOrNull ?: return@mapNotNull null
            key to content
        }.toMap()
    }.getOrDefault(emptyMap())
}

private fun onWebMessage(
    userData: COpaquePointer?,
    data: CPointer<ByteVar>?,
): Unit {
    val controller = userData?.asStableRef<SystemWebViewController>()?.get() ?: return
    controller.receiveMessage(data?.toKString().orEmpty())
}

private fun onJavaScriptResult(
    userData: COpaquePointer?,
    success: Int,
    value: CPointer<ByteVar>?,
): Unit {
    val stableRef = userData?.asStableRef<JavaScriptCallback>() ?: return
    val callback = stableRef.get()
    val text = value?.toKString()
    stableRef.dispose()
    if (success != 0) {
        callback.complete(JavaScriptResult.Value(text))
    } else {
        callback.complete(JavaScriptResult.Error(text ?: "JavaScript evaluation failed"))
    }
}

private fun onCookieResult(
    userData: COpaquePointer?,
    success: Int,
    value: CPointer<ByteVar>?,
): Unit {
    val stableRef = userData?.asStableRef<CookieContinuation>() ?: return
    val cookieContinuation = stableRef.get()
    val text = value?.toKString()
    stableRef.dispose()
    if (success != 0) cookieContinuation.resumeSuccess(text)
    else cookieContinuation.resumeError(IllegalStateException(text ?: "Cookie operation failed"))
}

private fun cookieHost(url: String): String {
    val authority = url.substringAfter("://", url).substringBefore('/')
    return authority.substringBefore(':').trim().also {
        require(it.isNotEmpty()) { "Cookie URL has no host: $url" }
    }
}

private fun Boolean?.toNativeBoolean(): Int = when (this) {
    true -> 1
    false -> 0
    null -> -1
}

private fun WebViewCookieSameSite?.toNativeSameSite(): Int = when (this) {
    WebViewCookieSameSite.None -> 0
    WebViewCookieSameSite.Lax -> 1
    WebViewCookieSameSite.Strict -> 2
    null -> -1
}

private fun windowsMessagingBridgeScript(): String =
    """
    (() => {
        window.webviewKmp = window.webviewKmp || {};
        window.webviewKmp.postMessage = data => window.chrome.webview.postMessage(String(data));
        window.chrome.webview.addEventListener('message', event => {
            const wrapped = new MessageEvent('message', { data: event.data });
            if (typeof window.webviewKmp.onmessage === 'function') {
                window.webviewKmp.onmessage(wrapped);
            }
            window.dispatchEvent(new MessageEvent('webview-kmp-message', { data: event.data }));
        });
    })();
    """.trimIndent()

private fun windowsUserScriptSource(script: WebViewUserScript): String {
    val source =
        if (script.mainFrameOnly) {
            "if (window.top === window) { ${script.source}\n }"
        } else {
            script.source
        }
    return when (script.injectionTime) {
        WebViewUserScriptInjectionTime.DocumentStart -> source
        WebViewUserScriptInjectionTime.DocumentEnd ->
            """
            (() => {
                const __webviewKmpRun = () => { $source };
                if (document.readyState === 'loading') {
                    document.addEventListener('DOMContentLoaded', __webviewKmpRun, { once: true });
                } else {
                    __webviewKmpRun();
                }
            })();
            """.trimIndent()
    }
}

private fun escapeHtmlAttribute(value: String): String =
    buildString(value.length) {
        value.forEach { character ->
            append(
                when (character) {
                    '&' -> "&amp;"
                    '"' -> "&quot;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    else -> character
                },
            )
        }
    }

@Composable
public fun PlatformWebView(
    controller: WebViewController,
    modifier: Modifier,
): Unit {
    val systemController =
        controller as? SystemWebViewController
            ?: error("The selected backend cannot be rendered by Windows WebView2")
    val hostWindow = remember(systemController) { ktn_webview2_find_host_window() }
    if (hostWindow == null) {
        NativeView(
            factory = { systemController.interopView },
            modifier = modifier,
        )
        return
    }
    DisposableEffect(systemController, hostWindow) {
        systemController.attachNativeHost(hostWindow)
        onDispose {
            systemController.detachNativeHost()
        }
    }
    Layout(
        content = {},
        modifier = modifier.onGloballyPositioned { coordinates ->
            systemController.updateNativeBounds(coordinates)
        },
    ) { _, constraints ->
        layout(
            width = if (constraints.hasFixedWidth) constraints.maxWidth else constraints.minWidth,
            height = if (constraints.hasFixedHeight) constraints.maxHeight else constraints.minHeight,
        ) {}
    }
}
