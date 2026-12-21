package dev.brahmkshatriya.webview

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private interface MacosWebViewNativeBridge : Library {
    fun interface StateCallback : Callback {
        fun invoke(userData: Pointer?)
    }

    fun interface JavaScriptCallback : Callback {
        fun invoke(userData: Pointer?, success: Int, value: String?)
    }

    fun interface CookieCallback : Callback {
        fun invoke(userData: Pointer?, success: Int, value: String?)
    }

    fun interface MessageCallback : Callback {
        fun invoke(userData: Pointer?, data: String?)
    }

    fun interface NavigationCallback : Callback {
        fun invoke(
            userData: Pointer?,
            url: String?,
            method: String?,
            isMainFrame: Int,
            headersJson: String?,
        ): Int
    }

    fun ktn_macos_webview_supports_persistent_profiles(): Int

    fun ktn_macos_webview_create(
        javascriptEnabled: Int,
        userAgent: String?,
        mediaPlaybackRequiresUserGesture: Int,
        profileMode: Int,
        profileName: String?,
        stateCallback: StateCallback,
        userData: Pointer?,
    ): Pointer?

    fun ktn_macos_webview_destroy(view: Pointer)
    fun ktn_macos_webview_url(view: Pointer): String?
    fun ktn_macos_webview_title(view: Pointer): String?
    fun ktn_macos_webview_error(view: Pointer): String?
    fun ktn_macos_webview_is_loading(view: Pointer): Int
    fun ktn_macos_webview_progress(view: Pointer): Float
    fun ktn_macos_webview_can_go_back(view: Pointer): Int
    fun ktn_macos_webview_can_go_forward(view: Pointer): Int
    fun ktn_macos_webview_render_pixels(
        view: Pointer,
        pixels: Pointer?,
        width: Int,
        height: Int,
        stride: Int,
        deviceScale: Float,
    ): Int

    fun ktn_macos_webview_load_url(view: Pointer, url: String)
    fun ktn_macos_webview_load_url_with_headers(
        view: Pointer,
        url: String,
        headerNames: StringArray,
        headerValues: StringArray,
        headerCount: Int,
    )

    fun ktn_macos_webview_load_html(view: Pointer, html: String, baseUrl: String?)
    fun ktn_macos_webview_reload(view: Pointer)
    fun ktn_macos_webview_stop(view: Pointer)
    fun ktn_macos_webview_go_back(view: Pointer)
    fun ktn_macos_webview_go_forward(view: Pointer)
    fun ktn_macos_webview_evaluate_javascript(
        view: Pointer,
        script: String,
        callback: JavaScriptCallback,
        userData: Pointer?,
    )

    fun ktn_macos_webview_add_user_script(
        view: Pointer,
        source: String,
        injectionTime: Int,
        mainFrameOnly: Int,
    )

    fun ktn_macos_webview_set_navigation_callback(
        view: Pointer,
        callback: NavigationCallback?,
        userData: Pointer?,
    )

    fun ktn_macos_webview_set_message_callback(
        view: Pointer,
        callback: MessageCallback?,
        userData: Pointer?,
    )

    fun ktn_macos_webview_post_message(view: Pointer, data: String)
    fun ktn_macos_webview_get_cookies(
        view: Pointer,
        url: String,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_macos_webview_set_cookie(
        view: Pointer,
        name: String,
        value: String,
        domain: String,
        path: String,
        expiresAtMillis: Long,
        secure: Int,
        httpOnly: Int,
        sameSite: Int,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_macos_webview_delete_cookie(
        view: Pointer,
        url: String,
        name: String,
        domain: String?,
        path: String?,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_macos_webview_clear_cookies(
        view: Pointer,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_macos_webview_set_focused(view: Pointer, focused: Int)
    fun ktn_macos_webview_pointer_motion(view: Pointer, x: Int, y: Int, time: Int, modifiers: Int)
    fun ktn_macos_webview_pointer_button(
        view: Pointer,
        x: Int,
        y: Int,
        time: Int,
        button: Int,
        pressed: Int,
        modifiers: Int,
    )

    fun ktn_macos_webview_scroll(
        view: Pointer,
        x: Int,
        y: Int,
        time: Int,
        deltaX: Double,
        deltaY: Double,
        modifiers: Int,
    )

    fun ktn_macos_webview_key(
        view: Pointer,
        composeKey: Long,
        codePoint: Int,
        pressed: Int,
        modifiers: Int,
    )
}

private val macosBridgeResult: Result<MacosWebViewNativeBridge> by lazy {
    runCatching {
        loadNativeBridge(
            os = JvmHostOs.MacOs,
            libraryFileName = "libwebview_kmp_macos.dylib",
            bridgeClass = MacosWebViewNativeBridge::class.java,
        )
    }
}

private val macosRenderExecutor: ScheduledExecutorService by lazy {
    Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "webview-kmp-macos").apply { isDaemon = true }
    }
}

internal fun macosWebKitAvailability(): WebViewBackendAvailability =
    macosBridgeResult.fold(
        onSuccess = { WebViewBackendAvailability.Available },
        onFailure = { error ->
            WebViewBackendAvailability.Unavailable(
                error.message ?: "macOS WKWebView JVM bridge could not be loaded",
            )
        },
    )

internal fun createMacosWebKitController(config: WebViewConfig): WebViewController {
    val bridge = macosBridgeResult.getOrThrow()
    require(config.profile !is WebViewProfile.Persistent || bridge.ktn_macos_webview_supports_persistent_profiles() != 0) {
        "Named persistent WKWebView profiles require macOS 14 or newer"
    }
    return MacosWebKitJvmController(bridge, config)
}

private class MacosWebKitJvmController(
    private val bridge: MacosWebViewNativeBridge,
    config: WebViewConfig,
) : JvmRenderableWebViewController {
    private val mutableStates = MutableStateFlow(WebViewState())
    private val mutableMessages = MutableSharedFlow<WebViewMessage>(extraBufferCapacity = 64)
    private val mutableFrames = MutableStateFlow<JvmWebViewFrame?>(null)
    private val closed = AtomicBoolean(false)
    private val callbackSeq = AtomicLong(0L)
    private val frameSeq = AtomicLong(0L)
    private val activeCallbacks = ConcurrentHashMap<Long, Callback>()
    private val pendingAborts = ConcurrentHashMap<Long, () -> Unit>()

    @Volatile
    private var viewportWidth: Int = 0

    @Volatile
    private var viewportHeight: Int = 0

    @Volatile
    private var viewportScale: Float = 1f

    @Volatile
    private var handle: Pointer? = null
    private var pixelMemory: Memory? = null
    private var pixelCapacity: Long = 0L
    private var pumpFuture: ScheduledFuture<*>? = null

    private val stateCallback = MacosWebViewNativeBridge.StateCallback { _ ->
        if (!closed.get()) handle?.let(::refreshState)
    }

    private val navigationCallback: MacosWebViewNativeBridge.NavigationCallback? =
        config.navigationHandler?.let { handler ->
            MacosWebViewNativeBridge.NavigationCallback { _, url, method, isMainFrame, headersJson ->
                val requestUrl = url ?: return@NavigationCallback 0
                when (
                    handler.decide(
                        WebViewNavigationRequest(
                            url = requestUrl,
                            method = method ?: "GET",
                            isMainFrame = isMainFrame != 0,
                            headers = parseNavigationHeadersJson(headersJson),
                        ),
                    )
                ) {
                    WebViewNavigationDecision.Allow -> 0
                    WebViewNavigationDecision.Cancel -> 1
                    WebViewNavigationDecision.OpenExternally -> 2
                }
            }
        }

    private val messageCallback = MacosWebViewNativeBridge.MessageCallback { _, data ->
        if (!closed.get()) {
            mutableMessages.tryEmit(WebViewMessage(data = data.orEmpty(), url = state.url))
        }
    }

    override val backendId: WebViewBackendId = WebViewBackendId.System
    override val capabilities: WebViewCapabilities = SystemWebViewBackend.macosCapabilities
    override val states: StateFlow<WebViewState> = mutableStates
    override val messages: Flow<WebViewMessage> = mutableMessages
    override val frames: StateFlow<JvmWebViewFrame?> = mutableFrames
    override val state: WebViewState
        get() = mutableStates.value
    override val profile: WebViewProfile = config.profile
    override val cookies: WebViewCookieStore = MacosCookieStore()

    init {
        val userAgent = (config.userAgent as? UserAgent.Custom)?.value
        val profileName = (config.profile as? WebViewProfile.Persistent)?.name
        val profileMode = when (config.profile) {
            WebViewProfile.Default -> 0
            WebViewProfile.Ephemeral -> 1
            is WebViewProfile.Persistent -> 2
        }
        val created = checkNotNull(
            bridge.ktn_macos_webview_create(
                javascriptEnabled = if (config.javaScript == JavaScriptMode.Enabled) 1 else 0,
                userAgent = userAgent,
                mediaPlaybackRequiresUserGesture = if (config.mediaPlaybackRequiresUserGesture) 1 else 0,
                profileMode = profileMode,
                profileName = profileName,
                stateCallback = stateCallback,
                userData = null,
            ),
        ) { "Could not create macOS WKWebView" }
        handle = created
        navigationCallback?.let { bridge.ktn_macos_webview_set_navigation_callback(created, it, null) }
        bridge.ktn_macos_webview_set_message_callback(created, messageCallback, null)
        config.userScripts.forEach { script ->
            bridge.ktn_macos_webview_add_user_script(
                created,
                script.source,
                if (script.injectionTime == WebViewUserScriptInjectionTime.DocumentStart) 0 else 1,
                if (script.mainFrameOnly) 1 else 0,
            )
        }
        config.initialUrl?.takeIf(String::isNotBlank)?.let { url ->
            mutableStates.value = WebViewState(url = url, isLoading = true)
            loadUrlNative(created, url, config.initialHeaders)
        }
        pumpFuture = macosRenderExecutor.scheduleAtFixedRate(
            {
                if (closed.get()) return@scheduleAtFixedRate
                val view = handle ?: return@scheduleAtFixedRate
                val w = viewportWidth
                val h = viewportHeight
                if (w > 0 && h > 0) {
                    val stride = w * 4
                    val needed = stride.toLong() * h.toLong()
                    val memory = pixelMemory?.takeIf { pixelCapacity >= needed } ?: Memory(needed).also {
                        pixelMemory = it
                        pixelCapacity = needed
                    }
                    if (bridge.ktn_macos_webview_render_pixels(view, memory, w, h, stride, viewportScale) != 0) {
                        val bytes = memory.getByteArray(0L, needed.toInt())
                        mutableFrames.value = JvmWebViewFrame(w, h, stride, bytes, frameSeq.incrementAndGet())
                    }
                }
            },
            16L,
            16L,
            TimeUnit.MILLISECONDS,
        )
    }

    override fun loadUrl(url: String, headers: Map<String, String>) {
        checkOpen()
        require(url.isNotBlank()) { "URL must not be blank" }
        validateWebViewRequestHeaders(headers)
        mutableStates.value = state.copy(url = url, isLoading = true, progress = 0f, error = null)
        handle?.let { loadUrlNative(it, url, headers) }
    }

    override fun loadHtml(html: String, baseUrl: String?) {
        checkOpen()
        mutableStates.value = state.copy(url = baseUrl, isLoading = true, progress = 0f, error = null)
        handle?.let { bridge.ktn_macos_webview_load_html(it, html, baseUrl) }
    }

    override fun reload() {
        checkOpen()
        mutableStates.value = state.copy(isLoading = true, progress = 0f, error = null)
        handle?.let(bridge::ktn_macos_webview_reload)
    }

    override fun stopLoading() {
        checkOpen()
        handle?.let(bridge::ktn_macos_webview_stop)
    }

    override fun goBack() {
        checkOpen()
        handle?.let(bridge::ktn_macos_webview_go_back)
    }

    override fun goForward() {
        checkOpen()
        handle?.let(bridge::ktn_macos_webview_go_forward)
    }

    override fun evaluateJavaScript(script: String, callback: (JavaScriptResult) -> Unit) {
        checkOpen()
        val view = handle
        if (closed.get() || view == null) {
            callback(JavaScriptResult.Error("WebViewController is closed"))
            return
        }
        val id = callbackSeq.incrementAndGet()
        val invoked = AtomicBoolean(false)
        val complete: (JavaScriptResult) -> Unit = { result ->
            if (invoked.compareAndSet(false, true)) {
                pendingAborts.remove(id)
                activeCallbacks.remove(id)
                callback(result)
            }
        }
        val cb = MacosWebViewNativeBridge.JavaScriptCallback { _, success, value ->
            if (success != 0) complete(JavaScriptResult.Value(value))
            else complete(JavaScriptResult.Error(value ?: "JavaScript evaluation failed"))
        }
        activeCallbacks[id] = cb
        pendingAborts[id] = { complete(JavaScriptResult.Error("WebViewController is closed")) }
        if (closed.get()) {
            pendingAborts.remove(id)?.invoke()
            return
        }
        bridge.ktn_macos_webview_evaluate_javascript(view, script, cb, null)
    }

    override fun postMessage(data: String) {
        checkOpen()
        handle?.let { bridge.ktn_macos_webview_post_message(it, data) }
    }

    override fun setViewport(width: Int, height: Int, scale: Float) {
        viewportWidth = width.coerceAtLeast(0)
        viewportHeight = height.coerceAtLeast(0)
        viewportScale = scale.coerceIn(0.1f, 5f)
    }

    override fun setFocused(focused: Boolean) {
        if (!closed.get()) handle?.let { bridge.ktn_macos_webview_set_focused(it, if (focused) 1 else 0) }
    }

    override fun pointerMotion(x: Int, y: Int, timeMillis: Int, modifiers: Int) {
        if (!closed.get()) handle?.let { bridge.ktn_macos_webview_pointer_motion(it, x, y, timeMillis, modifiers) }
    }

    override fun pointerButton(
        x: Int,
        y: Int,
        timeMillis: Int,
        button: Int,
        pressed: Boolean,
        modifiers: Int,
    ) {
        if (!closed.get()) {
            handle?.let {
                bridge.ktn_macos_webview_pointer_button(it, x, y, timeMillis, button, if (pressed) 1 else 0, modifiers)
            }
        }
    }

    override fun scroll(
        x: Int,
        y: Int,
        timeMillis: Int,
        deltaX: Double,
        deltaY: Double,
        modifiers: Int,
    ) {
        if (!closed.get()) {
            handle?.let { bridge.ktn_macos_webview_scroll(it, x, y, timeMillis, deltaX, deltaY, modifiers) }
        }
    }

    override fun key(composeKey: Long, codePoint: Int, pressed: Boolean, modifiers: Int) {
        if (!closed.get()) {
            handle?.let { bridge.ktn_macos_webview_key(it, composeKey, codePoint, if (pressed) 1 else 0, modifiers) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pumpFuture?.cancel(false)
        pumpFuture = null
        failPendingRequests()
        macosRenderExecutor.execute {
            val view = handle
            handle = null
            if (view != null) {
                bridge.ktn_macos_webview_set_navigation_callback(view, null, null)
                bridge.ktn_macos_webview_set_message_callback(view, null, null)
                bridge.ktn_macos_webview_destroy(view)
            }
            pixelMemory = null
            pixelCapacity = 0L
            failPendingRequests()
            activeCallbacks.clear()
        }
    }

    private fun failPendingRequests() {
        val keys = pendingAborts.keys.toList()
        for (key in keys) {
            pendingAborts.remove(key)?.invoke()
        }
    }

    private fun loadUrlNative(view: Pointer, url: String, headers: Map<String, String>) {
        if (headers.isEmpty()) {
            bridge.ktn_macos_webview_load_url(view, url)
            return
        }
        val names = headers.keys.toTypedArray()
        val values = names.map { headers.getValue(it) }.toTypedArray()
        bridge.ktn_macos_webview_load_url_with_headers(
            view,
            url,
            StringArray(names, "UTF-8"),
            StringArray(values, "UTF-8"),
            names.size,
        )
    }

    private fun refreshState(view: Pointer) {
        val previous = mutableStates.value
        val next = previous.copy(
            url = bridge.ktn_macos_webview_url(view)?.takeIf(String::isNotBlank) ?: previous.url,
            title = bridge.ktn_macos_webview_title(view)?.takeIf(String::isNotBlank),
            isLoading = bridge.ktn_macos_webview_is_loading(view) != 0,
            progress = bridge.ktn_macos_webview_progress(view).coerceIn(0f, 1f),
            canGoBack = bridge.ktn_macos_webview_can_go_back(view) != 0,
            canGoForward = bridge.ktn_macos_webview_can_go_forward(view) != 0,
            error = bridge.ktn_macos_webview_error(view)?.takeIf(String::isNotBlank),
        )
        if (next != previous) mutableStates.value = next
    }

    private inner class MacosCookieStore : WebViewCookieStore {
        override suspend fun get(url: String): List<WebViewCookie> {
            val text = awaitCookieCall { view, cb -> bridge.ktn_macos_webview_get_cookies(view, url, cb, null) }
                ?: return emptyList()
            return parseCookiesJson(text)
        }

        override suspend fun set(url: String, cookie: WebViewCookie) {
            val domain = cookie.domain ?: cookieHost(url)
            awaitCookieCall { view, cb ->
                bridge.ktn_macos_webview_set_cookie(
                    view = view,
                    name = cookie.name,
                    value = cookie.value,
                    domain = domain,
                    path = cookie.path ?: "/",
                    expiresAtMillis = cookie.expiresAtMillis ?: -1L,
                    secure = cookie.secure.toNativeBoolean(),
                    httpOnly = cookie.httpOnly.toNativeBoolean(),
                    sameSite = cookie.sameSite.toNativeSameSite(),
                    callback = cb,
                    userData = null,
                )
            }
        }

        override suspend fun delete(url: String, cookie: WebViewCookie) {
            awaitCookieCall { view, cb ->
                bridge.ktn_macos_webview_delete_cookie(
                    view = view,
                    url = url,
                    name = cookie.name,
                    domain = cookie.domain,
                    path = cookie.path,
                    callback = cb,
                    userData = null,
                )
            }
        }

        override suspend fun clear() {
            awaitCookieCall { view, cb -> bridge.ktn_macos_webview_clear_cookies(view, cb, null) }
        }

        private suspend fun awaitCookieCall(
            call: (Pointer, MacosWebViewNativeBridge.CookieCallback) -> Unit,
        ): String? = suspendCancellableCoroutine { continuation ->
            checkOpen()
            val view = handle
            if (closed.get() || view == null) {
                if (continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException("WebViewController is closed"))
                }
                return@suspendCancellableCoroutine
            }
            val id = callbackSeq.incrementAndGet()
            val cb = MacosWebViewNativeBridge.CookieCallback { _, success, value ->
                pendingAborts.remove(id)
                activeCallbacks.remove(id)
                if (!continuation.isActive) return@CookieCallback
                if (success != 0) continuation.resume(value)
                else continuation.resumeWithException(IllegalStateException(value ?: "Cookie operation failed"))
            }
            activeCallbacks[id] = cb
            pendingAborts[id] = {
                if (continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException("WebViewController is closed"))
                }
            }
            continuation.invokeOnCancellation {
                pendingAborts.remove(id)
            }
            if (closed.get()) {
                pendingAborts.remove(id)?.invoke()
                return@suspendCancellableCoroutine
            }
            call(view, cb)
        }
    }

    private fun checkOpen() {
        check(!closed.get()) { "WebViewController is closed" }
    }
}
