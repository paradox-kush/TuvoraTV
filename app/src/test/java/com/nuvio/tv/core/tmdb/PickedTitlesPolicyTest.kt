package com.nuvio.tv.core.tmdb

import com.nuvio.tv.domain.model.PickedTitle
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PickedTitlesPolicyTest {
    private fun movies(n: Int) = (1..n).map { PickedTitle(it, TmdbCollectionMediaType.MOVIE) }

    @Test
    fun `first page holds twenty items and signals more`() {
        val items = movies(45)
        assertEquals("page 1 ids", (1..20).toList(), PickedTitlesPolicy.pageItems(items, 1).map { it.tmdbId })
        assertTrue("more after page 1", PickedTitlesPolicy.hasMore(items, 1))
    }

    @Test
    fun `last page is the remainder and has no more`() {
        val items = movies(45)
        assertEquals("page 3 ids", (41..45).toList(), PickedTitlesPolicy.pageItems(items, 3).map { it.tmdbId })
        assertFalse("no more after page 3", PickedTitlesPolicy.hasMore(items, 3))
    }

    @Test
    fun `exactly one page has no next page`() {
        assertFalse("20 items", PickedTitlesPolicy.hasMore(movies(20), 1))
    }

    @Test
    fun `a page past the end is empty`() {
        assertTrue("page 2 of 5", PickedTitlesPolicy.pageItems(movies(5), 2).isEmpty())
    }

    @Test
    fun `same id and type is kept once but a different type is not a duplicate`() {
        val items = listOf(
            PickedTitle(1, TmdbCollectionMediaType.MOVIE),
            PickedTitle(1, TmdbCollectionMediaType.MOVIE, "again"),
            PickedTitle(1, TmdbCollectionMediaType.TV)
        )
        assertEquals("deduped", listOf(items[0], items[2]), PickedTitlesPolicy.dedupe(items))
    }

    @Test
    fun `endpoint follows the media type`() {
        assertEquals("movie", PickedTitlesPolicy.Endpoint.MOVIE_DETAILS, PickedTitlesPolicy.endpointFor(TmdbCollectionMediaType.MOVIE))
        assertEquals("tv", PickedTitlesPolicy.Endpoint.TV_DETAILS, PickedTitlesPolicy.endpointFor(TmdbCollectionMediaType.TV))
    }

    @Test
    fun `unknown ids are skipped and order is kept`() {
        assertEquals("kept", listOf("a", "c"), PickedTitlesPolicy.keepResolved(listOf("a", null, "c")))
        assertTrue("all unknown", PickedTitlesPolicy.keepResolved(listOf<String?>(null, null)).isEmpty())
    }
}
