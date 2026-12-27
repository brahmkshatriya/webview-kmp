@file:Suppress("OPT_IN_USAGE", "OPT_IN_USAGE_ERROR")
@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package dev.brahmkshatriya.webview

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.brahmkshatriya.wayland.appview.WaylandAppView as EmbeddedWaylandAppView
import dev.brahmkshatriya.wayland.appview.WaylandAppViewController
import dev.brahmkshatriya.wayland.appview.WaylandAppViewStatus
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import platform.posix.X_OK
import platform.posix.access
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.system

internal enum class LinuxBrowserFamily {
    Chromium,
    Firefox,
}

internal data class LinuxBrowser(
    val family: LinuxBrowserFamily,
    val executable: String,
)

internal val chromiumExecutableNames =
    listOf(
        "google-chrome-stable",
        "google-chrome",
        "google-chrome-beta",
        "google-chrome-unstable",
        "chromium",
        "chromium-browser",
        "chromium-freeworld",
        "chromium-snapshot",
        "chromium-dev",
        "brave-browser",
        "brave-browser-stable",
        "brave",
        "brave-browser-beta",
        "brave-browser-nightly",
        "microsoft-edge-stable",
        "microsoft-edge",
        "microsoft-edge-beta",
        "microsoft-edge-dev",
        "vivaldi-stable",
        "vivaldi",
        "vivaldi-snapshot",
        "ungoogled-chromium",
        "helium-browser",
        "thorium-browser",
        "cromite",
        "cromite-browser",
        "iridium-browser",
        "trivalent",
        "opera",
        "opera-beta",
        "opera-developer",
        "yandex-browser-stable",
        "yandex-browser",
        "yandex-browser-beta",
        "flashpeak-slimjet",
        "slimjet",
        "iron-browser",
        "naver-whale-stable",
        "naver-whale",
        "sidekick-browser-stable",
        "sidekick-browser",
        "ulaa-browser",
        "wavebox",
    )

internal val firefoxExecutableNames =
    listOf(
        "firefox",
        "firefox-esr",
        "firefox-beta",
        "firefox-developer-edition",
        "firefox-nightly",
        "firefox-bin",
        "firefox-esr-bin",
        "firefox-developer-edition-bin",
        "firefox-nightly-bin",
        "librewolf",
        "librewolf-bin",
        "floorp",
        "floorp-bin",
        "waterfox",
        "waterfox-current",
        "waterfox-g",
        "waterfox-bin",
        "zen-browser",
        "zen",
        "zen-twilight",
        "zen-browser-bin",
        "cachy-browser",
        "firedragon",
        "mercury-browser",
        "mullvad-browser",
        "mullvad-browser-bin",
        "icecat",
        "iceweasel",
        "abrowser",
    )

/** A host-installed Chromium-family browser embedded through Wayland AppView. */
public object ChromiumWebViewBackend : WebViewBackendProvider {
    override val id: WebViewBackendId = WebViewBackendId.Chromium
    override val displayName: String = "Chromium browser (Wayland AppView)"
    override val capabilities: WebViewCapabilities =
        WebViewCapabilities.of(
            WebViewCapability.CustomRequestHeaders,
            WebViewCapability.CustomUserAgent,
            WebViewCapability.JavaScriptEvaluation,
            WebViewCapability.CrossOriginJavaScriptEvaluation,
            WebViewCapability.NavigationState,
            WebViewCapability.LoadingProgress,
            WebViewCapability.MediaPlaybackPolicy,
            WebViewCapability.Cookies,
            WebViewCapability.UserScripts,
            WebViewCapability.Profiles,
            WebViewCapability.WebMessaging,
        )

    override fun availability(): WebViewBackendAvailability =
        browserAvailability(findBrowser(LinuxBrowserFamily.Chromium), "Chromium-family")

    override fun create(config: WebViewConfig): WebViewController =
        BrowserAppViewController(
            backendId = id,
            browser = requireNotNull(findBrowser(LinuxBrowserFamily.Chromium)) {
                "No supported Chromium-family browser executable was found on PATH"
            },
            config = config.also {
                require(it.javaScript == JavaScriptMode.Enabled) {
                    "JavaScript-disabled mode is not supported by the Chromium AppView backend"
                }
                require(it.navigationHandler == null) {
                    "Navigation interception is not supported by the Chromium AppView backend; use the WPE system backend"
                }
            },
        )

