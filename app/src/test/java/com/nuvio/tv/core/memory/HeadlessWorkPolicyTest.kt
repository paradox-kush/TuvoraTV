package com.nuvio.tv.core.memory

import com.nuvio.tv.core.contracts.HeadlessJobKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins [HeadlessWorkPolicy] — the 2026-12-10 headless kill/restart loop: the launcher-channel job ran on a
 * fixed 5 s deadline with no idle constraint and `onStopJob` returned true on every box, so a 1.3–2 GB box
 * under pressure kept killing and restarting the same job-bound process. JUnit order: (msg, expected, actual).
 */
class HeadlessWorkPolicyTest {

    private val tvKinds = HeadlessJobKind.entries

    @Test
    fun `LOW waits for device idle and never reschedules on stop`() {
        for (kind in tvKinds) {
            val plan = HeadlessWorkPolicy.plan(MemoryTier.LOW, kind, batteryPowered = false)
            assertTrue("$kind on LOW must require device idle", plan.requiresDeviceIdle)
            assertFalse("$kind on LOW must not reschedule on stop (the kill/restart loop)", plan.rescheduleOnStop)
            assertNull("$kind on LOW must carry no deadline: a deadline overrides the idle constraint", plan.overrideDeadlineMs)
        }
    }

    @Test
    fun `the old 5 s launcher deadline no longer applies on LOW or MID`() {
        // Red against the old code: every tier got setOverrideDeadline(5_000).
        assertNull("LOW", HeadlessWorkPolicy.plan(MemoryTier.LOW, HeadlessJobKind.TV_CHANNEL_REFRESH, false).overrideDeadlineMs)
        val mid = HeadlessWorkPolicy.plan(MemoryTier.MID, HeadlessJobKind.TV_CHANNEL_REFRESH, false)
        assertEquals("MID waits past the boot rush", HeadlessWorkPolicy.MID_CHANNEL_LATENCY_MS, mid.minLatencyMs)
        assertEquals("MID deadline", HeadlessWorkPolicy.MID_CHANNEL_DEADLINE_MS, mid.overrideDeadlineMs)
        assertEquals(
            "HIGH keeps the old behaviour",
            HeadlessWorkPolicy.HIGH_CHANNEL_DEADLINE_MS,
            HeadlessWorkPolicy.plan(MemoryTier.HIGH, HeadlessJobKind.TV_CHANNEL_REFRESH, false).overrideDeadlineMs,
        )
    }

    @Test
    fun `an idle plan never carries a backoff because JobInfo build throws on that combination`() {
        for (tier in MemoryTier.entries) for (kind in tvKinds) for (battery in listOf(true, false)) {
            val plan = HeadlessWorkPolicy.plan(tier, kind, battery)
            if (plan.requiresDeviceIdle) assertNull("$tier/$kind idle plan with a backoff", plan.backoff)
        }
    }

    @Test
    fun `a reschedule on stop is never immediate`() {
        for (tier in MemoryTier.entries) for (kind in tvKinds) {
            val plan = HeadlessWorkPolicy.plan(tier, kind, batteryPowered = false)
            if (plan.rescheduleOnStop) {
                val backoff = assertNotNullAndGet("$tier/$kind reschedules without a backoff", plan.backoff)
                assertTrue("$tier/$kind backoff must be at least a minute", backoff.initialMs >= 60_000L)
            }
        }
    }

    @Test
    fun `MID and HIGH run without the idle constraint`() {
        for (tier in listOf(MemoryTier.MID, MemoryTier.HIGH)) for (kind in tvKinds) {
            val plan = HeadlessWorkPolicy.plan(tier, kind, batteryPowered = false)
            assertFalse("$tier/$kind", plan.requiresDeviceIdle)
            assertTrue("$tier/$kind reschedules through its backoff", plan.rescheduleOnStop)
        }
    }

    @Test
    fun `mains-powered TV boxes get no charging or battery constraints`() {
        for (tier in MemoryTier.entries) for (kind in tvKinds) {
            val plan = HeadlessWorkPolicy.plan(tier, kind, batteryPowered = false)
            assertFalse("$tier/$kind charging", plan.requiresCharging)
            assertFalse("$tier/$kind battery-not-low", plan.requiresBatteryNotLow)
        }
    }

    @Test
    fun `battery-powered devices add battery-not-low and charge on LOW`() {
        val low = HeadlessWorkPolicy.plan(MemoryTier.LOW, HeadlessJobKind.IPTV_REFRESH, batteryPowered = true)
        assertTrue("LOW charging", low.requiresCharging)
        assertTrue("LOW battery-not-low", low.requiresBatteryNotLow)
        val high = HeadlessWorkPolicy.plan(MemoryTier.HIGH, HeadlessJobKind.IPTV_REFRESH, batteryPowered = true)
        assertFalse("HIGH charging", high.requiresCharging)
        assertTrue("HIGH battery-not-low", high.requiresBatteryNotLow)
    }

    @Test
    fun `the IPTV re-ingest needs free storage and the launcher reconcile does not`() {
        assertTrue("IPTV", HeadlessWorkPolicy.plan(MemoryTier.HIGH, HeadlessJobKind.IPTV_REFRESH, false).requiresStorageNotLow)
        assertFalse("channel", HeadlessWorkPolicy.plan(MemoryTier.HIGH, HeadlessJobKind.TV_CHANNEL_REFRESH, false).requiresStorageNotLow)
    }

    private fun <T : Any> assertNotNullAndGet(message: String, value: T?): T {
        assertNotNull(message, value)
        return value!!
    }
}
