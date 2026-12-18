package com.nuvio.tv.core.sync.library

import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryStatusPushPolicyTest {

    @Test
    fun `a server without the status RPC means keep the change local`() {
        assertEquals("PostgREST: function not in the schema cache", LibraryStatusPushOutcome.Unsupported,
            LibraryStatusPushPolicy.classifyFailure("PGRST202", 404))
        assertEquals("Postgres undefined function", LibraryStatusPushOutcome.Unsupported,
            LibraryStatusPushPolicy.classifyFailure("42883", 400))
        assertEquals("bare 404", LibraryStatusPushOutcome.Unsupported, LibraryStatusPushPolicy.classifyFailure(null, 404))
    }

    @Test
    fun `any other failure is a normal sync failure, retried with the queue intact`() {
        assertNull("server error", LibraryStatusPushPolicy.classifyFailure("XX000", 500))
        assertNull("permission", LibraryStatusPushPolicy.classifyFailure("42501", 403))
        assertNull("not a PostgREST error", LibraryStatusPushPolicy.classifyFailure(null, null))
    }

    @Test
    fun `live channels and unset statuses are never sent`() {
        fun item(id: String, type: String, status: TrackingListStatus?) = SavedLibraryItem(
            id = id, type = type, name = id, poster = null, posterShape = PosterShape.POSTER, background = null,
            description = null, releaseInfo = null, imdbRating = null, genres = emptyList(), addonBaseUrl = null,
            addedAt = 1L, status = status, statusUpdatedAt = 5L
        )
        val items = listOf(item("m", "movie", TrackingListStatus.COMPLETED), item("ch", "tv", TrackingListStatus.WATCHING),
            item("TV", "TV", TrackingListStatus.WATCHING), item("s", "series", null))
        assertEquals(listOf("m"), LibraryStatusPushPolicy.statusPushItems(items).map { it.id })
        assertNull("the full upsert strips a channel's status too", LibraryStatusPushPolicy.wireStatus(items[1]))
    }
}
