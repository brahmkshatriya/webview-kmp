package dev.brahmkshatriya.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Android's framework WebView provider. No browser engine is packaged by this library. */
public object SystemWebViewBackend : WebViewBackendProvider {
    override val id: WebViewBackendId = WebViewBackendId.System
    override val displayName: String = "Android System WebView"
    override val capabilities: WebViewCapabilities
        get() = WebViewCapabilities.of(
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
            WebViewCapability.WebMessaging,
            *if (supportsProfiles()) {
                arrayOf(WebViewCapability.Profiles)
            } else {
                emptyArray()
            },
        )

    @SuppressLint("WebViewApiAvailability") // WebViewBackendProvider.availability() has no Context for WebViewCompat.getCurrentWebViewPackage(context)
    override fun availability(): WebViewBackendAvailability =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                if (WebView.getCurrentWebViewPackage() != null) {
                    WebViewBackendAvailability.Available
                } else {
                    WebViewBackendAvailability.Unavailable("Android System WebView is disabled or missing")
                }
            } catch (failure: Throwable) {
                WebViewBackendAvailability.Unavailable(
                    failure.message ?: "Android System WebView is unavailable",
                )
            }
        } else {
            WebViewBackendAvailability.Available
        }

    override fun create(config: WebViewConfig): WebViewController {
        require(config.profile == WebViewProfile.Default || supportsProfiles()) {
            "This Android System WebView does not support multiple profiles"
        }
        return SystemWebViewController(config)
    }

    override suspend fun clearData(profile: WebViewProfile) {
        when (profile) {
            WebViewProfile.Default -> onAndroidMain {
                clearAndroidCookieManagerSync(CookieManager.getInstance())
                runCatching { WebStorage.getInstance().deleteAllData() }
            }
            WebViewProfile.Ephemeral -> sweepAndroidEphemeralProfiles()
            is WebViewProfile.Persistent -> {
                if (!supportsProfiles()) return
                val androidName = profile.androidProfileName() ?: return
                onAndroidMain {
                    clearAndroidProfileDataSync(androidName)
                }
            }
        }
    }

    override suspend fun deleteProfile(profile: WebViewProfile) {
        clearData(profile)
        if (profile is WebViewProfile.Persistent && supportsProfiles()) {
            val androidName = profile.androidProfileName() ?: return
            onAndroidMain {
                runCatching { ProfileStore.getInstance().deleteProfile(androidName) }
            }
        }
    }

    private fun supportsProfiles(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
}

public fun platformBackendProviders(): List<WebViewBackendProvider> = listOf(SystemWebViewBackend)

