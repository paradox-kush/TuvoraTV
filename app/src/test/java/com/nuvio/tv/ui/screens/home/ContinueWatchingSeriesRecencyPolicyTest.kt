package com.nuvio.tv.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Test

class ContinueWatchingSeriesRecencyPolicyTest {

    private fun supersedes(resumeAt: Long, resumeEp: Int?, seedAt: Long, nextEp: Int?) =
        ContinueWatchingSeriesRecencyPolicy.nextUpSupersedesResume(
            resumeLastWatched = resumeAt,
            resumeSeason = resumeEp?.let { 1 },
            resumeEpisode = resumeEp,
            nextUpSeedLastWatched = seedAt,
            nextUpSeason = nextEp?.let { 1 },
            nextUpEpisode = nextEp,
        )

    @Test
    fun `a newer next-up past a stale earlier resume supersedes it`() {
        assertEquals("B55: stale E1 resume loses to the newer E6 next-up", true, supersedes(1_000L, 1, 5_000L, 6))
    }

    @Test
    fun `a newer next-up on the episode being resumed keeps the resume`() {
        assertEquals("re-finishing E4 must not hide the E5 resume", false, supersedes(100L, 5, 200L, 5))
    }

    @Test
    fun `a newer next-up before the resumed episode keeps the resume`() {
        assertEquals("next-up E3 never replaces a resume on E5", false, supersedes(100L, 5, 200L, 3))
    }

    @Test
    fun `an older next-up never supersedes`() {
        assertEquals(false, supersedes(5_000L, 1, 1_000L, 6))
    }

    @Test
    fun `unknown positions fall back to recency`() {
        assertEquals(true, supersedes(100L, null, 200L, 5))
    }

    @Test
    fun `a later season resume is at or after the target`() {
        val result = ContinueWatchingSeriesRecencyPolicy.nextUpSupersedesResume(
            resumeLastWatched = 100L, resumeSeason = 2, resumeEpisode = 1,
            nextUpSeedLastWatched = 200L, nextUpSeason = 1, nextUpEpisode = 9,
        )
        assertEquals(false, result)
    }
}
