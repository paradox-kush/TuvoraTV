package com.nuvio.tv.core.radar

import com.nuvio.tv.core.iptv.XtreamProgram
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S1b: the live player's Game lookup asks the channel's guide at most once per programme (egress rule). */
class GuideCacheTest {
    private val min = 60_000L
    private fun p(start: Long, end: Long) = XtreamProgram("P", "", start, end, nowPlaying = false)

    @Test fun `a cached programme is reused until it ends`() {
        val e = GuideCache.Entry(fetchedAtMs = 10 * min, programmes = listOf(p(0, 60 * min), p(60 * min, 120 * min)))
        assertFalse("mid-programme", GuideCache.stale(e, 59 * min))
        assertTrue("programme over", GuideCache.stale(e, 60 * min))
    }

    @Test fun `a guide with nothing on air is asked again only after the retry window`() {
        val e = GuideCache.Entry(fetchedAtMs = 0, programmes = emptyList())
        assertFalse("too soon", GuideCache.stale(e, GuideCache.EMPTY_RETRY_MS - 1))
        assertTrue("window passed", GuideCache.stale(e, GuideCache.EMPTY_RETRY_MS))
    }
}
