package com.nuvio.tv.core.downloads.api

/** Where a new download is saved. Pure. */
object DownloadStoragePolicy {
    const val INTERNAL_ID = "internal"

    data class Choice(val volumeId: String, val fellBack: Boolean)

    /** The chosen volume if it is mounted; otherwise the TV's own storage, saying it fell back. */
    fun choose(mountedIds: Set<String>, preferredId: String?): Choice = when {
        preferredId == null || preferredId == INTERNAL_ID -> Choice(INTERNAL_ID, fellBack = false)
        preferredId in mountedIds -> Choice(preferredId, fellBack = false)
        else -> Choice(INTERNAL_ID, fellBack = true)
    }

    /** Whether a download's file can be reached now (its USB drive may be unplugged). */
    fun reachable(volumeId: String, mountedIds: Set<String>): Boolean = volumeId == INTERNAL_ID || volumeId in mountedIds
}
