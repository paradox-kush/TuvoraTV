package com.nuvio.tv.core.sync

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.sync.library.LibrarySyncLocalStore
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.core.sync.library.LibrarySyncRemoteDataSource
import io.mockk.every
import io.mockk.mockk
import com.nuvio.tv.domain.model.LibraryDeltaApplyResult
import com.nuvio.tv.domain.model.LibraryDeltaEvent
import com.nuvio.tv.domain.model.LibrarySnapshotApplyResult
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.LibrarySyncReducer
import com.nuvio.tv.domain.model.LibrarySyncState
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibrarySyncServiceTest {
    @Test
    fun bootstrapUsesSnapshotThenConsumesDelta() = runBlocking {
        val local = InMemoryLibrarySyncStore()
        val remote = FakeLibrarySyncRemote(
            snapshot = listOf(libraryItem("snapshot")),
            cursor = 10L,
            events = listOf(
                LibraryDeltaEvent(11L, "delete", libraryItem("snapshot")),
                LibraryDeltaEvent(12L, "upsert", libraryItem("delta"))
            )
        )
        val service = LibrarySyncService(remote, local, authManagerCanSync())

        val result = service.syncFromRemote(profileId = 3).getOrThrow()

        assertTrue(result.usedSnapshot)
        assertEquals(1, result.appliedUpserts)
        assertEquals(1, result.appliedDeletes)
        assertEquals(listOf("delta"), local.state.items.map { it.id })
        assertEquals(12L, local.state.deltaCursorEventId)
        assertEquals(
            listOf("cursor:3", "snapshot:3", "delta:3:10"),
            remote.calls
        )
    }

    @Test
    fun deltaSyncConsumesMoreThanTwoPages() = runBlocking {
        val events = (1..1_201).map { index ->
            LibraryDeltaEvent(
                eventId = index.toLong(),
                operation = "upsert",
                item = libraryItem("item-$index")
            )
        }
        val local = InMemoryLibrarySyncStore(
            LibrarySyncState(deltaInitialized = true)
        )
        val remote = FakeLibrarySyncRemote(events = events)
        val service = LibrarySyncService(remote, local, authManagerCanSync())

        val result = service.syncFromRemote(profileId = 5).getOrThrow()

        assertEquals(1_201, result.appliedUpserts)
        assertEquals(1_201, local.state.items.size)
        assertEquals(1_201L, local.state.deltaCursorEventId)
        assertEquals(
            listOf("delta:5:0", "delta:5:500", "delta:5:1000"),
            remote.calls
        )
    }

    @Test
    fun pendingLocalUpsertWinsRemoteDeleteAndIsPushed() = runBlocking {
        val localItem = libraryItem("local")
        val pendingState = LibrarySyncReducer.upsertLocal(
            state = LibrarySyncState(
                deltaCursorEventId = 4L,
                deltaInitialized = true
            ),
            item = localItem,
            nowEpochMs = 1L
        )
        val local = InMemoryLibrarySyncStore(pendingState)
        val remote = FakeLibrarySyncRemote(
            events = listOf(
                LibraryDeltaEvent(5L, "delete", localItem)
            )
        )
        val service = LibrarySyncService(remote, local, authManagerCanSync())

        val result = service.syncFromRemote(profileId = 1).getOrThrow()

        assertEquals(listOf("local"), local.state.items.map { it.id })
        assertTrue(local.state.pendingUpsertKeys.isEmpty())
        assertEquals(listOf("local"), remote.pushedItems.map { it.id })
        assertEquals(5L, local.state.deltaCursorEventId)
        assertEquals(1, result.pushedUpserts)
    }

    @Test
    fun finalItemDeletionUsesExplicitDeleteRpc() = runBlocking {
        val pendingState = LibrarySyncReducer.deleteLocal(
            state = LibrarySyncState(
                items = listOf(libraryItem("final")),
                deltaInitialized = true
            ),
            contentId = "final",
            contentType = "movie"
        )
        val local = InMemoryLibrarySyncStore(pendingState)
        val remote = FakeLibrarySyncRemote()
        val service = LibrarySyncService(remote, local, authManagerCanSync())

        val result = service.pushToRemote(profileId = 2)

        assertTrue(result.isSuccess)
        assertTrue(remote.pushedItems.isEmpty())
        assertEquals(listOf("final"), remote.deletedKeys.map { it.contentId })
        assertTrue(local.state.pendingDeleteKeys.isEmpty())
    }

    @Test
    fun failedDeleteKeepsPendingMutationForRetry() = runBlocking {
        val pendingState = LibrarySyncReducer.deleteLocal(
            state = LibrarySyncState(
                items = listOf(libraryItem("retry")),
                deltaInitialized = true
            ),
            contentId = "retry",
            contentType = "movie"
        )
        val local = InMemoryLibrarySyncStore(pendingState)
        val remote = FakeLibrarySyncRemote(deleteFailure = IllegalStateException("offline"))
        val service = LibrarySyncService(remote, local, authManagerCanSync())

        val result = service.pushToRemote(profileId = 1)

        assertTrue(result.isFailure)
        assertEquals(listOf("retry"), local.state.pendingDeleteKeys.map { it.contentId })
    }

    @Test
    fun preBootstrapPushQueuesLegacyItemsIncrementally() = runBlocking {
        val local = InMemoryLibrarySyncStore(
            LibrarySyncState(
                items = listOf(libraryItem("one"), libraryItem("two")),
                deltaInitialized = false
            )
        )
        val remote = FakeLibrarySyncRemote()
        val service = LibrarySyncService(remote, local, authManagerCanSync())

        val result = service.pushToRemote(profileId = 1)

        assertTrue(result.isSuccess)
        assertEquals(setOf("one", "two"), remote.pushedItems.map { it.id }.toSet())
        assertTrue(local.state.pendingUpsertKeys.isEmpty())
    }

    // These tests exercise the sync logic for a signed-in device, so canSync is true. The entry
    // gate itself (canSync == false -> failure) is covered by the sync services' own gate reasoning.
    @Test
    fun automaticStatusGoesThroughTheStatusOnlyRpcNeverAFullUpsert() = runBlocking {
        val synced = libraryItem("a").copy(status = TrackingListStatus.PLAN_TO_WATCH, statusUpdatedAt = 1L)
        val local = InMemoryLibrarySyncStore(
            LibrarySyncReducer.setStatusLocal(
                LibrarySyncState(items = listOf(synced), deltaInitialized = true), "a", "movie", TrackingListStatus.COMPLETED, 50L
            )
        )
        val remote = FakeLibrarySyncRemote()
        LibrarySyncService(remote, local, authManagerCanSync()).syncFromRemote(profileId = 2).getOrThrow()

        assertEquals("no full upsert", emptyList<SavedLibraryItem>(), remote.pushedItems)
        assertEquals("status-only", listOf("a" to TrackingListStatus.COMPLETED), remote.statusPushes.map { it.id to it.status })
        assertFalse(local.state.hasPendingMutations)
    }

    @Test
    fun missingStatusRpcKeepsTheChangeLocalWithoutWedgingTheQueue() = runBlocking {
        val synced = libraryItem("a").copy(status = TrackingListStatus.PLAN_TO_WATCH, statusUpdatedAt = 1L)
        val withStatus = LibrarySyncReducer.setStatusLocal(
            LibrarySyncState(items = listOf(synced), deltaInitialized = true), "a", "movie", TrackingListStatus.COMPLETED, 50L
        )
        val local = InMemoryLibrarySyncStore(LibrarySyncReducer.upsertLocal(withStatus, libraryItem("added"), nowEpochMs = 60L))
        val remote = FakeLibrarySyncRemote(statusRpcAvailable = false)
        val service = LibrarySyncService(remote, local, authManagerCanSync())

        assertTrue("an old server is not a failed sync", service.syncFromRemote(profileId = 2).isSuccess)
        assertEquals("the add still went out", listOf("added"), remote.pushedItems.map { it.id })
        assertEquals("never a full-upsert fallback for the status", listOf("added"), remote.pushedItems.map { it.id })
        assertEquals("upserts acknowledged", emptyList<LibrarySyncKey>(), local.state.pendingUpsertKeys)
        assertEquals("status kept for later", listOf("a"), local.state.pendingStatusKeys.map { it.contentId })
        assertEquals(TrackingListStatus.COMPLETED, local.state.items.first { it.id == "a" }.status)

        remote.statusRpcAvailable = true
        service.syncFromRemote(profileId = 2).getOrThrow()
        assertEquals("delivered once the server has the RPC", listOf("a"), remote.statusPushes.map { it.id })
        assertFalse(local.state.hasPendingMutations)
    }

    private fun authManagerCanSync(): AuthManager =
        mockk(relaxed = true) { every { canSync } returns true }

    @Test
    fun outdatedSnapshotVersionPullsOneFreshSnapshot() = runBlocking {
        val local = InMemoryLibrarySyncStore(
            LibrarySyncState(
                items = listOf(libraryItem("stale")),
                deltaCursorEventId = 3L,
                deltaInitialized = true,
                snapshotVersion = 0
            )
        )
        val remote = FakeLibrarySyncRemote(
            snapshot = listOf(libraryItem("fresh").copy(status = TrackingListStatus.COMPLETED, statusUpdatedAt = 9L)),
            cursor = 7L
        )
        val service = LibrarySyncService(remote, local, authManagerCanSync())

        val first = service.syncFromRemote(profileId = 2).getOrThrow()
        val second = service.syncFromRemote(profileId = 2).getOrThrow()

        assertTrue(first.usedSnapshot)
        assertFalse(second.usedSnapshot)
        assertEquals(listOf("fresh"), local.state.items.map { it.id })
        assertEquals(TrackingListStatus.COMPLETED, local.state.items.single().status)
        assertEquals(listOf("cursor:2", "snapshot:2", "delta:2:7", "delta:2:7"), remote.calls)
    }

    private fun libraryItem(id: String): SavedLibraryItem {
        return SavedLibraryItem(
            id = id,
            type = "movie",
            name = id,
            poster = null,
            posterShape = PosterShape.POSTER,
            background = null,
            description = null,
            releaseInfo = null,
            imdbRating = null,
            genres = emptyList(),
            addonBaseUrl = null,
            addedAt = 1L
        )
    }
}

