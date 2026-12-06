package com.nuvio.tv.core.radar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B320: `RadarFixture.startEpochMs` is a computed getter hit by every sort / filter / row render on the Sports
 * hub (Main thread). The split-based parse allocated ~10 strings + 3 lists per call and OOM'd a low-RAM TV
 * inside `StringsKt.split$default` -> `String.substring`.
 */
class RadarTimestampParseTest {
    // Reference below is the pre-fix split-based parse (rawDateOld + inline in the ts test).


    private val corpus = listOf(
        "2026-07-02T14:00:00", "2026-07-02 14:00:00", "2026-07-02T14:00:00Z", "2026-07-02T14:00:00.123Z",
        "2026-07-02", "  2026-07-02T09:05  ", "2026-07-02T", "2026-07-02T14", "2026-07-02T14:30",
        "2026-07-02Tab:cd:ef", "", "   ", "2026", "2026-07", "2026-07-02-01", "x-y-z", "2026--02", "2026-07-",
        "2026-07-02T14:00:00T15:00:00", "1970-01-01T00:00:00", "2026-7-2T1:2:3",
    )

    @Test
    fun `date parse matches the split-based reference on edge cases`() {
        for (c in corpus + null) {
            val expected = if (c == null) null else rawDateOld(c)
            assertEquals("date '$c'", expected, radarDateToEpochMs(c))
        }
    }

    // Reference for dates alone (no recursion into the new function for the numeric result).
    private fun rawDateOld(date: String): Long? {
        val parts = date.trim().split("-")
        if (parts.size != 3) return null
        val y = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        val d = parts[2].toIntOrNull() ?: return null
        return civil(y, m, d) * 86_400_000L
    }

    private fun civil(year: Int, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468L
    }

    @Test
    fun `timestamp parse matches the split-based reference on edge cases`() {
        for (c in corpus + null) {
            val t = c?.trim()?.replace(' ', 'T')
            val parts = t?.split("T")
            val dayMs = parts?.getOrNull(0)?.let { rawDateOld(it) }
            val expected: Long? = if (c == null || dayMs == null) null else {
                val hms = parts.getOrNull(1)?.removeSuffix("Z")?.split(":")
                if (hms == null) dayMs else {
                    val h = hms.getOrNull(0)?.toIntOrNull() ?: 0
                    val min = hms.getOrNull(1)?.toIntOrNull() ?: 0
                    val s = hms.getOrNull(2)?.substringBefore('.')?.toIntOrNull() ?: 0
                    dayMs + ((h * 60L + min) * 60L + s) * 1000L
                }
            }
            assertEquals("ts '$c'", expected, radarTimestampToEpochMs(c))
        }
    }

    @Test
    fun `a fixture start time is parsed without allocating per call`() {
        // java.lang.management is missing from the android.jar compile classpath but present in the test JVM.
        val bean = runCatching {
            Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        }.getOrNull() ?: return
        val api = runCatching { Class.forName("com.sun.management.ThreadMXBean") }.getOrNull() ?: return
        if (!api.isInstance(bean) || api.getMethod("isThreadAllocatedMemorySupported").invoke(bean) != true) return
        val allocated = api.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        val ts = "2026-07-02T14:00:00"
        repeat(20_000) { radarTimestampToEpochMs(ts) } // warm up
        val id = Thread.currentThread().id
        val before = allocated.invoke(bean, id) as Long
        val n = 100_000
        var sink = 0L
        repeat(n) { sink += radarTimestampToEpochMs(ts) ?: 0 }
        val after = allocated.invoke(bean, id) as Long
        val perCall = (after - before) / n
        // The boxed Long? results (two of ~24 B; the JIT sometimes removes one) are allowed. The split-based parse
        // this replaced built a copy, three lists and ~8 substrings per call (several hundred bytes), so it fails this.
        assertTrue("startEpochMs must not build strings/lists per call (sink=$sink): $perCall B/call", perCall < 128)
    }
}