/** Android controller backed by [android.webkit.WebView]. */
public class SystemWebViewController public constructor(
    private val config: WebViewConfig = WebViewConfig(),
) : WebViewController {
    private val mutableStates = MutableStateFlow(WebViewState())
    private val mutableMessages = MutableSharedFlow<WebViewMessage>(extraBufferCapacity = 64)
    private val pendingLock = Any()
    private val pendingCommands = mutableListOf<PendingCommand>()
    private val pendingAborts = ConcurrentHashMap<Long, () -> Unit>()
    private val requestSeq = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val androidProfileName: String? = config.profile.androidProfileName()
    private var profileCookieManager: CookieManager? = null
    @Volatile
    private var nativeView: WebView? = null
    private val closed = AtomicBoolean(false)

    private class PendingCommand(
        val execute: (WebView) -> Unit,
        val abort: () -> Unit = {},
    )

    override val backendId: WebViewBackendId = WebViewBackendId.System
    override val capabilities: WebViewCapabilities = SystemWebViewBackend.capabilities
    override val states: StateFlow<WebViewState> = mutableStates
    override val state: WebViewState
        get() = mutableStates.value
    override val messages: Flow<WebViewMessage> = mutableMessages
    override val profile: WebViewProfile = config.profile
    override val cookies: WebViewCookieStore =
        AndroidCookieStore(
            managerProvider = {
                if (config.profile == WebViewProfile.Default) {
                    CookieManager.getInstance()
                } else {
                    profileCookieManager
                }
            },
            isClosed = { closed.get() },
            registerAbort = ::registerPendingAbort,
        )

    init {
        config.initialUrl?.takeIf(String::isNotBlank)?.let { url ->
            val initialHeaders = config.initialHeaders.toMap()
            pendingCommands += PendingCommand(
                execute = { view ->
                    if (initialHeaders.isEmpty()) view.loadUrl(url) else view.loadUrl(url, initialHeaders)
                },
            )
        }
    }

    override fun loadUrl(url: String, headers: Map<String, String>) {
        require(url.isNotBlank()) { "URL must not be blank" }
        validateWebViewRequestHeaders(headers)
        val headerCopy = headers.toMap()
        withView { view ->
            if (headerCopy.isEmpty()) view.loadUrl(url) else view.loadUrl(url, headerCopy)
        }
    }

    override fun loadHtml(html: String, baseUrl: String?) {
        withView { view -> view.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null) }
    }

    override fun reload(): Unit = withView { it.reload() }

    override fun stopLoading(): Unit = withView { it.stopLoading() }

    override fun goBack(): Unit = withView { if (it.canGoBack()) it.goBack() }

    override fun goForward(): Unit = withView { if (it.canGoForward()) it.goForward() }

    override fun evaluateJavaScript(
        script: String,
        callback: (JavaScriptResult) -> Unit,
    ) {
        check(!closed.get()) { "WebViewController is closed" }
        val id = requestSeq.incrementAndGet()
        val invoked = AtomicBoolean(false)
        val complete: (JavaScriptResult) -> Unit = { result ->
            if (invoked.compareAndSet(false, true)) {
                pendingAborts.remove(id)
                callback(result)
            }
        }
        pendingAborts[id] = { complete(JavaScriptResult.Error("WebViewController is closed")) }
        if (closed.get()) {
            pendingAborts.remove(id)?.invoke()
            return
        }
        withView(
            onAbort = { pendingAborts.remove(id)?.invoke() },
        ) { view ->
            if (closed.get()) {
                complete(JavaScriptResult.Error("WebViewController is closed"))
                return@withView
            }
            view.evaluateJavascript(script) { value ->
                complete(JavaScriptResult.Value(value))
            }
        }
    }

    override fun postMessage(data: String) {
        val quoted = JSONObject.quote(data)
        withView { view ->
            view.evaluateJavascript(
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

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        drainPendingCommands()
        failAllPending()
        val view = nativeView
        nativeView = null
        if (view != null) {
            destroyView(view, deleteEphemeralProfile = config.profile == WebViewProfile.Ephemeral)
        } else if (config.profile == WebViewProfile.Ephemeral) {
            scheduleEphemeralProfileDeletion()
        }
    }

    override suspend fun clearData() {
        check(!closed.get()) { "WebViewController is closed" }
        try {
            cookies.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
        onAndroidMain(
            isClosed = { closed.get() },
            registerAbort = ::registerPendingAbort,
        ) {
            if (config.profile == WebViewProfile.Default) {
                clearAndroidCookieManagerSync(CookieManager.getInstance())
                runCatching { WebStorage.getInstance().deleteAllData() }
            } else if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) && androidProfileName != null) {
                clearAndroidProfileDataSync(androidProfileName)
            }
            runCatching { nativeView?.clearCache(true) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    internal fun attach(context: Context): WebView {
        check(!closed.get()) { "WebViewController is closed" }
        nativeView?.let { return it }

        if (config.profile == WebViewProfile.Ephemeral && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            sweepAndroidEphemeralProfilesSync(excludeProfileName = androidProfileName)
        }

        val view = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        androidProfileName?.let { profileName ->
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                WebViewCompat.setProfile(view, profileName)
                profileCookieManager = WebViewCompat.getProfile(view).cookieManager
            }
        }
        nativeView = view
        view.settings.javaScriptEnabled = config.javaScript == JavaScriptMode.Enabled
        view.settings.domStorageEnabled = true
        view.settings.useWideViewPort = true
        view.settings.loadWithOverviewMode = true
        view.settings.mediaPlaybackRequiresUserGesture = config.mediaPlaybackRequiresUserGesture
        runCatching {
            val cookieManager = profileCookieManager ?: CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(view, true)
        }
        when (val userAgent = config.userAgent) {
            UserAgent.Default -> Unit
            is UserAgent.Custom -> view.settings.userAgentString = userAgent.value
        }
        if (config.debugLogging) WebView.setWebContentsDebuggingEnabled(true)

        view.addJavascriptInterface(
            AndroidMessageBridge { data ->
                mutableMessages.tryEmit(WebViewMessage(data = data, url = state.url))
            },
            "webviewKmp",
        )

        view.webViewClient = createWebViewClient()
        view.webChromeClient = createWebChromeClient()

        val commands = synchronized(pendingLock) {
            val list = pendingCommands.toList()
            pendingCommands.clear()
            list
        }
        if (closed.get()) {
            commands.forEach { it.abort() }
            failAllPending()
            return view
        }
        commands.forEach { it.execute(view) }
        updateState(view)
        return view
    }

    internal fun detach(view: WebView) {
        if (nativeView !== view) return
        nativeView = null
        failAllPending()
        destroyView(view, deleteEphemeralProfile = false)
    }

    private fun destroyView(view: WebView, deleteEphemeralProfile: Boolean) {
        val destroy = {
            view.stopLoading()
            view.removeJavascriptInterface("webviewKmp")
            view.webChromeClient = null
            view.webViewClient = DetachedWebViewClient
            view.destroy()
            profileCookieManager = null
            if (deleteEphemeralProfile) scheduleEphemeralProfileDeletion()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) destroy() else mainHandler.post(destroy)
    }

    private fun scheduleEphemeralProfileDeletion(attempt: Int = 0) {
        val profileName = androidProfileName ?: return
        mainHandler.post {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return@post
            try {
                ProfileStore.getInstance().deleteProfile(profileName)
            } catch (failure: IllegalStateException) {
                if (attempt < EPHEMERAL_DELETE_BACKOFF_MS.size) {
                    mainHandler.postDelayed(
                        { scheduleEphemeralProfileDeletion(attempt + 1) },
                        EPHEMERAL_DELETE_BACKOFF_MS[attempt],
                    )
                } else {
                    runCatching { clearAndroidProfileDataSync(profileName) }
                    Log.w(TAG, "Could not delete ephemeral WebView profile $profileName", failure)
                }
            }
        }
    }

    private fun withView(
        onAbort: (() -> Unit)? = null,
        command: (WebView) -> Unit,
    ) {
        check(!closed.get()) { "WebViewController is closed" }
        val view = nativeView
        if (view == null) {
            synchronized(pendingLock) {
                pendingCommands += PendingCommand(command, onAbort ?: {})
            }
            if (closed.get()) {
                drainPendingCommands()
            }
            return
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (closed.get()) {
                onAbort?.invoke()
            } else {
                command(view)
            }
        } else {
            view.post {
                if (closed.get() || nativeView !== view) {
                    onAbort?.invoke()
                } else {
                    command(view)
                }
            }
        }
    }

    private fun registerPendingAbort(abort: () -> Unit): () -> Unit {
        val id = requestSeq.incrementAndGet()
        pendingAborts[id] = abort
        return { pendingAborts.remove(id) }
    }

    private fun drainPendingCommands() {
        val drained = synchronized(pendingLock) {
            val list = pendingCommands.toList()
            pendingCommands.clear()
            list
        }
        drained.forEach { it.abort() }
    }

    private fun failAllPending() {
        val keys = pendingAborts.keys.toList()
        for (key in keys) {
            pendingAborts.remove(key)?.invoke()
        }
    }

    @SuppressLint("MissingOnRenderProcessGone") // onRenderProcessGone is implemented; webkit 1.17.1 lint flags Kotlin ': WebViewClient()' super calls
    private fun createWebViewClient(): WebViewClient =
        object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean =
                handleNavigation(
                    view,
                    WebViewNavigationRequest(
                        url = request.url.toString(),
                        method = request.method,
                        isMainFrame = request.isForMainFrame,
                        isRedirect = request.isRedirect,
                        hasUserGesture = request.hasGesture(),
                        headers = request.requestHeaders?.toMap().orEmpty(),
                    ),
                )

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                updateState(view, url = url, loading = true, progress = 0f, error = null)
                injectScripts(view, WebViewUserScriptInjectionTime.DocumentStart)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                injectScripts(view, WebViewUserScriptInjectionTime.DocumentEnd)
                updateState(view, url = url, loading = false, progress = 1f)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    updateState(
                        view,
                        url = request.url.toString(),
                        error = error.description?.toString() ?: "WebView load failed",
                    )
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                val crashed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail.didCrash()
                val reason = if (crashed) {
                    "WebView render process crashed"
                } else {
                    "WebView render process was killed"
                }
                Log.w(TAG, reason)
                updateState(view, loading = false, error = reason)
                detach(view)
                return true
            }
        }

    internal fun handleNavigation(
        view: WebView,
        request: WebViewNavigationRequest,
    ): Boolean =
        when (config.navigationHandler?.decide(request) ?: WebViewNavigationDecision.Allow) {
            WebViewNavigationDecision.Allow -> false
            WebViewNavigationDecision.Cancel -> true
            WebViewNavigationDecision.OpenExternally -> {
                @Suppress("AndroidLintUseKtx") // core-ktx is not a dependency of webview-android
                val targetUri = Uri.parse(request.url)
                runCatching {
                    view.context.startActivity(
                        Intent(Intent.ACTION_VIEW, targetUri)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
                true
            }
        }

    internal fun injectScripts(
        view: WebView,
        injectionTime: WebViewUserScriptInjectionTime,
    ) {
        config.userScripts
            .asSequence()
            .filter { it.injectionTime == injectionTime }
            .forEach { script -> view.evaluateJavascript(script.source, null) }
    }

    private fun createWebChromeClient(): WebChromeClient =
        object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                updateState(view, progress = (newProgress / 100f).coerceIn(0f, 1f))
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                updateState(view, title = title)
            }
        }

    internal fun updateState(
        view: WebView,
        url: String? = view.url,
        title: String? = view.title,
        loading: Boolean = view.progress < 100,
        progress: Float = (view.progress / 100f).coerceIn(0f, 1f),
        error: String? = state.error,
    ) {
        mutableStates.value =
            WebViewState(
                url = url,
                title = title,
                isLoading = loading,
                progress = progress,
                canGoBack = view.canGoBack(),
                canGoForward = view.canGoForward(),
                error = error,
            )
    }

    private companion object {
        const val TAG: String = "webview-kmp"
    }
}

