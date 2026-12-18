package com.nuvio.tv.core.sync.library

import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.isLiveChannelLibraryType

/** What happened to a status-only push. */
enum class LibraryStatusPushOutcome {
    /** The server took the batch (rows it changed or not). */
    Delivered,

    /** The server has no `sync_set_library_item_status` yet: keep the change local, retry on a later sync. */
    Unsupported,
}

/**
 * Library status sync, owner-approved 2026-12-18 (backend contract `20261218120000_library_item_status`). Pure.
 *
 * - Automatic and edited statuses of items the server has go through the status-only RPC, never a full upsert.
 * - Live channels (type "tv") never carry a status, on either write.
 * - An old server without the RPC is not an error that wedges the queue and never a reason to fall back to the
 *   full upsert (which would re-create items deleted elsewhere).
 */
object LibraryStatusPushPolicy {
    private val MISSING_FUNCTION_CODES = setOf("PGRST202", "42883")
    private const val HTTP_NOT_FOUND = 404

    /**
     * A failed status push: [LibraryStatusPushOutcome.Unsupported] when the server has no such RPC (PostgREST
     * PGRST202, Postgres 42883, a bare 404), null for anything else, which fails the sync as before and keeps
     * the queue for the next one.
     */
    fun classifyFailure(postgrestCode: String?, httpStatus: Int?): LibraryStatusPushOutcome? = when {
        postgrestCode?.trim()?.uppercase() in MISSING_FUNCTION_CODES -> LibraryStatusPushOutcome.Unsupported
        httpStatus == HTTP_NOT_FOUND -> LibraryStatusPushOutcome.Unsupported
        else -> null
    }

    fun isLiveChannel(contentType: String): Boolean = isLiveChannelLibraryType(contentType)

    /** The status a write may carry for [item]: none for a live channel. */
    fun wireStatus(item: SavedLibraryItem): TrackingListStatus? = item.status?.takeUnless { isLiveChannel(item.type) }

    /** Items a status-only push may send. */
    fun statusPushItems(items: Collection<SavedLibraryItem>): List<SavedLibraryItem> =
        items.filter { wireStatus(it) != null }
}
