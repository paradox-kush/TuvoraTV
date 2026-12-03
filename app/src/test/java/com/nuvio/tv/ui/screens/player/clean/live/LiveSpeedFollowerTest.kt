package com.nuvio.tv.ui.screens.player.clean.live

import com.nuvio.tv.core.contracts.LivePausePhase
import com.nuvio.tv.core.contracts.LivePauseView
import org.junit.Assert.assertEquals
import org.junit.Test

/** F58: what the live players send to the engine as the time-shift view changes. */
class LiveSpeedFollowerTest {

    private val sent = mutableListOf<Float>()
    private val follower = LiveSpeedFollower { sent += it }
    private fun shifted(behindMs: Long) = LivePauseView(phase = LivePausePhase.SHIFTED, behindLiveMs = behindMs)

    @Test
    fun `a pick at the live edge sends nothing and stays at normal`() {
        follower.request(2f)
        assertEquals("sent", emptyList<Float>(), sent)
        assertEquals("shown", 1f, follower.speed.value, 0f)
    }

    @Test
    fun `a pick while time-shifted is sent once and position ticks send nothing more`() {
        follower.onView(shifted(120_000L))
        follower.request(1.5f)
        follower.onView(shifted(119_000L))
        follower.onView(shifted(118_000L))
        assertEquals(listOf(1.5f), sent)
    }

    @Test
    fun `catching up with the edge drops to normal once`() {
        follower.onView(shifted(60_000L))
        follower.request(2f)
        follower.onView(shifted(4_000L))
        follower.onView(shifted(3_000L))
        assertEquals("sent", listOf(2f, 1f), sent)
        assertEquals("shown", 1f, follower.speed.value, 0f)
    }

    @Test
    fun `go live resets to normal`() {
        follower.onView(shifted(60_000L))
        follower.request(0.5f)
        follower.onView(LivePauseView.OFF)
        assertEquals(listOf(0.5f, 1f), sent)
    }

    @Test
    fun `a new session re-sends the speed it should run at`() {
        follower.onView(shifted(60_000L))
        follower.request(1.5f)
        follower.onSessionStarted()
        assertEquals(listOf(1.5f, 1.5f), sent)
    }
}
