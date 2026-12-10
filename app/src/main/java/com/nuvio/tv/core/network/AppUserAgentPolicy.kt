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
     * an agent, it is not http(s), it goes to an IPTV / own-source host, or it is YouTube media). Trailers are YouTube
     * or add-on direct URLs; only the add-on ones name the app. YouTube media keeps exactly what it sent before:
     * [com.nuvio.tv.data.trailer.InAppYouTubeExtractor] impersonates YouTube's own clients, googlevideo is known to
     * reject some agents with a 403, and its URLs are only proven to play with the stock agent.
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
        if (isYouTubeHost(host)) return null
        val path = uri.rawPath.orEmpty()
        return if (shouldNameApp(existingUserAgent, host, path, isPanelHost)) appUserAgent(versionName) else null
    }

    /** YouTube's media and page hosts, and their subdomains: what the YouTube extractor hands the player. */
    private val YOUTUBE_HOSTS = listOf("googlevideo.com", "youtube.com", "ytimg.com", "youtube-nocookie.com")

    fun isYouTubeHost(host: String): Boolean {
        val h = host.trim().trimEnd('.').lowercase()
        return YOUTUBE_HOSTS.any { h == it || h.endsWith(".$it") }
    }
}
