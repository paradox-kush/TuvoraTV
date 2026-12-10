package com.nuvio.tv.core.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins `start_kind` attribution: first claimant within the window of process start. JUnit: (msg, expected, actual). */
class StartKindPolicyTest {

    @Test
    fun `a job that starts right after process start claims the run`() {
        assertTrue("fresh process", StartKindPolicy.shouldRecord(existing = null, processAgeMs = 800L))
        assertTrue("edge of window", StartKindPolicy.shouldRecord(null, StartKindPolicy.WINDOW_MS))
    }

    @Test
    fun `the first claimant wins`() {
        assertFalse("ui launched first", StartKindPolicy.shouldRecord(existing = StartKind.UI.wire, processAgeMs = 1_000L))
    }

    @Test
    fun `a job inside a long-running process did not start it`() {
        assertFalse("an hour in", StartKindPolicy.shouldRecord(null, 60 * 60_000L))
        assertFalse("just past window", StartKindPolicy.shouldRecord(null, StartKindPolicy.WINDOW_MS + 1))
        assertFalse("clock oddity", StartKindPolicy.shouldRecord(null, -1L))
    }

    @Test
    fun `wire names are stable telemetry values`() {
        assertEquals("ui", "ui", StartKind.UI.wire)
        assertEquals("channel", "tv_channel_job", StartKind.TV_CHANNEL_JOB.wire)
        assertEquals("iptv", "iptv_refresh_worker", StartKind.IPTV_REFRESH_WORKER.wire)
    }
}
