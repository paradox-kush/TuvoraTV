package com.nuvio.tv.data.repository

import com.nuvio.tv.core.contracts.OwnSourcePolicy
import com.nuvio.tv.core.contracts.PlaybackTrustHosts
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream

/**
 * Fork guard for upstream's 15-minute shared stream-search cache ([StreamSearchSessionCache], item 12).
 *
 * Upstream reuses a finished source search for 15 minutes. That is safe for add-on, plugin and debrid
 * results, and wrong for anything an own source handed out: an IPTV (Xtream / M3U / Stalker) copy, a
 * catch-up replay, a single-use or per-play minted link, or a signed-in media server's result. Those are
 * minted per play and may carry a token, so replaying a stored copy spends a dead link (memory
 * `nuvio-stalker-link-refresh`, playback skill 7.5).
 *
 * The rule, in two layers:
 *  - [mayCacheRequest]: an own-source content id or a catch-up request never enters the cache at all.
 *  - [mayCacheResult]: a result holding even one own-source / single-use / media-server stream is never
 *    retained after its search ends, never handed to a later observer and never peeked. Whole result, not
 *    a filtered copy: a cache hit without the IPTV rows would silently hide the viewer's IPTV copies.
 *
 * Pure: host checks are injected so the decision tests without the registries.
 */
internal object StreamSearchCachePolicy {
    /** Literal own-source id prefixes, checked even if the registry was never populated (tests, early start). */
    private val OWN_CONTENT_ID_PREFIXES = listOf("xtream:", "m3u:")

    /** Matched Stalker candidates are listed with this marker and minted at play time (XtreamStreamSource). */
    private const val STALKER_DEFERRED_PREFIX = "stalker-deferred:"

    /** Stream tags set by the own-source lanes (XtreamStreamSource, StreamRepositoryImpl, ServerStreams). */
    private val OWN_SOURCE_KINDS = setOf("iptv", "media_server")

    /** Query keys that mark a minted, per-play or signed link (Stalker play_token, media-server tokens). */
    private val TOKEN_QUERY_KEYS = setOf(
        "play_token", "token", "x-plex-token", "api_key", "apikey", "x-emby-token", "x-mediabrowser-token",
    )

    fun mayCacheRequest(videoId: String, isCatchUp: Boolean = false): Boolean {
        if (isCatchUp) return false
        val id = videoId.trim()
        if (OWN_CONTENT_ID_PREFIXES.any { id.startsWith(it, ignoreCase = true) }) return false
        // A signed-in media server's own item (its results resolve with the server's token at play time).
        if (com.nuvio.tv.data.mediaserver.ServerItemRef.isServerId(id)) return false
        return !OwnSourcePolicy.isOwnContentId(id)
    }

    fun mayCacheResult(
        groups: List<AddonStreams>,
        isPanelHost: (String) -> Boolean = PlaybackTrustHosts::isPanelHost,
        isMediaServerHost: (String) -> Boolean = PlaybackTrustHosts::isMediaServerHost,
    ): Boolean = groups.none { group ->
        OwnSourcePolicy.isOwnStreamLabel(group.addonName) ||
            group.streams.any { isNeverCached(it, isPanelHost, isMediaServerHost) }
    }

    fun isNeverCached(
        stream: Stream,
        isPanelHost: (String) -> Boolean = PlaybackTrustHosts::isPanelHost,
        isMediaServerHost: (String) -> Boolean = PlaybackTrustHosts::isMediaServerHost,
    ): Boolean {
        if (stream.deviceSourceKind?.lowercase() in OWN_SOURCE_KINDS) return true
        if (stream.serverTarget != null) return true
        if (OwnSourcePolicy.isOwnStreamLabel(stream.addonName)) return true
        if (OwnSourcePolicy.isOwnProviderId(stream.sourceId)) return true
        if (OwnSourcePolicy.isNeverCachedLinkId(stream.sourceId)) return true
        return listOfNotNull(stream.url, stream.externalUrl).any { isNeverCachedUrl(it, isPanelHost, isMediaServerHost) }
    }

    private fun isNeverCachedUrl(
        url: String,
        isPanelHost: (String) -> Boolean,
        isMediaServerHost: (String) -> Boolean,
    ): Boolean {
        val trimmed = url.trim()
        if (trimmed.startsWith(STALKER_DEFERRED_PREFIX, ignoreCase = true)) return true
        if (OWN_CONTENT_ID_PREFIXES.any { trimmed.startsWith(it, ignoreCase = true) }) return true
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return false
        val host = uri.host?.lowercase()
        if (host != null && (isPanelHost(host) || isMediaServerHost(host))) return true
        val queryKeys = uri.rawQuery.orEmpty().split('&')
            .map { it.substringBefore('=').lowercase() }
            .filter { it.isNotEmpty() }
        return queryKeys.any { it in TOKEN_QUERY_KEYS }
    }
}
