package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review finding (sync 19): the episode options overlay offered "Start from beginning" only for a stored
 * position, so a percent-only resume (MDBList / Simkl / Trakt playback) lost it while still resuming.
 */
class EpisodeStartFromBeginningPolicyTest {
    private fun progress(position: Long, duration: Long, percent: Float? = null) = WatchProgress(
        contentId = "tt0903747", contentType = "series", name = "Show", poster = null, backdrop = null,
        logo = null, videoId = "tt0903747:1:2", season = 1, episode = 2, episodeTitle = null,
        position = position, duration = duration, lastWatched = 1L, progressPercent = percent,
    )

    @Test
    fun `a stored position offers start from beginning`() {
        assertEquals("position", true, EpisodeStartFromBeginningPolicy.offers(progress(600_000L, 2_400_000L)))
    }

    @Test
    fun `a percent-only resume offers start from beginning`() {
        assertEquals("percent only", true, EpisodeStartFromBeginningPolicy.offers(progress(0L, 0L, percent = 42f)))
    }

    @Test
    fun `no progress or a completed episode offers nothing`() {
        assertEquals("none", false, EpisodeStartFromBeginningPolicy.offers(null))
        assertEquals("untouched", false, EpisodeStartFromBeginningPolicy.offers(progress(0L, 0L)))
        assertEquals("completed", false, EpisodeStartFromBeginningPolicy.offers(progress(0L, 0L, percent = 99f)))
    }

    @Test
    fun `the episode options overlay asks the policy`() {
        val source = mainSource("ui/screens/detail/EpisodesSection.kt")
        assertTrue("EpisodesSection must use EpisodeStartFromBeginningPolicy", source.contains("EpisodeStartFromBeginningPolicy.offers("))
        assertTrue("no position-only gate may remain", !source.contains("progress.position > 0"))
    }
}
