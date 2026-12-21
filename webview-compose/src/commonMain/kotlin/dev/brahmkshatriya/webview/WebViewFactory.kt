package dev.brahmkshatriya.webview

import kotlinx.coroutines.CancellationException

/** Returns the WebView backend providers implemented by the current platform. */
public expect fun platformWebViewBackends(): List<WebViewBackendProvider>

/**
 * Creates a WebView using the first available backend in [order].
 *
 * Platforms may register additional providers alongside the system backend; callers can select
 * them explicitly through [order] without changing the controller API.
 */
public fun createWebViewController(
    order: List<WebViewBackendId> = listOf(WebViewBackendId.System),
    config: WebViewConfig = WebViewConfig(),
    requiredCapabilities: Set<WebViewCapability> = emptySet(),
): WebViewController =
    WebViewBackendSelector(platformWebViewBackends()).create(order, config, requiredCapabilities)

/** Clears stored WebView data for [profile] across matching available platform backends. */
public suspend fun clearWebViewData(
    profile: WebViewProfile,
    order: List<WebViewBackendId> = platformWebViewBackends().map(WebViewBackendProvider::id),
) {
    val byId = platformWebViewBackends().associateBy(WebViewBackendProvider::id)
    for (id in order.distinct()) {
        val provider = byId[id] ?: continue
        if (provider.availability() is WebViewBackendAvailability.Available) {
            try {
                provider.clearData(profile)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }
}

/** Deletes stored WebView profile state for [profile] across matching available platform backends. */
public suspend fun deleteWebViewProfile(
    profile: WebViewProfile,
    order: List<WebViewBackendId> = platformWebViewBackends().map(WebViewBackendProvider::id),
) {
    val byId = platformWebViewBackends().associateBy(WebViewBackendProvider::id)
    for (id in order.distinct()) {
        val provider = byId[id] ?: continue
        if (provider.availability() is WebViewBackendAvailability.Available) {
            try {
                provider.deleteProfile(profile)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }
}
