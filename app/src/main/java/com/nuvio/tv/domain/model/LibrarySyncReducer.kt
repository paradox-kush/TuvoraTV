package com.nuvio.tv.domain.model

import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.data.mediaserver.ServerItemRef

object LibrarySyncReducer {
    fun sanitize(state: LibrarySyncState): LibrarySyncState {
        val items = state.items.toItemMap()
        val pendingUpserts = state.pendingUpsertKeys.toKeyMap()
        val pendingDeletes = state.pendingDeleteKeys.toKeyMap()
        val pendingStatuses = state.pendingStatusKeys.toKeyMap()

        pendingUpserts.keys.retainAll(items.keys)
        pendingUpserts.keys.forEach(pendingDeletes::remove)
        pendingDeletes.keys.forEach(items::remove)
        // Status-only changes exist only for items still here, not carried by a full upsert, never a live channel.
        pendingStatuses.keys.retainAll(items.keys)
        pendingStatuses.keys.removeAll(pendingUpserts.keys)
        pendingStatuses.values.removeAll { isLiveChannelLibraryType(it.contentType) }

        return state.copy(
            items = items.values.toList(),
            deltaCursorEventId = state.deltaCursorEventId.coerceAtLeast(0L),
            pendingUpsertKeys = pendingUpserts.values.toList(),
            pendingDeleteKeys = pendingDeletes.values.toList(),
            pendingStatusKeys = pendingStatuses.values.toList(),
            mutationRevision = state.mutationRevision.coerceAtLeast(0L)
        )
    }

    fun upsertLocal(
        state: LibrarySyncState,
        item: SavedLibraryItem,
        nowEpochMs: Long
    ): LibrarySyncState {
        val current = sanitize(state)
        if (item.id.isBlank() || item.type.isBlank()) return current

        val identity = librarySyncIdentity(item.id, item.type)
        val items = current.items.toItemMap()
        val existing = items[identity]
        val datedItem = if (item.addedAt == 0L) {
            item.copy(addedAt = nowEpochMs)
        } else {
            item
        }
        val storedItem = when {
            datedItem.status == null && existing != null ->
                datedItem.copy(status = existing.status, statusUpdatedAt = existing.statusUpdatedAt)
            datedItem.status == null || datedItem.statusUpdatedAt == 0L ->
                datedItem.copy(status = datedItem.effectiveStatus, statusUpdatedAt = nowEpochMs)
            else -> datedItem
        }
        val pendingUpserts = current.pendingUpsertKeys.toKeyMap()
        val pendingDeletes = current.pendingDeleteKeys.toKeyMap()

        items[identity] = storedItem
        pendingUpserts[identity] = storedItem.toLibrarySyncKey()
        pendingDeletes.remove(identity)

        return current.copy(
            items = items.values.toList(),
            pendingUpsertKeys = pendingUpserts.values.toList(),
            pendingDeleteKeys = pendingDeletes.values.toList(),
            // The full upsert carries this item's status.
            pendingStatusKeys = current.pendingStatusKeys.filterNot { librarySyncIdentity(it.contentId, it.contentType) == identity },
            mutationRevision = current.mutationRevision + 1L
        )
    }

    fun setStatusLocal(
        state: LibrarySyncState,
        contentId: String,
        contentType: String,
        status: TrackingListStatus,
        statusUpdatedAt: Long
    ): LibrarySyncState {
        val current = sanitize(state)
        val identity = librarySyncIdentity(contentId, contentType)
        val items = current.items.toItemMap()
        val existing = items[identity] ?: return current
        // Live channels never carry a status (backend contract).
        if (isLiveChannelLibraryType(existing.type)) return current
        if (existing.status == status || statusUpdatedAt <= existing.statusUpdatedAt) return current
        val pendingStatuses = current.pendingStatusKeys.toKeyMap()

        items[identity] = existing.copy(
            status = status,
            statusUpdatedAt = statusUpdatedAt
        )
        // Status-only (sync_set_library_item_status): it updates existing server rows only, so a change made while
        // another device deletes the item can never re-create it. An item still waiting for its first push carries
        // the new status in that upsert instead (sanitize drops the duplicate).
        if (current.pendingUpsertKeys.none { librarySyncIdentity(it.contentId, it.contentType) == identity }) {
            pendingStatuses[identity] = existing.toLibrarySyncKey()
        }

        return current.copy(
            items = items.values.toList(),
            pendingStatusKeys = pendingStatuses.values.toList(),
            mutationRevision = current.mutationRevision + 1L
        )
    }

    fun deleteLocal(
        state: LibrarySyncState,
        contentId: String,
        contentType: String
    ): LibrarySyncState {
        val current = sanitize(state)
        val identity = librarySyncIdentity(contentId, contentType)
        val items = current.items.toItemMap()
        val removed = items.remove(identity) ?: return current
        val pendingUpserts = current.pendingUpsertKeys.toKeyMap()
        val pendingDeletes = current.pendingDeleteKeys.toKeyMap()

        pendingUpserts.remove(identity)
        pendingDeletes[identity] = removed.toLibrarySyncKey()

        return current.copy(
            items = items.values.toList(),
            pendingUpsertKeys = pendingUpserts.values.toList(),
            pendingDeleteKeys = pendingDeletes.values.toList(),
            pendingStatusKeys = current.pendingStatusKeys.filterNot { librarySyncIdentity(it.contentId, it.contentType) == identity },
            mutationRevision = current.mutationRevision + 1L
        )
    }

