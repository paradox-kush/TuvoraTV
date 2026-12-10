package com.nuvio.tv.core.memory

import com.nuvio.tv.core.memory.MemoryPressureSignalPolicy.Signal
import com.nuvio.tv.core.memory.MemoryPressureSignalPolicy.SystemMemory
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins which Android signal counts as foreground memory pressure on which API level, and the
 * debounce. Regression: before 12-10 nothing called AppMemory.onPressure, so a RUNNING_* trim
 * seconds before a low-memory kill was only logged. JUnit twin of the mobile commonTest.
 */
class MemoryPressureSignalPolicyTest {

    private val mb = 1024L * 1024L

    private fun mem(availMb: Long, thresholdMb: Long = 200, totalMb: Long = 2048, low: Boolean = false) =
        SystemMemory(lowMemory = low, availBytes = availMb * mb, thresholdBytes = thresholdMb * mb, totalBytes = totalMb * mb)

    @Test
    fun `running trims are pressure below api 34`() {
        for (level in listOf(5, 10, 15)) {
            assertEquals("level $level on API 33", Signal.PRESSURE, MemoryPressureSignalPolicy.fromTrimLevel(level, 33))
            assertEquals("level $level on API 30", Signal.PRESSURE, MemoryPressureSignalPolicy.fromTrimLevel(level, 30))
        }
    }

    @Test
    fun `ui hidden and background trims are never pressure`() {
        for (api in listOf(30, 33, 34, 36)) {
            assertEquals("UI_HIDDEN on $api", Signal.NONE, MemoryPressureSignalPolicy.fromTrimLevel(20, api))
            assertEquals("BACKGROUND on $api", Signal.NONE, MemoryPressureSignalPolicy.fromTrimLevel(40, api))
        }
    }

    @Test
    fun `trim levels are not the source from api 34`() {
        assertEquals("RUNNING_CRITICAL on 34", Signal.NONE, MemoryPressureSignalPolicy.fromTrimLevel(15, 34))
        assertEquals("RUNNING_LOW on 35", Signal.NONE, MemoryPressureSignalPolicy.fromTrimLevel(10, 35))
    }

    @Test
    fun `memory info is pressure on api 34 when low or near the threshold`() {
        assertEquals("lowMemory flag", Signal.PRESSURE, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 900, low = true), 34))
        assertEquals("at threshold", Signal.PRESSURE, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 200), 34))
        assertEquals("within 25 percent", Signal.PRESSURE, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 250), 35))
    }

    @Test
    fun `memory info relaxes with headroom and is silent in the hysteresis band`() {
        assertEquals("twice the threshold", Signal.RELAX, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 400), 34))
        assertEquals("band", Signal.NONE, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 300), 34))
    }

    @Test
    fun `below api 34 memory info only relaxes so one event never counts twice`() {
        assertEquals("pressured sample on 33", Signal.NONE, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 150, low = true), 33))
        assertEquals("headroom on 33", Signal.RELAX, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 1000), 33))
    }

    @Test
    fun `an untrustworthy reading is no signal`() {
        assertEquals("zero threshold", Signal.NONE, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 10, thresholdMb = 0), 34))
        assertEquals("zero total", Signal.NONE, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 10, totalMb = 0), 34))
        assertEquals("avail above total", Signal.NONE, MemoryPressureSignalPolicy.fromSystemMemory(mem(availMb = 4096), 34))
    }

    @Test
    fun `debouncer admits at most one pressure per interval`() {
        val d = MemoryPressureSignalPolicy.Debouncer(minIntervalMs = 10_000L)
        assertEquals("first", Signal.PRESSURE, d.admit(Signal.PRESSURE, 1_000L))
        assertEquals("burst", Signal.NONE, d.admit(Signal.PRESSURE, 5_000L))
        assertEquals("just inside", Signal.NONE, d.admit(Signal.PRESSURE, 10_999L))
        assertEquals("interval elapsed", Signal.PRESSURE, d.admit(Signal.PRESSURE, 11_000L))
    }

    @Test
    fun `debouncer never swallows relax or none`() {
        val d = MemoryPressureSignalPolicy.Debouncer(minIntervalMs = 10_000L)
        d.admit(Signal.PRESSURE, 0L)
        assertEquals("relax", Signal.RELAX, d.admit(Signal.RELAX, 1L))
        assertEquals("none", Signal.NONE, d.admit(Signal.NONE, 2L))
        assertEquals("relax does not reset the window", Signal.NONE, d.admit(Signal.PRESSURE, 3L))
    }

    @Test
    fun `the default interval is shorter than the 30 s sampler`() {
        // Two consecutive pressured samples must both reach the governor's 2-consecutive escalation.
        assertEquals("default interval", true, MemoryPressureSignalPolicy.MIN_PRESSURE_INTERVAL_MS < 30_000L)
    }
}
