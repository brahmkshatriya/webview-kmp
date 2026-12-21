package dev.brahmkshatriya.webview

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

internal class AndroidCookieStore(
    private val managerProvider: () -> CookieManager? = { CookieManager.getInstance() },
    private val isClosed: () -> Boolean = { false },
    private val registerAbort: (() -> Unit) -> () -> Unit = { {} },
) : WebViewCookieStore {
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun manager(): CookieManager =
        requireNotNull(managerProvider()) {
            "The Android WebView profile is not attached yet; render the WebView before accessing its cookies"
        }

    override suspend fun get(url: String): List<WebViewCookie> = onMain {
        manager().getCookie(url)
            ?.split(';')
            ?.mapNotNull { raw ->
                val part = raw.trim()
                if (part.isEmpty()) return@mapNotNull null
                val separator = part.indexOf('=')
                if (separator < 0) WebViewCookie(name = part, value = "")
                else WebViewCookie(
                    name = part.substring(0, separator).trim(),
                    value = part.substring(separator + 1).trim(),
                )
            }
            .orEmpty()
    }

    override suspend fun set(url: String, cookie: WebViewCookie): Unit =
        setRaw(url, cookie.toSetCookieValue())

    override suspend fun delete(url: String, cookie: WebViewCookie): Unit =
        setRaw(
            url,
            cookie.copy(value = "", expiresAtMillis = 0L).toSetCookieValue(maxAgeSeconds = 0),
        )

    override suspend fun clear(): Unit = awaitMainCallback { complete, fail ->
        val manager = manager()
        manager.removeAllCookies {
            flushAndComplete(manager, complete, fail)
        }
    }

    private suspend fun setRaw(url: String, value: String): Unit = awaitMainCallback { complete, fail ->
        val manager = manager()
        manager.setCookie(url, value) {
            flushAndComplete(manager, complete, fail)
        }
    }

    private fun flushAndComplete(
        manager: CookieManager,
        complete: (Unit) -> Unit,
        fail: (Throwable) -> Unit,
    ) {
        try {
            manager.flush()
            complete(Unit)
        } catch (t: Throwable) {
            fail(t)
        }
    }

    private suspend fun <T> onMain(block: () -> T): T = awaitMainCallback { complete, _ ->
        complete(block())
    }

    private suspend fun <T> awaitMainCallback(
        block: (complete: (T) -> Unit, fail: (Throwable) -> Unit) -> Unit,
    ): T = suspendCancellableCoroutine { continuation ->
        if (isClosed()) {
            if (continuation.isActive) {
                continuation.resumeWithException(IllegalStateException("WebViewController is closed"))
            }
            return@suspendCancellableCoroutine
        }
        val completed = AtomicBoolean(false)
        var unregister: () -> Unit = {}
        val finishSuccess: (T) -> Unit = { value ->
            if (completed.compareAndSet(false, true)) {
                unregister()
                if (continuation.isActive) continuation.resume(value)
            }
        }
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
            completed.set(true)
            unregister()
        }
        if (isClosed()) {
            finishError(IllegalStateException("WebViewController is closed"))
            return@suspendCancellableCoroutine
        }
        runOnMain {
            if (isClosed()) {
                finishError(IllegalStateException("WebViewController is closed"))
                return@runOnMain
            }
            try {
                block(finishSuccess, finishError)
            } catch (t: Throwable) {
                finishError(t)
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }
}

private fun WebViewCookie.toSetCookieValue(maxAgeSeconds: Long? = null): String = buildString {
    append(name)
    append('=')
    append(value)
    domain?.takeIf(String::isNotBlank)?.let { append("; Domain=").append(it) }
    append("; Path=").append(path?.takeIf(String::isNotBlank) ?: "/")
    expiresAtMillis?.let { append("; Expires=").append(httpDate(it)) }
    maxAgeSeconds?.let { append("; Max-Age=").append(it) }
    if (secure == true) append("; Secure")
    if (httpOnly == true) append("; HttpOnly")
    sameSite?.let { append("; SameSite=").append(it.name) }
}

private fun httpDate(timestampMillis: Long): String =
    SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("GMT")
    }.format(Date(timestampMillis))
