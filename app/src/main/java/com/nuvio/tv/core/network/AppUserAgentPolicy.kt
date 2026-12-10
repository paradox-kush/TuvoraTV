package com.nuvio.tv.core.network

import java.net.URI

/**
 * Whether a request that names no User-Agent gets the app's own ("Tuvora/<version>"). Twin of the
 * NuvioMobile/NuvioDesktop `AppUserAgentPolicy` (same rule, same panel markers).
 *
 * Fork rule (sync 18, owner decision): never on an IPTV provider's request. Provider firewalls key on the client's
 * fingerprint (the HTTP 456 case), so those requests keep whatever they sent before. A panel is recognised by its host
 * (a saved account, or a stream host an IPTV lane handed out) or, before any account is saved, by the panel API path.
 */
internal object AppUserAgentPolicy {
    private val PANEL_PATH_MARKERS = listOf(
        "/player_api.php", "/get.php", "/xmltv.php", "/panel_api.php",
        "/portal.php", "/server/load.php", "/stalker_portal/", "/c/",
    )

    fun appUserAgent(versionName: String): String = "Tuvora/${versionName.ifBlank { "dev" }}"

    fun shouldNameApp(
        existingUserAgent: String?,
        host: String,
        encodedPath: String,
        isPanelHost: (String) -> Boolean,
    ): Boolean {
        if (!existingUserAgent.isNullOrBlank()) return false
        if (isPanelHost(host)) return false
        val path = encodedPath.lowercase()
        return PANEL_PATH_MARKERS.none { path == it.trimEnd('/') || path.startsWith(it) || path.endsWith(it) }
    }

    /**
     * The User-Agent a trailer request to [url] should carry, or null to leave the request as it was (it already names
     * an agent, it is not http(s), or it goes to an IPTV / own-source host). Trailers are YouTube or add-on direct URLs.
     */
    fun trailerUserAgent(
        url: String,
        existingUserAgent: String?,
        versionName: String,
        isPanelHost: (String) -> Boolean,
    ): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.trim('[', ']')?.trimEnd('.')?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val path = uri.rawPath.orEmpty()
        return if (shouldNameApp(existingUserAgent, host, path, isPanelHost)) appUserAgent(versionName) else null
    }
}
