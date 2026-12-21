@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.brahmkshatriya.webview

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AppKitInteropPlacement
import androidx.compose.ui.viewinterop.AppKitInteropProperties
import androidx.compose.ui.viewinterop.AppKitView
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.CoreGraphics.CGRectMake
import platform.Foundation.HTTPMethod
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSUUID
import platform.Foundation.NSURL
import platform.Foundation.allHTTPHeaderFields
import platform.Foundation.distantPast
import platform.Foundation.setValue
import platform.AppKit.NSWorkspace
import platform.WebKit.WKAudiovisualMediaTypeAll
import platform.WebKit.WKAudiovisualMediaTypeNone
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationAction
import platform.WebKit.WKNavigationActionPolicy
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKScriptMessage
import platform.WebKit.WKScriptMessageHandlerProtocol
import platform.WebKit.WKUserContentController
import platform.WebKit.WKUserScript
import platform.WebKit.WKUserScriptInjectionTime
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.NSObject

/** macOS system WebKit provider. The browser engine is supplied by macOS. */
public object SystemWebViewBackend : WebViewBackendProvider {
    override val id: WebViewBackendId = WebViewBackendId.System
    override val displayName: String = "macOS WKWebView"
    override val capabilities: WebViewCapabilities =
        WebViewCapabilities.of(
            WebViewCapability.CustomRequestHeaders,
            WebViewCapability.CustomUserAgent,
            WebViewCapability.JavaScriptEvaluation,
            WebViewCapability.CrossOriginJavaScriptEvaluation,
            WebViewCapability.NavigationState,
            WebViewCapability.LoadingProgress,
            WebViewCapability.JavaScriptControl,
            WebViewCapability.MediaPlaybackPolicy,
            WebViewCapability.Cookies,
            WebViewCapability.NavigationInterception,
            WebViewCapability.UserScripts,
            WebViewCapability.Profiles,
            WebViewCapability.WebMessaging,
        )

    override fun availability(): WebViewBackendAvailability = WebViewBackendAvailability.Available

    override fun create(config: WebViewConfig): WebViewController {
        require(config.profile !is WebViewProfile.Persistent || supportsPersistentAppleProfiles()) {
            "Named persistent WKWebView profiles require macOS 14 or newer"
        }
        return SystemWebViewController(config)
    }

    override suspend fun clearData(profile: WebViewProfile): Unit {
        when (profile) {
            WebViewProfile.Default -> clearAppleDataStore(WKWebsiteDataStore.defaultDataStore())
            WebViewProfile.Ephemeral -> Unit
            is WebViewProfile.Persistent -> {
                if (supportsPersistentAppleProfiles()) {
                    clearAppleDataStore(
                        WKWebsiteDataStore.dataStoreForIdentifier(appleProfileIdentifier(profile.name)),
                    )
                }
            }
        }
    }

    override suspend fun deleteProfile(profile: WebViewProfile): Unit {
        clearData(profile)
        if (profile is WebViewProfile.Persistent && supportsPersistentAppleProfiles()) {
            removeAppleDataStore(appleProfileIdentifier(profile.name))
        }
    }
}

public fun platformBackendProviders(): List<WebViewBackendProvider> = listOf(SystemWebViewBackend)

