@file:Suppress("OPT_IN_USAGE", "OPT_IN_USAGE_ERROR")
@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.webview

import kotlinx.cinterop.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.IPPROTO_TCP
import platform.posix.MSG_NOSIGNAL
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.bind
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.getsockname
import platform.posix.htons
import platform.posix.getenv
import platform.posix.rand
import platform.posix.recv
import platform.posix.send
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar

internal class BrowserTransportException(
    message: String,
) : IllegalStateException(message)

internal data class BrowserPageSnapshot(
    val url: String?,
    val title: String?,
    val isLoading: Boolean,
    val progress: Float,
    val canGoBack: Boolean,
    val canGoForward: Boolean,
)

internal interface BrowserPageSession {
    suspend fun initialize(url: String, headers: Map<String, String> = emptyMap()) {
        if (headers.isNotEmpty() || snapshot().url != url) navigate(url, headers)
    }

    suspend fun navigate(url: String, headers: Map<String, String> = emptyMap())

    suspend fun reload()

    suspend fun stopLoading()

    suspend fun goBack()

    suspend fun goForward()

    suspend fun evaluateJavaScript(script: String): JavaScriptResult

    suspend fun enableMessaging()

    suspend fun postMessage(data: String)

    suspend fun installUserScripts(scripts: List<WebViewUserScript>)

    suspend fun snapshot(): BrowserPageSnapshot

    suspend fun getCookies(url: String): List<WebViewCookie>

    suspend fun setCookie(url: String, cookie: WebViewCookie)

    suspend fun deleteCookie(url: String, cookie: WebViewCookie)

    suspend fun clearCookies()

    fun close()
}

internal fun allocateLoopbackPort(): Int {
    val descriptor = socket(AF_INET, SOCK_STREAM, 0)
    check(descriptor >= 0) { "Could not allocate TCP socket" }
    try {
        return memScoped {
            val address = alloc<sockaddr_in>()
            address.sin_family = AF_INET.convert()
            address.sin_port = htons(0u)
            // 127.0.0.1 stored in network byte order on the supported little-endian Linux targets.
            address.sin_addr.s_addr = 0x0100007fu
            check(
                bind(
                    descriptor,
                    address.ptr.reinterpret(),
                    sizeOf<sockaddr_in>().convert(),
                ) == 0,
            ) { "Could not bind loopback socket" }

            val length = alloc<socklen_tVar>()
            length.value = sizeOf<sockaddr_in>().convert()
            check(
                getsockname(
                    descriptor,
                    address.ptr.reinterpret(),
                    length.ptr,
                ) == 0,
            ) { "Could not read loopback socket address" }
            networkToHostShort(address.sin_port).toInt()
        }
    } finally {
        close(descriptor)
    }
}

