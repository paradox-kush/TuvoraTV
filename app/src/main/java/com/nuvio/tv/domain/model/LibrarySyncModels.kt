package com.nuvio.tv.domain.model

const val LIBRARY_SNAPSHOT_VERSION = 1

data class LibrarySyncKey(
    val contentId: String,
    val contentType: String
)

data class LibraryDeltaEvent(
    val eventId: Long,
    val operation: String,
    val item: SavedLibraryItem
)

data class LibrarySyncState(
    val items: List<SavedLibraryItem> = emptyList(),
    val deltaCursorEventId: Long = 0L,
    val deltaInitialized: Boolean = false,
    val pendingUpsertKeys: List<LibrarySyncKey> = emptyList(),
    val pendingDeleteKeys: List<LibrarySyncKey> = emptyList(),
    /**
     * Status-only changes to items the server already has (automatic statuses, a user's status edit). They go
     * through `sync_set_library_item_status`, which updates existing rows only, so they can never re-create an
     * item another device deleted. A full upsert (`pendingUpsertKeys`) carries the status of its own item.
     */
    val pendingStatusKeys: List<LibrarySyncKey> = emptyList(),
    val mutationRevision: Long = 0L,
    val snapshotVersion: Int = LIBRARY_SNAPSHOT_VERSION
) {
    val hasPendingMutations: Boolean
        get() = pendingUpsertKeys.isNotEmpty() || pendingDeleteKeys.isNotEmpty() || pendingStatusKeys.isNotEmpty()

    val needsSnapshot: Boolean
        get() = !deltaInitialized || snapshotVersion < LIBRARY_SNAPSHOT_VERSION
}

data class LibrarySnapshotApplyResult(
    val state: LibrarySyncState,
    val preservedLocalItems: Boolean
)

data class LibraryDeltaApplyResult(
    val state: LibrarySyncState,
    val appliedUpserts: Int,
    val appliedDeletes: Int
)

fun SavedLibraryItem.toLibrarySyncKey(): LibrarySyncKey {
    return LibrarySyncKey(
        contentId = id,
        contentType = type
    )
}

fun librarySyncIdentity(contentId: String, contentType: String): String {
    return "${contentType.trim().lowercase()}:${contentId.trim()}"
}

/** Live TV channels saved to the library ("tv" type) never carry a watch status. */
fun isLiveChannelLibraryType(contentType: String): Boolean = contentType.trim().equals("tv", ignoreCase = true)
