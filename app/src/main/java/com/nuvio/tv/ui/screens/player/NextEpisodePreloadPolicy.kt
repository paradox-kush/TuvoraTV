package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.contracts.OwnSourcePolicy

/**
 * Upstream's next-episode preload (sync 19: also fired ahead of a post-credits skip) runs the next
 * episode's whole source search early and throws the results away unless its shared search cache
 * keeps them. For an own-source episode (IPTV Xtream/Stalker "xtream:…", M3U "m3u:…") that search IS
 * the play resolve: a Stalker `create_link` is minted (single-use, and on a max_connections=1 line it
 * competes with the episode still playing) and then discarded, so the real "next episode" mints again.
 * The same holds for a catch-up replay or any single-use link. Those never preload; the next episode
 * resolves fresh when it is actually played. Pure so it tests without the player; twin of the
 * NuvioMobile/NuvioDesktop `NextEpisodePreloadPolicy`.
 */
internal object NextEpisodePreloadPolicy {
    fun mayPreload(
        nextVideoId: String?,
        currentVideoId: String?,
        parentMetaId: String?,
        isCatchUp: Boolean,
        singleUseLink: Boolean,
    ): Boolean =
        !isCatchUp && !singleUseLink &&
            listOf(nextVideoId, currentVideoId, parentMetaId).none(OwnSourcePolicy::isOwnContentId)
}