private const val EPHEMERAL_PROFILE_PREFIX: String = "webview-kmp-ephemeral-"
private val EPHEMERAL_DELETE_BACKOFF_MS: LongArray = longArrayOf(100L, 250L, 500L, 1000L, 1500L)
private val androidMainHandler: Handler = Handler(Looper.getMainLooper())

internal suspend fun <T> onAndroidMain(
    isClosed: () -> Boolean = { false },
    registerAbort: (() -> Unit) -> () -> Unit = { {} },
    block: () -> T,
): T = suspendCancellableCoroutine { continuation ->
    if (isClosed()) {
        if (continuation.isActive) {
            continuation.resumeWithException(IllegalStateException("WebViewController is closed"))
        }
        return@suspendCancellableCoroutine
    }
    val completed = AtomicBoolean(false)
    var unregister: () -> Unit = {}
    val finishError: (Throwable) -> Unit = { t ->
        if (completed.compareAndSet(false, true)) {
            unregister()
            if (continuation.isActive) continuation.resumeWithException(t)
        }
    }
    unregister = registerAbort {
        finishError(IllegalStateException("WebViewController is closed"))
    }
    continuation.invokeOnCancellation {
        completed.set(true)
        unregister()
    }
    if (isClosed()) {
        finishError(IllegalStateException("WebViewController is closed"))
        return@suspendCancellableCoroutine
    }
    val run = {
        if (isClosed()) {
            finishError(IllegalStateException("WebViewController is closed"))
        } else {
            try {
                val result = block()
                if (completed.compareAndSet(false, true)) {
                    unregister()
                    if (continuation.isActive) continuation.resume(result)
                }
            } catch (t: Throwable) {
                finishError(t)
            }
        }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) run() else androidMainHandler.post(run)
}

