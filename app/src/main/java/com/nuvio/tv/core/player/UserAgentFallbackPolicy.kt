package com.nuvio.tv.core.player

/**
 * Whether a playback request that a server rejected with 403/428 under a browser User-Agent may be
 * repeated once with a non-browser agent (upstream's UA fallback, 64bd09ada / bfb71eb69).
 *
 * Like the HTTP/2 retry ([Http2RetryPolicy]) the repeat is a SECOND request for the same URL. An IPTV
 * panel, a Stalker / catch-up single-use link, a playlist resolved through its own DNS or a media
 * server never takes it: there a 403 means "spent", "expired" or "not signed in", and a repeat can
 * only burn a single-use link or the line's connection budget. Only a plain add-on / CDN stream may.
 * Pure: the host classes arrive as predicates so this tests without the IPTV registry; a null host
 * means "decide on the link flags only" (the client-level check).
 */
object UserAgentFallbackPolicy {
    fun allowed(
        host: String?,
        singleUseLink: Boolean,
        playlistDnsInUse: Boolean,
        isPanelHost: (String) -> Boolean,
        isMediaServerHost: (String) -> Boolean,
    ): Boolean {
        if (singleUseLink || playlistDnsInUse) return false
        val normalized = host?.trim()?.removePrefix("[")?.removeSuffix("]")?.trimEnd('.')?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: return host == null
        return !isPanelHost(normalized) && !isMediaServerHost(normalized)
    }
}
