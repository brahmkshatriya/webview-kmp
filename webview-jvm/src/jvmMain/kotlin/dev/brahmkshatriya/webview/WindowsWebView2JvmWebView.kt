package dev.brahmkshatriya.webview

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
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

private interface WebView2NativeBridge : Library {
    fun interface StateCallback : Callback {
        fun invoke(userData: Pointer?)
    }

    fun interface JavaScriptCallback : Callback {
        fun invoke(userData: Pointer?, success: Int, value: String?)
    }

    fun interface CookieCallback : Callback {
        fun invoke(userData: Pointer?, success: Int, value: String?)
    }

    fun interface NavigationCallback : Callback {
        fun invoke(
            userData: Pointer?,
            url: String?,
            isRedirect: Int,
            isUserInitiated: Int,
            headersJson: String?,
        ): Int
    }

    fun interface MessageCallback : Callback {
        fun invoke(userData: Pointer?, data: String?)
    }

    fun ktn_webview2_runtime_available(): Int
    fun ktn_webview2_runtime_status(): String?
    fun ktn_webview2_pump_events()

    fun ktn_webview2_create(
        javascriptEnabled: Int,
        userAgent: String?,
        profileMode: Int,
        profileName: String?,
        stateCallback: StateCallback,
        userData: Pointer?,
    ): Pointer?

    fun ktn_webview2_destroy(view: Pointer)
    fun ktn_webview2_is_ready(view: Pointer): Int
    fun ktn_webview2_is_loading(view: Pointer): Int
    fun ktn_webview2_progress(view: Pointer): Float
    fun ktn_webview2_can_go_back(view: Pointer): Int
    fun ktn_webview2_can_go_forward(view: Pointer): Int
    fun ktn_webview2_url(view: Pointer): String?
    fun ktn_webview2_title(view: Pointer): String?
    fun ktn_webview2_error(view: Pointer): String?
    fun ktn_webview2_render_pixels(
        view: Pointer,
        pixels: Pointer?,
        width: Int,
        height: Int,
        stride: Int,
    ): Int

    fun ktn_webview2_navigate(view: Pointer, url: String)
    fun ktn_webview2_navigate_with_headers(
        view: Pointer,
        url: String,
        headerNames: StringArray,
        headerValues: StringArray,
        headerCount: Int,
    )

    fun ktn_webview2_navigate_html(view: Pointer, html: String)
    fun ktn_webview2_reload(view: Pointer)
    fun ktn_webview2_stop(view: Pointer)
    fun ktn_webview2_go_back(view: Pointer)
    fun ktn_webview2_go_forward(view: Pointer)
    fun ktn_webview2_set_focused(view: Pointer, focused: Int)
    fun ktn_webview2_pointer_motion(view: Pointer, x: Int, y: Int, time: Int, modifiers: Int)
    fun ktn_webview2_pointer_button(
        view: Pointer,
        x: Int,
        y: Int,
        time: Int,
        button: Int,
        pressed: Int,
        modifiers: Int,
    )

    fun ktn_webview2_scroll(
        view: Pointer,
        x: Int,
        y: Int,
        time: Int,
        deltaX: Double,
        deltaY: Double,
        modifiers: Int,
    )

    fun ktn_webview2_key(
        view: Pointer,
        composeKey: Long,
        codePoint: Int,
        pressed: Int,
        modifiers: Int,
    )

    fun ktn_webview2_evaluate_javascript(
        view: Pointer,
        script: String,
        callback: JavaScriptCallback,
        userData: Pointer?,
    )

    fun ktn_webview2_set_navigation_callback(
        view: Pointer,
        callback: NavigationCallback?,
        userData: Pointer?,
    )

    fun ktn_webview2_add_user_script(view: Pointer, script: String)
    fun ktn_webview2_set_message_callback(
        view: Pointer,
        callback: MessageCallback?,
        userData: Pointer?,
    )

