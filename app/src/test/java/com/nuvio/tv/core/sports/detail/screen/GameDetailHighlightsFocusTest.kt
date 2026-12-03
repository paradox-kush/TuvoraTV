package com.nuvio.tv.core.sports.detail.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** S4: "Watch highlights" joins the left column's D-pad row after Play and Channels. */
class GameDetailHighlightsFocusTest {
    private val play = WatchUi(WatchMode.BROWSING, null, PrimaryAction.Play(WatchCandidate("a", "A", 0, 1)), WatchStatus.READY, 0)
    private val loaded = GameDetailUiState.Loaded(
        com.nuvio.tv.core.sports.detail.GameDetail.skeleton(com.nuvio.tv.core.sports.detail.GameRef("tsdb:1", "1", "A", "B", 0L)),
    )
    private val all = setOf(FocusKey.PRIMARY, FocusKey.CHANNELS, FocusKey.HIGHLIGHTS, FocusKey.SECTION_PLAYS)

    @Test fun `highlights is a control only when the game has them`() {
        assertEquals("with", setOf(FocusKey.PRIMARY, FocusKey.CHANNELS, FocusKey.HIGHLIGHTS), GameDetailFocus.controls(loaded, play, highlights = true))
        assertEquals("without", setOf(FocusKey.PRIMARY, FocusKey.CHANNELS), GameDetailFocus.controls(loaded, play))
    }

    @Test fun `right walks Play then Channels then Highlights then the chips`() {
        assertEquals("play", FocusKey.CHANNELS, GameDetailFocus.move(FocusKey.PRIMARY, FocusDir.RIGHT, all, null))
        assertEquals("channels", FocusKey.HIGHLIGHTS, GameDetailFocus.move(FocusKey.CHANNELS, FocusDir.RIGHT, all, null))
        assertEquals("highlights", FocusKey.SECTION_PLAYS, GameDetailFocus.move(FocusKey.HIGHLIGHTS, FocusDir.RIGHT, all, null))
    }

    @Test fun `left from a chip lands on Highlights and walks back`() {
        assertEquals("chip", FocusKey.HIGHLIGHTS, GameDetailFocus.move(FocusKey.SECTION_PLAYS, FocusDir.LEFT, all, null))
        assertEquals("highlights", FocusKey.CHANNELS, GameDetailFocus.move(FocusKey.HIGHLIGHTS, FocusDir.LEFT, all, null))
        assertNull("play is the left edge", GameDetailFocus.move(FocusKey.PRIMARY, FocusDir.LEFT, all, null))
    }

    @Test fun `highlights alone in the row still reaches the chips`() {
        val only = setOf(FocusKey.HIGHLIGHTS, FocusKey.SECTION_PLAYS)
        assertEquals("right", FocusKey.SECTION_PLAYS, GameDetailFocus.move(FocusKey.HIGHLIGHTS, FocusDir.RIGHT, only, null))
        assertEquals("up", FocusKey.SECTION_PLAYS, GameDetailFocus.move(FocusKey.HIGHLIGHTS, FocusDir.UP, only, null))
        assertEquals("down from chip", FocusKey.HIGHLIGHTS, GameDetailFocus.move(FocusKey.SECTION_PLAYS, FocusDir.DOWN, only, null))
    }
}