    override suspend fun deleteProfile(profile: WebViewProfile) {
        if (profile is WebViewProfile.Persistent) {
            system("rm -rf -- ${shellQuote(profileDirectory(LinuxBrowserFamily.Chromium, profile))}")
        }
    }
}

/** A host-installed Firefox-family browser embedded through Wayland AppView. */
public object FirefoxWebViewBackend : WebViewBackendProvider {
    override val id: WebViewBackendId = WebViewBackendId.Firefox
    override val displayName: String = "Firefox browser (Wayland AppView)"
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
            WebViewCapability.UserScripts,
            WebViewCapability.Profiles,
            WebViewCapability.WebMessaging,
        )

    override fun availability(): WebViewBackendAvailability =
        browserAvailability(findBrowser(LinuxBrowserFamily.Firefox), "Firefox-family")

    override fun create(config: WebViewConfig): WebViewController =
        BrowserAppViewController(
            backendId = id,
            browser = requireNotNull(findBrowser(LinuxBrowserFamily.Firefox)) {
                "No supported Firefox-family browser executable was found on PATH"
            },
            config = config.also {
                require(it.navigationHandler == null) {
                    "Navigation interception is not supported by the Firefox AppView backend; use the WPE system backend"
                }
            },
        )

    override suspend fun deleteProfile(profile: WebViewProfile) {
        if (profile is WebViewProfile.Persistent) {
            system("rm -rf -- ${shellQuote(profileDirectory(LinuxBrowserFamily.Firefox, profile))}")
        }
    }
}

