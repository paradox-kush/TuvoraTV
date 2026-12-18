package com.nuvio.tv.core.sync.library

import com.nuvio.tv.domain.model.LibraryDeltaEvent
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.SavedLibraryItem

interface LibrarySyncRemoteDataSource {
    suspend fun pullSnapshot(
        profileId: Int,
        pageSize: Int
    ): List<SavedLibraryItem>

    suspend fun getDeltaCursor(profileId: Int): Long

    suspend fun pullDelta(
        profileId: Int,
        sinceEventId: Long,
        limit: Int
    ): List<LibraryDeltaEvent>

    suspend fun pushItems(
        profileId: Int,
        items: Collection<SavedLibraryItem>
    )

    suspend fun deleteItems(
        profileId: Int,
        keys: Collection<LibrarySyncKey>
    )

    /**
     * Status-only write for items the server already has (`sync_set_library_item_status`): updates existing rows
     * only, newer clock wins, so it cannot resurrect a deleted item. Returns false when the server has no such RPC
     * yet (an old backend): the caller keeps the change local and retries on a later sync.
     */
    suspend fun setItemStatuses(
        profileId: Int,
        items: Collection<SavedLibraryItem>
    ): Boolean
}
