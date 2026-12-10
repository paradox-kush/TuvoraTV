package com.nuvio.tv.core.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMemoryPeakPolicyTest {
    private fun mb(n: Long) = n * 1_024L

    @Test
    fun pssBucketsAtTheirEdges() {
        assertNull("no sample", SessionMemoryPeakPolicy.pssBucket(0))
        assertEquals("99 MB", "lt100", SessionMemoryPeakPolicy.pssBucket(mb(99)))
        assertEquals("100 MB", "100_200", SessionMemoryPeakPolicy.pssBucket(mb(100)))
        assertEquals("299 MB", "200_300", SessionMemoryPeakPolicy.pssBucket(mb(299)))
        assertEquals("300 MB", "300_400", SessionMemoryPeakPolicy.pssBucket(mb(300)))
        assertEquals("599 MB", "400_600", SessionMemoryPeakPolicy.pssBucket(mb(599)))
        assertEquals("600 MB", "600p", SessionMemoryPeakPolicy.pssBucket(mb(600)))
    }

    @Test
    fun javaPercentRoundsDownToTens() {
        assertEquals("67 percent", 60, SessionMemoryPeakPolicy.javaPctBucket(mb(67), mb(100)))
        assertEquals("exactly 90", 90, SessionMemoryPeakPolicy.javaPctBucket(mb(90), mb(100)))
        assertEquals("over max clamps", 100, SessionMemoryPeakPolicy.javaPctBucket(mb(150), mb(100)))
        assertEquals("under 10", 0, SessionMemoryPeakPolicy.javaPctBucket(mb(5), mb(100)))
        assertNull("unknown max", SessionMemoryPeakPolicy.javaPctBucket(mb(5), 0))
    }

    @Test
    fun propertiesAreEmptyWithoutSamplesAndTierNeverStandsAlone() {
        assertTrue("nothing sampled", SessionMemoryPeakPolicy.properties(0, 0, 0, "LOW").isEmpty())
        val p = SessionMemoryPeakPolicy.properties(mb(250), mb(40), mb(256), "MID")
        assertEquals("pss", "200_300", p["mem_peak_pss_mb_bucket"])
        assertEquals("java", 10, p["mem_peak_java_pct"])
        assertEquals("tier", "MID", p["mem_tier"])
    }
}
