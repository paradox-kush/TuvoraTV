package com.nuvio.tv.core.tracking

import com.nuvio.tv.domain.model.WatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** B325 cause 4: removing a Continue Watching row that came from Trakt/Simkl was lost on restart. */
class ProviderRemovalTombstonePolicyTest {
    private val trakt = "trakt"

    private fun row(contentId: String, lastWatched: Long, season: Int? = null, episode: Int? = null) = WatchProgress(
        contentId = contentId,
        contentType = if (season == null) "movie" else "series",
        name = "Title",
        poster = null,
        backdrop = null,
        logo = null,
        videoId = "$contentId:${season ?: 0}:${episode ?: 0}",
        season = season,
        episode = episode,
        episodeTitle = null,
        position = 10L,
        duration = 100L,
        lastWatched = lastWatched
    )

    private fun tombstones(contentId: String, season: Int? = null, episode: Int? = null, at: Long = 200L) =
        ProviderRemovalTombstonePolicy.record(emptyList(), trakt, contentId, season, episode, at)

    @Test
    fun aTrackerReimportDoesNotResurrectATombstonedRow() {
        val visible = ProviderRemovalTombstonePolicy.suppress(
            items = listOf(row("tt1", 100L), row("tt2", 100L)),
            providerId = trakt,
            tombstones = tombstones("tt1")
        )

        assertEquals(listOf("tt2"), visible.map { it.contentId })
    }

    @Test
    fun aRowWatchedAfterTheRemovalIsShownAgainAndEndsTheTombstone() {
        val newer = row("tt1", 300L)

        assertEquals(
            listOf(newer),
            ProviderRemovalTombstonePolicy.suppress(listOf(newer), trakt, tombstones("tt1"))
        )
        assertTrue(ProviderRemovalTombstonePolicy.reconcile(tombstones("tt1"), trakt, listOf(newer)).isEmpty())
    }

    @Test
    fun anEpisodeTombstoneHidesOnlyThatEpisode() {
        val visible = ProviderRemovalTombstonePolicy.suppress(
            items = listOf(row("tt1", 100L, 1, 2), row("tt1", 100L, 1, 3)),
            providerId = trakt,
            tombstones = tombstones("tt1", 1, 2)
        )

        assertEquals(listOf(3), visible.map { it.episode })
    }

    @Test
    fun aTombstoneSurvivesUntilTheTrackerStopsReturningTheRow() {
        val pending = tombstones("tt1")

        assertEquals(1, ProviderRemovalTombstonePolicy.reconcile(pending, trakt, listOf(row("tt1", 100L))).size)
        assertTrue(ProviderRemovalTombstonePolicy.reconcile(pending, trakt, listOf(row("tt2", 100L))).isEmpty())
    }

    @Test
    fun aTombstoneBelongsToItsTracker() {
        val pending = tombstones("tt1")

        assertEquals(1, ProviderRemovalTombstonePolicy.suppress(listOf(row("tt1", 100L)), "simkl", pending).size)
        assertEquals(1, ProviderRemovalTombstonePolicy.reconcile(pending, "simkl", emptyList()).size)
    }

    @Test
    fun aTombstoneTheTrackerStillReturnsIsRetriedABoundedNumberOfTimes() {
        var pending = tombstones("tt1", at = 0L)
        val remote = listOf(row("tt1", 0L))
        val later = ProviderRemovalTombstonePolicy.MIN_RETRY_AGE_MS
        var retries = 0
        repeat(ProviderRemovalTombstonePolicy.MAX_REMOVAL_ATTEMPTS + 2) {
            val (next, toRetry) = ProviderRemovalTombstonePolicy.planRetry(pending, trakt, remote, later)
            pending = next
            retries += toRetry.size
        }

        assertEquals(ProviderRemovalTombstonePolicy.MAX_REMOVAL_ATTEMPTS, retries)
        assertEquals("an exhausted tombstone keeps hiding the row", 1, pending.size)
    }

    @Test
    fun aRemovalStillInFlightIsNotRetried() {
        val pending = tombstones("tt1", at = 1_000L)

        val (_, toRetry) = ProviderRemovalTombstonePolicy.planRetry(pending, trakt, listOf(row("tt1", 0L)), 1_500L)

        assertTrue(toRetry.isEmpty())
    }

    @Test
    fun aRowAlreadyGoneFromTheTrackerIsNotRetried() {
        val (_, toRetry) = ProviderRemovalTombstonePolicy.planRetry(
            tombstones("tt1", at = 0L), trakt, emptyList(), ProviderRemovalTombstonePolicy.MIN_RETRY_AGE_MS
        )

        assertTrue(toRetry.isEmpty())
    }
}
