package com.nuvio.tv.core.downloads.api

enum class DownloadAction { PLAY, PAUSE, RESUME, RETRY, CANCEL, DELETE }

/** The actions a download's sheet offers, in order; the first is where the cursor lands. Pure. */
object DownloadActionsPolicy {
    fun actionsFor(status: DownloadStatus, fileReachable: Boolean): List<DownloadAction> = when (status) {
        DownloadStatus.QUEUED, DownloadStatus.DOWNLOADING -> listOf(DownloadAction.PAUSE, DownloadAction.CANCEL)
        DownloadStatus.PAUSED -> listOf(DownloadAction.RESUME, DownloadAction.CANCEL)
        DownloadStatus.FAILED -> listOf(DownloadAction.RETRY, DownloadAction.DELETE)
        DownloadStatus.COMPLETED -> if (fileReachable) listOf(DownloadAction.PLAY, DownloadAction.DELETE) else listOf(DownloadAction.DELETE)
    }

    /** Destructive actions are never where the first OK lands; a sheet with only Delete starts on Close. */
    fun focusFirst(actions: List<DownloadAction>): DownloadAction? =
        actions.firstOrNull { it != DownloadAction.DELETE && it != DownloadAction.CANCEL }

    /** The sidebar shows Downloads once there is something in it; the stream list's long-press is the way in before that. */
    fun showInSidebar(itemCount: Int): Boolean = itemCount > 0
}