internal class BrowserAppViewController(
    override val backendId: WebViewBackendId,
    private val browser: LinuxBrowser,
    private val config: WebViewConfig,
) : WebViewController {
    private val appView = WaylandAppViewController()
    private val profileDirectory = profileDirectory(browser.family, config.profile)
    private val deleteProfileOnClose = config.profile !is WebViewProfile.Persistent
    private val remoteDebuggingPort = allocateLoopbackPort()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sessionReady = CompletableDeferred<BrowserPageSession>()
    private val mutableStates = MutableStateFlow(WebViewState())
    private val mutableMessages = MutableSharedFlow<WebViewMessage>(extraBufferCapacity = 64)
    private val messagingRequested = AtomicBoolean(config.userScripts.isNotEmpty())
    private val pageSessionRef = AtomicReference<BrowserPageSession?>(null)
    private val closed = AtomicBoolean(false)
    private val commandChannel = Channel<BrowserCommand>(Channel.UNLIMITED)

    private sealed interface BrowserCommand {
        class PageOperation(
            val operation: suspend BrowserPageSession.() -> Unit,
        ) : BrowserCommand

        class EvaluateJavaScript(
            val script: String,
            val callback: (JavaScriptResult) -> Unit,
        ) : BrowserCommand
    }

    override val capabilities: WebViewCapabilities =
        when (browser.family) {
            LinuxBrowserFamily.Chromium -> ChromiumWebViewBackend.capabilities
            LinuxBrowserFamily.Firefox -> FirefoxWebViewBackend.capabilities
        }
    override val states: StateFlow<WebViewState> = mutableStates
    override val state: WebViewState
        get() = mutableStates.value
    override val messages: Flow<WebViewMessage> = mutableMessages
    override val profile: WebViewProfile = config.profile
    override val cookies: WebViewCookieStore = object : WebViewCookieStore {
        override suspend fun get(url: String): List<WebViewCookie> =
            currentSession().getCookies(url)

        override suspend fun set(url: String, cookie: WebViewCookie) {
            currentSession().setCookie(url, cookie)
        }

        override suspend fun delete(url: String, cookie: WebViewCookie) {
            currentSession().deleteCookie(url, cookie)
        }

        override suspend fun clear() {
            currentSession().clearCookies()
        }
    }

    internal val embeddedController: WaylandAppViewController
        get() = appView

    init {
        check(system("mkdir -p -- ${shellQuote(profileDirectory)}") == 0) {
            "Could not create browser profile directory $profileDirectory"
        }
        configureProfile()
        val initialUrl = config.initialUrl ?: initialBrowserUrl(browser.family)
        val initialHeaders =
            if (config.initialUrl != null) config.initialHeaders.toMap() else emptyMap()
        mutableStates.value = WebViewState(url = initialUrl, isLoading = true)
        startCommandActor()
        observeMessageSubscribers()
        if (!appView.launch(browserCommand())) {
            val failure = IllegalStateException(appView.error ?: "Failed to launch ${browser.executable}")
            mutableStates.value = mutableStates.value.copy(isLoading = false, error = failure.message)
            sessionReady.completeExceptionally(failure)
        } else {
            scope.launch { connectAndMonitorSession(initialUrl, initialHeaders) }
        }
    }

    private suspend fun connectAndMonitorSession(
        initialUrl: String,
        initialHeaders: Map<String, String>,
    ) {
        try {
            val session = connectBrowserSession()
            if (closed.load()) {
                runCatching { session.close() }
                return
            }
            initializeSession(session, initialUrl, initialHeaders)
            if (closed.load() || !pageSessionRef.compareAndSet(null, session)) {
                runCatching { session.close() }
                return
            }
            if (closed.load()) {
                pageSessionRef.exchange(null)?.let { runCatching { it.close() } }
                return
            }
            sessionReady.complete(session)
            pollSessionState(session)
        } catch (e: CancellationException) {
            if (!sessionReady.isCompleted) sessionReady.cancel(e)
            throw e
        } catch (failure: Throwable) {
            if (!sessionReady.isCompleted) sessionReady.completeExceptionally(failure)
            if (!closed.load()) {
                mutableStates.value =
                    mutableStates.value.copy(
                        isLoading = false,
                        error = failure.message ?: "Browser page controller failed",
                    )
            }
        }
    }

    private suspend fun currentSession(): BrowserPageSession =
        pageSessionRef.load() ?: sessionReady.await()

    private suspend fun connectBrowserSession(
        expectedUrl: String? = initialBrowserUrl(browser.family),
        maxAttempts: Int = 160,
    ): BrowserPageSession {
        val onMessage: (String) -> Unit = { payload ->
            mutableMessages.tryEmit(WebViewMessage(data = payload, url = mutableStates.value.url))
        }
        return when (browser.family) {
            LinuxBrowserFamily.Chromium ->
                connectChromiumPageSession(remoteDebuggingPort, expectedUrl, maxAttempts, onMessage)
            LinuxBrowserFamily.Firefox ->
                connectFirefoxPageSession(remoteDebuggingPort, expectedUrl, maxAttempts, onMessage)
        }
    }

    private fun observeMessageSubscribers() {
        scope.launch {
            mutableMessages.subscriptionCount.collect { count ->
                if (count > 0 && messagingRequested.compareAndSet(false, true)) {
                    submit { enableMessaging() }
                }
            }
        }
    }

    private suspend fun initializeSession(
        session: BrowserPageSession,
        initialUrl: String,
        initialHeaders: Map<String, String>,
    ) {
        try {
            if (messagingRequested.load() || mutableMessages.subscriptionCount.value > 0) {
                messagingRequested.store(true)
                session.enableMessaging()
            }
            session.installUserScripts(config.userScripts)
            session.initialize(initialUrl, initialHeaders)
        } catch (failure: Throwable) {
            runCatching { session.close() }
            throw failure
        }
    }

    private suspend fun pollSessionState(initialSession: BrowserPageSession) {
        var activeSession = initialSession
        var consecutiveFailures = 0
        while (!closed.load()) {
            val failure = tryRefreshFromSession(activeSession)
            if (failure == null) {
                consecutiveFailures = 0
                delay(100.milliseconds)
                continue
            }
            consecutiveFailures += 1
            val shouldReconnect = failure is BrowserTransportException || consecutiveFailures >= 5
            val reconnected = if (shouldReconnect) reconnectSession(activeSession) else null
            if (reconnected != null) {
                activeSession = reconnected
                consecutiveFailures = 0
                continue
            }
            delay(100.milliseconds)
        }
    }

    private suspend fun tryRefreshFromSession(session: BrowserPageSession): Throwable? =
        try {
            refreshFromSession(session)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Throwable) {
            failure
        }

    private suspend fun reconnectSession(previous: BrowserPageSession): BrowserPageSession? {
        if (closed.load()) return null
        val next =
            try {
                connectBrowserSession(expectedUrl = mutableStates.value.url, maxAttempts = 40)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return null
            }
        if (closed.load()) {
            runCatching { next.close() }
            return null
        }
        try {
            if (messagingRequested.load() || mutableMessages.subscriptionCount.value > 0) {
                messagingRequested.store(true)
                next.enableMessaging()
            }
            next.installUserScripts(config.userScripts)
        } catch (e: CancellationException) {
            runCatching { next.close() }
            throw e
        } catch (_: Throwable) {
            runCatching { next.close() }
            return null
        }
        val displaced = pageSessionRef.exchange(next)
        if (displaced != null && displaced !== next) {
            runCatching { displaced.close() }
        } else if (previous !== next) {
            runCatching { previous.close() }
        }
        if (closed.load()) {
            pageSessionRef.exchange(null)?.let { runCatching { it.close() } }
            return null
        }
        return next
    }

    override fun loadUrl(url: String, headers: Map<String, String>) {
        checkOpen()
        require(url.isNotBlank()) { "URL must not be blank" }
        validateWebViewRequestHeaders(headers)
        val headerCopy = headers.toMap()
        mutableStates.value = mutableStates.value.copy(url = url, isLoading = true, progress = 0f, error = null)
        submit { navigate(url, headerCopy) }
    }

    override fun loadHtml(html: String, baseUrl: String?) {
        checkOpen()
        val page = "$profileDirectory/webview-kmp-page.html"
        val base = baseUrl?.let { "<base href=\"${escapeHtmlAttribute(it)}\">" }.orEmpty()
        writeTextFile(page, base + html)
        loadUrl("file://$page")
    }

    override fun reload() {
        checkOpen()
        mutableStates.value = mutableStates.value.copy(isLoading = true, progress = 0f, error = null)
        submit { reload() }
    }

    override fun stopLoading() {
        checkOpen()
        submit { stopLoading() }
    }

    override fun goBack() {
        checkOpen()
        mutableStates.value = mutableStates.value.copy(isLoading = true, progress = 0f, error = null)
        submit { goBack() }
    }

    override fun goForward() {
        checkOpen()
        mutableStates.value = mutableStates.value.copy(isLoading = true, progress = 0f, error = null)
        submit { goForward() }
    }

    override fun evaluateJavaScript(
        script: String,
        callback: (JavaScriptResult) -> Unit,
    ) {
        checkOpen()
        val result = commandChannel.trySend(BrowserCommand.EvaluateJavaScript(script, callback))
        if (result.isFailure) {
            callback(JavaScriptResult.Error("WebViewController is closed"))
        }
    }

    override fun postMessage(data: String) {
        checkOpen()
        submit { postMessage(data) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        commandChannel.close()
        drainPendingCommands()
        sessionReady.completeExceptionally(IllegalStateException("WebViewController is closed"))
        scope.cancel()
        pageSessionRef.exchange(null)?.let { runCatching { it.close() } }
        appView.close()
        if (deleteProfileOnClose) system("rm -rf -- ${shellQuote(profileDirectory)}")
    }

    internal fun updateStatus(status: WaylandAppViewStatus) {
        if (closed.load()) return
        val previous = mutableStates.value
        val next = if (pageSessionRef.load() == null) {
            previous.copy(
                title = status.title.takeIf(String::isNotBlank) ?: previous.title,
                isLoading = !status.isMapped && status.processId != null,
                progress = if (status.isMapped) 0.5f else 0f,
                error = status.error ?: previous.error,
            )
        } else {
            previous.copy(error = status.error ?: previous.error)
        }
        if (next != previous) mutableStates.value = next
    }

    private fun startCommandActor() {
        scope.launch {
            for (command in commandChannel) {
                when (command) {
                    is BrowserCommand.PageOperation -> handlePageOperation(command)
                    is BrowserCommand.EvaluateJavaScript -> handleEvaluateJavaScript(command)
                }
            }
        }
    }

    private suspend fun handlePageOperation(command: BrowserCommand.PageOperation) {
        try {
            if (closed.load()) return
            val session = currentSession()
            if (closed.load()) return
            command.operation(session)
            tryRefreshFromSession(session)
        } catch (e: CancellationException) {
            throw e
        } catch (failure: Throwable) {
            if (!closed.load()) {
                mutableStates.value =
                    mutableStates.value.copy(
                        isLoading = false,
                        error = failure.message ?: "Browser page command failed",
                    )
            }
        }
    }

    private suspend fun handleEvaluateJavaScript(command: BrowserCommand.EvaluateJavaScript) {
        val result =
            try {
                if (closed.load()) {
                    JavaScriptResult.Error("WebViewController is closed")
                } else {
                    currentSession().evaluateJavaScript(command.script)
                }
            } catch (e: CancellationException) {
                command.callback(JavaScriptResult.Error("WebViewController is closed"))
                throw e
            } catch (failure: Throwable) {
                if (closed.load()) {
                    JavaScriptResult.Error("WebViewController is closed")
                } else {
                    JavaScriptResult.Error(failure.message ?: "JavaScript evaluation failed")
                }
            }
        command.callback(result)
    }

    private fun drainPendingCommands() {
        while (true) {
            val command = commandChannel.tryReceive().getOrNull() ?: break
            if (command is BrowserCommand.EvaluateJavaScript) {
                command.callback(JavaScriptResult.Error("WebViewController is closed"))
            }
        }
    }

    private fun submit(operation: suspend BrowserPageSession.() -> Unit) {
        commandChannel.trySend(BrowserCommand.PageOperation(operation))
    }

    private suspend fun refreshFromSession(session: BrowserPageSession) {
        val snapshot = session.snapshot()
        val previous = mutableStates.value
        val next =
            previous.copy(
                url = snapshot.url ?: previous.url,
                title = snapshot.title ?: previous.title,
                isLoading = snapshot.isLoading,
                progress = snapshot.progress,
                canGoBack = snapshot.canGoBack,
                canGoForward = snapshot.canGoForward,
                error = null,
            )
        if (next != previous) mutableStates.value = next
    }

    private fun browserCommand(): String =
        when (browser.family) {
            LinuxBrowserFamily.Chromium ->
                buildList {
                    add(shellQuote(browser.executable))
                    add("--ozone-platform=wayland")
                    add("--no-first-run")
                    add("--no-default-browser-check")
                    add("--disable-session-crashed-bubble")
                    add("--disable-features=UsePortalFilePicker")
                    add("--user-data-dir=${shellQuote(profileDirectory)}")
                    add("--remote-debugging-address=127.0.0.1")
                    add("--remote-debugging-port=$remoteDebuggingPort")
                    add("--remote-allow-origins=*")
                    if (!config.mediaPlaybackRequiresUserGesture) {
                        add("--autoplay-policy=no-user-gesture-required")
                    }
                    if (config.debugLogging) {
                        add("--enable-logging=stderr")
                        add("--v=1")
                    }
                    when (val userAgent = config.userAgent) {
                        UserAgent.Default -> Unit
                        is UserAgent.Custom -> add("--user-agent=${shellQuote(userAgent.value)}")
                    }
                    add("--app=${shellQuote(initialBrowserUrl(LinuxBrowserFamily.Chromium))}")
                }.joinToString(" ")

            LinuxBrowserFamily.Firefox ->
                buildList {
                    add("MOZ_ENABLE_WAYLAND=1")
                    add(shellQuote(browser.executable))
                    add("--no-remote")
                    add("--new-instance")
                    add("--profile")
                    add(shellQuote(profileDirectory))
                    add("--remote-debugging-port")
                    add(remoteDebuggingPort.toString())
                    add(shellQuote(initialBrowserUrl(LinuxBrowserFamily.Firefox)))
                }.joinToString(" ")
        }

    private fun configureProfile() {
        if (browser.family != LinuxBrowserFamily.Firefox) return

        val prefs =
            buildString {
                appendLine("user_pref(\"browser.shell.checkDefaultBrowser\", false);")
                appendLine("user_pref(\"browser.sessionstore.resume_from_crash\", false);")
                appendLine("user_pref(\"toolkit.legacyUserProfileCustomizations.stylesheets\", true);")
                appendLine("user_pref(\"javascript.enabled\", ${config.javaScript == JavaScriptMode.Enabled});")
                if (!config.mediaPlaybackRequiresUserGesture) {
                    appendLine("user_pref(\"media.autoplay.default\", 0);")
                    appendLine("user_pref(\"media.autoplay.blocking_policy\", 0);")
                }
                val userAgent = config.userAgent
                if (userAgent is UserAgent.Custom) {
                    appendLine(
                        "user_pref(\"general.useragent.override\", \"${escapeJavaScriptString(userAgent.value)}\");",
                    )
                }
            }
        writeTextFile("$profileDirectory/user.js", prefs)
        check(system("mkdir -p -- ${shellQuote("$profileDirectory/chrome")}") == 0) {
            "Could not create Firefox chrome profile directory"
        }
        writeTextFile(
            "$profileDirectory/chrome/userChrome.css",
            """
                #navigator-toolbox,
                #titlebar,
                #TabsToolbar {
                    visibility: collapse !important;
                    min-height: 0 !important;
                    max-height: 0 !important;
                }
            """.trimIndent(),
        )
    }

    private fun checkOpen(): Unit = check(!closed.load()) { "WebViewController is closed" }
}

private fun browserAvailability(
    browser: LinuxBrowser?,
    family: String,
): WebViewBackendAvailability =
    if (browser != null) {
        WebViewBackendAvailability.Available
    } else {
        WebViewBackendAvailability.Unavailable("No supported $family browser executable was found on PATH")
    }

private fun findBrowser(family: LinuxBrowserFamily): LinuxBrowser? {
    val override =
        when (family) {
            LinuxBrowserFamily.Chromium -> getenv("WEBVIEW_KMP_CHROMIUM_EXECUTABLE")?.toKString()
            LinuxBrowserFamily.Firefox -> getenv("WEBVIEW_KMP_FIREFOX_EXECUTABLE")?.toKString()
        }
    if (!override.isNullOrBlank()) {
        val executable = findExecutable(override)
        if (executable != null) return LinuxBrowser(family, executable)
    }

    val names =
        when (family) {
            LinuxBrowserFamily.Chromium -> chromiumExecutableNames
            LinuxBrowserFamily.Firefox -> firefoxExecutableNames
        }
    for (name in names) {
        val executable = findExecutable(name) ?: continue
        return LinuxBrowser(family, executable)
    }
    return null
}

private fun findExecutable(name: String): String? {
    if ('/' in name) return name.takeIf { access(it, X_OK) == 0 }
    val path = getenv("PATH")?.toKString().orEmpty()
    for (directory in path.split(':')) {
        if (directory.isBlank()) continue
        val candidate = "$directory/$name"
        if (access(candidate, X_OK) == 0) return candidate
    }
    return null
}

private var browserProfileSerial: Int = 0

private fun profileDirectory(
    family: LinuxBrowserFamily,
    profile: WebViewProfile,
): String {
    if (profile is WebViewProfile.Persistent) {
        val dataHome =
            getenv("XDG_DATA_HOME")?.toKString()?.takeIf(String::isNotBlank)
                ?: getenv("HOME")?.toKString()?.let { "$it/.local/share" }
                ?: "/tmp"
        val safeName =
            profile.name.map { char ->
                if (char.isLetterOrDigit() || char == '.' || char == '_' || char == '-') char else '_'
            }.joinToString("")
        return "$dataHome/webview-kmp/profiles/${family.name.lowercase()}/$safeName"
    }
    val serial = browserProfileSerial++
    return "/tmp/webview-kmp-${family.name.lowercase()}-${getpid()}-$serial"
}

private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

private fun initialBrowserUrl(family: LinuxBrowserFamily): String =
    when (family) {
        // Chromium's --app flag rejects about: as a non-web-safe pseudo-scheme and falls back to
        // a normal tabbed browser window; data: is web-safe and opens chromeless.
        LinuxBrowserFamily.Chromium -> "data:text/html,"
        LinuxBrowserFamily.Firefox -> "about:blank"
    }

private fun writeTextFile(path: String, value: String) {
    val file = checkNotNull(fopen(path, "wb")) { "Could not open $path for writing" }
    try {
        check(fputs(value, file) >= 0) { "Could not write $path" }
    } finally {
        fclose(file)
    }
}

private fun escapeHtmlAttribute(value: String): String =
    value
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

private fun escapeJavaScriptString(value: String): String =
    buildString(value.length) {
        for (char in value) {
            when (char) {
                '\\' -> append("\\\\")
                '\"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(char)
            }
        }
    }

@Composable
internal fun BrowserPlatformWebView(
    controller: BrowserAppViewController,
    modifier: Modifier,
) {
    EmbeddedWaylandAppView(
        controller = controller.embeddedController,
        modifier = modifier,
        onFullscreenRequest = {},
        onStatusChange = controller::updateStatus,
    )
}
