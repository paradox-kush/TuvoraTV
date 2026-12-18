package com.nuvio.tv.core.sync

import android.util.Log
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.sync.library.LIBRARY_DELTA_PAGE_SIZE
import com.nuvio.tv.core.sync.library.LIBRARY_SNAPSHOT_PAGE_SIZE
import com.nuvio.tv.core.sync.library.LibrarySyncLocalStore
import com.nuvio.tv.core.sync.library.LibrarySyncRemoteDataSource
import com.nuvio.tv.core.sync.library.consumeCursorPages
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.domain.model.LibrarySyncReducer
import com.nuvio.tv.domain.model.LibrarySyncState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class LibraryRemoteSyncResult(
    val appliedUpserts: Int,
    val appliedDeletes: Int,
    val pushedUpserts: Int,
    val pushedDeletes: Int,
    val usedSnapshot: Boolean,
    val preservedLocalItems: Boolean
)

@Singleton
class LibrarySyncService @Inject constructor(
    private val remoteDataSource: LibrarySyncRemoteDataSource,
    private val localStore: LibrarySyncLocalStore,
    private val authManager: AuthManager
) {
    private val syncMutex = Mutex()

    suspend fun pushToRemote(profileId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            try {
                var state = localStore.getSyncState(profileId)
                if (!state.deltaInitialized) {
                    state = localStore.queueAllItemsForPush(profileId)
                }
                pushPendingMutations(profileId, state)
                Result.success(Unit)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Failed to push library mutations for profile $profileId", error)
                Result.failure(error)
            }
        }
    }

    suspend fun syncFromRemote(
        profileId: Int
    ): Result<LibraryRemoteSyncResult> = withContext(Dispatchers.IO) {
        // Gate at entry: the pull RPCs (sync_get_library_delta_cursor / sync_pull_library /
        // sync_pull_library_delta) live in the remote data source, which this is the sole caller of.
        // A lapsed/anon session would send them as `anon` and collect 42501, and — worse — an empty
        // gated snapshot would wrongly mark delta state initialized at cursor 0. AuthManager isn't on
        // the data-source port, so gate here where the sync cycle is owned. Fail so callers stay on
        // their existing "pull failed, keep local" path.
        if (!authManager.canSync) {
            return@withContext Result.failure(SyncNotAuthenticatedException())
        }
        syncMutex.withLock {
            try {
                var state = localStore.getSyncState(profileId)
                var usedSnapshot = false
                var preservedLocalItems = false
                var appliedUpserts = 0
                var appliedDeletes = 0

                if (state.needsSnapshot) {
                    val cursorBeforeSnapshot = remoteDataSource.getDeltaCursor(profileId)
                    val remoteItems = remoteDataSource.pullSnapshot(
                        profileId = profileId,
                        pageSize = LIBRARY_SNAPSHOT_PAGE_SIZE
                    )
                    val snapshotResult = localStore.applyRemoteSnapshot(
                        profileId = profileId,
                        remoteItems = remoteItems,
                        cursorEventId = cursorBeforeSnapshot
                    )
                    state = snapshotResult.state
                    usedSnapshot = true
                    preservedLocalItems = snapshotResult.preservedLocalItems
                }

                consumeCursorPages(
                    initialCursor = state.deltaCursorEventId,
                    pageSize = LIBRARY_DELTA_PAGE_SIZE,
                    fetchPage = { cursor, limit ->
                        remoteDataSource.pullDelta(
                            profileId = profileId,
                            sinceEventId = cursor,
                            limit = limit
                        )
                    },
                    applyPage = { events, _ ->
                        val deltaResult = localStore.applyRemoteDelta(
                            profileId = profileId,
                            events = events
                        )
                        appliedUpserts += deltaResult.appliedUpserts
                        appliedDeletes += deltaResult.appliedDeletes
                        deltaResult.state.deltaCursorEventId
                    }
                )

                state = localStore.getSyncState(profileId)
                val pushed = pushPendingMutations(profileId, state)
                val result = LibraryRemoteSyncResult(
                    appliedUpserts = appliedUpserts,
                    appliedDeletes = appliedDeletes,
                    pushedUpserts = pushed.first,
                    pushedDeletes = pushed.second,
                    usedSnapshot = usedSnapshot,
                    preservedLocalItems = preservedLocalItems
                )
                Log.d(
                    TAG,
                    "Library sync completed profile=$profileId snapshot=$usedSnapshot " +
                        "appliedUpserts=$appliedUpserts appliedDeletes=$appliedDeletes " +
                        "pushedUpserts=${pushed.first} pushedDeletes=${pushed.second}"
                )
                Result.success(result)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Failed to sync library for profile $profileId", error)
                Result.failure(error)
            }
        }
    }

    private suspend fun pushPendingMutations(
        profileId: Int,
        state: LibrarySyncState
    ): Pair<Int, Int> {
        if (!state.hasPendingMutations) return 0 to 0

        val upsertItems = LibrarySyncReducer.pendingUpsertItems(state).filterNot { ServerItemRef.isServerId(it.id) }
        val deleteKeys = state.pendingDeleteKeys.filterNot { ServerItemRef.isServerId(it.contentId) }
        val statusItems = LibrarySyncReducer.pendingStatusItems(state).filterNot { ServerItemRef.isServerId(it.id) }
        remoteDataSource.pushItems(profileId, upsertItems)
        remoteDataSource.deleteItems(profileId, deleteKeys)
        // Status-only: never a full upsert (that would re-create an item deleted elsewhere). A server without the
        // RPC keeps the changes local for a later sync; the adds and deletes above are still acknowledged.
        val statusDelivered = statusItems.isEmpty() || remoteDataSource.setItemStatuses(profileId, statusItems)
        if (!statusDelivered) {
            Log.i(TAG, "Library status RPC not on this server yet; ${statusItems.size} status change(s) kept local")
        }
        val acknowledged = localStore.acknowledgePush(
            profileId = profileId,
            expectedMutationRevision = state.mutationRevision,
            statusDelivered = statusDelivered
        )
        if (!acknowledged) {
            Log.d(TAG, "Library mutations changed during push for profile $profileId")
        }
        return upsertItems.size to deleteKeys.size
    }

    private companion object {
        const val TAG = "LibrarySyncService"
    }
}
