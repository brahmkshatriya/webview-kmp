@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.brahmkshatriya.webview

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.HtmlElementView
import kotlinx.browser.document
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.w3c.dom.HTMLIFrameElement
import org.w3c.dom.events.Event

/** Browser iframe backend. The current browser itself is the system web runtime. */
public object SystemWebViewBackend : WebViewBackendProvider {
    override val id: WebViewBackendId = WebViewBackendId.System
    override val displayName: String = "Browser iframe"
    override val capabilities: WebViewCapabilities =
        WebViewCapabilities.of(
            WebViewCapability.JavaScriptEvaluation,
            WebViewCapability.JavaScriptControl,
        )

    override fun availability(): WebViewBackendAvailability = WebViewBackendAvailability.Available

    override fun create(config: WebViewConfig): WebViewController {
        require(config.userAgent == UserAgent.Default) {
            "A browser iframe cannot override the browser user agent"
        }
        require(config.profile == WebViewProfile.Default) {
            "Browser iframes do not expose independent WebView profiles"
        }
        require(config.navigationHandler == null) {
            "Browser iframes cannot reliably intercept cross-origin navigation"
        }
        require(config.userScripts.isEmpty()) {
            "Browser iframes cannot inject scripts into arbitrary cross-origin pages"
        }
        require(config.initialHeaders.isEmpty()) {
            "Custom request headers are not supported by browser iframes"
        }
        return SystemWebViewController(config)
    }
}

public fun platformBackendProviders(): List<WebViewBackendProvider> = listOf(SystemWebViewBackend)

