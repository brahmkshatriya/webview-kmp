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
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private interface WpeNativeBridge : Library {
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
            isRedirect: Int,
            hasUserGesture: Int,
            headersJson: String?,
        ): Int
    }

    fun ktn_wpe_webview_runtime_available(): Int
    fun ktn_wpe_webview_runtime_status(): String?

    fun ktn_wpe_webview_create(
        uri: String?,
        javaScriptEnabled: Int,
        userAgent: String?,
        mediaPlaybackRequiresUserGesture: Int,
        debugLogging: Int,
        ephemeralProfile: Int,
        dataDirectory: String?,
        cacheDirectory: String?,
    ): Pointer?

    fun ktn_wpe_webview_destroy(view: Pointer)
    fun ktn_wpe_webview_error(view: Pointer): String?
    fun ktn_wpe_webview_url(view: Pointer): String?
    fun ktn_wpe_webview_title(view: Pointer): String?
    fun ktn_wpe_webview_is_loading(view: Pointer): Int
    fun ktn_wpe_webview_progress(view: Pointer): Float
    fun ktn_wpe_webview_render_pixels(
        view: Pointer,
        pixels: Pointer?,
        width: Int,
        height: Int,
        stride: Int,
        deviceScale: Float,
    ): Int

    fun ktn_wpe_webview_load_uri(view: Pointer, uri: String)
    fun ktn_wpe_webview_load_uri_with_headers(
        view: Pointer,
        uri: String,
        headerNames: StringArray,
        headerValues: StringArray,
        headerCount: Int,
    )

    fun ktn_wpe_webview_load_html(view: Pointer, html: String, baseUri: String?)
    fun ktn_wpe_webview_stop(view: Pointer)
    fun ktn_wpe_webview_go_back(view: Pointer)
    fun ktn_wpe_webview_go_forward(view: Pointer)
    fun ktn_wpe_webview_reload(view: Pointer)
    fun ktn_wpe_webview_can_go_back(view: Pointer): Int
    fun ktn_wpe_webview_can_go_forward(view: Pointer): Int
    fun ktn_wpe_webview_evaluate_javascript(
        view: Pointer,
        script: String,
        callback: JavaScriptCallback,
        userData: Pointer?,
    )

    fun ktn_wpe_webview_set_navigation_callback(
        view: Pointer,
        callback: NavigationCallback?,
        userData: Pointer?,
    )

    fun ktn_wpe_webview_add_user_script(
        view: Pointer,
        source: String,
        injectionTime: Int,
        mainFrameOnly: Int,
    )

    fun ktn_wpe_webview_set_message_callback(
        view: Pointer,
        callback: MessageCallback?,
        userData: Pointer?,
    )

    fun ktn_wpe_webview_get_cookies(
        view: Pointer,
        uri: String,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_wpe_webview_set_cookie(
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

    fun ktn_wpe_webview_delete_cookie(
        view: Pointer,
        name: String,
        value: String,
        domain: String,
        path: String,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_wpe_webview_clear_cookies(
        view: Pointer,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_wpe_webview_set_focused(view: Pointer, focused: Int)
    fun ktn_wpe_webview_pointer_motion(view: Pointer, x: Int, y: Int, time: Int, modifiers: Int)
    fun ktn_wpe_webview_pointer_button(
        view: Pointer,
        x: Int,
        y: Int,
        time: Int,
        button: Int,
        pressed: Int,
        modifiers: Int,
    )

    fun ktn_wpe_webview_scroll(
        view: Pointer,
        x: Int,
        y: Int,
        time: Int,
        deltaX: Double,
        deltaY: Double,
        modifiers: Int,
    )

    fun ktn_wpe_webview_key(
        view: Pointer,
        composeKey: Long,
        codePoint: Int,
        pressed: Int,
        modifiers: Int,
    )

    fun ktn_wpe_webview_set_clipboard_text(view: Pointer, text: String)
}

private val wpeBridgeResult: Result<WpeNativeBridge> by lazy {
    runCatching {
        loadNativeBridge(
            os = JvmHostOs.Linux,
            libraryFileName = "libwebview_kmp_wpe.so",
            bridgeClass = WpeNativeBridge::class.java,
        )
    }
}

// WPE WebKit / GLib default GMainContext must be driven on a single dedicated thread.
private val wpeExecutor: ScheduledExecutorService by lazy {
    Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "webview-kmp-wpe").apply { isDaemon = true }
    }
}

internal fun linuxWpeAvailability(): WebViewBackendAvailability =
    wpeBridgeResult.fold(
        onSuccess = { bridge ->
            if (bridge.ktn_wpe_webview_runtime_available() != 0) {
                WebViewBackendAvailability.Available
            } else {
                WebViewBackendAvailability.Unavailable(
                    bridge.ktn_wpe_webview_runtime_status()?.takeIf(String::isNotBlank)
                        ?: "WPE WebKit runtime (libWPEWebKit-2.0.so.1) is not installed",
                )
            }
        },
        onFailure = { error ->
            WebViewBackendAvailability.Unavailable(
                error.message ?: "WPE WebKit JVM bridge could not be loaded",
            )
        },
    )

internal fun createLinuxWpeController(config: WebViewConfig): WebViewController {
    val bridge = wpeBridgeResult.getOrThrow()
    if (bridge.ktn_wpe_webview_runtime_available() == 0) {
        throw IllegalStateException(
            bridge.ktn_wpe_webview_runtime_status()?.takeIf(String::isNotBlank)
                ?: "WPE WebKit runtime (libWPEWebKit-2.0.so.1) is not installed",
        )
    }
    return LinuxWpeJvmController(bridge, config)
}

private class LinuxWpeJvmController(
    private val bridge: WpeNativeBridge,
    config: WebViewConfig,
) : JvmRenderableWebViewController {
    private val mutableStates = MutableStateFlow(WebViewState())
    private val mutableMessages = MutableSharedFlow<WebViewMessage>(extraBufferCapacity = 64)
    private val mutableFrames = MutableStateFlow<JvmWebViewFrame?>(null)
    private val closed = AtomicBoolean(false)
    private val initFailed = AtomicBoolean(false)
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

    // Owned exclusively by wpeExecutor thread:
    private var handle: Pointer? = null
    private var pixelMemory: Memory? = null
    private var pixelCapacity: Long = 0L
    private var pumpFuture: ScheduledFuture<*>? = null

    private val navigationCallback: WpeNativeBridge.NavigationCallback? =
        config.navigationHandler?.let { handler ->
            WpeNativeBridge.NavigationCallback { _, url, method, isMainFrame, isRedirect, hasUserGesture, headersJson ->
                val requestUrl = url ?: return@NavigationCallback 0
                when (
                    handler.decide(
                        WebViewNavigationRequest(
                            url = requestUrl,
                            method = method ?: "GET",
                            isMainFrame = isMainFrame != 0,
                            isRedirect = isRedirect != 0,
                            hasUserGesture = hasUserGesture != 0,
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

    private val messageCallback = WpeNativeBridge.MessageCallback { _, data ->
        if (!closed.get()) {
            mutableMessages.tryEmit(WebViewMessage(data = data.orEmpty(), url = state.url))
        }
    }

    override val backendId: WebViewBackendId = WebViewBackendId.System
    override val capabilities: WebViewCapabilities = SystemWebViewBackend.linuxCapabilities
    override val states: StateFlow<WebViewState> = mutableStates
    override val messages: Flow<WebViewMessage> = mutableMessages
    override val frames: StateFlow<JvmWebViewFrame?> = mutableFrames
    override val state: WebViewState
        get() = mutableStates.value
    override val profile: WebViewProfile = config.profile
    override val cookies: WebViewCookieStore = WpeCookieStore()

    init {
        val initialUrl = config.initialUrl?.takeIf(String::isNotBlank)
        val initialHeaders = config.initialHeaders.toMap()
        if (initialUrl != null) {
            mutableStates.value = WebViewState(url = initialUrl, isLoading = true)
        }
        wpeExecutor.execute {
            if (closed.get()) {
                failPendingRequests()
                return@execute
            }
            val dirs = persistentDirectories(config.profile)
            val userAgent = (config.userAgent as? UserAgent.Custom)?.value
            val created = bridge.ktn_wpe_webview_create(
                uri = null,
                javaScriptEnabled = if (config.javaScript == JavaScriptMode.Enabled) 1 else 0,
                userAgent = userAgent,
                mediaPlaybackRequiresUserGesture = if (config.mediaPlaybackRequiresUserGesture) 1 else 0,
                debugLogging = if (config.debugLogging) 1 else 0,
                ephemeralProfile = if (config.profile == WebViewProfile.Ephemeral) 1 else 0,
                dataDirectory = dirs?.first,
                cacheDirectory = dirs?.second,
            )
            if (created == null) {
                initFailed.set(true)
                mutableStates.value = state.copy(isLoading = false, error = "Could not create WPE WebKit")
                failPendingRequests()
                return@execute
            }
            handle = created
            navigationCallback?.let { bridge.ktn_wpe_webview_set_navigation_callback(created, it, null) }
            bridge.ktn_wpe_webview_set_message_callback(created, messageCallback, null)
            bridge.ktn_wpe_webview_add_user_script(created, wpeMessagingBridgeScript, 0, 0)
            config.userScripts.forEach { script ->
                bridge.ktn_wpe_webview_add_user_script(
                    created,
                    script.source,
                    if (script.injectionTime == WebViewUserScriptInjectionTime.DocumentStart) 0 else 1,
                    if (script.mainFrameOnly) 1 else 0,
                )
            }
            if (initialUrl != null) {
                loadUrlNative(created, initialUrl, initialHeaders)
            }
            stepAndRefresh(created)
        }
        pumpFuture = wpeExecutor.scheduleAtFixedRate(
            {
                if (closed.get()) return@scheduleAtFixedRate
                val view = handle ?: return@scheduleAtFixedRate
                stepAndRefresh(view)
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
        val headerCopy = headers.toMap()
        mutableStates.value = state.copy(url = url, isLoading = true, progress = 0f, error = null)
        submit { view -> loadUrlNative(view, url, headerCopy) }
    }

    override fun loadHtml(html: String, baseUrl: String?) {
        checkOpen()
        mutableStates.value = state.copy(url = baseUrl, isLoading = true, progress = 0f, error = null)
        submit { view -> bridge.ktn_wpe_webview_load_html(view, html, baseUrl) }
    }

    override fun reload() {
        checkOpen()
        mutableStates.value = state.copy(isLoading = true, progress = 0f, error = null)
        submit { view -> bridge.ktn_wpe_webview_reload(view) }
    }

    override fun stopLoading() {
        checkOpen()
        submit { view -> bridge.ktn_wpe_webview_stop(view) }
    }

    override fun goBack() {
        checkOpen()
        submit { view -> bridge.ktn_wpe_webview_go_back(view) }
    }

    override fun goForward() {
        checkOpen()
        submit { view -> bridge.ktn_wpe_webview_go_forward(view) }
    }

    override fun evaluateJavaScript(script: String, callback: (JavaScriptResult) -> Unit) {
        checkOpen()
        if (initFailed.get()) {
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
        pendingAborts[id] = { complete(JavaScriptResult.Error("WebViewController is closed")) }
        if (closed.get() || initFailed.get()) {
            pendingAborts.remove(id)?.invoke()
            return
        }
        submit(
            onAbort = { pendingAborts.remove(id)?.invoke() },
        ) { view ->
            val nativeCallback = WpeNativeBridge.JavaScriptCallback { _, success, value ->
                if (success != 0) {
                    complete(JavaScriptResult.Value(value))
                } else {
                    complete(JavaScriptResult.Error(value ?: "JavaScript evaluation failed"))
                }
            }
            activeCallbacks[id] = nativeCallback
            if (closed.get()) {
                pendingAborts.remove(id)?.invoke()
                return@submit
            }
            bridge.ktn_wpe_webview_evaluate_javascript(view, script, nativeCallback, null)
        }
    }

    override fun postMessage(data: String) {
        val quoted = JsonPrimitive(data).toString()
        evaluateJavaScript(
            """
            (() => {
                const event = new MessageEvent('message', { data: $quoted });
                if (window.webviewKmp && typeof window.webviewKmp.onmessage === 'function') {
                    window.webviewKmp.onmessage(event);
                }
                window.dispatchEvent(new MessageEvent('webview-kmp-message', { data: $quoted }));
            })();
            """.trimIndent(),
        ) {}
    }

    override fun setViewport(width: Int, height: Int, scale: Float) {
        viewportWidth = width.coerceAtLeast(0)
        viewportHeight = height.coerceAtLeast(0)
        viewportScale = scale.coerceIn(0.1f, 5f)
    }

    override fun setFocused(focused: Boolean) {
        if (closed.get()) return
        submit { view -> bridge.ktn_wpe_webview_set_focused(view, if (focused) 1 else 0) }
    }

    override fun pointerMotion(x: Int, y: Int, timeMillis: Int, modifiers: Int) {
        if (closed.get()) return
        submit { view -> bridge.ktn_wpe_webview_pointer_motion(view, x, y, timeMillis, modifiers) }
    }

    override fun pointerButton(
        x: Int,
        y: Int,
        timeMillis: Int,
        button: Int,
        pressed: Boolean,
        modifiers: Int,
    ) {
        if (closed.get()) return
        submit { view ->
            bridge.ktn_wpe_webview_pointer_button(view, x, y, timeMillis, button, if (pressed) 1 else 0, modifiers)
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
        if (closed.get()) return
        submit { view ->
            bridge.ktn_wpe_webview_scroll(view, x, y, timeMillis, deltaX * 40.0, deltaY * 40.0, modifiers)
        }
    }

    override fun key(composeKey: Long, codePoint: Int, pressed: Boolean, modifiers: Int) {
        if (closed.get()) return
        val isPaste = pressed && (modifiers and 1) != 0 && (modifiers and 4) == 0 && composeKey == 9L
        val clipboardText = if (isPaste) readAwtClipboardText() else null
        submit { view ->
            if (clipboardText != null) bridge.ktn_wpe_webview_set_clipboard_text(view, clipboardText)
            bridge.ktn_wpe_webview_key(view, composeKey, codePoint, if (pressed) 1 else 0, modifiers)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pumpFuture?.cancel(false)
        pumpFuture = null
        failPendingRequests()
        wpeExecutor.execute {
            val view = handle
            handle = null
            if (view != null) {
                bridge.ktn_wpe_webview_set_navigation_callback(view, null, null)
                bridge.ktn_wpe_webview_set_message_callback(view, null, null)
                bridge.ktn_wpe_webview_destroy(view)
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

    private fun submit(onAbort: (() -> Unit)? = null, block: (Pointer) -> Unit) {
        wpeExecutor.execute {
            if (closed.get() || initFailed.get()) {
                onAbort?.invoke()
                return@execute
            }
            val view = handle
            if (view == null) {
                onAbort?.invoke()
                return@execute
            }
            block(view)
            stepAndRefresh(view)
        }
    }

    private fun loadUrlNative(view: Pointer, url: String, headers: Map<String, String>) {
        if (headers.isEmpty()) {
            bridge.ktn_wpe_webview_load_uri(view, url)
            return
        }
        val names = headers.keys.toTypedArray()
        val values = names.map { headers.getValue(it) }.toTypedArray()
        bridge.ktn_wpe_webview_load_uri_with_headers(
            view,
            url,
            StringArray(names, "UTF-8"),
            StringArray(values, "UTF-8"),
            names.size,
        )
    }

    private fun stepAndRefresh(view: Pointer) {
        val w = viewportWidth
        val h = viewportHeight
        val scale = viewportScale
        if (w > 0 && h > 0) {
            val stride = w * 4
            val needed = stride.toLong() * h.toLong()
            val memory = pixelMemory?.takeIf { pixelCapacity >= needed } ?: Memory(needed).also {
                pixelMemory = it
                pixelCapacity = needed
            }
            val rendered = bridge.ktn_wpe_webview_render_pixels(view, memory, w, h, stride, scale)
            if (rendered != 0) {
                val bytes = memory.getByteArray(0L, needed.toInt())
                mutableFrames.value = JvmWebViewFrame(w, h, stride, bytes, frameSeq.incrementAndGet())
            }
        } else {
            // Pump headless with a non-degenerate default viewport so pending loads run without Compose UI.
            bridge.ktn_wpe_webview_render_pixels(view, null, 1024, 768, 0, 1f)
        }
        refreshState(view)
    }

    private fun refreshState(view: Pointer) {
        val previous = mutableStates.value
        val next = previous.copy(
            url = bridge.ktn_wpe_webview_url(view)?.takeIf(String::isNotBlank) ?: previous.url,
            title = bridge.ktn_wpe_webview_title(view)?.takeIf(String::isNotBlank),
            isLoading = bridge.ktn_wpe_webview_is_loading(view) != 0,
            progress = bridge.ktn_wpe_webview_progress(view).coerceIn(0f, 1f),
            canGoBack = bridge.ktn_wpe_webview_can_go_back(view) != 0,
            canGoForward = bridge.ktn_wpe_webview_can_go_forward(view) != 0,
            error = bridge.ktn_wpe_webview_error(view)?.takeIf(String::isNotBlank),
        )
        if (next != previous) mutableStates.value = next
    }

    private inner class WpeCookieStore : WebViewCookieStore {
        override suspend fun get(url: String): List<WebViewCookie> {
            val text = awaitCookieCall { view, cb ->
                bridge.ktn_wpe_webview_get_cookies(view, url, cb, null)
            } ?: return emptyList()
            return parseCookiesJson(text)
        }

        override suspend fun set(url: String, cookie: WebViewCookie) {
            val domain = cookie.domain ?: cookieHost(url)
            awaitCookieCall { view, cb ->
                bridge.ktn_wpe_webview_set_cookie(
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
            val existing = get(url).firstOrNull { candidate ->
                candidate.name == cookie.name &&
                    (cookie.domain == null || candidate.domain == cookie.domain) &&
                    (cookie.path == null || candidate.path == cookie.path)
            } ?: return
            awaitCookieCall { view, cb ->
                bridge.ktn_wpe_webview_delete_cookie(
                    view = view,
                    name = existing.name,
                    value = existing.value,
                    domain = existing.domain ?: cookieHost(url),
                    path = existing.path ?: "/",
                    callback = cb,
                    userData = null,
                )
            }
        }

        override suspend fun clear() {
            awaitCookieCall { view, cb ->
                bridge.ktn_wpe_webview_clear_cookies(view, cb, null)
            }
        }

        private suspend fun awaitCookieCall(
            call: (Pointer, WpeNativeBridge.CookieCallback) -> Unit,
        ): String? = suspendCancellableCoroutine { continuation ->
            checkOpen()
            if (initFailed.get()) {
                if (continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException("WebViewController is closed"))
                }
                return@suspendCancellableCoroutine
            }
            val id = callbackSeq.incrementAndGet()
            pendingAborts[id] = {
                if (continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException("WebViewController is closed"))
                }
            }
            continuation.invokeOnCancellation {
                pendingAborts.remove(id)
            }
            if (closed.get() || initFailed.get()) {
                pendingAborts.remove(id)?.invoke()
                return@suspendCancellableCoroutine
            }
            submit(
                onAbort = { pendingAborts.remove(id)?.invoke() },
            ) { view ->
                val cb = WpeNativeBridge.CookieCallback { _, success, value ->
                    pendingAborts.remove(id)
                    activeCallbacks.remove(id)
                    if (!continuation.isActive) return@CookieCallback
                    if (success != 0) continuation.resume(value)
                    else continuation.resumeWithException(IllegalStateException(value ?: "Cookie operation failed"))
                }
                activeCallbacks[id] = cb
                if (closed.get()) {
                    pendingAborts.remove(id)?.invoke()
                    return@submit
                }
                call(view, cb)
            }
        }
    }

    private fun checkOpen() {
        check(!closed.get()) { "WebViewController is closed" }
    }
}

private data class WpeProfilePaths(
    val dataDir: File,
    val cacheDir: File,
)

private fun persistentPaths(profile: WebViewProfile.Persistent): WpeProfilePaths {
    val safeName = profile.name.map { ch ->
        if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_'
    }.joinToString("")
    val home = System.getProperty("user.home").orEmpty()
    val dataHome = System.getenv("XDG_DATA_HOME")?.takeIf(String::isNotBlank)
        ?: if (home.isNotBlank()) "$home/.local/share" else "/tmp"
    val cacheHome = System.getenv("XDG_CACHE_HOME")?.takeIf(String::isNotBlank)
        ?: if (home.isNotBlank()) "$home/.cache" else "/tmp"
    return WpeProfilePaths(
        dataDir = File("$dataHome/webview-kmp/profiles/wpe/$safeName"),
        cacheDir = File("$cacheHome/webview-kmp/profiles/wpe/$safeName"),
    )
}

private fun persistentDirectories(profile: WebViewProfile): Pair<String, String>? {
    if (profile !is WebViewProfile.Persistent) return null
    val (dataDir, cacheDir) = persistentPaths(profile)
    dataDir.mkdirs()
    cacheDir.mkdirs()
    return dataDir.absolutePath to cacheDir.absolutePath
}

internal fun deleteLinuxWpeProfile(profile: WebViewProfile) {
    if (profile !is WebViewProfile.Persistent) return
    val (dataDir, cacheDir) = persistentPaths(profile)
    dataDir.deleteRecursively()
    cacheDir.deleteRecursively()
}

private val wpeMessagingBridgeScript: String =
    """
    (() => {
        const nativeBridge = window.webkit?.messageHandlers?.webviewKmp;
        if (!nativeBridge) return;
        window.webviewKmp = window.webviewKmp || {};
        window.webviewKmp.postMessage = data => nativeBridge.postMessage(String(data));
    })();
    """.trimIndent()
