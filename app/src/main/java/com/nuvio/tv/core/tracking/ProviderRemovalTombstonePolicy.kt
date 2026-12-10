package com.nuvio.tv.core.tracking

import com.nuvio.tv.domain.model.WatchProgress

/**
 * A Continue Watching removal of a tracker (Trakt, Simkl, MDBList) row (B325, cause 4).
 *
 * The removal used to be an HTTP DELETE whose failure was swallowed and left no trace, so the tracker still
 * had the row and the next refresh (or restart) imported it again. The removal is now a tombstone kept on
 * disk: it hides the row, wins over an import of the same or an older row, retries the tracker-side removal
 * after later refreshes (bounded), and ends only when the tracker stops returning the row or the item is
 * watched again. [season] and [episode] are null for a whole-title removal.
 */
data class ProviderRemovalTombstone(
    val providerId: String,
    val contentId: String,
    val season: Int?,
    val episode: Int?,
    val deletedAtEpochMs: Long,
    val removalAttempts: Int = 0
)

object ProviderRemovalTombstonePolicy {
    const val MAX_REMOVAL_ATTEMPTS = 3
    const val MAX_TOMBSTONES = 500

    /** A removal still in flight is not a failed one: no retry before this long after it was made. */
    const val MIN_RETRY_AGE_MS = 60_000L

    fun record(
        existing: List<ProviderRemovalTombstone>,
        providerId: String,
        contentId: String,
        season: Int?,
        episode: Int?,
        nowEpochMs: Long
    ): List<ProviderRemovalTombstone> {
        val id = contentId.trim()
        if (id.isEmpty()) return existing
        val next = existing.filterNot { it.sameTarget(providerId, id, season, episode) } +
            ProviderRemovalTombstone(providerId, id, season, episode, nowEpochMs)
        return next.sortedByDescending { it.deletedAtEpochMs }.take(MAX_TOMBSTONES)
    }

    fun matches(tombstone: ProviderRemovalTombstone, progress: WatchProgress): Boolean =
        tombstone.contentId.equals(progress.contentId, ignoreCase = true) &&
            (tombstone.season == null && tombstone.episode == null ||
                tombstone.season == progress.season && tombstone.episode == progress.episode)

    /** Hides tracker rows the user removed, unless the tracker row is newer than the removal (watched again). */
    fun suppress(
        items: List<WatchProgress>,
        providerId: String,
        tombstones: List<ProviderRemovalTombstone>
    ): List<WatchProgress> {
        val own = tombstones.filter { it.providerId == providerId }
        if (own.isEmpty()) return items
        return items.filterNot { progress ->
            own.any { matches(it, progress) && progress.lastWatched <= it.deletedAtEpochMs }
        }
    }

    /**
     * Run only against a COMPLETE tracker load. A tombstone ends when the tracker returns no row for it
     * (removal confirmed) or returns one newer than the removal (watched again). Anything else stays.
     */
    fun reconcile(
        tombstones: List<ProviderRemovalTombstone>,
        providerId: String,
        remote: List<WatchProgress>
    ): List<ProviderRemovalTombstone> = tombstones.filter { tombstone ->
        if (tombstone.providerId != providerId) return@filter true
        val rows = remote.filter { matches(tombstone, it) }
        rows.isNotEmpty() && rows.all { it.lastWatched <= tombstone.deletedAtEpochMs }
    }

    /** Tombstones the tracker still returns and whose removal has retries left; their attempt counter is bumped. */
    fun planRetry(
        tombstones: List<ProviderRemovalTombstone>,
        providerId: String,
        remote: List<WatchProgress>,
        nowEpochMs: Long
    ): Pair<List<ProviderRemovalTombstone>, List<ProviderRemovalTombstone>> {
        val retry = tombstones.filter { tombstone ->
            tombstone.providerId == providerId &&
                tombstone.removalAttempts < MAX_REMOVAL_ATTEMPTS &&
                nowEpochMs - tombstone.deletedAtEpochMs >= MIN_RETRY_AGE_MS &&
                remote.any { matches(tombstone, it) }
        }
        if (retry.isEmpty()) return tombstones to emptyList()
        val bumped = tombstones.map { if (it in retry) it.copy(removalAttempts = it.removalAttempts + 1) else it }
        return bumped to retry
    }

    private fun ProviderRemovalTombstone.sameTarget(
        providerId: String,
        contentId: String,
        season: Int?,
        episode: Int?
    ): Boolean = this.providerId == providerId &&
        this.contentId.equals(contentId, ignoreCase = true) &&
        this.season == season && this.episode == episode
}
