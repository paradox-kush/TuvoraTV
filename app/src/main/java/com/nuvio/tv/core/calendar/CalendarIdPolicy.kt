package com.nuvio.tv.core.calendar

import com.nuvio.tv.core.contracts.OwnSourcePolicy
import com.nuvio.tv.data.mediaserver.ServerItemRef

/**
 * Fork: which ids upstream's episode calendar may fetch an episode schedule (or premiere) for. The schedule is read
 * through the add-ons' meta endpoints, so an id that embeds a provider's identity must never be asked: an IPTV id
 * (`xtream:{account}:…` holds the server, username or the M3U URL), any other own source's namespaced id, or a
 * signed-in media server's item. TV twin of the KMP `CalendarIdPolicy`. Pure; the predicates are injected for tests.
 */
internal object CalendarIdPolicy {
    // Refused by prefix as well, so the guard does not depend on the IPTV feature having registered its predicate.
    private const val IPTV_PREFIX = "xtream:"

    fun mayFetchSchedule(
        contentId: String?,
        isOwnContentId: (String) -> Boolean = { OwnSourcePolicy.isOwnContentId(it) },
        isServerId: (String) -> Boolean = { ServerItemRef.isServerId(it) }
    ): Boolean {
        val id = contentId?.trim().orEmpty()
        if (id.isEmpty()) return false
        if (id.startsWith(IPTV_PREFIX, ignoreCase = true)) return false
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
