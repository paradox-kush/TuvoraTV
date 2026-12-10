package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.functionBody
import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream's next-episode preload (now also triggered before a post-credits skip, sync 19) runs the next
 * episode's search early. For IPTV that search mints a single-use Stalker link, so it must never preload.
 */
class NextEpisodePreloadPolicyTest {
    private fun may(
        nextIptvId: String? = null,
        currentIptvId: String? = null,
        isCatchUp: Boolean = false,
        singleUseLink: Boolean = false,
    ) = NextEpisodePreloadPolicy.mayPreload(nextIptvId, currentIptvId, isCatchUp, singleUseLink)

    @Test
    fun `an add-on episode may preload its next episode`() {
        assertEquals("plain add-on episode", true, may())
    }

    @Test
    fun `an IPTV next episode never preloads`() {
        assertEquals("next is iptv", false, may(nextIptvId = "xtream:acc:series:42:1:2"))
    }

    @Test
    fun `an IPTV episode playing now never preloads`() {
        assertEquals("current is iptv", false, may(currentIptvId = "xtream:acc:series:42:1:1"))
    }

    @Test
    fun `catch-up and single-use links never preload`() {
        assertEquals("catch-up", false, may(isCatchUp = true))
        assertEquals("single-use", false, may(singleUseLink = true))
    }

    @Test
    fun `the preload asks the policy before it starts any search`() {
        val body = functionBody(source("PlayerRuntimeControllerStreams.kt"), "fun PlayerRuntimeController.preloadNextEpisodeSources(")
        val gateAt = body.indexOf("NextEpisodePreloadPolicy.mayPreload(")
        val searchAt = body.indexOf("streamRepository.getStreamsFromAllAddons(")
        assertTrue("preloadNextEpisodeSources must consult NextEpisodePreloadPolicy", gateAt >= 0)
        assertTrue("preloadNextEpisodeSources must still search for add-on episodes", searchAt >= 0)
        assertTrue("the policy must gate the search", gateAt < searchAt)
    }
}
