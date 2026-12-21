package dev.brahmkshatriya.webview

public data class WebViewBackendId(public val value: String) {
    init {
        require(value.isNotBlank()) { "Backend id must not be blank" }
    }

    override fun toString(): String = value

    public companion object {
        public val System: WebViewBackendId = WebViewBackendId("system")
        public val Chromium: WebViewBackendId = WebViewBackendId("chromium")
        public val Firefox: WebViewBackendId = WebViewBackendId("firefox")
    }
}

public sealed interface WebViewBackendAvailability {
    public data object Available : WebViewBackendAvailability

    public data class Unavailable(public val reason: String) : WebViewBackendAvailability
}

public interface WebViewBackendProvider {
    public val id: WebViewBackendId
    public val displayName: String
    public val capabilities: WebViewCapabilities

    public fun availability(): WebViewBackendAvailability

    public fun create(config: WebViewConfig = WebViewConfig()): WebViewController

    /**
     * Clears stored site data (cookies, web storage, caches) associated with [profile].
     *
     * Passing [WebViewProfile.Ephemeral] sweeps any orphaned ephemeral profiles left behind
     * by previous sessions.
     */
    public suspend fun clearData(profile: WebViewProfile): Unit = Unit

    /**
     * Permanently deletes stored profile state for [profile] (or sweeps orphaned ephemeral
     * profiles when passed [WebViewProfile.Ephemeral]).
     */
    public suspend fun deleteProfile(profile: WebViewProfile): Unit = clearData(profile)
}

public data class WebViewBackendAttempt(
    public val id: WebViewBackendId,
    public val reason: String,
)

public class NoWebViewBackendException(
    public val attempts: List<WebViewBackendAttempt>,
) : IllegalStateException(
    buildString {
        append("No requested WebView backend is available")
        if (attempts.isNotEmpty()) {
            append(": ")
            append(attempts.joinToString { "${it.id} (${it.reason})" })
        }
    },
)

public class WebViewBackendSelector(
    providers: List<WebViewBackendProvider>,
) {
    private val providersById: Map<WebViewBackendId, WebViewBackendProvider> =
        providers.associateBy(WebViewBackendProvider::id)

    init {
        require(providersById.size == providers.size) { "Backend provider ids must be unique" }
    }

    public val providers: List<WebViewBackendProvider> = providers.toList()

    public fun create(
        order: List<WebViewBackendId> = providers.map(WebViewBackendProvider::id),
        config: WebViewConfig = WebViewConfig(),
        requiredCapabilities: Set<WebViewCapability> = emptySet(),
    ): WebViewController {
        val effectiveRequired =
            if (config.initialHeaders.isEmpty()) {
                requiredCapabilities
            } else {
                requiredCapabilities + WebViewCapability.CustomRequestHeaders
            }
        val attempts = mutableListOf<WebViewBackendAttempt>()
        for (id in order.distinct()) {
            val provider = providersById[id]
            if (provider == null) {
                attempts += WebViewBackendAttempt(id, "provider is not registered")
                continue
            }
            tryCreate(id, provider, effectiveRequired, config, attempts)?.let { return it }
        }
        throw NoWebViewBackendException(attempts)
    }

    private fun tryCreate(
        id: WebViewBackendId,
        provider: WebViewBackendProvider,
        effectiveRequired: Set<WebViewCapability>,
        config: WebViewConfig,
        attempts: MutableList<WebViewBackendAttempt>,
    ): WebViewController? {
        val availability = provider.availability()
        if (availability is WebViewBackendAvailability.Unavailable) {
            attempts += WebViewBackendAttempt(id, availability.reason)
            return null
        }
        val missing = effectiveRequired.filterNot { it in provider.capabilities }
        if (missing.isNotEmpty()) {
            attempts += WebViewBackendAttempt(id, "missing capabilities: ${missing.joinToString()}")
            return null
        }
        return try {
            provider.create(config)
        } catch (t: Throwable) {
            attempts += WebViewBackendAttempt(id, t.message ?: t::class.simpleName ?: "creation failed")
            null
        }
    }
}
