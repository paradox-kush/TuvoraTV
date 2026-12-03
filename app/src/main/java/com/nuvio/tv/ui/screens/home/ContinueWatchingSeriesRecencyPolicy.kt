package com.nuvio.tv.ui.screens.home

/**
 * B55: when a show has both a resume row and a next-up card, which one represents it in Continue
 * Watching. The fresher activity wins; a tie keeps the resume row (an explicit position beats a
 * derived suggestion). Mirrors Mobile/Desktop `buildHomeContinueWatchingItems`, which dedupes by
 * recency with progress entries first on a tie.
 *
 * Upstream (sync 18): a resume on the episode the next-up points at, or a later one, is never
 * replaced by it, however recent its seed — re-finishing an earlier episode must not hide the
 * episode actually being watched. Only a resume BEFORE the next-up target can be superseded.
 */
internal object ContinueWatchingSeriesRecencyPolicy {
    fun nextUpSupersedesResume(resumeLastWatched: Long, nextUpSeedLastWatched: Long): Boolean =
        nextUpSeedLastWatched > resumeLastWatched

    fun nextUpSupersedesResume(
        resumeLastWatched: Long,
        resumeSeason: Int?,
        resumeEpisode: Int?,
        nextUpSeedLastWatched: Long,
        nextUpSeason: Int?,
        nextUpEpisode: Int?,
    ): Boolean {
        if (!nextUpSupersedesResume(resumeLastWatched, nextUpSeedLastWatched)) return false
        if (resumeSeason == null || resumeEpisode == null || nextUpSeason == null || nextUpEpisode == null) return true
        val resumeAtOrAfterTarget = resumeSeason > nextUpSeason ||
            (resumeSeason == nextUpSeason && resumeEpisode >= nextUpEpisode)
        return !resumeAtOrAfterTarget
    }
}
