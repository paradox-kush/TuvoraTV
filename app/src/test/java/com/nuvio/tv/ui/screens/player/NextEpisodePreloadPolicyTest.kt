package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.contracts.OwnSourcePolicy
import com.nuvio.tv.core.iptv.IptvSourceRegistrations
import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.functionBody
import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.source
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Upstream's next-episode preload (now also triggered before a post-credits skip, sync 19) runs the next
 * episode's search early. For an own-source (IPTV) episode that search mints a single-use Stalker link,
 * so it must never preload.
 */
class NextEpisodePreloadPolicyTest {
    @Before
    fun wireIptv() {
        OwnSourcePolicy.resetForTest()
        IptvSourceRegistrations.register()
    }

    @After
    fun unwireIptv() = OwnSourcePolicy.resetForTest()

    private fun may(
        nextVideoId: String? = "tt0903747:1:2",
        currentVideoId: String? = "tt0903747:1:1",
        parentMetaId: String? = "tt0903747",
        isCatchUp: Boolean = false,
        singleUseLink: Boolean = false,
    ) = NextEpisodePreloadPolicy.mayPreload(nextVideoId, currentVideoId, parentMetaId, isCatchUp, singleUseLink)

    @Test
    fun `an add-on episode may preload its next episode`() {
        assertEquals("plain add-on episode", true, may())
    }

    @Test
    fun `an Xtream or Stalker next episode never preloads`() {
        assertEquals("next is xtream/stalker", false, may(nextVideoId = "xtream:acc:series:42:1:2"))
    }

    @Test
    fun `an IPTV episode playing now never preloads`() {
        assertEquals("current is iptv", false, may(currentVideoId = "xtream:acc:series:42:1:1"))
    }

    @Test
    fun `an IPTV series parent never preloads`() {
        assertEquals("parent is iptv", false, may(parentMetaId = "xtream:acc:series:42"))
    }

    @Test
    fun `an M3U episode never preloads`() {
        assertEquals("m3u", false, may(nextVideoId = "m3u:https://host/list.m3u#ep2"))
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
        assertTrue("the gate must not depend on the optional IPTV classifier", !body.contains("refreshableIptvId"))
    }
}
