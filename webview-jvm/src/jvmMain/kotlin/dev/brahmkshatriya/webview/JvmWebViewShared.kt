package dev.brahmkshatriya.webview

import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.nio.file.Files

internal enum class JvmHostOs(val slug: String) {
    Linux("linux"),
    Windows("windows"),
    MacOs("macos"),
}

internal fun currentHostOs(): JvmHostOs {
    val name = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        name.contains("win") -> JvmHostOs.Windows
        name.contains("mac") -> JvmHostOs.MacOs
        else -> JvmHostOs.Linux
    }
}

internal fun currentHostArch(): String =
    if (System.getProperty("os.arch").orEmpty().lowercase() in setOf("aarch64", "arm64")) {
        "aarch64"
    } else {
        "x86_64"
    }

internal class JvmWebViewFrame(
    val width: Int,
    val height: Int,
    val stride: Int,
    val pixels: ByteArray,
    val serial: Long,
)

internal interface JvmRenderableWebViewController : WebViewController {
    val frames: StateFlow<JvmWebViewFrame?>

    fun setViewport(width: Int, height: Int, scale: Float)

    fun setFocused(focused: Boolean)

    fun pointerMotion(x: Int, y: Int, timeMillis: Int, modifiers: Int)

    fun pointerButton(x: Int, y: Int, timeMillis: Int, button: Int, pressed: Boolean, modifiers: Int)

    fun scroll(x: Int, y: Int, timeMillis: Int, deltaX: Double, deltaY: Double, modifiers: Int)

    fun key(composeKey: Long, codePoint: Int, pressed: Boolean, modifiers: Int)
}

/** JVM system WebView backend backed by WPE WebKit on Linux, WebView2 on Windows, and WKWebView on macOS. */
public object SystemWebViewBackend : WebViewBackendProvider {
    override val id: WebViewBackendId = WebViewBackendId.System

    override val displayName: String
        get() = when (currentHostOs()) {
            JvmHostOs.Linux -> "WPE WebKit"
            JvmHostOs.Windows -> "Windows WebView2"
            JvmHostOs.MacOs -> "macOS WKWebView"
        }

    override val capabilities: WebViewCapabilities
        get() = when (currentHostOs()) {
            JvmHostOs.Linux -> linuxCapabilities
            JvmHostOs.Windows -> windowsCapabilities
            JvmHostOs.MacOs -> macosCapabilities
        }

    override fun availability(): WebViewBackendAvailability = when (currentHostOs()) {
        JvmHostOs.Linux -> linuxWpeAvailability()
        JvmHostOs.Windows -> windowsWebView2Availability()
        JvmHostOs.MacOs -> macosWebKitAvailability()
    }

    override fun create(config: WebViewConfig): WebViewController = when (currentHostOs()) {
        JvmHostOs.Linux -> createLinuxWpeController(config)
        JvmHostOs.Windows -> createWindowsWebView2Controller(config)
        JvmHostOs.MacOs -> createMacosWebKitController(config)
    }

    override suspend fun clearData(profile: WebViewProfile) {
        when (currentHostOs()) {
            JvmHostOs.Windows -> deleteWindowsWebView2Profile(profile)
            JvmHostOs.Linux,
            JvmHostOs.MacOs -> Unit
        }
    }

    override suspend fun deleteProfile(profile: WebViewProfile) {
        when (currentHostOs()) {
            JvmHostOs.Linux -> deleteLinuxWpeProfile(profile)
            JvmHostOs.Windows -> deleteWindowsWebView2Profile(profile)
            JvmHostOs.MacOs -> Unit
        }
    }

    internal val linuxCapabilities: WebViewCapabilities = WebViewCapabilities.of(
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

    internal val windowsCapabilities: WebViewCapabilities = WebViewCapabilities.of(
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

    internal val macosCapabilities: WebViewCapabilities = WebViewCapabilities.of(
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
}

public fun platformBackendProviders(): List<WebViewBackendProvider> = listOf(SystemWebViewBackend)

internal fun <T : Library> loadNativeBridge(
    os: JvmHostOs,
    libraryFileName: String,
    companionFiles: List<String> = emptyList(),
    bridgeClass: Class<T>,
): T {
    val overridePath = System.getenv("WEBVIEW_KMP_JVM_NATIVE_LIBRARY")?.takeIf(String::isNotBlank)
    val libraryPath = overridePath ?: extractNativeLibrary(os, libraryFileName, companionFiles).absolutePath
    return Native.load(
        libraryPath,
        bridgeClass,
        mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"),
    )
}

private fun extractNativeLibrary(
    os: JvmHostOs,
    libraryFileName: String,
    companionFiles: List<String>,
): File {
    val arch = currentHostArch()
    val resourceDir = "/native/${os.slug}-$arch"
    val tempDir = Files.createTempDirectory("webview-kmp-${os.slug}-").toFile().apply { deleteOnExit() }
    for (companion in companionFiles) {
        val stream = SystemWebViewBackend::class.java.getResourceAsStream("$resourceDir/$companion") ?: continue
        val target = File(tempDir, companion).apply { deleteOnExit() }
        stream.use { input -> target.outputStream().use(input::copyTo) }
    }
    val stream = SystemWebViewBackend::class.java.getResourceAsStream("$resourceDir/$libraryFileName")
        ?: error("Missing bundled JVM native bridge $resourceDir/$libraryFileName")
    val target = File(tempDir, libraryFileName).apply { deleteOnExit() }
    stream.use { input -> target.outputStream().use(input::copyTo) }
    return target
}

internal fun parseCookiesJson(text: String): List<WebViewCookie> =
    Json.parseToJsonElement(text).jsonArray.mapNotNull { element ->
        runCatching {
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
    }

internal fun parseNavigationHeadersJson(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
        Json.parseToJsonElement(raw).jsonObject.mapNotNull { (key, value) ->
            val content = value.jsonPrimitive.contentOrNull ?: return@mapNotNull null
            key to content
        }.toMap()
    }.getOrDefault(emptyMap())
}

internal fun cookieHost(url: String): String {
    val authority = url.substringAfter("://", url).substringBefore('/')
    return authority.substringBefore(':').trim().also {
        require(it.isNotEmpty()) { "Cookie URL has no host: $url" }
    }
}

internal fun Boolean?.toNativeBoolean(): Int = when (this) {
    true -> 1
    false -> 0
    null -> -1
}

internal fun WebViewCookieSameSite?.toNativeSameSite(): Int = when (this) {
    WebViewCookieSameSite.None -> 0
    WebViewCookieSameSite.Lax -> 1
    WebViewCookieSameSite.Strict -> 2
    null -> -1
}

internal fun escapeHtmlAttribute(value: String): String =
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

internal fun readAwtClipboardText(): String? = runCatching {
    val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    if (clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
        clipboard.getData(DataFlavor.stringFlavor) as? String
    } else {
        null
    }
}.getOrNull()