/** Web browser controller backed by an HTML iframe. */
public class SystemWebViewController public constructor(
    private val config: WebViewConfig = WebViewConfig(),
) : WebViewController {
    private val mutableStates = MutableStateFlow(WebViewState())
    private val pendingCommands = mutableListOf<PendingCommand>()
    private var iframe: HTMLIFrameElement? = null
    private var closed: Boolean = false

    private class PendingCommand(
        val execute: (HTMLIFrameElement) -> Unit,
        val abort: () -> Unit = {},
    )
    private val loadListener: (Event) -> Unit = {
        iframe?.let(::refreshState)
    }

    override val backendId: WebViewBackendId = WebViewBackendId.System
    override val capabilities: WebViewCapabilities = SystemWebViewBackend.capabilities
    override val states: StateFlow<WebViewState> = mutableStates
    override val state: WebViewState
        get() = mutableStates.value

    init {
        require(config.initialHeaders.isEmpty()) {
            "Custom request headers are not supported by browser iframes"
        }
        config.initialUrl?.takeIf(String::isNotBlank)?.let { url ->
            pendingCommands += PendingCommand(execute = { it.src = url })
        }
    }

    override fun loadUrl(url: String, headers: Map<String, String>) {
        require(url.isNotBlank()) { "URL must not be blank" }
        require(headers.isEmpty()) { "Custom request headers are not supported by browser iframes" }
        withFrame {
            mutableStates.value = state.copy(url = url, isLoading = true, progress = 0f, error = null)
            it.src = url
        }
    }

    override fun loadHtml(html: String, baseUrl: String?) {
        withFrame { frame ->
            mutableStates.value = state.copy(isLoading = true, progress = 0f, error = null)
            frame.srcdoc =
                if (baseUrl.isNullOrBlank()) html
                else "<base href=\"${escapeAttribute(baseUrl)}\">$html"
        }
    }

    override fun reload(): Unit = withFrame { reloadFrameJs(it) }

    override fun stopLoading(): Unit = withFrame { stopFrameJs(it) }

    override fun goBack(): Unit = withFrame { goBackFrameJs(it) }

    override fun goForward(): Unit = withFrame { goForwardFrameJs(it) }

    override fun evaluateJavaScript(
        script: String,
        callback: (JavaScriptResult) -> Unit,
    ) {
        withFrame(
            onAbort = { callback(JavaScriptResult.Error("WebViewController is closed")) },
        ) { frame ->
            if (closed) {
                callback(JavaScriptResult.Error("WebViewController is closed"))
                return@withFrame
            }
            evalFrameScriptJs(
                frame = frame,
                script = script,
                onValue = { json -> callback(JavaScriptResult.Value(json)) },
                onError = { message -> callback(JavaScriptResult.Error(message)) },
            )
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val pending = pendingCommands.toList()
        pendingCommands.clear()
        pending.forEach { it.abort() }
        iframe?.removeEventListener("load", loadListener)
        iframe = null
    }

    internal fun attach(): HTMLIFrameElement {
        check(!closed) { "WebViewController is closed" }
        iframe?.let { return it }
        val frame = document.createElement("iframe") as HTMLIFrameElement
        iframe = frame
        frame.style.border = "0"
        frame.style.width = "100%"
        frame.style.height = "100%"
        if (config.javaScript == JavaScriptMode.Disabled) {
            frame.setAttribute("sandbox", "allow-forms allow-popups allow-same-origin")
        }
        frame.addEventListener("load", loadListener)
        val commands = pendingCommands.toList()
        pendingCommands.clear()
        commands.forEach { it.execute(frame) }
        return frame
    }

    internal fun detach(frame: HTMLIFrameElement) {
        if (iframe !== frame) return
        frame.removeEventListener("load", loadListener)
        iframe = null
    }

    private fun withFrame(
        onAbort: () -> Unit = {},
        command: (HTMLIFrameElement) -> Unit,
    ) {
        check(!closed) { "WebViewController is closed" }
        val frame = iframe
        if (frame == null) pendingCommands += PendingCommand(command, onAbort) else command(frame)
    }

    private fun refreshState(frame: HTMLIFrameElement) {
        val url = readFrameHrefJs(frame).ifBlank { frame.src }
        val title = readFrameTitleJs(frame)
        mutableStates.value =
            WebViewState(
                url = url,
                title = title,
                isLoading = false,
                progress = 1f,
                canGoBack = false,
                canGoForward = false,
                error = null,
            )
    }
}

// Parameters in the functions below are bound directly inside Kotlin/Wasm js(...) bodies.
@Suppress("UNUSED_PARAMETER")
private fun reloadFrameJs(frame: HTMLIFrameElement): Unit = js("""(() => {
    try {
        if (frame.contentWindow && frame.contentWindow.location) {
            frame.contentWindow.location.reload();
        }
    } catch (_) {
    }
})()""")

@Suppress("UNUSED_PARAMETER")
private fun stopFrameJs(frame: HTMLIFrameElement): Unit = js("""(() => {
    try {
        if (frame.contentWindow) {
            frame.contentWindow.stop();
        }
    } catch (_) {
    }
})()""")

@Suppress("UNUSED_PARAMETER")
private fun goBackFrameJs(frame: HTMLIFrameElement): Unit = js("""(() => {
    try {
        if (frame.contentWindow && frame.contentWindow.history) {
            frame.contentWindow.history.back();
        }
    } catch (_) {
    }
})()""")

@Suppress("UNUSED_PARAMETER")
private fun goForwardFrameJs(frame: HTMLIFrameElement): Unit = js("""(() => {
    try {
        if (frame.contentWindow && frame.contentWindow.history) {
            frame.contentWindow.history.forward();
        }
    } catch (_) {
    }
})()""")

@Suppress("UNUSED_PARAMETER")
private fun readFrameHrefJs(frame: HTMLIFrameElement): String = js("""(() => {
    try {
        return (frame.contentWindow && frame.contentWindow.location && frame.contentWindow.location.href) || frame.src || "";
    } catch (_) {
        return frame.src || "";
    }
})()""")

@Suppress("UNUSED_PARAMETER")
private fun readFrameTitleJs(frame: HTMLIFrameElement): String? = js("""(() => {
    try {
        const t = frame.contentDocument && frame.contentDocument.title;
        return t ? String(t) : null;
    } catch (_) {
        return null;
    }
})()""")

@Suppress("UNUSED_PARAMETER")
private fun evalFrameScriptJs(
    frame: HTMLIFrameElement,
    script: String,
    onValue: (String) -> Unit,
    onError: (String) -> Unit,
): Unit = js("""(() => {
    try {
        const win = frame.contentWindow;
        if (!win) {
            onError("Iframe contentWindow is unavailable");
            return;
        }
        const result = win.eval(script);
        const json = JSON.stringify(result);
        onValue(json === undefined ? "null" : String(json));
    } catch (err) {
        onError(String((err && err.message) || err || "JavaScript evaluation failed; cross-origin frames cannot be scripted"));
    }
})()""")

private fun escapeAttribute(value: String): String =
    value.replace("&", "&amp;").replace("\"", "&quot;")

@Composable
public fun PlatformWebView(
    controller: WebViewController,
    modifier: Modifier,
) {
    val systemController =
        controller as? SystemWebViewController
            ?: error("The selected backend cannot be rendered as an iframe")
    HtmlElementView(
        factory = systemController::attach,
        modifier = modifier,
        onRelease = systemController::detach,
    )
}
