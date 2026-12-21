package dev.brahmkshatriya.webview

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class JvmSystemWebViewTest {
    @Test
    fun backendIsRegisteredAndAvailable() {
        val providers = platformBackendProviders()
        assertEquals(listOf(WebViewBackendId.System), providers.map(WebViewBackendProvider::id))
        assertEquals(WebViewBackendAvailability.Available, SystemWebViewBackend.availability())
    }

    @Test
    fun navigationJavascriptHeadersCookiesMessagingAndPixelRenderingWork() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/page1") { exchange ->
            val headerValue = exchange.requestHeaders.getFirst("X-WebView-Test") ?: "MISSING"
            val html = """
                <!doctype html>
                <html>
                <head><title>Page One</title></head>
                <body style="margin:0;background:#ff3366;">
                <div id="hdr">$headerValue</div>
                <script>
                    window.answer = 41;
                    window.receivedFromHost = null;
                    window.webviewKmp = window.webviewKmp || {};
                    window.webviewKmp.onmessage = e => { window.receivedFromHost = e.data; };
                    if (window.webviewKmp.postMessage) window.webviewKmp.postMessage('hello-from-page');
                </script>
                </body>
                </html>
            """.trimIndent().toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        server.createContext("/page2") { exchange ->
            val html = """
                <!doctype html>
                <html>
                <head><title>Page Two</title></head>
                <body style="margin:0;background:#22cc88;">
                <script>window.answer = 42;</script>
                </body>
                </html>
            """.trimIndent().toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        server.createContext("/blocked") { exchange ->
            val html = "<html><head><title>Blocked</title></head></html>".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        server.start()

        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val controller = SystemWebViewBackend.create(
            WebViewConfig(
                profile = WebViewProfile.Ephemeral,
                userScripts = listOf(
                    WebViewUserScript(
                        source = "window.userScriptInjected = 'yes';",
                        injectionTime = WebViewUserScriptInjectionTime.DocumentStart,
                    ),
                ),
                navigationHandler = WebViewNavigationHandler { request ->
                    if (request.url.endsWith("/blocked")) {
                        WebViewNavigationDecision.Cancel
                    } else {
                        WebViewNavigationDecision.Allow
                    }
                },
            ),
        )
        try {
            // Custom request headers + user script + JS evaluation + messaging
            val incomingMessage = async {
                withTimeout(15.seconds) { controller.messages.first() }
            }
            controller.loadUrl("$baseUrl/page1", mapOf("X-WebView-Test" to "HEADER-OK"))
            withTimeout(15.seconds) {
                controller.states.first { it.title == "Page One" && !it.isLoading }
            }
            assertEquals("hello-from-page", incomingMessage.await().data)
            assertEquals(
                JavaScriptResult.Value("\"HEADER-OK\""),
                withTimeout(10.seconds) { controller.evaluateJavaScript("document.getElementById('hdr').textContent") },
            )
            assertEquals(
                JavaScriptResult.Value("\"yes\""),
                withTimeout(10.seconds) { controller.evaluateJavaScript("window.userScriptInjected") },
            )
            assertEquals(
                JavaScriptResult.Value("41"),
                withTimeout(10.seconds) { controller.evaluateJavaScript("window.answer") },
            )
            assertTrue(
                withTimeout(10.seconds) { controller.evaluateJavaScript("throw new Error('boom')") } is JavaScriptResult.Error,
            )

            // Host -> page and page -> host messaging
            controller.postMessage("ping-from-host")
            assertEquals(
                JavaScriptResult.Value("\"ping-from-host\""),
                withTimeout(10.seconds) { controller.evaluateJavaScript("window.receivedFromHost") },
            )

            // Cookies
            controller.cookies.set(
                "$baseUrl/page1",
                WebViewCookie(name = "echo_session", value = "abc123", domain = "127.0.0.1", path = "/"),
            )
            val cookies = controller.cookies.get("$baseUrl/page1")
            assertTrue(cookies.any { it.name == "echo_session" && it.value == "abc123" })
            controller.cookies.delete("$baseUrl/page1", WebViewCookie(name = "echo_session", value = ""))
            assertTrue(controller.cookies.get("$baseUrl/page1").none { it.name == "echo_session" })

            // Navigation + back/forward + cancellation
            controller.loadUrl("$baseUrl/page2")
            val page2 = withTimeout(15.seconds) {
                controller.states.first { it.title == "Page Two" && !it.isLoading }
            }
            assertTrue(page2.canGoBack)
            controller.loadUrl("$baseUrl/blocked")
            // Still on Page Two after blocked navigation
            assertEquals(
                JavaScriptResult.Value("42"),
                withTimeout(10.seconds) { controller.evaluateJavaScript("window.answer") },
            )
            controller.goBack()
            withTimeout(15.seconds) {
                controller.states.first { it.title == "Page One" && !it.isLoading }
            }
            assertTrue(controller.state.canGoForward)

            // Offscreen pixel rendering
            val renderable = controller as JvmRenderableWebViewController
            renderable.setViewport(320, 240, 1f)
            val frame = withTimeoutOrNull(5.seconds) {
                renderable.frames.first { it != null && it.width == 320 && it.height == 240 }
            } ?: throw AssertionError("No rendered frame received; state=${controller.state}")
            assertNotNull(frame)
            assertEquals(320 * 240 * 4, frame.pixels.size)
            // Verify non-blank rendered pixels (#ff3366 -> B=0x66, G=0x33, R=0xff in BGRA)
            val centerOffset = (120 * frame.stride) + (160 * 4)
            val b = frame.pixels[centerOffset].toInt() and 0xFF
            val g = frame.pixels[centerOffset + 1].toInt() and 0xFF
            val r = frame.pixels[centerOffset + 2].toInt() and 0xFF
            assertTrue(r > 200 && g < 100 && b in 60..140, "Expected reddish pixel, got RGB=($r,$g,$b)")
        } finally {
            controller.close()
            server.stop(0)
        }
    }
}
