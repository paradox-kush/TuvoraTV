package com.nuvio.tv.core.iptv.stalker

import com.nuvio.tv.core.iptv.stalker.StalkerLineupPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class StalkerLineupPolicyTest {
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L

    @Test
    fun `nothing stored waits for the fetch`() {
        assertEquals(Action.FETCH, StalkerLineupPolicy.decide(null, null, 0, now, force = false))
    }

    @Test
    fun `a fresh lineup is served`() {
        assertEquals(Action.SERVE_STORED, StalkerLineupPolicy.decide(now - 2 * hour, 26_000, 0, now, force = false))
    }

    @Test
    fun `a due lineup is served and refreshed in the background`() {
        assertEquals(
            "a day-old 26k lineup never makes the viewer wait for the download",
            Action.SERVE_STORED_AND_REFRESH, StalkerLineupPolicy.decide(now - 24 * hour, 26_000, 0, now, force = false),
        )
    }

    @Test
    fun `the playlist's own interval decides when a refresh is due`() {
        assertEquals(Action.SERVE_STORED, StalkerLineupPolicy.decide(now - 30 * hour, 10, 48, now, force = false))
        assertEquals(Action.SERVE_STORED_AND_REFRESH, StalkerLineupPolicy.decide(now - 50 * hour, 10, 48, now, force = false))
    }

    @Test
    fun `a due but empty stored lineup waits for the fetch`() {
        assertEquals(Action.FETCH, StalkerLineupPolicy.decide(now - 24 * hour, 0, 0, now, force = false))
    }

    @Test
    fun `an explicit refresh always fetches`() {
        assertEquals(Action.FETCH, StalkerLineupPolicy.decide(now - hour, 26_000, 0, now, force = true))
    }
}
