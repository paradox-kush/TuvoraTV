package com.nuvio.tv.domain.model

import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.core.tracking.TrackingListStatus.COMPLETED
import com.nuvio.tv.core.tracking.TrackingListStatus.PLAN_TO_WATCH
import com.nuvio.tv.core.tracking.TrackingListStatus.WATCHING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Library status sync (owner-approved 2026-12-18, backend `sync_set_library_item_status`). A status change on an
 * item the server already has is status-only: it can never re-create an item another device deleted, and the
 * server's synthesized `plantowatch@0` for a never-set status never beats a real local status.
 */
class LibraryStatusSyncReducerTest {

    private fun item(id: String, status: TrackingListStatus? = PLAN_TO_WATCH, at: Long = 10L, type: String = "series") =
        SavedLibraryItem(
            id = id, type = type, name = id, poster = null, posterShape = PosterShape.POSTER, background = null,
            description = null, releaseInfo = null, imdbRating = null, genres = emptyList(), addonBaseUrl = null,
            addedAt = 1L, status = status, statusUpdatedAt = at
        )

    private fun synced(vararg items: SavedLibraryItem) = LibrarySyncState(items = items.toList(), deltaInitialized = true)

    @Test
    fun `an automatic status change on a synced item is status-only, never a full upsert`() {
        val state = LibrarySyncReducer.setStatusLocal(synced(item("a")), "a", "series", WATCHING, 500L)
        assertEquals("no full upsert", emptyList<LibrarySyncKey>(), state.pendingUpsertKeys)
        assertEquals("one status-only change", listOf("a"), state.pendingStatusKeys.map { it.contentId })
        assertEquals("what the status push sends", listOf(WATCHING to 500L),
            LibrarySyncReducer.pendingStatusItems(state).map { it.status to it.statusUpdatedAt })
        assertTrue(state.hasPendingMutations)
    }

    @Test
    fun `a status change on an item still waiting for its first push rides that upsert`() {
        val added = LibrarySyncReducer.upsertLocal(synced(), item("a", status = null, at = 0L), nowEpochMs = 100L)
        val state = LibrarySyncReducer.setStatusLocal(added, "a", "series", WATCHING, 500L)
        assertEquals("the add carries the new status", listOf("a"), state.pendingUpsertKeys.map { it.contentId })
        assertEquals("nothing status-only", emptyList<LibrarySyncKey>(), state.pendingStatusKeys)
        assertEquals(WATCHING, LibrarySyncReducer.pendingUpsertItems(state).single().status)
    }

    @Test
    fun `a pending status change never resurrects an item deleted on another device (delta)`() {
        val pending = LibrarySyncReducer.setStatusLocal(synced(item("a")), "a", "series", COMPLETED, 500L)
        val result = LibrarySyncReducer.applyDelta(pending, listOf(LibraryDeltaEvent(7L, "delete", item("a"))))
        assertEquals("the delete wins", emptyList<String>(), result.state.items.map { it.id })
        assertEquals("the status change is dropped", emptyList<LibrarySyncKey>(), result.state.pendingStatusKeys)
        assertEquals("nothing is upserted back", emptyList<LibrarySyncKey>(), result.state.pendingUpsertKeys)
        assertFalse(result.state.hasPendingMutations)
    }

    @Test
    fun `a pending status change never resurrects an item deleted on another device (snapshot)`() {
        val pending = LibrarySyncReducer.setStatusLocal(synced(item("a"), item("b")), "a", "series", COMPLETED, 500L)
        val result = LibrarySyncReducer.applySnapshot(pending, listOf(item("b")), cursorEventId = 3L)
        assertEquals("only what the server has", listOf("b"), result.state.items.map { it.id })
        assertEquals(emptyList<LibrarySyncKey>(), result.state.pendingStatusKeys)
        assertEquals(emptyList<LibrarySyncKey>(), result.state.pendingUpsertKeys)
    }

    @Test
    fun `the server's plantowatch at 0 never overrides a real local status`() {
        val local = synced(item("a", status = COMPLETED, at = 500L))
        val snapshot = LibrarySyncReducer.applySnapshot(local, listOf(item("a", status = PLAN_TO_WATCH, at = 0L)), 1L)
        assertEquals("snapshot", COMPLETED to 500L, snapshot.state.items.single().let { it.status to it.statusUpdatedAt })
        val delta = LibrarySyncReducer.applyDelta(local, listOf(LibraryDeltaEvent(2L, "upsert", item("a", status = PLAN_TO_WATCH, at = 0L))))
        assertEquals("delta", COMPLETED to 500L, delta.state.items.single().let { it.status to it.statusUpdatedAt })
    }

    @Test
    fun `a newer remote status wins on the clock`() {
        val local = synced(item("a", status = COMPLETED, at = 500L))
        val snapshot = LibrarySyncReducer.applySnapshot(local, listOf(item("a", status = WATCHING, at = 900L)), 1L)
        assertEquals(WATCHING to 900L, snapshot.state.items.single().let { it.status to it.statusUpdatedAt })
        val nullDelta = LibrarySyncReducer.applyDelta(local, listOf(LibraryDeltaEvent(2L, "upsert", item("a", status = null, at = 0L))))
        assertEquals("a delta without a status keeps the local one", COMPLETED, nullDelta.state.items.single().status)
    }

    @Test
    fun `a snapshot where every item has a status stops the re-pull`() {
        val stale = LibrarySyncState(items = listOf(item("a")), deltaInitialized = true, snapshotVersion = 0)
        assertTrue(stale.needsSnapshot)
        val result = LibrarySyncReducer.applySnapshot(stale, listOf(item("a", PLAN_TO_WATCH, 0L), item("b", COMPLETED, 9L)), 4L)
        assertFalse("all statuses present: the snapshot is complete", result.state.needsSnapshot)
    }

    @Test
    fun `a live channel never gets a status`() {
        val channel = item("ch1", status = null, at = 0L, type = "tv")
        val state = LibrarySyncReducer.setStatusLocal(synced(channel), "ch1", "tv", WATCHING, 500L)
        assertEquals("no change queued", emptyList<LibrarySyncKey>(), state.pendingStatusKeys)
        assertEquals(null, state.items.single().status)
    }

    @Test
    fun `an undelivered status push stays queued while upserts and deletes are acknowledged`() {
        val pending = LibrarySyncReducer.setStatusLocal(
            LibrarySyncReducer.upsertLocal(synced(item("a")), item("new"), nowEpochMs = 100L), "a", "series", WATCHING, 500L)
        val kept = LibrarySyncReducer.acknowledgePush(pending, pending.mutationRevision, statusDelivered = false)!!
        assertEquals("upsert acknowledged", emptyList<LibrarySyncKey>(), kept.pendingUpsertKeys)
        assertEquals("status kept for a later sync", listOf("a"), kept.pendingStatusKeys.map { it.contentId })
        val done = LibrarySyncReducer.acknowledgePush(kept, kept.mutationRevision, statusDelivered = true)!!
        assertFalse(done.hasPendingMutations)
    }
}