private class InMemoryLibrarySyncStore(
    initialState: LibrarySyncState = LibrarySyncState()
) : LibrarySyncLocalStore {
    var state: LibrarySyncState = initialState

    override suspend fun getSyncState(profileId: Int): LibrarySyncState {
        return state
    }

    override suspend fun applyRemoteSnapshot(
        profileId: Int,
        remoteItems: Collection<SavedLibraryItem>,
        cursorEventId: Long
    ): LibrarySnapshotApplyResult {
        return LibrarySyncReducer.applySnapshot(
            state = state,
            remoteItems = remoteItems,
            cursorEventId = cursorEventId
        ).also { result ->
            state = result.state
        }
    }

    override suspend fun applyRemoteDelta(
        profileId: Int,
        events: Collection<LibraryDeltaEvent>
    ): LibraryDeltaApplyResult {
        return LibrarySyncReducer.applyDelta(state, events).also { result ->
            state = result.state
        }
    }

    override suspend fun queueAllItemsForPush(profileId: Int): LibrarySyncState {
        state = LibrarySyncReducer.queueAllItemsForPush(state)
        return state
    }

    override suspend fun acknowledgePush(
        profileId: Int,
        expectedMutationRevision: Long,
        statusDelivered: Boolean
    ): Boolean {
        val updated = LibrarySyncReducer.acknowledgePush(
            state = state,
            expectedMutationRevision = expectedMutationRevision,
            statusDelivered = statusDelivered
        ) ?: return false
        state = updated
        return true
    }
}

