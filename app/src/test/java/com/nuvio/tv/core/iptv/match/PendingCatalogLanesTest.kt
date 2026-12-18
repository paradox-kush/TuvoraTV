package com.nuvio.tv.core.iptv.match

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B336 follow-up: a title opened during a playlist's first catalog download said "still loading" until the viewer
 * left. The stream screen now takes the playlists that said so and asks once more when their downloads end.
 */
class PendingCatalogLanesTest {
    private val movie = PendingCatalogLanes.key("movie", "tt1", null, null)

    @Test
    fun thePlaylistsThatSaidStillLoadingAreHandedOut() {
        val lanes = PendingCatalogLanes()
        lanes.record(movie, "a")
        lanes.record(movie, "b")
        lanes.record(movie, "a")
        assertEquals("each playlist once", setOf("a", "b"), lanes.take(movie))
    }

    @Test
    fun theyAreHandedOutOnlyOnceSoATitleIsReaskedAtMostOnce() {
        val lanes = PendingCatalogLanes()
        lanes.record(movie, "a")
        lanes.take(movie)
        assertTrue("a second take finds nothing to wait for", lanes.take(movie).isEmpty())
    }

    @Test
    fun anotherTitleOrEpisodeIsKeptApart() {
        val lanes = PendingCatalogLanes()
        val episode = PendingCatalogLanes.key("series", "tt2", 1, 2)
        lanes.record(episode, "a")
        assertTrue("the movie request had nothing pending", lanes.take(movie).isEmpty())
        assertEquals("the episode keeps its own", setOf("a"), lanes.take(PendingCatalogLanes.key("series", "tt2", 1, 2)))
        assertTrue("a different episode is not the same request", lanes.take(PendingCatalogLanes.key("series", "tt2", 1, 3)).isEmpty())
    }
}
