package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.ui.screens.iptv.GuideRemoteHintPolicy.Hint
import org.junit.Assert.assertEquals
import org.junit.Test

/** B253: the first OK on a category enters it; the panel must say so instead of showing row 1's hint. */
class GuideRemoteHintPolicyTest {
    // categoryFocused = the category column holds focus (the screen's `!inCategory`).
    @Test
    fun `category column focused shows the category hint and dims the channel info`() {
        assertEquals("category hint", Hint.CATEGORY, GuideRemoteHintPolicy.hintFor(categoryFocused = true))
        assertEquals("dimmed", true, GuideRemoteHintPolicy.dimChannelInfo(categoryFocused = true))
    }

    @Test
    fun `channel list focused shows the channel hint and full-strength info`() {
        assertEquals("channel hint", Hint.CHANNEL, GuideRemoteHintPolicy.hintFor(categoryFocused = false))
        assertEquals("not dimmed", false, GuideRemoteHintPolicy.dimChannelInfo(categoryFocused = false))
    }

    // UX271 / DR-63 ------------------------------------------------------------------------------------------

    private fun hint(intent: GuideCellIntent.Intent, start: Long = 1_000L, end: Long = 2_000L, now: Long = 1_500L) =
        GuideRemoteHintPolicy.hintFor(
            categoryFocused = false, aimedIsPlaying = false,
            programme = GuideRemoteHintPolicy.programmeHint(intent, start, end, now),
        )

    @Test
    fun `a replayable programme hints replay and never MENU`() {
        assertEquals("replay", Hint.PROGRAMME_REPLAY, hint(GuideCellIntent.Intent.REPLAY, now = 5_000L))
    }

    @Test
    fun `an airing programme with a sheet hints watch live or start over`() {
        assertEquals("live choice", Hint.PROGRAMME_LIVE_CHOICE, hint(GuideCellIntent.Intent.OPEN_SHEET))
    }

    @Test
    fun `an airing programme without a sheet hints watch live`() {
        assertEquals("live", Hint.PROGRAMME_LIVE, hint(GuideCellIntent.Intent.PLAY_LIVE))
    }

    @Test
    fun `a programme that has not started hints options`() {
        assertEquals("upcoming", Hint.PROGRAMME_UPCOMING, hint(GuideCellIntent.Intent.OPEN_SHEET, now = 500L))
    }

    @Test
    fun `a programme with nothing to do hints browsing only`() {
        assertEquals("browse", Hint.PROGRAMME_BROWSE, hint(GuideCellIntent.Intent.NONE))
    }

    @Test
    fun `a programme on a channel in the lane never gets the channel hint`() {
        val onProgramme = GuideCellIntent.Intent.entries.map { hint(it) }
        assertEquals("no programme hint is the channel hint", false, onProgramme.any { it == Hint.CHANNEL || it == Hint.CHANNEL_PLAYING })
    }

    @Test
    fun `focus off a programme keeps the old hints`() {
        assertEquals("channel", Hint.CHANNEL, GuideRemoteHintPolicy.hintFor(false, false, null))
        assertEquals("playing", Hint.CHANNEL_PLAYING, GuideRemoteHintPolicy.hintFor(false, true, null))
        assertEquals(
            "group column wins",
            Hint.CATEGORY,
            GuideRemoteHintPolicy.hintFor(true, false, GuideRemoteHintPolicy.ProgrammeHint.REPLAY),
        )
    }
}