    fun queueAllItemsForPush(state: LibrarySyncState): LibrarySyncState {
        val current = sanitize(state)
        val pendingUpserts = current.pendingUpsertKeys.toKeyMap()
        val pendingDeletes = current.pendingDeleteKeys.toKeyMap()
        val beforeUpserts = pendingUpserts.toMap()
        val beforeDeletes = pendingDeletes.toMap()

        current.items.forEach { item ->
            val identity = librarySyncIdentity(item.id, item.type)
            pendingUpserts[identity] = item.toLibrarySyncKey()
            pendingDeletes.remove(identity)
        }

        if (pendingUpserts == beforeUpserts && pendingDeletes == beforeDeletes) {
            return current
        }

        return current.copy(
            pendingUpsertKeys = pendingUpserts.values.toList(),
            pendingDeleteKeys = pendingDeletes.values.toList(),
            // Every item now goes as a full upsert, carrying its status.
            pendingStatusKeys = emptyList(),
            mutationRevision = current.mutationRevision + 1L
        )
    }

    fun applySnapshot(
        state: LibrarySyncState,
        remoteItems: kotlin.collections.Collection<SavedLibraryItem>,
        cursorEventId: Long
    ): LibrarySnapshotApplyResult {
        val current = sanitize(state)
        val localItems = current.items.toItemMap()
        val remoteItemsByKey = linkedMapOf<String, SavedLibraryItem>()
        remoteItems.forEach { remoteItem ->
            if (remoteItem.id.isBlank() || remoteItem.type.isBlank()) return@forEach
            val identity = librarySyncIdentity(remoteItem.id, remoteItem.type)
            remoteItemsByKey[identity] = remoteItem.withPreservedLocalFields(localItems[identity])
        }
        val pendingUpserts = current.pendingUpsertKeys.toKeyMap()
        val pendingDeletes = current.pendingDeleteKeys.toKeyMap()
        val beforeUpserts = pendingUpserts.toMap()

        // Server is authoritative: apply pending local deletes/upserts on top of the server set,
        // but never resurrect local items the server no longer has. The old migrateLegacyLocal path
        // re-upserted every local item whenever a pull returned an empty server set (e.g. before the
        // delta was initialized), undoing a deletion made on another device. (upstream 1854dfc3c)
        pendingDeletes.keys.forEach(remoteItemsByKey::remove)
        pendingUpserts.keys.forEach { identity ->
            localItems[identity]?.let { localItem ->
                remoteItemsByKey[identity] = localItem.withNewerStatusFrom(remoteItemsByKey[identity])
            }
        }
        // Media-server items are local-only (never synced): keep them even though the server set lacks them.
        localItems.filterValues { ServerItemRef.isServerId(it.id) }.forEach(remoteItemsByKey::putIfAbsent)
        val reconciledItems = remoteItemsByKey
        // A status-only change to an item the server no longer has is dropped with the item: never resurrected.
        val pendingStatuses = current.pendingStatusKeys.toKeyMap().apply {
            keys.retainAll(reconciledItems.keys)
            // A newer remote status supersedes the pending local one: nothing left to send.
            keys.removeAll { identity -> reconciledItems[identity]?.statusUpdatedAt != localItems[identity]?.statusUpdatedAt }
        }

        val pendingChanged = pendingUpserts != beforeUpserts
        return LibrarySnapshotApplyResult(
            state = current.copy(
                items = reconciledItems.values.toList(),
                deltaCursorEventId = cursorEventId.coerceAtLeast(0L),
                deltaInitialized = true,
                pendingUpsertKeys = pendingUpserts.values.toList(),
                pendingDeleteKeys = pendingDeletes.values.toList(),
                pendingStatusKeys = pendingStatuses.values.toList(),
                mutationRevision = current.mutationRevision + if (pendingChanged) 1L else 0L,
                // Fork: Tuvora's backend (sync_push/pull_library_items) has no status column, so its
                // snapshot carries no statuses at all. Treat that as complete too; otherwise every
                // sync would re-pull the full library forever (egress). Only a mixed answer retries.
                snapshotVersion = if (remoteItems.all { it.status != null } || remoteItems.none { it.status != null }) {
                    LIBRARY_SNAPSHOT_VERSION
                } else {
                    current.snapshotVersion
                }
            ),
            preservedLocalItems =
                pendingUpserts.isNotEmpty() ||
                    pendingDeletes.isNotEmpty()
        )
    }

