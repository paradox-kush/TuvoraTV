package com.nuvio.tv.core.downloads.api

import java.util.Locale

/** Sizes in the units Mobile shows. Pure. */
object DownloadFormat {
    fun size(bytes: Long): String = when {
        bytes >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> String.format(Locale.US, "%.0f MB", bytes / 1_048_576.0)
        bytes >= 1_024L -> String.format(Locale.US, "%.0f KB", bytes / 1_024.0)
        else -> "$bytes B"
    }

    /** "S01E02 Pilot" for an episode, null for a movie. */
    fun episodeLine(item: DownloadItem): String? {
        if (!item.isEpisode) return null
        val code = "S${item.season.toString().padStart(2, '0')}E${item.episode.toString().padStart(2, '0')}"
        return listOfNotNull(code, item.episodeTitle?.takeIf { it.isNotBlank() }).joinToString(" ")
    }
}

/** What the Downloads screen shows, decided without Compose. Pure. */
object DownloadsScreenPolicy {
    /** The screen stops waiting after this and offers Retry (bounded-load rule). */
    const val LOAD_DEADLINE_MS = 10_000L

    enum class View { LOADING, READY, TIMED_OUT }

    fun view(loaded: Boolean, startedAtMs: Long, nowMs: Long): View = when {
        loaded -> View.READY
        nowMs - startedAtMs >= LOAD_DEADLINE_MS -> View.TIMED_OUT
        else -> View.LOADING
    }

    enum class Section { ACTIVE, DOWNLOADED }

    /** Mobile's two sections: Active (everything not finished, failures included) above Downloaded; newest first in each. */
    fun sections(items: List<DownloadItem>): List<Pair<Section, List<DownloadItem>>> {
        val sorted = items.sortedWith(compareByDescending<DownloadItem> { it.createdAtMs }.thenBy { it.id })
        return listOf(
            Section.ACTIVE to sorted.filter { it.status != DownloadStatus.COMPLETED },
            Section.DOWNLOADED to sorted.filter { it.status == DownloadStatus.COMPLETED },
        ).filter { it.second.isNotEmpty() }
    }

    /** Pause all while anything is wanted; Resume all while something is paused; neither otherwise. */
    fun bulkAction(items: List<DownloadItem>): DownloadAction? = when {
        items.any { it.isWanted } -> DownloadAction.PAUSE
        items.any { it.status == DownloadStatus.PAUSED } -> DownloadAction.RESUME
        else -> null
    }

    /** Where the cursor goes after [removedId] left: the row that took its place, else the one above, else none. */
    fun afterRemoval(before: List<String>, removedId: String, now: List<String>): String? {
        val index = before.indexOf(removedId)
        if (index < 0) return now.firstOrNull()
        return before.drop(index + 1).firstOrNull { it in now } ?: before.take(index).lastOrNull { it in now }
    }
}
