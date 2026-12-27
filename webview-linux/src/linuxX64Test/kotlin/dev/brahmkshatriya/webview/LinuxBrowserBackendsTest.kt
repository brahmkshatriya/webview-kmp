@file:OptIn(ExperimentalForeignApi::class)

package dev.brahmkshatriya.webview

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.setenv
import platform.posix.unsetenv
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LinuxBrowserBackendsTest {
    @Test
    fun registersSystemWebKitAndBrowserAlternatives() {
        val providers = platformBackendProviders()
        assertEquals(WebViewBackendId.System, providers.first().id)
        assertEquals("WPE WebKit", SystemWebViewBackend.displayName)

        val ids = providers.map(WebViewBackendProvider::id)
        assertContains(ids, WebViewBackendId.Chromium)
        assertContains(ids, WebViewBackendId.Firefox)
        assertContains(ids, WebViewBackendId.System)
        assertTrue(WebViewCapability.CustomRequestHeaders in ChromiumWebViewBackend.capabilities)
        assertTrue(WebViewCapability.CustomRequestHeaders in FirefoxWebViewBackend.capabilities)
        assertTrue(WebViewCapability.CustomRequestHeaders in SystemWebViewBackend.capabilities)
        assertTrue(WebViewCapability.Cookies in ChromiumWebViewBackend.capabilities)
        assertTrue(WebViewCapability.Cookies in FirefoxWebViewBackend.capabilities)
        assertTrue(WebViewCapability.Cookies in SystemWebViewBackend.capabilities)
        assertTrue(WebViewCapability.WebMessaging in ChromiumWebViewBackend.capabilities)
        assertTrue(WebViewCapability.WebMessaging in FirefoxWebViewBackend.capabilities)
        assertTrue(WebViewCapability.WebMessaging in SystemWebViewBackend.capabilities)
    }

    @Test
    fun linuxBrowserExecutableListsAreUniqueAndIncludeForks() {
        assertEquals(chromiumExecutableNames.distinct(), chromiumExecutableNames)
        assertEquals(firefoxExecutableNames.distinct(), firefoxExecutableNames)
        assertTrue(chromiumExecutableNames.all(String::isNotBlank))
        assertTrue(firefoxExecutableNames.all(String::isNotBlank))
        assertContains(chromiumExecutableNames, "helium-browser")
        assertContains(chromiumExecutableNames, "cromite")
        assertContains(chromiumExecutableNames, "iridium-browser")
        assertContains(chromiumExecutableNames, "trivalent")
        assertContains(firefoxExecutableNames, "firefox-esr")
        assertContains(firefoxExecutableNames, "cachy-browser")
        assertContains(firefoxExecutableNames, "firedragon")
        assertContains(firefoxExecutableNames, "mercury-browser")
    }

    @Test
    fun reportsUnavailableWhenWpeRuntimeDisabled() {
        val previous = getenv("WEBVIEW_KMP_DISABLE_WPE")?.toKString()
        try {
            setenv("WEBVIEW_KMP_DISABLE_WPE", "1", 1)
            val availability = SystemWebViewBackend.availability()
            assertIs<WebViewBackendAvailability.Unavailable>(availability)
            assertTrue(availability.reason.isNotBlank())
            assertFailsWith<IllegalStateException> {
                SystemWebViewBackend.create(WebViewConfig())
            }
        } finally {
            if (previous != null) {
                setenv("WEBVIEW_KMP_DISABLE_WPE", previous, 1)
            } else {
                unsetenv("WEBVIEW_KMP_DISABLE_WPE")
            }
        }
    }
}
