package com.nuvio.tv.core.iptv.stalker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B294: the variant order, fallback triggers and bounds of Stalker Series rows and Series search. */
class StalkerSeriesRowPolicyTest {

    private val xc = StalkerSeriesDialect.Dialect.XC
    private val ministra = StalkerSeriesDialect.Dialect.MINISTRA

    @Test
    fun `an XC portal tries its series module then the flagged vod rows`() {
        assertEquals(
            listOf(StalkerSeriesRowPolicy.Source.SERIES_MODULE, StalkerSeriesRowPolicy.Source.VOD_FLAGGED),
            StalkerSeriesRowPolicy.sources(xc),
        )
    }

    @Test
    fun `a Ministra portal only has flagged vod rows`() {
        assertEquals(listOf(StalkerSeriesRowPolicy.Source.VOD_FLAGGED), StalkerSeriesRowPolicy.sources(ministra))
    }

    @Test
    fun `source types are the portal module names`() {
        assertEquals("series", StalkerSeriesRowPolicy.Source.SERIES_MODULE.type)
        assertEquals("vod", StalkerSeriesRowPolicy.Source.VOD_FLAGGED.type)
    }

    @Test
    fun `a failure or a hang on the first window falls back`() {
        assertTrue(StalkerSeriesRowPolicy.tryNextSource(StalkerSeriesRowPolicy.Outcome.FAILED, 0))
        assertTrue(StalkerSeriesRowPolicy.tryNextSource(StalkerSeriesRowPolicy.Outcome.TIMED_OUT, 0))
    }

    @Test
    fun `an empty category or a later window never falls back`() {
        assertFalse(StalkerSeriesRowPolicy.tryNextSource(StalkerSeriesRowPolicy.Outcome.EMPTY, 0))
        assertFalse(StalkerSeriesRowPolicy.tryNextSource(StalkerSeriesRowPolicy.Outcome.SHOWED_SERIES, 0))
        assertFalse(StalkerSeriesRowPolicy.tryNextSource(StalkerSeriesRowPolicy.Outcome.FAILED, 14))
    }

    @Test
    fun `the empty scan is bounded by pages and by time`() {
        assertTrue(StalkerSeriesRowPolicy.mayReadOnForSeries(0, 0))
        assertTrue(StalkerSeriesRowPolicy.mayReadOnForSeries(StalkerSeriesRowPolicy.MAX_EMPTY_WINDOW_PAGES - 1, 100))
        assertFalse(StalkerSeriesRowPolicy.mayReadOnForSeries(StalkerSeriesRowPolicy.MAX_EMPTY_WINDOW_PAGES, 100))
        assertFalse(StalkerSeriesRowPolicy.mayReadOnForSeries(1, StalkerSeriesRowPolicy.EMPTY_SCAN_BUDGET_MS))
    }

    @Test
    fun `two source budgets fit inside the 20 second row deadline`() {
        assertTrue(StalkerSeriesRowPolicy.SOURCE_BUDGET_MS * 2 < 20_000L)
        assertTrue(StalkerSeriesRowPolicy.EMPTY_SCAN_BUDGET_MS < 20_000L)
    }

    @Test
    fun `a vod search reads more pages than a series module search`() {
        assertEquals(4, StalkerSeriesRowPolicy.searchPages(StalkerSeriesRowPolicy.Source.VOD_FLAGGED))
        assertEquals(2, StalkerSeriesRowPolicy.searchPages(StalkerSeriesRowPolicy.Source.SERIES_MODULE))
    }

    @Test
    fun `a search stops paging once it has enough series`() {
        assertFalse(StalkerSeriesRowPolicy.searchHasEnough(StalkerSeriesRowPolicy.SEARCH_ENOUGH_SERIES - 1))
        assertTrue(StalkerSeriesRowPolicy.searchHasEnough(StalkerSeriesRowPolicy.SEARCH_ENOUGH_SERIES))
    }

    @Test
    fun `an empty search tries the next source only when one is left`() {
        assertTrue(StalkerSeriesRowPolicy.searchTryNextOnEmpty(0, 2))
        assertFalse(StalkerSeriesRowPolicy.searchTryNextOnEmpty(1, 2))
        assertFalse(StalkerSeriesRowPolicy.searchTryNextOnEmpty(0, 1))
    }

    @Test
    fun `the first failure is the one reported`() {
        val first = IllegalStateException("first")
        assertEquals(first, StalkerSeriesRowPolicy.reportedFailure(listOf(first, IllegalStateException("second"))))
        assertNull(StalkerSeriesRowPolicy.reportedFailure(emptyList<Throwable>()))
    }
}