internal fun clearAndroidCookieManagerSync(manager: CookieManager) {
    runCatching {
        manager.removeAllCookies {
            runCatching { manager.flush() }
        }
    }
}

internal fun clearAndroidProfileDataSync(profileName: String) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
    runCatching {
        ProfileStore.getInstance().getProfile(profileName)?.let { profile ->
            clearAndroidCookieManagerSync(profile.cookieManager)
            runCatching { profile.webStorage.deleteAllData() }
        }
    }
}

internal fun sweepAndroidEphemeralProfilesSync(excludeProfileName: String? = null) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
    val store = runCatching { ProfileStore.getInstance() }.getOrNull() ?: return
    val names = runCatching { store.allProfileNames }.getOrNull().orEmpty()
    for (name in names) {
        if (!name.startsWith(EPHEMERAL_PROFILE_PREFIX) || name == excludeProfileName) continue
        runCatching { store.deleteProfile(name) }
    }
}

@SuppressLint("MissingOnRenderProcessGone") // onRenderProcessGone is implemented; webkit 1.17.1 lint flags Kotlin ': WebViewClient()' super calls
private object DetachedWebViewClient : WebViewClient() {
    override fun onRenderProcessGone(
        view: WebView,
        detail: RenderProcessGoneDetail,
    ): Boolean = true
}

internal suspend fun sweepAndroidEphemeralProfiles() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
    onAndroidMain {
        sweepAndroidEphemeralProfilesSync()
    }
}

internal fun WebViewProfile.androidProfileName(): String? =
    when (this) {
        WebViewProfile.Default -> null
        WebViewProfile.Ephemeral -> "$EPHEMERAL_PROFILE_PREFIX${UUID.randomUUID()}"
        is WebViewProfile.Persistent ->
            "webview-kmp-${UUID.nameUUIDFromBytes("persistent:$name".toByteArray())}"
    }

private class AndroidMessageBridge(
    private val onMessage: (String) -> Unit,
) {
    @JavascriptInterface
    fun postMessage(data: String): Unit = onMessage(data)
}

@Composable
public fun PlatformWebView(
    controller: WebViewController,
    modifier: Modifier,
) {
    val systemController =
        controller as? SystemWebViewController
            ?: error("The selected backend cannot be rendered by AndroidView")
    AndroidView(
        factory = systemController::attach,
        modifier = modifier,
        onRelease = systemController::detach,
    )
}
