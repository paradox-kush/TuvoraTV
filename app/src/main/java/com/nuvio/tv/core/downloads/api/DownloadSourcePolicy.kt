package com.nuvio.tv.core.downloads.api

/**
 * Which picked streams can become a download, and how long their link lives. Pure.
 *
 * Mirrors Mobile's `isSupportedDownloadUrl` (no magnet, torrent, HLS or DASH; http(s) only) and adds what
 * TV knows about its own sources: a deferred Stalker edition is minted fresh before each attempt, any
 * other single-use IPTV link cannot be resumed, and a debrid link expires.
 */
object DownloadSourcePolicy {

    data class Facts(
        val url: String?,
        val isTorrentOnly: Boolean = false,
        val isUsenet: Boolean = false,
        val isExternal: Boolean = false,
        val isYouTubeOnly: Boolean = false,
        /** [url] is a not-yet-minted placeholder that the source mints on demand. */
        val isDeferred: Boolean = false,
        /** The stream comes from a provider whose links work once (a Stalker portal). */
        val singleUseProvider: Boolean = false,
        /** [url] came from Tuvora's own debrid resolve. */
        val debridResolved: Boolean = false,
    )

    sealed interface Decision {
        data class Accept(val linkKind: DownloadLinkKind, val renewUrl: String?) : Decision
        data class Reject(val result: DownloadEnqueueResult) : Decision
    }

    fun decide(facts: Facts): Decision {
        if (facts.isUsenet || facts.isTorrentOnly || facts.isExternal || facts.isYouTubeOnly) {
            return Decision.Reject(DownloadEnqueueResult.UNSUPPORTED_FORMAT)
        }
        val url = facts.url?.trim()?.takeIf { it.isNotEmpty() } ?: return Decision.Reject(DownloadEnqueueResult.MISSING_URL)
        if (facts.isDeferred) return Decision.Accept(DownloadLinkKind.SINGLE_USE, renewUrl = url)
        if (!isSupportedUrl(url)) return Decision.Reject(DownloadEnqueueResult.UNSUPPORTED_FORMAT)
        val kind = when {
            facts.singleUseProvider -> DownloadLinkKind.SINGLE_USE
            facts.debridResolved -> DownloadLinkKind.EXPIRING
            else -> DownloadLinkKind.STABLE
        }
        return Decision.Accept(kind, renewUrl = null)
    }

    /**
     * Whether an IPTV account's source type hands out single-use play links (Stalker portals mint a link per play).
     * Compared by value so upstream-aligned callers need not name the fork's account type.
     */
    fun isSingleUseSourceType(sourceType: String?): Boolean = sourceType.equals(STALKER_SOURCE_TYPE, ignoreCase = true)

    /** Mirrors the IPTV account's Stalker source-type value (`"stalker"`), pinned by a test. */
    const val STALKER_SOURCE_TYPE = "stalker"

    fun isSupportedUrl(url: String): Boolean {
        val u = url.trim().lowercase()
        val path = u.substringBefore('?').substringBefore('#')
        if (u.startsWith("magnet:")) return false
        if (path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".mpd") || path.endsWith(".torrent")) return false
        return u.startsWith("http://") || u.startsWith("https://")
    }
}
