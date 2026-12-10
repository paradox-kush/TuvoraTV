package com.nuvio.tv.ui.screens.player

/**
 * Upstream's next-episode preload runs the next episode's whole source search early and throws the
 * results away unless its shared search cache keeps them. For an IPTV episode that search IS the play
 * resolve: a Stalker `create_link` is minted (single-use, and on a max_connections=1 line it competes
 * with the episode still playing) and then discarded, so the real "next episode" mints again. The same
 * holds for a catch-up replay or any single-use link. Those never preload; the next episode resolves
 * fresh when it is actually played. Pure so it tests without the player.
 */
internal object NextEpisodePreloadPolicy {
    fun mayPreload(
        nextIptvId: String?,
        currentIptvId: String?,
        isCatchUp: Boolean,
        singleUseLink: Boolean,
    ): Boolean = nextIptvId == null && currentIptvId == null && !isCatchUp && !singleUseLink
}
