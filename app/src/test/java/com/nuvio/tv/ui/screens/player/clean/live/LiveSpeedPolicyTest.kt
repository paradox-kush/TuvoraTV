package com.nuvio.tv.ui.screens.player.clean.live

import com.nuvio.tv.core.contracts.LivePausePhase
import com.nuvio.tv.core.contracts.LivePauseView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F58: speed on live only while time-shifted, never at the live edge. */
class LiveSpeedPolicyTest {

    private fun shifted(behindMs: Long) = LivePauseView(phase = LivePausePhase.SHIFTED, behindLiveMs = behindMs)

    @Test
    fun `speed is not offered at the live edge`() {
        assertFalse("off", LiveSpeedPolicy.offered(LivePauseView.OFF))
        assertFalse("preparing", LiveSpeedPolicy.offered(LivePauseView(phase = LivePausePhase.PREPARING)))
        assertFalse("failed", LiveSpeedPolicy.offered(LivePauseView(phase = LivePausePhase.FAILED)))
    }

    @Test
    fun `speed is offered while time-shifted`() {
        assertTrue(LiveSpeedPolicy.offered(shifted(60_000L)))
    }

    @Test
    fun `going live resets any speed to normal`() {
        assertEquals("edge", 1f, LiveSpeedPolicy.effectiveSpeed(2f, LivePauseView.OFF), 0f)
        assertEquals("failed", 1f, LiveSpeedPolicy.effectiveSpeed(0.5f, LivePauseView(phase = LivePausePhase.FAILED)), 0f)
    }

    @Test
    fun `a fast speed far behind the edge is kept`() {
        assertEquals(2f, LiveSpeedPolicy.effectiveSpeed(2f, shifted(120_000L)), 0f)
    }

    @Test
    fun `a fast speed that catches up with the edge drops to normal`() {
        assertEquals("at headroom", 1f, LiveSpeedPolicy.effectiveSpeed(1.5f, shifted(5_000L)), 0f)
        assertEquals("inside", 1f, LiveSpeedPolicy.effectiveSpeed(2f, shifted(1_000L)), 0f)
        assertEquals("just outside", 1.5f, LiveSpeedPolicy.effectiveSpeed(1.5f, shifted(5_001L)), 0f)
    }

    @Test
    fun `a slow speed near the edge is kept because it only adds headroom`() {
        assertEquals(0.5f, LiveSpeedPolicy.effectiveSpeed(0.5f, shifted(1_000L)), 0f)
        assertEquals(0.25f, LiveSpeedPolicy.effectiveSpeed(0.25f, shifted(0L)), 0f)
    }

    @Test
    fun `the vod player offers speed for vod and catch-up but not a live stream at the edge`() {
        assertTrue("vod", LiveSpeedPolicy.vodPlayerOffers(isLive = false, isCatchUp = false))
        assertTrue("catch-up", LiveSpeedPolicy.vodPlayerOffers(isLive = true, isCatchUp = true))
        assertFalse("live edge", LiveSpeedPolicy.vodPlayerOffers(isLive = true, isCatchUp = false))
    }
}