    fun applyDelta(
        state: LibrarySyncState,
        events: kotlin.collections.Collection<LibraryDeltaEvent>
    ): LibraryDeltaApplyResult {
        val current = sanitize(state)
        val items = current.items.toItemMap()
        val pendingUpserts = current.pendingUpsertKeys.toKeyMap()
        val pendingDeletes = current.pendingDeleteKeys.toKeyMap()
        val pendingStatuses = current.pendingStatusKeys.toKeyMap()
        var appliedUpserts = 0
        var appliedDeletes = 0

        events.sortedBy(LibraryDeltaEvent::eventId).forEach { event ->
            val identity = librarySyncIdentity(event.item.id, event.item.type)
            if (identity in pendingDeletes) return@forEach
            if (identity in pendingUpserts) {
                items[identity]?.let { localItem ->
                    if (event.operation.trim().equals("upsert", ignoreCase = true)) {
                        items[identity] = localItem.withNewerStatusFrom(event.item)
                    }
                }
                return@forEach
            }

            when (event.operation.trim().lowercase()) {
                "upsert" -> {
                    val local = items[identity]
                    val merged = event.item.withPreservedLocalFields(local)
                    items[identity] = merged
                    // A newer remote status supersedes the pending local one: nothing left to send.
                    if (local != null && merged.statusUpdatedAt != local.statusUpdatedAt) pendingStatuses.remove(identity)
                    appliedUpserts += 1
                }
                "delete" -> {
                    items.remove(identity)
                    // A remote delete beats a pending status-only change: the status goes with the item.
                    pendingStatuses.remove(identity)
                    appliedDeletes += 1
                }
            }
        }

        val cursor = maxOf(
            current.deltaCursorEventId,
            events.maxOfOrNull(LibraryDeltaEvent::eventId) ?: current.deltaCursorEventId
        )
        return LibraryDeltaApplyResult(
            state = current.copy(
                items = items.values.toList(),
                deltaCursorEventId = cursor,
                deltaInitialized = true,
                pendingStatusKeys = pendingStatuses.values.toList()
            ),
            appliedUpserts = appliedUpserts,
            appliedDeletes = appliedDeletes
        )
    }

    fun acknowledgePush(
        state: LibrarySyncState,
        expectedMutationRevision: Long,
        statusDelivered: Boolean = true
    ): LibrarySyncState? {
        val current = sanitize(state)
        if (current.mutationRevision != expectedMutationRevision) return null

        return current.copy(
            pendingUpsertKeys = emptyList(),
            pendingDeleteKeys = emptyList(),
            // An old server without the status RPC: keep them local and send them on a later sync.
            pendingStatusKeys = if (statusDelivered) emptyList() else current.pendingStatusKeys,
            mutationRevision = current.mutationRevision + 1L
        )
    }

    /** The items whose status-only change is waiting to be sent (never a live channel, never an unset status). */
    fun pendingStatusItems(state: LibrarySyncState): List<SavedLibraryItem> {
        val current = sanitize(state)
        val items = current.items.toItemMap()
        return current.pendingStatusKeys.mapNotNull { key ->
            items[librarySyncIdentity(key.contentId, key.contentType)]
        }.filter { it.status != null && !isLiveChannelLibraryType(it.type) }
    }

    fun pendingUpsertItems(state: LibrarySyncState): List<SavedLibraryItem> {
        val current = sanitize(state)
        val items = current.items.toItemMap()
        return current.pendingUpsertKeys.mapNotNull { key ->
            items[librarySyncIdentity(key.contentId, key.contentType)]
        }
    }
}

private fun kotlin.collections.Collection<SavedLibraryItem>.toItemMap(): LinkedHashMap<String, SavedLibraryItem> {
    val result = linkedMapOf<String, SavedLibraryItem>()
    forEach { item ->
        if (item.id.isNotBlank() && item.type.isNotBlank()) {
            result[librarySyncIdentity(item.id, item.type)] = item
        }
    }
    return result
}

private fun kotlin.collections.Collection<LibrarySyncKey>.toKeyMap(): LinkedHashMap<String, LibrarySyncKey> {
    val result = linkedMapOf<String, LibrarySyncKey>()
    forEach { key ->
        if (key.contentId.isNotBlank() && key.contentType.isNotBlank()) {
            result[librarySyncIdentity(key.contentId, key.contentType)] = key
        }
    }
    return result
}

private fun SavedLibraryItem.withPreservedLocalFields(localItem: SavedLibraryItem?): SavedLibraryItem {
    if (localItem == null) return this
    val withLogo = if (logo == null && localItem.logo != null) copy(logo = localItem.logo) else this
    // Last writer wins on the status clock. The server synthesizes `plantowatch@0` for a status it never got, and
    // a delta row may carry none: neither may replace a real local status.
    val remoteStatusWins = status != null && (localItem.status == null || statusUpdatedAt > localItem.statusUpdatedAt)
    return if (remoteStatusWins) {
        withLogo
    } else {
        withLogo.copy(status = localItem.status, statusUpdatedAt = localItem.statusUpdatedAt)
    }
}

private fun SavedLibraryItem.withNewerStatusFrom(remoteItem: SavedLibraryItem?): SavedLibraryItem {
    val remoteStatus = remoteItem?.status ?: return this
    return if (remoteItem.statusUpdatedAt > statusUpdatedAt) {
        copy(status = remoteStatus, statusUpdatedAt = remoteItem.statusUpdatedAt)
    } else {
        this
    }
}