    fun ktn_webview2_post_message(view: Pointer, data: String)
    fun ktn_webview2_get_cookies(
        view: Pointer,
        url: String,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_webview2_set_cookie(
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

    fun ktn_webview2_delete_cookie(
        view: Pointer,
        url: String,
        name: String,
        domain: String?,
        path: String?,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_webview2_clear_cookies(
        view: Pointer,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_webview2_clear_browsing_data(
        view: Pointer,
        callback: CookieCallback,
        userData: Pointer?,
    )

    fun ktn_webview2_delete_profile(
        profileMode: Int,
        profileName: String?,
    )
}

private val webView2BridgeResult: Result<WebView2NativeBridge> by lazy {
    runCatching {
        loadNativeBridge(
            os = JvmHostOs.Windows,
            libraryFileName = "webview_kmp_webview2.dll",
            companionFiles = listOf("WebView2Loader.dll"),
            bridgeClass = WebView2NativeBridge::class.java,
        )
    }
}

// WebView2 requires a single STA thread running a Win32 message pump.
private val webView2Executor: ScheduledExecutorService by lazy {
    Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "webview-kmp-webview2").apply { isDaemon = true }
    }
}

internal fun windowsWebView2Availability(): WebViewBackendAvailability =
    webView2BridgeResult.fold(
        onSuccess = { bridge ->
            if (bridge.ktn_webview2_runtime_available() != 0) {
                WebViewBackendAvailability.Available
            } else {
                val reason = bridge.ktn_webview2_runtime_status()?.takeIf(String::isNotBlank)
                    ?: "The system WebView2 Runtime is unavailable"
                WebViewBackendAvailability.Unavailable(reason)
            }
        },
        onFailure = { error ->
            WebViewBackendAvailability.Unavailable(
                error.message ?: "Windows WebView2 JVM bridge could not be loaded",
            )
        },
    )

internal fun createWindowsWebView2Controller(config: WebViewConfig): WebViewController {
    require(config.mediaPlaybackRequiresUserGesture) {
        "Disabling the media-playback user-gesture requirement is not supported by the Windows WebView2 backend"
    }
    val bridge = webView2BridgeResult.getOrThrow()
    return WindowsWebView2JvmController(bridge, config)
}

private class WindowsWebView2JvmController(
    private val bridge: WebView2NativeBridge,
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
    private val pendingCommands = mutableListOf<PendingCommand>()

    private class PendingCommand(
        val execute: (Pointer) -> Unit,
        val abort: () -> Unit = {},
    )

    @Volatile
    private var viewportWidth: Int = 0

    @Volatile
    private var viewportHeight: Int = 0

    private var handle: Pointer? = null
    private var pixelMemory: Memory? = null
    private var pixelCapacity: Long = 0L
    private var pumpFuture: ScheduledFuture<*>? = null

    private val stateCallback = WebView2NativeBridge.StateCallback { _ ->
        if (closed.get()) return@StateCallback
        val view = handle ?: return@StateCallback
        refreshState(view)
        flushPendingIfReady(view)
    }

    private val navigationCallback: WebView2NativeBridge.NavigationCallback? =
        config.navigationHandler?.let { handler ->
            WebView2NativeBridge.NavigationCallback { _, url, isRedirect, isUserInitiated, headersJson ->
                val requestUrl = url ?: return@NavigationCallback 0
                when (
                    handler.decide(
                        WebViewNavigationRequest(
                            url = requestUrl,
                            method = "GET",
                            isMainFrame = true,
                            isRedirect = isRedirect != 0,
                            hasUserGesture = isUserInitiated != 0,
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

    private val messageCallback = WebView2NativeBridge.MessageCallback { _, data ->
        if (!closed.get()) {
            mutableMessages.tryEmit(WebViewMessage(data = data.orEmpty(), url = state.url))
        }
    }

    override val backendId: WebViewBackendId = WebViewBackendId.System
    override val capabilities: WebViewCapabilities = SystemWebViewBackend.windowsCapabilities
    override val states: StateFlow<WebViewState> = mutableStates
    override val messages: Flow<WebViewMessage> = mutableMessages
    override val frames: StateFlow<JvmWebViewFrame?> = mutableFrames
    override val state: WebViewState
        get() = mutableStates.value
    override val profile: WebViewProfile = config.profile
    override val cookies: WebViewCookieStore = WindowsCookieStore()

    init {
        val initialUrl = config.initialUrl?.takeIf(String::isNotBlank)
        val initialHeaders = config.initialHeaders.toMap()
        if (initialUrl != null) {
            mutableStates.value = WebViewState(url = initialUrl, isLoading = true, progress = 0f)
        }
        webView2Executor.execute {
            if (closed.get()) {
                val pending = pendingCommands.toList()
                pendingCommands.clear()
                pending.forEach { it.abort() }
                failPendingRequests()
                return@execute
            }
            pendingCommands += PendingCommand({ view -> bridge.ktn_webview2_add_user_script(view, windowsMessagingBridgeScript()) })
            config.userScripts.forEach { script ->
                pendingCommands += PendingCommand({ view -> bridge.ktn_webview2_add_user_script(view, windowsUserScriptSource(script)) })
            }
            if (initialUrl != null) {
                pendingCommands += PendingCommand({ view -> navigateNative(view, initialUrl, initialHeaders) })
            }
            val userAgent = (config.userAgent as? UserAgent.Custom)?.value
            val profileName = (config.profile as? WebViewProfile.Persistent)?.name
            val profileMode = when (config.profile) {
                WebViewProfile.Default -> 0
                WebViewProfile.Ephemeral -> 1
                is WebViewProfile.Persistent -> 2
            }
            val created = bridge.ktn_webview2_create(
                javascriptEnabled = if (config.javaScript == JavaScriptMode.Enabled) 1 else 0,
                userAgent = userAgent,
                profileMode = profileMode,
                profileName = profileName,
                stateCallback = stateCallback,
                userData = null,
            )
            if (created == null) {
                initFailed.set(true)
                val pending = pendingCommands.toList()
                pendingCommands.clear()
                pending.forEach { it.abort() }
                failPendingRequests()
                mutableStates.value = state.copy(isLoading = false, error = "Could not create the WebView2 bridge")
                return@execute
            }
            handle = created
            navigationCallback?.let { bridge.ktn_webview2_set_navigation_callback(created, it, null) }
            bridge.ktn_webview2_set_message_callback(created, messageCallback, null)
            refreshState(created)
            flushPendingIfReady(created)
        }
        pumpFuture = webView2Executor.scheduleAtFixedRate(
            {
                if (closed.get()) return@scheduleAtFixedRate
                bridge.ktn_webview2_pump_events()
                val view = handle ?: return@scheduleAtFixedRate
                flushPendingIfReady(view)
                val w = viewportWidth
                val h = viewportHeight
                if (w > 0 && h > 0) {
                    val stride = w * 4
                    val needed = stride.toLong() * h.toLong()
                    val memory = pixelMemory?.takeIf { pixelCapacity >= needed } ?: Memory(needed).also {
                        pixelMemory = it
                        pixelCapacity = needed
                    }
                    if (bridge.ktn_webview2_render_pixels(view, memory, w, h, stride) != 0) {
                        val bytes = memory.getByteArray(0L, needed.toInt())
                        mutableFrames.value = JvmWebViewFrame(w, h, stride, bytes, frameSeq.incrementAndGet())
                    }
                }
                refreshState(view)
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
        submitWhenReady { view -> navigateNative(view, url, headerCopy) }
    }

    override fun loadHtml(html: String, baseUrl: String?) {
        checkOpen()
        val content = baseUrl?.takeIf(String::isNotBlank)?.let { base ->
            "<base href=\"${escapeHtmlAttribute(base)}\">$html"
        } ?: html
        mutableStates.value = state.copy(url = baseUrl, isLoading = true, progress = 0f, error = null)
        submitWhenReady { view -> bridge.ktn_webview2_navigate_html(view, content) }
    }

    override fun reload() {
        checkOpen()
        mutableStates.value = state.copy(isLoading = true, progress = 0f, error = null)
        submitWhenReady { view -> bridge.ktn_webview2_reload(view) }
    }

    override fun stopLoading() {
        checkOpen()
        submitWhenReady { view -> bridge.ktn_webview2_stop(view) }
    }

    override fun goBack() {
        checkOpen()
        submitWhenReady { view -> bridge.ktn_webview2_go_back(view) }
    }

    override fun goForward() {
        checkOpen()
        submitWhenReady { view -> bridge.ktn_webview2_go_forward(view) }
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
        submitWhenReady(
            onAbort = { pendingAborts.remove(id)?.invoke() },
        ) { view ->
            val cb = WebView2NativeBridge.JavaScriptCallback { _, success, value ->
                if (success != 0) complete(JavaScriptResult.Value(value))
                else complete(JavaScriptResult.Error(value ?: "JavaScript evaluation failed"))
            }
            activeCallbacks[id] = cb
            if (closed.get()) {
                pendingAborts.remove(id)?.invoke()
                return@submitWhenReady
            }
            bridge.ktn_webview2_evaluate_javascript(view, script, cb, null)
        }
    }

    override fun postMessage(data: String) {
        checkOpen()
        submitWhenReady { view -> bridge.ktn_webview2_post_message(view, data) }
    }

    override fun setViewport(width: Int, height: Int, scale: Float) {
        viewportWidth = width.coerceAtLeast(0)
        viewportHeight = height.coerceAtLeast(0)
    }

    override fun setFocused(focused: Boolean) {
        if (closed.get()) return
        webView2Executor.execute {
            val view = handle ?: return@execute
            bridge.ktn_webview2_set_focused(view, if (focused) 1 else 0)
        }
    }

    override fun pointerMotion(x: Int, y: Int, timeMillis: Int, modifiers: Int) {
        if (closed.get()) return
        webView2Executor.execute {
            val view = handle ?: return@execute
            bridge.ktn_webview2_pointer_motion(view, x, y, timeMillis, modifiers)
        }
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
        webView2Executor.execute {
            val view = handle ?: return@execute
            bridge.ktn_webview2_pointer_button(view, x, y, timeMillis, button, if (pressed) 1 else 0, modifiers)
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
        webView2Executor.execute {
            val view = handle ?: return@execute
            bridge.ktn_webview2_scroll(view, x, y, timeMillis, deltaX, deltaY, modifiers)
        }
    }

    override fun key(composeKey: Long, codePoint: Int, pressed: Boolean, modifiers: Int) {
        if (closed.get()) return
        webView2Executor.execute {
            val view = handle ?: return@execute
            bridge.ktn_webview2_key(view, composeKey, codePoint, if (pressed) 1 else 0, modifiers)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pumpFuture?.cancel(false)
        pumpFuture = null
        failPendingRequests()
        webView2Executor.execute {
            val pending = pendingCommands.toList()
            pendingCommands.clear()
            pending.forEach { it.abort() }
            val view = handle
            handle = null
            if (view != null) {
                bridge.ktn_webview2_set_navigation_callback(view, null, null)
                bridge.ktn_webview2_set_message_callback(view, null, null)
                bridge.ktn_webview2_destroy(view)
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

    private fun submitWhenReady(onAbort: (() -> Unit)? = null, command: (Pointer) -> Unit) {
        webView2Executor.execute {
            if (closed.get() || initFailed.get()) {
                onAbort?.invoke()
                return@execute
            }
            val view = handle
            if (view != null && bridge.ktn_webview2_is_ready(view) != 0) {
                command(view)
            } else {
                pendingCommands += PendingCommand(command, onAbort ?: {})
            }
        }
    }

    private fun flushPendingIfReady(view: Pointer) {
        if (bridge.ktn_webview2_is_ready(view) == 0 || pendingCommands.isEmpty()) return
        val commands = pendingCommands.toList()
        pendingCommands.clear()
        commands.forEach { it.execute(view) }
    }

    private fun navigateNative(view: Pointer, url: String, headers: Map<String, String>) {
        if (headers.isEmpty()) {
            bridge.ktn_webview2_navigate(view, url)
            return
        }
        val names = headers.keys.toTypedArray()
        val values = names.map { headers.getValue(it) }.toTypedArray()
        bridge.ktn_webview2_navigate_with_headers(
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
            url = bridge.ktn_webview2_url(view)?.takeIf(String::isNotBlank) ?: previous.url,
            title = bridge.ktn_webview2_title(view)?.takeIf(String::isNotBlank) ?: previous.title,
            isLoading = bridge.ktn_webview2_is_loading(view) != 0,
            progress = bridge.ktn_webview2_progress(view).coerceIn(0f, 1f),
            canGoBack = bridge.ktn_webview2_can_go_back(view) != 0,
            canGoForward = bridge.ktn_webview2_can_go_forward(view) != 0,
            error = bridge.ktn_webview2_error(view)?.takeIf(String::isNotBlank),
        )
        if (next != previous) mutableStates.value = next
    }

    private inner class WindowsCookieStore : WebViewCookieStore {
        override suspend fun get(url: String): List<WebViewCookie> {
            val text = awaitCookieCall { view, cb ->
                bridge.ktn_webview2_get_cookies(view, url, cb, null)
            } ?: return emptyList()
            return parseCookiesJson(text)
        }

        override suspend fun set(url: String, cookie: WebViewCookie) {
            val domain = cookie.domain ?: cookieHost(url)
            awaitCookieCall { view, cb ->
                bridge.ktn_webview2_set_cookie(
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
                bridge.ktn_webview2_delete_cookie(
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
            awaitCookieCall { view, cb -> bridge.ktn_webview2_clear_cookies(view, cb, null) }
        }
    }

    private suspend fun awaitCookieCall(
        call: (Pointer, WebView2NativeBridge.CookieCallback) -> Unit,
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
        submitWhenReady(
            onAbort = { pendingAborts.remove(id)?.invoke() },
        ) { view ->
            val cb = WebView2NativeBridge.CookieCallback { _, success, value ->
                pendingAborts.remove(id)
                activeCallbacks.remove(id)
                if (!continuation.isActive) return@CookieCallback
                if (success != 0) continuation.resume(value)
                else continuation.resumeWithException(IllegalStateException(value ?: "Cookie operation failed"))
            }
            activeCallbacks[id] = cb
            if (closed.get()) {
                pendingAborts.remove(id)?.invoke()
                return@submitWhenReady
            }
            call(view, cb)
        }
    }

    override suspend fun clearData() {
        try {
            awaitCookieCall { view, cb -> bridge.ktn_webview2_clear_browsing_data(view, cb, null) }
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

    private fun checkOpen() {
        check(!closed.get()) { "WebViewController is closed" }
    }
}

internal fun deleteWindowsWebView2Profile(profile: WebViewProfile) {
    val localAppData = System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
    when (profile) {
        WebViewProfile.Default -> {
            val dir = if (localAppData != null) File(File(localAppData, "WebViewKmp"), "WebView2") else File("WebViewKmpWebView2")
            dir.deleteRecursively()
        }
        WebViewProfile.Ephemeral -> {
            val tmpParent = System.getProperty("java.io.tmpdir")?.takeIf(String::isNotBlank)
                ?.let { File(it, "WebViewKmp") }
                ?: File("WebViewKmp")
            tmpParent.listFiles { file -> file.isDirectory && file.name.startsWith("Ephemeral-") }
                ?.forEach { it.deleteRecursively() }
        }
        is WebViewProfile.Persistent -> {
            val parent = if (localAppData != null) {
                File(File(localAppData, "WebViewKmp"), "Profiles")
            } else {
                File("WebViewKmp", "Profiles")
            }
            val safeName = profile.name.ifBlank { "default" }.map { ch ->
                if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_'
            }.joinToString("")
            File(parent, safeName).deleteRecursively()
        }
    }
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
    val source = if (script.mainFrameOnly) {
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