/** macOS controller backed by the system WebKit framework's [WKWebView]. */
public class SystemWebViewController public constructor(
    private val config: WebViewConfig = WebViewConfig(),
) : WebViewController {
    private val mutableStates = MutableStateFlow(WebViewState())
    private val mutableMessages = MutableSharedFlow<WebViewMessage>(extraBufferCapacity = 64)
    private val pendingCommands = AtomicReference<List<PendingCommand>>(emptyList())
    private val pendingAborts = AtomicReference<Map<Long, () -> Unit>>(emptyMap())
    private val requestSeq = AtomicLong(0L)
    private val navigationDelegate = NavigationDelegate(this)
    private val messageHandler = MessageHandler(this)
    @Volatile
    private var nativeView: WKWebView? = null
    private val closed = AtomicBoolean(false)

    private class PendingCommand(
        val execute: (WKWebView) -> Unit,
        val abort: () -> Unit = {},
    )
    private val websiteDataStore: WKWebsiteDataStore =
        when (val selectedProfile = config.profile) {
            WebViewProfile.Default -> WKWebsiteDataStore.defaultDataStore()
            WebViewProfile.Ephemeral -> WKWebsiteDataStore.nonPersistentDataStore()
            is WebViewProfile.Persistent ->
                WKWebsiteDataStore.dataStoreForIdentifier(appleProfileIdentifier(selectedProfile.name))
        }

    override val backendId: WebViewBackendId = WebViewBackendId.System
    override val capabilities: WebViewCapabilities = SystemWebViewBackend.capabilities
    override val states: StateFlow<WebViewState> = mutableStates
    override val messages: Flow<WebViewMessage> = mutableMessages
    override val state: WebViewState
        get() = mutableStates.value
    override val profile: WebViewProfile = config.profile
    override val cookies: WebViewCookieStore =
        AppleCookieStore(
            store = websiteDataStore.httpCookieStore,
            isClosed = { closed.load() },
            registerAbort = ::registerPendingAbort,
        )

    init {
        config.initialUrl?.takeIf(String::isNotBlank)?.let { url ->
            val initialHeaders = config.initialHeaders.toMap()
            enqueuePendingCommand(
                PendingCommand(
                    execute = { view ->
                        mutableStates.value =
                            state.copy(url = url, isLoading = true, progress = 0f, error = null)
                        view.loadRequest(request(url, initialHeaders))
                    },
                ),
            )
        }
    }

    override fun loadUrl(url: String, headers: Map<String, String>): Unit {
        require(url.isNotBlank()) { "URL must not be blank" }
        validateWebViewRequestHeaders(headers)
        val headerCopy = headers.toMap()
        withView { view ->
            mutableStates.value =
                state.copy(url = url, isLoading = true, progress = 0f, error = null)
            view.loadRequest(request(url, headerCopy))
        }
    }

    override fun loadHtml(html: String, baseUrl: String?): Unit {
        withView { view ->
            val base = baseUrl?.takeIf(String::isNotBlank)?.let(NSURL::URLWithString)
            mutableStates.value =
                state.copy(url = baseUrl, isLoading = true, progress = 0f, error = null)
            view.loadHTMLString(html, baseURL = base)
        }
    }

    override fun reload(): Unit {
        withView { view ->
            mutableStates.value = state.copy(isLoading = true, progress = 0f, error = null)
            view.reload()
        }
    }

    override fun stopLoading(): Unit {
        withView { view ->
            view.stopLoading()
            refreshState(view)
        }
    }

    override fun goBack(): Unit {
        withView { view ->
            if (view.canGoBack) {
                mutableStates.value = state.copy(isLoading = true, progress = 0f, error = null)
                view.goBack()
            }
        }
    }

    override fun goForward(): Unit {
        withView { view ->
            if (view.canGoForward) {
                mutableStates.value = state.copy(isLoading = true, progress = 0f, error = null)
                view.goForward()
            }
        }
    }

    override fun evaluateJavaScript(
        script: String,
        callback: (JavaScriptResult) -> Unit,
    ): Unit {
        check(!closed.load()) { "WebViewController is closed" }
        val id = requestSeq.incrementAndFetch()
        val completed = AtomicBoolean(false)
        val complete: (JavaScriptResult) -> Unit = { result ->
            if (completed.compareAndSet(false, true)) {
                unregisterPendingAbort(id)
                callback(result)
            }
        }
        registerPendingAbort(id) {
            complete(JavaScriptResult.Error("WebViewController is closed"))
        }
        if (closed.load()) {
            unregisterPendingAbort(id)?.invoke()
            return
        }
        withView(
            onAbort = { unregisterPendingAbort(id)?.invoke() },
        ) { view ->
            if (closed.load()) {
                complete(JavaScriptResult.Error("WebViewController is closed"))
                return@withView
            }
            view.evaluateJavaScript(script) { result, error ->
                if (error != null) {
                    complete(JavaScriptResult.Error(error.localizedDescription))
                } else {
                    complete(JavaScriptResult.Value(result?.toString()))
                }
            }
        }
    }

    override fun postMessage(data: String): Unit {
        val quoted = quoteJavaScriptString(data)
        withView { view ->
            view.evaluateJavaScript(
                """
                (() => {
                    const event = new MessageEvent('message', { data: $quoted });
                    if (window.webviewKmp && typeof window.webviewKmp.onmessage === 'function') {
                        window.webviewKmp.onmessage(event);
                    }
                    window.dispatchEvent(new MessageEvent('webview-kmp-message', { data: $quoted }));
                })();
                """.trimIndent(),
                null,
            )
        }
    }

    override fun close(): Unit {
        if (!closed.compareAndSet(false, true)) return
        drainPendingCommands()
        failAllPending()
        nativeView?.configuration?.userContentController?.removeScriptMessageHandlerForName("webviewKmp")
        nativeView?.navigationDelegate = null
        nativeView?.stopLoading()
        nativeView = null
    }

    internal fun attach(): WKWebView {
        check(!closed.load()) { "WebViewController is closed" }
        nativeView?.let { return it }

        val configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = websiteDataStore
        configuration.defaultWebpagePreferences.allowsContentJavaScript =
            config.javaScript == JavaScriptMode.Enabled
        configuration.mediaTypesRequiringUserActionForPlayback =
            if (config.mediaPlaybackRequiresUserGesture) {
                WKAudiovisualMediaTypeAll
            } else {
                WKAudiovisualMediaTypeNone
            }
        configuration.userContentController.addScriptMessageHandler(messageHandler, name = "webviewKmp")
        configuration.userContentController.addUserScript(
            WKUserScript(
                source = webViewKmpBridgeScript(),
                injectionTime = WKUserScriptInjectionTime.WKUserScriptInjectionTimeAtDocumentStart,
                forMainFrameOnly = false,
            ),
        )
        config.userScripts.forEach { script ->
            configuration.userContentController.addUserScript(
                WKUserScript(
                    source = script.source,
                    injectionTime = script.injectionTime.toWkInjectionTime(),
                    forMainFrameOnly = script.mainFrameOnly,
                ),
            )
        }

        val view =
            WKWebView(
                frame = CGRectMake(0.0, 0.0, 0.0, 0.0),
                configuration = configuration,
            )
        nativeView = view
        view.navigationDelegate = navigationDelegate
        when (val userAgent = config.userAgent) {
            UserAgent.Default -> Unit
            is UserAgent.Custom -> view.customUserAgent = userAgent.value
        }

        val commands = pendingCommands.exchange(emptyList())
        if (closed.load()) {
            commands.forEach { it.abort() }
            failAllPending()
            return view
        }
        commands.forEach { command -> command.execute(view) }
        refreshState(view)
        return view
    }

    internal fun detach(view: WKWebView): Unit {
        if (nativeView !== view) return
        view.configuration.userContentController.removeScriptMessageHandlerForName("webviewKmp")
        view.navigationDelegate = null
        view.stopLoading()
        nativeView = null
        failAllPending()
    }

    internal fun refreshState(
        view: WKWebView,
        error: String? = state.error,
        progress: Float = view.estimatedProgress.toFloat().coerceIn(0f, 1f),
    ): Unit {
        mutableStates.value =
            WebViewState(
                url = view.URL?.absoluteString,
                title = view.title,
                isLoading = view.loading,
                progress = progress,
                canGoBack = view.canGoBack,
                canGoForward = view.canGoForward,
                error = error,
            )
    }

    internal fun decideNavigation(action: WKNavigationAction): WebViewNavigationDecision {
        val url = action.request.URL?.absoluteString ?: return WebViewNavigationDecision.Allow
        val requestHeaders =
            action.request.allHTTPHeaderFields
                .orEmpty()
                .entries
                .mapNotNull { (key, value) ->
                    val name = key as? String ?: return@mapNotNull null
                    val headerValue = value as? String ?: return@mapNotNull null
                    name to headerValue
                }
                .toMap()
        val request =
            WebViewNavigationRequest(
                url = url,
                method = action.request.HTTPMethod ?: "GET",
                isMainFrame = action.targetFrame?.mainFrame ?: true,
                headers = requestHeaders,
            )
        return config.navigationHandler?.decide(request) ?: WebViewNavigationDecision.Allow
    }

    internal fun openExternally(url: String): Unit {
        val target = NSURL.URLWithString(url) ?: return
        NSWorkspace.sharedWorkspace.openURL(target)
    }

    internal fun receiveMessage(data: String): Unit {
        mutableMessages.tryEmit(WebViewMessage(data = data, url = state.url))
    }

    private fun withView(
        onAbort: () -> Unit = {},
        command: (WKWebView) -> Unit,
    ): Unit {
        check(!closed.load()) { "WebViewController is closed" }
        val view = nativeView
        if (view == null) {
            enqueuePendingCommand(PendingCommand(command, onAbort))
            if (closed.load()) {
                drainPendingCommands()
            }
        } else {
            command(view)
        }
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

    private fun registerPendingAbort(abort: () -> Unit): () -> Unit {
        val id = requestSeq.incrementAndFetch()
        registerPendingAbort(id, abort)
        return { unregisterPendingAbort(id) }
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

    private fun request(url: String, headers: Map<String, String>): NSMutableURLRequest {
        val nsUrl = NSURL.URLWithString(url) ?: error("Invalid URL: $url")
        return NSMutableURLRequest.requestWithURL(nsUrl).apply {
            headers.forEach { (key, value) -> setValue(value, key) }
        }
    }

    private fun WebViewUserScriptInjectionTime.toWkInjectionTime(): WKUserScriptInjectionTime =
        when (this) {
            WebViewUserScriptInjectionTime.DocumentStart ->
                WKUserScriptInjectionTime.WKUserScriptInjectionTimeAtDocumentStart
            WebViewUserScriptInjectionTime.DocumentEnd ->
                WKUserScriptInjectionTime.WKUserScriptInjectionTimeAtDocumentEnd
        }

    override suspend fun clearData(): Unit {
        check(!closed.load()) { "WebViewController is closed" }
        try {
            cookies.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
        clearAppleDataStore(
            store = websiteDataStore,
            isClosed = { closed.load() },
            registerAbort = ::registerPendingAbort,
        )
    }
}

private suspend fun clearAppleDataStore(
    store: WKWebsiteDataStore,
    isClosed: () -> Boolean = { false },
    registerAbort: (() -> Unit) -> () -> Unit = { {} },
): Unit =
    suspendCancellableCoroutine { continuation ->
        if (isClosed()) {
            if (continuation.isActive) {
                continuation.resumeWithException(IllegalStateException("WebViewController is closed"))
            }
            return@suspendCancellableCoroutine
        }
        val completed = AtomicBoolean(false)
        var unregister: () -> Unit = {}
        val finishError: (Throwable) -> Unit = { error ->
            if (completed.compareAndSet(false, true)) {
                unregister()
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }
        unregister = registerAbort {
            finishError(IllegalStateException("WebViewController is closed"))
        }
        continuation.invokeOnCancellation {
            completed.store(true)
            unregister()
        }
        if (isClosed()) {
            finishError(IllegalStateException("WebViewController is closed"))
            return@suspendCancellableCoroutine
        }
        store.removeDataOfTypes(
            WKWebsiteDataStore.allWebsiteDataTypes(),
            modifiedSince = NSDate.distantPast,
        ) {
            if (completed.compareAndSet(false, true)) {
                unregister()
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
    }

private suspend fun removeAppleDataStore(identifier: NSUUID): Unit =
    suspendCancellableCoroutine { continuation ->
        WKWebsiteDataStore.removeDataStoreForIdentifier(identifier) { _ ->
            if (continuation.isActive) continuation.resume(Unit)
        }
    }

private fun supportsPersistentAppleProfiles(): Boolean =
    NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion >= 14 }

private fun appleProfileIdentifier(name: String): NSUUID {
    var high = 0xcbf29ce484222325uL
    var low = 0x84222325cbf29ce4uL
    name.encodeToByteArray().forEachIndexed { index, byte ->
        val value = byte.toUByte().toULong()
        high = (high xor value) * 0x100000001b3uL
        low = (low xor (value + index.toULong())) * 0x100000001b3uL
    }
    // Mark the custom deterministic identifier as UUID version 8 / RFC 4122 variant.
    high = (high and 0xffffffffffff0fffuL) or 0x0000000000008000uL
    low = (low and 0x3fffffffffffffffuL) or 0x8000000000000000uL
    val hex = high.toString(16).padStart(16, '0') + low.toString(16).padStart(16, '0')
    val uuid = buildString(36) {
        append(hex, 0, 8); append('-')
        append(hex, 8, 12); append('-')
        append(hex, 12, 16); append('-')
        append(hex, 16, 20); append('-')
        append(hex, 20, 32)
    }
    return requireNotNull(NSUUID(uUIDString = uuid)) { "Could not create WebKit profile identifier" }
}

private class MessageHandler(
    private val controller: SystemWebViewController,
) : NSObject(), WKScriptMessageHandlerProtocol {
    override fun userContentController(
        userContentController: WKUserContentController,
        didReceiveScriptMessage: WKScriptMessage,
    ): Unit {
        controller.receiveMessage(didReceiveScriptMessage.body.toString())
    }
}

private fun webViewKmpBridgeScript(): String =
    """
    (() => {
        const nativeBridge = window.webkit?.messageHandlers?.webviewKmp;
        if (!nativeBridge) return;
        window.webviewKmp = window.webviewKmp || {};
        window.webviewKmp.postMessage = data => nativeBridge.postMessage(String(data));
    })();
    """.trimIndent()

private fun quoteJavaScriptString(value: String): String =
    buildString(value.length + 2) {
        append('"')
        value.forEach { character ->
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(character)
            }
        }
        append('"')
    }

private class NavigationDelegate(
    private val controller: SystemWebViewController,
) : NSObject(), WKNavigationDelegateProtocol {
    @ObjCSignatureOverride
    override fun webView(
        webView: WKWebView,
        decidePolicyForNavigationAction: WKNavigationAction,
        decisionHandler: (WKNavigationActionPolicy) -> Unit,
    ): Unit {
        when (controller.decideNavigation(decidePolicyForNavigationAction)) {
            WebViewNavigationDecision.Allow ->
                decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyAllow)
            WebViewNavigationDecision.Cancel ->
                decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
            WebViewNavigationDecision.OpenExternally -> {
                decidePolicyForNavigationAction.request.URL?.absoluteString?.let(controller::openExternally)
                decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
            }
        }
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didStartProvisionalNavigation: WKNavigation?): Unit {
        controller.refreshState(webView, error = null, progress = 0f)
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didReceiveServerRedirectForProvisionalNavigation: WKNavigation?): Unit {
        controller.refreshState(webView, error = null)
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didCommitNavigation: WKNavigation?): Unit {
        controller.refreshState(webView, error = null)
    }

    @ObjCSignatureOverride
    override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?): Unit {
        controller.refreshState(webView, error = null, progress = 1f)
    }

    @ObjCSignatureOverride
    override fun webView(
        webView: WKWebView,
        didFailNavigation: WKNavigation?,
        withError: NSError,
    ): Unit {
        controller.refreshState(webView, error = withError.localizedDescription)
    }

    @ObjCSignatureOverride
    override fun webView(
        webView: WKWebView,
        didFailProvisionalNavigation: WKNavigation?,
        withError: NSError,
    ): Unit {
        controller.refreshState(webView, error = withError.localizedDescription)
    }
}

@Composable
public fun PlatformWebView(
    controller: WebViewController,
    modifier: Modifier,
): Unit {
    val systemController =
        controller as? SystemWebViewController
            ?: error("The selected backend cannot be rendered by AppKitView")
    AppKitView(
        factory = systemController::attach,
        modifier = modifier,
        onRelease = systemController::detach,
        properties =
            AppKitInteropProperties(
                placement = AppKitInteropPlacement.Background,
                isInteractive = true,
                clipToBounds = true,
            ),
    )
}