private class FakeLibrarySyncRemote(
    private val snapshot: List<SavedLibraryItem> = emptyList(),
    private val cursor: Long = 0L,
    private val events: List<LibraryDeltaEvent> = emptyList(),
    private val deleteFailure: Exception? = null,
    /** False models a server without `sync_set_library_item_status` (before the backend deploy). */
    var statusRpcAvailable: Boolean = true
) : LibrarySyncRemoteDataSource {
    val calls = mutableListOf<String>()
    val pushedItems = mutableListOf<SavedLibraryItem>()
    val statusPushes = mutableListOf<SavedLibraryItem>()

    override suspend fun setItemStatuses(
        profileId: Int,
        items: Collection<SavedLibraryItem>
    ): Boolean {
        calls += "status:$profileId"
        if (!statusRpcAvailable) return false
        statusPushes += items
        return true
    }
    val deletedKeys = mutableListOf<LibrarySyncKey>()

    override suspend fun pullSnapshot(
        profileId: Int,
        pageSize: Int
    ): List<SavedLibraryItem> {
        calls += "snapshot:$profileId"
        return snapshot
    }

    override suspend fun getDeltaCursor(profileId: Int): Long {
        calls += "cursor:$profileId"
        return cursor
    }

    override suspend fun pullDelta(
        profileId: Int,
        sinceEventId: Long,
        limit: Int
    ): List<LibraryDeltaEvent> {
        calls += "delta:$profileId:$sinceEventId"
        return events
            .filter { it.eventId > sinceEventId }
            .sortedBy { it.eventId }
            .take(limit)
    }

    override suspend fun pushItems(
        profileId: Int,
        items: Collection<SavedLibraryItem>
    ) {
        pushedItems += items
    }

    override suspend fun deleteItems(
        profileId: Int,
        keys: Collection<LibrarySyncKey>
    ) {
        deleteFailure?.let { throw it }
        deletedKeys += keys
    }
}
