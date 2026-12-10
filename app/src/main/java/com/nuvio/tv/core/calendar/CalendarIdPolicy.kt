package com.nuvio.tv.core.calendar

import com.nuvio.tv.core.contracts.OwnSourcePolicy
import com.nuvio.tv.data.mediaserver.ServerItemRef

/**
 * Fork: which ids upstream's calendar may track: fetch an episode schedule or premiere for through the add-ons' meta
 * endpoints, and sync through `sync_push_calendar_series`. An id that embeds a provider's identity never qualifies:
 * an IPTV id (`xtream:{account}:…` holds the server, username or M3U URL; `m3u:` names the playlist), any other own
 * source's namespaced id ([OwnSourcePolicy]) or a signed-in media server's item ([ServerItemRef]). The IPTV prefixes
 * are refused literally as well, so the guard does not depend on the IPTV feature having registered its predicate.
 * Pure; the predicates are injected for tests. Same rule as NuvioMobile's `CalendarIdPolicy` and NuvioDesktop's
 * `CalendarForkPolicy.mayFetchSchedule`.
 */
internal object CalendarIdPolicy {
    private val IPTV_PREFIXES = listOf("xtream:", "m3u:")

    fun mayTrack(
        contentId: String?,
        isOwnContentId: (String) -> Boolean = OwnSourcePolicy::isOwnContentId,
        isServerId: (String) -> Boolean = ServerItemRef::isServerId,
    ): Boolean {
        val id = contentId?.trim().orEmpty()
        if (id.isEmpty()) return false
        if (IPTV_PREFIXES.any { id.startsWith(it, ignoreCase = true) }) return false
        return !isServerId(id) && !isOwnContentId(id)
    }
}

/**
 * Fork (egress): the premiere candidates the episode calendar tracks, and so fetches, beside the shows being followed.
 * None while "Show premieres" (Continue Watching) is off, so opening upstream's calendar page never looks premieres up
 * behind the toggle (Home already obeys it: LibraryPremiereRefreshPolicy). Pure, unit-tested.
 */
internal object CalendarPremiereTrackingPolicy {
    fun <T> premieresToTrack(showPremieresInCw: Boolean, candidates: List<T>): List<T> =
        if (showPremieresInCw) candidates else emptyList()
}