internal suspend fun connectChromiumPageSession(
    port: Int,
    expectedUrl: String? = null,
    maxAttempts: Int = 160,
    onMessage: (String) -> Unit = {},
): BrowserPageSession {
    var lastFailure: Throwable? = null
    repeat(maxAttempts) {
        try {
            val targets = browserJson.parseToJsonElement(fetchChromiumTargetList(port)).jsonArray
            val pages =
                targets
                    .asSequence()
                    .map(JsonElement::jsonObject)
                    .filter { it["type"]?.jsonPrimitive?.contentOrNull == "page" }
                    .toList()
            val page =
                pages.firstOrNull { it["url"]?.jsonPrimitive?.contentOrNull == expectedUrl }
                    ?: pages.firstOrNull()
            val webSocketUrl = page?.get("webSocketDebuggerUrl")?.jsonPrimitive?.contentOrNull
            if (webSocketUrl != null) {
                val path = webSocketUrl.substringAfter("127.0.0.1:$port", missingDelimiterValue = "")
                check(path.startsWith('/')) { "Unexpected Chrome debugger WebSocket URL: $webSocketUrl" }
                val rpc = WebSocketRpc.connect(port, path)
                try {
                    return initializeChromiumPageSession(rpc, onMessage)
                } catch (failure: Throwable) {
                    runCatching { rpc.close() }
                    throw failure
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            lastFailure = failure
        }
        delay(50.milliseconds)
    }
    error("Chrome DevTools endpoint did not become ready: ${lastFailure?.message ?: "unknown error"}")
}

private suspend fun initializeChromiumPageSession(
    rpc: WebSocketRpc,
    onMessage: (String) -> Unit,
): ChromiumPageSession {
    rpc.call("Page.enable")
    val frame = rpc.call("Page.getFrameTree")["result"]
        ?.jsonObject
        ?.get("frameTree")
        ?.jsonObject
        ?.get("frame")
        ?.jsonObject
    val mainFrameId = frame?.get("id")?.jsonPrimitive?.contentOrNull
    val initialUrl = frame?.get("url")?.jsonPrimitive?.contentOrNull
    return ChromiumPageSession(
        rpc = rpc,
        initialMainFrameId = mainFrameId,
        initialUrl = initialUrl,
        onMessage = onMessage,
    )
}

internal suspend fun connectFirefoxPageSession(
    port: Int,
    expectedUrl: String? = null,
    maxAttempts: Int = 160,
    onMessage: (String) -> Unit = {},
): BrowserPageSession {
    var lastFailure: Throwable? = null
    repeat(maxAttempts) {
        try {
            val rpc = WebSocketRpc.connect(port, "/session")
            try {
                rpc.call(
                    "session.new",
                    buildJsonObject {
                        put("capabilities", buildJsonObject { put("alwaysMatch", buildJsonObject {}) })
                    },
                )
                val tree = rpc.call("browsingContext.getTree")
                val contexts =
                    tree["result"]
                        ?.jsonObject
                        ?.get("contexts")
                        ?.jsonArray
                        ?.map(JsonElement::jsonObject)
                        .orEmpty()
                val selected =
                    contexts.firstOrNull { it["url"]?.jsonPrimitive?.contentOrNull == expectedUrl }
                        ?: contexts.firstOrNull { it["url"]?.jsonPrimitive?.contentOrNull != "about:blank" }
                        ?: contexts.firstOrNull()
                val context = selected
                        ?.get("context")
                        ?.jsonPrimitive
                        ?.contentOrNull
                        ?: error("Firefox BiDi did not expose a top-level browsing context")
                rpc.call(
                    "session.subscribe",
                    buildJsonObject {
                        put("events", JsonArray(listOf(JsonPrimitive("network.beforeRequestSent"))))
                        put("contexts", JsonArray(listOf(JsonPrimitive(context))))
                    },
                )
                return FirefoxPageSession(rpc, context, onMessage)
            } catch (failure: Throwable) {
                runCatching { rpc.close() }
                throw failure
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            lastFailure = failure
        }
        delay(50.milliseconds)
    }
    error("Firefox WebDriver BiDi endpoint did not become ready: ${lastFailure?.message ?: "unknown error"}")
}

private suspend fun installFirefoxMessagingBridge(rpc: WebSocketRpc, context: String) {
    val channelValue = buildJsonObject { put("channel", FIREFOX_MESSAGE_CHANNEL) }
    val channelArg = buildJsonObject {
        put("type", "channel")
        put("value", channelValue)
    }
    val params = buildJsonObject {
        put("functionDeclaration", firefoxMessagingBridgeFunction)
        put("arguments", JsonArray(listOf(channelArg)))
        put("contexts", JsonArray(listOf(JsonPrimitive(context))))
    }
    rpc.call("script.addPreloadScript", params)
}

private class ChromiumPageSession(
    private val rpc: WebSocketRpc,
    initialMainFrameId: String?,
    initialUrl: String?,
    private val onMessage: (String) -> Unit,
) : BrowserPageSession {
    private var mainFrameId: String? = initialMainFrameId
    private var lastEventUrl: String? = initialUrl
    private var isLoading: Boolean = false
    private var messagingEnabled: Boolean = false
    private var lastCanGoBack: Boolean = false
    private var lastCanGoForward: Boolean = false

    init {
        rpc.defaultEventHandler = ::handleProtocolEvent
    }

    override suspend fun navigate(url: String, headers: Map<String, String>) {
        isLoading = true
        if (headers.isEmpty()) {
            rpc.call("Page.navigate", buildJsonObject { put("url", url) })
            return
        }

        validateWebViewRequestHeaders(headers)
        rpc.call("Fetch.enable", buildFetchEnableParams(url))
        try {
            rpc.call(
                "Page.navigate",
                buildJsonObject { put("url", url) },
            ) { event, responder ->
                handlePausedRequest(event, responder, url, headers)
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    rpc.call("Fetch.disable")
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun buildFetchEnableParams(url: String): JsonObject {
        val pattern = buildJsonObject {
            put("urlPattern", url)
            put("resourceType", "Document")
            put("requestStage", "Request")
        }
        return buildJsonObject {
            put("patterns", JsonArray(listOf(pattern)))
        }
    }

    private fun handlePausedRequest(
        event: JsonObject,
        responder: WebSocketRpc.EventResponder,
        url: String,
        headers: Map<String, String>,
    ) {
        if (event["method"]?.jsonPrimitive?.contentOrNull != "Fetch.requestPaused") return
        val params = event["params"]?.jsonObject ?: return
        val request = params["request"]?.jsonObject ?: return
        val requestId = params["requestId"]?.jsonPrimitive?.contentOrNull ?: return
        if (request["url"]?.jsonPrimitive?.contentOrNull != url) {
            responder.send("Fetch.continueRequest", buildJsonObject { put("requestId", requestId) })
            return
        }
        val merged = mergeChromiumHeaders(request["headers"]?.jsonObject, headers)
        responder.send(
            "Fetch.continueRequest",
            buildJsonObject {
                put("requestId", requestId)
                put("headers", merged)
            },
        )
    }

    override suspend fun reload() {
        isLoading = true
        rpc.call("Page.reload")
    }

    override suspend fun stopLoading() {
        rpc.call("Page.stopLoading")
        isLoading = false
    }

    override suspend fun goBack(): Unit = navigateHistory(-1)

    override suspend fun goForward(): Unit = navigateHistory(1)

    override suspend fun enableMessaging() {
        if (messagingEnabled) return
        rpc.call("Runtime.enable")
        rpc.call(
            "Runtime.addBinding",
            buildJsonObject { put("name", CHROMIUM_MESSAGE_BINDING) },
        )
        rpc.call(
            "Page.addScriptToEvaluateOnNewDocument",
            buildJsonObject { put("source", chromiumMessagingBridgeScript) },
        )
        messagingEnabled = true
    }

    override suspend fun postMessage(data: String) {
        evaluateJavaScript(dispatchHostMessageScript(data))
    }

    override suspend fun evaluateJavaScript(script: String): JavaScriptResult {
        val response =
            rpc.call(
                "Runtime.evaluate",
                buildJsonObject {
                    put("expression", script)
                    put("awaitPromise", true)
                    put("returnByValue", true)
                },
            )
        val result = response["result"]?.jsonObject ?: return JavaScriptResult.Error("Missing CDP result")
        result["exceptionDetails"]?.let { details ->
            return JavaScriptResult.Error(chromiumExceptionMessage(details.jsonObject))
        }
        val remote = result["result"]?.jsonObject ?: return JavaScriptResult.Error("Missing CDP remote value")
        if (remote["type"]?.jsonPrimitive?.contentOrNull == "undefined") {
            return JavaScriptResult.Value(null)
        }
        return JavaScriptResult.Value(remote["value"]?.toString())
    }

    override suspend fun installUserScripts(scripts: List<WebViewUserScript>) {
        scripts.forEach { script ->
            rpc.call(
                "Page.addScriptToEvaluateOnNewDocument",
                buildJsonObject { put("source", browserUserScriptSource(script)) },
            )
        }
    }

    override suspend fun snapshot(): BrowserPageSnapshot {
        val history = readNavigationHistoryOrNull()
        val index = history?.get("currentIndex")?.jsonPrimitive?.intOrNull ?: 0
        val entries = history?.get("entries")?.jsonArray ?: JsonArray(emptyList())
        val activeEntry = entries.getOrNull(index)?.jsonObject
        val historyUrl = activeEntry?.get("url")?.jsonPrimitive?.contentOrNull
        val historyTitle = activeEntry?.get("title")?.jsonPrimitive?.contentOrNull
        if (history != null) {
            lastCanGoBack = index > 0
            lastCanGoForward = index >= 0 && index < entries.lastIndex
        }
        val loading = isLoading
        return BrowserPageSnapshot(
            url = historyUrl ?: lastEventUrl,
            title = historyTitle,
            isLoading = loading,
            progress = if (loading) 0.5f else 1f,
            canGoBack = lastCanGoBack,
            canGoForward = lastCanGoForward,
        )
    }

    override suspend fun getCookies(url: String): List<WebViewCookie> {
        val cookies = rpc.call(
            "Network.getCookies",
            buildJsonObject { put("urls", JsonArray(listOf(JsonPrimitive(url)))) },
        )["result"]?.jsonObject?.get("cookies")?.jsonArray.orEmpty()
        return cookies.mapNotNull { element ->
            runCatching { element.jsonObject.toChromiumCookie() }.getOrNull()
        }
    }

    override suspend fun setCookie(url: String, cookie: WebViewCookie) {
        val result = rpc.call(
            "Network.setCookie",
            buildJsonObject {
                put("name", cookie.name)
                put("value", cookie.value)
                put("url", url)
                cookie.domain?.let { put("domain", it) }
                cookie.path?.let { put("path", it) }
                cookie.secure?.let { put("secure", it) }
                cookie.httpOnly?.let { put("httpOnly", it) }
                cookie.sameSite?.let { put("sameSite", it.toChromiumSameSite()) }
                cookie.expiresAtMillis?.let { put("expires", it / 1000.0) }
            },
        )["result"]?.jsonObject
        check(result?.get("success")?.jsonPrimitive?.booleanOrNull != false) {
            "Chromium rejected the cookie"
        }
    }

    override suspend fun deleteCookie(url: String, cookie: WebViewCookie) {
        rpc.call(
            "Network.deleteCookies",
            buildJsonObject {
                put("name", cookie.name)
                put("url", url)
                cookie.domain?.let { put("domain", it) }
                cookie.path?.let { put("path", it) }
            },
        )
    }

    override suspend fun clearCookies() {
        rpc.call("Network.clearBrowserCookies")
    }

    override fun close(): Unit = rpc.close()

    private suspend fun navigateHistory(delta: Int) {
        val history = rpc.call("Page.getNavigationHistory")["result"]?.jsonObject ?: return
        val index = history["currentIndex"]?.jsonPrimitive?.intOrNull ?: return
        val entries = history["entries"]?.jsonArray ?: return
        val target = entries.getOrNull(index + delta)?.jsonObject ?: return
        val entryId = target["id"]?.jsonPrimitive?.intOrNull ?: return
        isLoading = true
        rpc.call("Page.navigateToHistoryEntry", buildJsonObject { put("entryId", entryId) })
    }

    private suspend fun readNavigationHistoryOrNull(): JsonObject? =
        try {
            rpc.call("Page.getNavigationHistory")["result"]?.jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrowserTransportException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    private fun handleProtocolEvent(
        event: JsonObject,
        @Suppress("UNUSED_PARAMETER") responder: WebSocketRpc.EventResponder,
    ) {
        val method = event["method"]?.jsonPrimitive?.contentOrNull ?: return
        val params = event["params"]?.jsonObject ?: return
        when (method) {
            "Page.frameStartedLoading" -> {
                if (isMainFrameEvent(params["frameId"]?.jsonPrimitive?.contentOrNull)) {
                    isLoading = true
                }
            }
            "Page.frameStoppedLoading" -> {
                if (isMainFrameEvent(params["frameId"]?.jsonPrimitive?.contentOrNull)) {
                    isLoading = false
                }
            }
            "Page.loadEventFired" -> {
                isLoading = false
            }
            "Page.frameNavigated" -> handleFrameNavigated(params)
            "Page.navigatedWithinDocument" -> {
                if (isMainFrameEvent(params["frameId"]?.jsonPrimitive?.contentOrNull)) {
                    params["url"]?.jsonPrimitive?.contentOrNull?.let { lastEventUrl = it }
                    isLoading = false
                }
            }
            "Runtime.bindingCalled" -> handleBindingCalled(params)
        }
    }

    private fun handleFrameNavigated(params: JsonObject) {
        val frame = params["frame"]?.jsonObject ?: return
        if (frame["parentId"]?.jsonPrimitive?.contentOrNull != null) return
        frame["id"]?.jsonPrimitive?.contentOrNull?.let { mainFrameId = it }
        frame["url"]?.jsonPrimitive?.contentOrNull?.let { lastEventUrl = it }
        val navType = params["type"]?.jsonPrimitive?.contentOrNull
        if (navType == "BackForwardCacheRestore") {
            isLoading = false
        }
    }

    private fun handleBindingCalled(params: JsonObject) {
        if (params["name"]?.jsonPrimitive?.contentOrNull != CHROMIUM_MESSAGE_BINDING) return
        val payload = params["payload"]?.jsonPrimitive?.contentOrNull ?: return
        onMessage(payload)
    }

    private fun isMainFrameEvent(frameId: String?): Boolean {
        val known = mainFrameId ?: return true
        return frameId == null || frameId == known
    }
}

private class FirefoxPageSession(
    private val rpc: WebSocketRpc,
    private val context: String,
    private val onMessage: (String) -> Unit,
) : BrowserPageSession {
    private var historyIndex: Int = 0
    private var maxHistoryIndex: Int = 0
    private var messagingEnabled: Boolean = false

    init {
        rpc.defaultEventHandler = ::handleProtocolEvent
    }

    override suspend fun initialize(url: String, headers: Map<String, String>) {
        val current = snapshot().url
        if (headers.isNotEmpty() || current != url) {
            navigate(url, headers)
        }
        // Firefox's remote agent always exposes an internal about:blank entry before the
        // requested page. Keep that implementation detail outside the public WebView history.
        historyIndex = 0
        maxHistoryIndex = 0
    }

    override suspend fun navigate(url: String, headers: Map<String, String>) {
        if (headers.isEmpty()) {
            rpc.call("browsingContext.navigate", buildNavigateParams(url))
        } else {
            navigateWithHeaders(url, headers)
        }
        historyIndex += 1
        maxHistoryIndex = historyIndex
    }

    private fun buildNavigateParams(url: String): JsonObject = buildJsonObject {
        put("context", context)
        put("url", url)
        put("wait", "none")
    }

    private fun buildInterceptParams(url: String): JsonObject {
        val pattern = buildJsonObject {
            put("type", "string")
            put("pattern", url)
        }
        return buildJsonObject {
            put("phases", JsonArray(listOf(JsonPrimitive("beforeRequestSent"))))
            put("contexts", JsonArray(listOf(JsonPrimitive(context))))
            put("urlPatterns", JsonArray(listOf(pattern)))
        }
    }

    private suspend fun navigateWithHeaders(url: String, headers: Map<String, String>) {
        validateWebViewRequestHeaders(headers)
        val intercept =
            rpc.call("network.addIntercept", buildInterceptParams(url))["result"]
                ?.jsonObject
                ?.get("intercept")
                ?.jsonPrimitive
                ?.contentOrNull
                ?: error("Firefox BiDi did not return an intercept id")
        try {
            rpc.call("browsingContext.navigate", buildNavigateParams(url)) { event, responder ->
                handleBeforeRequestSent(event, responder, url, headers)
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    rpc.call("network.removeIntercept", buildJsonObject { put("intercept", intercept) })
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun handleBeforeRequestSent(
        event: JsonObject,
        responder: WebSocketRpc.EventResponder,
        url: String,
        headers: Map<String, String>,
    ) {
        if (event["method"]?.jsonPrimitive?.contentOrNull != "network.beforeRequestSent") return
        val params = event["params"]?.jsonObject ?: return
        if (params["isBlocked"]?.jsonPrimitive?.contentOrNull != "true") return
        val request = params["request"]?.jsonObject ?: return
        val requestId = request["request"]?.jsonPrimitive?.contentOrNull ?: return
        if (request["url"]?.jsonPrimitive?.contentOrNull != url) {
            responder.send("network.continueRequest", buildJsonObject { put("request", requestId) })
            return
        }
        val merged = mergeFirefoxHeaders(request["headers"]?.jsonArray, headers)
        responder.send(
            "network.continueRequest",
            buildJsonObject {
                put("request", requestId)
                put("headers", merged)
            },
        )
    }

    override suspend fun reload() {
        rpc.call(
            "browsingContext.reload",
            buildJsonObject {
                put("context", context)
                put("wait", "none")
            },
        )
    }

    override suspend fun stopLoading() {
        evaluateExpression("window.stop(); null")
    }

    override suspend fun goBack() {
        if (historyIndex <= 0) return
        rpc.call(
            "browsingContext.traverseHistory",
            buildJsonObject {
                put("context", context)
                put("delta", -1)
            },
        )
        historyIndex -= 1
    }

    override suspend fun goForward() {
        if (historyIndex >= maxHistoryIndex) return
        rpc.call(
            "browsingContext.traverseHistory",
            buildJsonObject {
                put("context", context)
                put("delta", 1)
            },
        )
        historyIndex += 1
    }

    override suspend fun evaluateJavaScript(script: String): JavaScriptResult {
        val quoted = JsonPrimitive(script).toString()
        val wrapper =
            "(async()=>{" +
                "try{const __v=await (0,eval)($quoted);" +
                "return JSON.stringify({ok:true,value:__v===undefined?null:__v,isUndefined:__v===undefined});}" +
                "catch(__e){return JSON.stringify({ok:false,error:String(__e&&__e.message||__e)});}" +
                "})()"
        val response = evaluateExpression(wrapper)
        if (response["type"]?.jsonPrimitive?.contentOrNull == "exception") {
            val text =
                response["exceptionDetails"]
                    ?.jsonObject
                    ?.get("text")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?: "JavaScript evaluation failed"
            return JavaScriptResult.Error(text)
        }
        val value = response["result"]?.jsonObject
        val rawJson = value?.takeIf { it["type"]?.jsonPrimitive?.contentOrNull == "string" }
            ?.get("value")
            ?.jsonPrimitive
            ?.contentOrNull
            ?: return JavaScriptResult.Error("Firefox BiDi did not return a JSON string result")
        val envelope = browserJson.parseToJsonElement(rawJson).jsonObject
        if (envelope["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return JavaScriptResult.Error(
                envelope["error"]?.jsonPrimitive?.contentOrNull ?: "JavaScript evaluation failed",
            )
        }
        if (envelope["isUndefined"]?.jsonPrimitive?.booleanOrNull == true) {
            return JavaScriptResult.Value(null)
        }
        return JavaScriptResult.Value(envelope["value"]?.toString())
    }

    override suspend fun enableMessaging() {
        if (messagingEnabled) return
        rpc.call(
            "session.subscribe",
            buildJsonObject {
                put("events", JsonArray(listOf(JsonPrimitive("script.message"))))
                put("contexts", JsonArray(listOf(JsonPrimitive(context))))
            },
        )
        installFirefoxMessagingBridge(rpc, context)
        messagingEnabled = true
    }

    override suspend fun postMessage(data: String) {
        evaluateExpression(dispatchHostMessageScript(data))
    }

    override suspend fun installUserScripts(scripts: List<WebViewUserScript>) {
        scripts.forEach { script ->
            rpc.call(
                "script.addPreloadScript",
                buildJsonObject {
                    put("functionDeclaration", "() => { ${browserUserScriptSource(script)} }")
                    put("contexts", JsonArray(listOf(JsonPrimitive(context))))
                },
            )
        }
    }

    override suspend fun snapshot(): BrowserPageSnapshot {
        val result =
            evaluateExpression(
                "JSON.stringify({url:location.href,title:document.title,readyState:document.readyState})",
            )
        val value =
            result["result"]
                ?.jsonObject
                ?.get("value")
                ?.jsonPrimitive
                ?.contentOrNull
                ?: error("Firefox BiDi snapshot did not return a string")
        val state = browserJson.parseToJsonElement(value).jsonObject
        val loading = state["readyState"]?.jsonPrimitive?.contentOrNull != "complete"
        return BrowserPageSnapshot(
            url = state["url"]?.jsonPrimitive?.contentOrNull,
            title = state["title"]?.jsonPrimitive?.contentOrNull,
            isLoading = loading,
            progress = if (loading) 0.5f else 1f,
            canGoBack = historyIndex > 0,
            canGoForward = historyIndex < maxHistoryIndex,
        )
    }

    override suspend fun getCookies(url: String): List<WebViewCookie> {
        val cookies =
            rpc.call("storage.getCookies")["result"]
                ?.jsonObject
                ?.get("cookies")
                ?.jsonArray
                .orEmpty()
                .mapNotNull { element ->
                    runCatching { element.jsonObject.toFirefoxCookie() }.getOrNull()
                }
        return cookies.filter { it.matchesUrl(url) }
    }

    override suspend fun setCookie(url: String, cookie: WebViewCookie) {
        val parsed = ParsedCookieUrl(url)
        rpc.call(
            "storage.setCookie",
            buildJsonObject {
                put(
                    "cookie",
                    buildJsonObject {
                        put("name", cookie.name)
                        put("value", bidiBytes(cookie.value))
                        put("domain", cookie.domain ?: parsed.host)
                        put("path", cookie.path ?: "/")
                        cookie.secure?.let { put("secure", it) }
                        cookie.httpOnly?.let { put("httpOnly", it) }
                        cookie.sameSite?.let { put("sameSite", it.name.lowercase()) }
                        cookie.expiresAtMillis?.let { put("expiry", it / 1000.0) }
                    },
                )
            },
        )
    }

    override suspend fun deleteCookie(url: String, cookie: WebViewCookie) {
        val parsed = ParsedCookieUrl(url)
        rpc.call(
            "storage.deleteCookies",
            buildJsonObject {
                put(
                    "filter",
                    buildJsonObject {
                        put("name", cookie.name)
                        put("domain", cookie.domain ?: parsed.host)
                        put("path", cookie.path ?: "/")
                    },
                )
            },
        )
    }

    override suspend fun clearCookies() {
        rpc.call("storage.deleteCookies", buildJsonObject {})
    }

    override fun close(): Unit = rpc.close()

    private suspend fun evaluateExpression(expression: String): JsonObject =
        rpc.call(
            "script.evaluate",
            buildJsonObject {
                put("expression", expression)
                put("target", buildJsonObject { put("context", context) })
                put("awaitPromise", true)
            },
        )["result"]?.jsonObject ?: error("Missing Firefox BiDi result")

    private fun handleProtocolEvent(
        event: JsonObject,
        @Suppress("UNUSED_PARAMETER") responder: WebSocketRpc.EventResponder,
    ) {
        if (event["method"]?.jsonPrimitive?.contentOrNull != "script.message") return
        val params = event["params"]?.jsonObject ?: return
        if (params["channel"]?.jsonPrimitive?.contentOrNull != FIREFOX_MESSAGE_CHANNEL) return
        val payload = params["data"]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull ?: return
        onMessage(payload)
    }
}

private fun JsonObject.toChromiumCookie(): WebViewCookie =
    WebViewCookie(
        name = getValue("name").jsonPrimitive.content,
        value = getValue("value").jsonPrimitive.content,
        domain = get("domain")?.jsonPrimitive?.contentOrNull,
        path = get("path")?.jsonPrimitive?.contentOrNull,
        expiresAtMillis =
            get("expires")?.jsonPrimitive?.doubleOrNull
                ?.takeIf { it > 0 }
                ?.times(1000.0)
                ?.toLong(),
        secure = get("secure")?.jsonPrimitive?.booleanOrNull,
        httpOnly = get("httpOnly")?.jsonPrimitive?.booleanOrNull,
        sameSite = get("sameSite")?.jsonPrimitive?.contentOrNull.toCookieSameSite(),
    )

private fun JsonObject.toFirefoxCookie(): WebViewCookie =
    WebViewCookie(
        name = getValue("name").jsonPrimitive.content,
        value = get("value")?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty(),
        domain = get("domain")?.jsonPrimitive?.contentOrNull,
        path = get("path")?.jsonPrimitive?.contentOrNull,
        expiresAtMillis = get("expiry")?.jsonPrimitive?.doubleOrNull?.times(1000.0)?.toLong(),
        secure = get("secure")?.jsonPrimitive?.booleanOrNull,
        httpOnly = get("httpOnly")?.jsonPrimitive?.booleanOrNull,
        sameSite = get("sameSite")?.jsonPrimitive?.contentOrNull.toCookieSameSite(),
    )

private fun String?.toCookieSameSite(): WebViewCookieSameSite? =
    when (this?.lowercase()) {
        "strict" -> WebViewCookieSameSite.Strict
        "lax" -> WebViewCookieSameSite.Lax
        "none" -> WebViewCookieSameSite.None
        else -> null
    }

private fun WebViewCookieSameSite.toChromiumSameSite(): String =
    when (this) {
        WebViewCookieSameSite.Strict -> "Strict"
        WebViewCookieSameSite.Lax -> "Lax"
        WebViewCookieSameSite.None -> "None"
    }

private fun browserUserScriptSource(script: WebViewUserScript): String {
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

private fun bidiBytes(value: String): JsonObject =
    buildJsonObject {
        put("type", "string")
        put("value", value)
    }

private data class ParsedCookieUrl(private val url: String) {
    private val afterScheme: String = url.substringAfter("://", url)
    val secure: Boolean = url.startsWith("https://", ignoreCase = true)
    val host: String = afterScheme.substringBefore('/').substringBefore(':').lowercase()
    val path: String =
        afterScheme.substringAfter('/', "").let { suffix ->
            if (suffix.isEmpty()) "/" else "/$suffix"
        }
}

private fun WebViewCookie.matchesUrl(url: String): Boolean {
    val parsed = ParsedCookieUrl(url)
    if (secure == true && !parsed.secure) return false
    val cookieDomain = domain?.trimStart('.')?.lowercase()
    if (
        cookieDomain != null &&
        parsed.host != cookieDomain &&
        !parsed.host.endsWith(".$cookieDomain")
    ) return false
    val cookiePath = path?.takeIf(String::isNotEmpty) ?: "/"
    return parsed.path.startsWith(cookiePath)
}

private fun chromiumExceptionMessage(details: JsonObject): String =
    details["exception"]
        ?.jsonObject
        ?.get("description")
        ?.jsonPrimitive
        ?.contentOrNull
        ?: details["text"]?.jsonPrimitive?.contentOrNull
        ?: "JavaScript evaluation failed"

private fun mergeChromiumHeaders(
    existing: JsonObject?,
    additions: Map<String, String>,
): JsonArray {
    val replacedNames = additions.keys.mapTo(mutableSetOf()) { it.lowercase() }
    val result = mutableListOf<JsonElement>()
    existing.orEmpty().forEach { (key, value) ->
        if (key.lowercase() !in replacedNames) {
            result +=
                buildJsonObject {
                    put("name", key)
                    put("value", value.jsonPrimitive.contentOrNull ?: value.toString())
                }
        }
    }
    additions.forEach { (key, value) ->
        result +=
            buildJsonObject {
                put("name", key)
                put("value", value)
            }
    }
    return JsonArray(result)
}

private fun mergeFirefoxHeaders(
    existing: JsonArray?,
    additions: Map<String, String>,
): JsonArray {
    val replacedNames = additions.keys.mapTo(mutableSetOf()) { it.lowercase() }
    val result = mutableListOf<JsonElement>()
    existing.orEmpty().forEach { header ->
        val name = header.jsonObject["name"]?.jsonPrimitive?.contentOrNull
        if (name == null || name.lowercase() !in replacedNames) result += header
    }
    additions.forEach { (key, value) ->
        result +=
            buildJsonObject {
                put("name", key)
                put(
                    "value",
                    buildJsonObject {
                        put("type", "string")
                        put("value", value)
                    },
                )
            }
    }
    return JsonArray(result)
}

private const val CHROMIUM_MESSAGE_BINDING: String = "__webviewKmpPostMessage"
private const val FIREFOX_MESSAGE_CHANNEL: String = "webviewKmp"

private val chromiumMessagingBridgeScript: String =
    """
    (() => {
        window.webviewKmp = window.webviewKmp || {};
        window.webviewKmp.postMessage = data => {
            if (typeof window.$CHROMIUM_MESSAGE_BINDING === 'function') {
                window.$CHROMIUM_MESSAGE_BINDING(String(data));
            }
        };
    })();
    """.trimIndent()

private val firefoxMessagingBridgeFunction: String =
    """
    (send) => {
        window.webviewKmp = window.webviewKmp || {};
        window.webviewKmp.postMessage = data => send(String(data));
    }
    """.trimIndent()

private fun dispatchHostMessageScript(data: String): String {
    val quoted = JsonPrimitive(data).toString()
    return """
        (() => {
            const event = new MessageEvent('message', { data: $quoted });
            if (window.webviewKmp && typeof window.webviewKmp.onmessage === 'function') {
                window.webviewKmp.onmessage(event);
            }
            window.dispatchEvent(new MessageEvent('webview-kmp-message', { data: $quoted }));
        })();
    """.trimIndent()
}

private val browserJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private val browserProtocolTrace: Boolean = getenv("WEBVIEW_KMP_DEBUG_PROTOCOL") != null

private fun traceBrowserProtocol(message: String) {
    if (browserProtocolTrace) println("WEBVIEW_PROTOCOL $message")
}

private class WebSocketRpc private constructor(
    private val webSocket: SimpleWebSocket,
) {
    private val mutex = Mutex()
    private var nextId: Int = 1
    var defaultEventHandler: ((JsonObject, EventResponder) -> Unit)? = null

    suspend fun call(
        method: String,
        params: JsonObject = buildJsonObject {},
        onEvent: ((JsonObject, EventResponder) -> Unit)? = null,
    ): JsonObject {
        mutex.withLock {
            val id = nextId++
            send(id, method, params)
            traceBrowserProtocol("-> #$id $method")
            val responder = EventResponder(this)
            while (true) {
                val raw = webSocket.readText()
                traceBrowserProtocol("<- $raw")
                val response = browserJson.parseToJsonElement(raw).jsonObject
                if (response["id"]?.jsonPrimitive?.intOrNull != id) {
                    if (response["method"] != null) {
                        defaultEventHandler?.invoke(response, responder)
                        onEvent?.invoke(response, responder)
                    }
                    continue
                }
                if (response["type"]?.jsonPrimitive?.contentOrNull == "error") {
                    val message = response["message"]?.jsonPrimitive?.contentOrNull
                        ?: response["error"]?.jsonPrimitive?.contentOrNull
                        ?: "$method failed"
                    error(message)
                }
                response["error"]?.let { error(it.toString()) }
                return response
            }
        }
    }

    private fun send(id: Int, method: String, params: JsonObject) {
        webSocket.sendText(
            buildJsonObject {
                put("id", id)
                put("method", method)
                put("params", params)
            }.toString(),
        )
    }

    class EventResponder(
        private val rpc: WebSocketRpc,
    ) {
        fun send(method: String, params: JsonObject = buildJsonObject {}) {
            val id = rpc.nextId++
            rpc.send(id, method, params)
            traceBrowserProtocol("-> #$id $method (event response)")
        }
    }

    fun close(): Unit = webSocket.close()

    companion object {
        fun connect(port: Int, path: String): WebSocketRpc =
            WebSocketRpc(
                SimpleWebSocket.connect(port, path).also {
                    traceBrowserProtocol("WS connected $port$path")
                },
            )
    }
}

private class SimpleWebSocket private constructor(
    private val socket: BufferedTcpSocket,
) {
    fun sendText(text: String): Unit = sendFrame(0x1, text.encodeToByteArray())

    fun readText(): String {
        val fragments = mutableListOf<ByteArray>()
        var totalSize = 0
        var receivingText = false
        while (true) {
            val first = socket.readExact(2)
            val finalFrame = first[0].toInt() and 0x80 != 0
            val opcode = first[0].toInt() and 0x0f
            val masked = first[1].toInt() and 0x80 != 0
            var length = (first[1].toInt() and 0x7f).toLong()
            if (length == 126L) {
                val bytes = socket.readExact(2)
                length = ((bytes[0].toInt() and 0xff) shl 8 or (bytes[1].toInt() and 0xff)).toLong()
            } else if (length == 127L) {
                val bytes = socket.readExact(8)
                length = 0
                for (byte in bytes) length = (length shl 8) or (byte.toInt() and 0xff).toLong()
            }
            check(length <= 16 * 1024 * 1024) { "WebSocket frame is too large: $length bytes" }
            val mask = if (masked) socket.readExact(4) else null
            val payload = socket.readExact(length.toInt())
            if (mask != null) {
                for (index in payload.indices) {
                    payload[index] = (payload[index].toInt() xor mask[index % 4].toInt()).toByte()
                }
            }

            when (opcode) {
                0x0 -> check(receivingText) { "Unexpected WebSocket continuation frame" }
                0x1 -> receivingText = true
                0x8 -> throw BrowserTransportException("Browser debugger WebSocket closed")
                0x9 -> {
                    sendFrame(0xA, payload)
                    continue
                }
                0xA -> continue
                else -> continue
            }
            fragments += payload
            totalSize += payload.size
            if (finalFrame) {
                val combined = ByteArray(totalSize)
                var offset = 0
                for (fragment in fragments) {
                    fragment.copyInto(combined, offset)
                    offset += fragment.size
                }
                return combined.decodeToString()
            }
        }
    }

    fun close() {
        runCatching { sendFrame(0x8, ByteArray(0)) }
        socket.close()
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val lengthBytes =
            when {
                payload.size < 126 -> 0
                payload.size <= 0xffff -> 2
                else -> 8
            }
        val header = ByteArray(2 + lengthBytes + 4)
        header[0] = (0x80 or opcode).toByte()
        when (lengthBytes) {
            0 -> header[1] = (0x80 or payload.size).toByte()
            2 -> {
                header[1] = (0x80 or 126).toByte()
                header[2] = (payload.size ushr 8).toByte()
                header[3] = payload.size.toByte()
            }
            else -> {
                header[1] = (0x80 or 127).toByte()
                val size = payload.size.toLong()
                for (index in 0 until 8) {
                    header[2 + index] = (size ushr (56 - index * 8)).toByte()
                }
            }
        }
        val maskOffset = 2 + lengthBytes
        for (index in 0 until 4) header[maskOffset + index] = (rand() and 0xff).toByte()
        val maskedPayload = payload.copyOf()
        for (index in maskedPayload.indices) {
            maskedPayload[index] =
                (maskedPayload[index].toInt() xor header[maskOffset + index % 4].toInt()).toByte()
        }
        socket.write(header)
        socket.write(maskedPayload)
    }

    companion object {
        fun connect(port: Int, path: String): SimpleWebSocket {
            val socket = BufferedTcpSocket(connectTcp(port))
            try {
                socket.write(
                    buildString {
                        append("GET $path HTTP/1.1\r\n")
                        append("Host: 127.0.0.1:$port\r\n")
                        append("Upgrade: WebSocket\r\n")
                        append("Connection: Upgrade\r\n")
                        append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
                        append("Sec-WebSocket-Version: 13\r\n")
                        append("\r\n")
                    }.encodeToByteArray(),
                )
                val header = socket.readUntil("\r\n\r\n".encodeToByteArray()).decodeToString()
                check(header.startsWith("HTTP/1.1 101") || header.startsWith("HTTP/1.0 101")) {
                    "WebSocket upgrade failed: ${header.lineSequence().firstOrNull().orEmpty()}"
                }
                return SimpleWebSocket(socket)
            } catch (failure: Throwable) {
                runCatching { socket.close() }
                throw failure
            }
        }
    }
}

private class BufferedTcpSocket(
    private val descriptor: Int,
) {
    private var buffered: ByteArray = ByteArray(0)

    fun write(bytes: ByteArray) {
        var offset = 0
        bytes.usePinned { pinned ->
            while (offset < bytes.size) {
                val written = send(
                    descriptor,
                    pinned.addressOf(offset),
                    (bytes.size - offset).convert(),
                    MSG_NOSIGNAL,
                ).toInt()
                if (written < 0 && errno == EINTR) continue
                if (written <= 0) throw BrowserTransportException("TCP write failed")
                offset += written
            }
        }
    }

    fun readExact(size: Int): ByteArray {
        while (buffered.size < size) fill()
        val result = buffered.copyOfRange(0, size)
        buffered = buffered.copyOfRange(size, buffered.size)
        return result
    }

    fun readUntil(delimiter: ByteArray): ByteArray {
        while (true) {
            val index = buffered.indexOfSubsequence(delimiter)
            if (index >= 0) {
                val end = index + delimiter.size
                val result = buffered.copyOfRange(0, end)
                buffered = buffered.copyOfRange(end, buffered.size)
                return result
            }
            fill()
        }
    }

    fun readToEnd(): ByteArray {
        val chunks = mutableListOf(buffered)
        var total = buffered.size
        buffered = ByteArray(0)
        while (true) {
            val next = receiveChunk() ?: break
            chunks += next
            total += next.size
        }
        val result = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }

    fun close() {
        close(descriptor)
    }

    private fun fill() {
        val next = receiveChunk() ?: throw BrowserTransportException("TCP connection closed")
        buffered += next
    }

    private fun receiveChunk(): ByteArray? {
        val bytes = ByteArray(8192)
        while (true) {
            val received = bytes.usePinned { pinned ->
                recv(descriptor, pinned.addressOf(0), bytes.size.convert(), 0).toInt()
            }
            if (received < 0 && errno == EINTR) continue
            if (received < 0) throw BrowserTransportException("TCP read failed")
            if (received == 0) return null
            return bytes.copyOf(received)
        }
    }
}

private fun connectTcp(port: Int): Int = memScoped {
    val hints = cValue<addrinfo> {
        ai_family = AF_INET
        ai_socktype = SOCK_STREAM
        ai_protocol = IPPROTO_TCP
    }
    val result = alloc<CPointerVar<addrinfo>>()
    check(getaddrinfo("127.0.0.1", port.toString(), hints, result.ptr) == 0) {
        "Could not resolve localhost"
    }
    try {
        var current = result.value
        while (current != null) {
            val info = current.pointed
            val descriptor = socket(info.ai_family, info.ai_socktype, info.ai_protocol)
            if (descriptor >= 0) {
                if (connect(descriptor, info.ai_addr, info.ai_addrlen) == 0) return@memScoped descriptor
                close(descriptor)
            }
            current = info.ai_next
        }
        error("Could not connect to browser debugger on 127.0.0.1:$port")
    } finally {
        freeaddrinfo(result.value)
    }
}

private fun fetchChromiumTargetList(port: Int): String {
    val socket = BufferedTcpSocket(connectTcp(port))
    return try {
        socket.write(
            buildString {
                append("GET /json/list HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }.encodeToByteArray(),
        )
        val header = socket.readUntil("\r\n\r\n".encodeToByteArray()).decodeToString()
        check(header.startsWith("HTTP/1.1 200") || header.startsWith("HTTP/1.0 200")) {
            "HTTP request failed: ${header.lineSequence().firstOrNull().orEmpty()}"
        }
        val contentLength =
            header.lineSequence()
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toIntOrNull()
                ?: error("HTTP response did not provide Content-Length")
        socket.readExact(contentLength).decodeToString()
    } finally {
        socket.close()
    }
}

private fun ByteArray.indexOfSubsequence(needle: ByteArray): Int {
    if (needle.isEmpty()) return 0
    outer@ for (start in 0..size - needle.size) {
        for (index in needle.indices) {
            if (this[start + index] != needle[index]) continue@outer
        }
        return start
    }
    return -1
}

private fun networkToHostShort(value: UShort): UShort =
    ((value.toInt() and 0xff) shl 8 or ((value.toInt() ushr 8) and 0xff)).toUShort()
