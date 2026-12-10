package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode
import org.junit.Assert.*
import org.junit.Test

class GuidePlaybackInteractionPolicyTest {
    @Test fun `moving focus clears a channel action notice without clearing playback state`() {
        val listed = listOf("old", "new").map { GuideChannel(it, it, null, "", 1, entityId = it) }
        val state = LiveGuideUiState(channels = listed, focusedChannelId = "old", actionError = "No recording")
        val next = GuidePlaybackInteractionPolicy.focus(state, "new")
        assertEquals("new", next.focusedChannelId)
        assertNull(next.actionError)
    }
    @Test fun `OK on a pending initial tune opens fullscreen without another tune`() {
        assertEquals(GuidePlaybackInteractionPolicy.Click.FULLSCREEN,
            GuidePlaybackInteractionPolicy.click("new", null, "new", false))
    }
    @Test fun `OK on a pending zap does not retry the previous failed channel`() {
        assertEquals(GuidePlaybackInteractionPolicy.Click.FULLSCREEN,
            GuidePlaybackInteractionPolicy.click("new", "old", "new", false))
    }
    @Test fun `another channel tunes and settled failure retries`() {
        assertEquals(GuidePlaybackInteractionPolicy.Click.TUNE,
            GuidePlaybackInteractionPolicy.click("other", "old", "new", true))
        assertEquals(GuidePlaybackInteractionPolicy.Click.RETRY,
            GuidePlaybackInteractionPolicy.click("old", "old", null, false))
        assertEquals(GuidePlaybackInteractionPolicy.Click.FULLSCREEN,
            GuidePlaybackInteractionPolicy.click("old", "old", null, true))
    }
    @Test fun `focus on another channel cannot inherit the playback error`() {
        assertFalse(GuidePlaybackInteractionPolicy.showFocusedError("new", "old"))
        assertFalse(GuidePlaybackInteractionPolicy.showFocusedError(null, "old"))
        assertTrue(GuidePlaybackInteractionPolicy.showFocusedError("old", "old"))
    }
    @Test fun `terminal playback error covers the retained video frame`() {
        assertTrue(GuidePlaybackInteractionPolicy.coverFailedFrame(true))
        assertFalse(GuidePlaybackInteractionPolicy.coverFailedFrame(false))
    }
    @Test fun `a new tune dims the previous channel's frame until its own picture arrives - B301 P9`() {
        assertTrue("tuning", GuidePlaybackInteractionPolicy.dimPreviousFrame(LivePlaybackUiStatusCode.STARTING, hasPlaybackError = false))
        assertTrue("resolving the link", GuidePlaybackInteractionPolicy.dimPreviousFrame(LivePlaybackUiStatusCode.RESOLVING, false))
        assertFalse("the new picture is playing", GuidePlaybackInteractionPolicy.dimPreviousFrame(null, false))
        assertFalse("a reconnect of the same channel is not a tune", GuidePlaybackInteractionPolicy.dimPreviousFrame(LivePlaybackUiStatusCode.RECONNECTING, false))
        assertFalse("a stall of the same channel is not a tune", GuidePlaybackInteractionPolicy.dimPreviousFrame(LivePlaybackUiStatusCode.BUFFERING, false))
        assertFalse("a failure covers the frame itself", GuidePlaybackInteractionPolicy.dimPreviousFrame(LivePlaybackUiStatusCode.STARTING, true))
    }
    @Test fun `focus on a row that is no longer listed does not re-aim the guide`() {
        // UX168: the hidden row's late focus callback re-aimed the guide at a channel that had left the
        // list, so the notice-expiry restore had nothing to request and fell back to row one.
        val channels = listOf("a", "c").map { GuideChannel(it, it.uppercase(), null, "http://fixture.invalid/$it", 1, entityId = it) }
        val state = LiveGuideUiState(channels = channels, focusedChannelId = "c")
        assertEquals("a removed row keeps the neighbour aim", "c", GuidePlaybackInteractionPolicy.focus(state, "b").focusedChannelId)
        assertEquals("a listed row takes the aim", "a", GuidePlaybackInteractionPolicy.focus(state, "a").focusedChannelId)
    }

    /**
     * Regression (12-09 TV device pass, bug 2): after a failover the copy playing (and failing) is another playlist's
     * row, so the error was keyed to a row the guide does not list and the focused channel showed a black preview with
     * no error text. A backup's failure belongs to the channel the viewer picked.
     */
    @Test fun `a failed backup's error shows on the channel the viewer picked - F2`() {
        assertEquals("the picked row carries the backup's error", "a:1",
            GuidePlaybackInteractionPolicy.errorChannelId(playingId = "b:1", pendingId = null, requestedId = "b:1",
                backupId = "b:1", pickedId = "a:1"))
        assertTrue("so the focused channel shows it", GuidePlaybackInteractionPolicy.showFocusedError("a:1",
            GuidePlaybackInteractionPolicy.errorChannelId("b:1", null, "b:1", backupId = "b:1", pickedId = "a:1")))
    }
    @Test fun `without a failover the error stays on the playing row and a pending pick hides it`() {
        assertEquals("plain failure", "a:1", GuidePlaybackInteractionPolicy.errorChannelId("a:1", null, "a:1", null, null))
        assertNull("a new pick on its way", GuidePlaybackInteractionPolicy.errorChannelId("a:1", "c:1", "c:1", null, null))
        assertEquals("nothing tuned yet", "c:1", GuidePlaybackInteractionPolicy.errorChannelId(null, null, "c:1", null, null))
    }
    /**
     * Regression (12-09 TV device pass, bug 1): "Backup · <playlist>" (a status line with its own spinner) stayed up over
     * the backup's terminal failure for 90 s and more, reading as a load that never ends.
     */
    @Test fun `the backup notice never sits over a failure - F2`() {
        assertFalse("the backup failed", GuidePlaybackInteractionPolicy.showBackupNotice(
            backupId = "b:1", playingId = "b:1", pendingId = null, hasPlaybackError = true))
        assertFalse("the switch was refused: the failed primary is still what plays", GuidePlaybackInteractionPolicy.showBackupNotice(
            backupId = "b:1", playingId = "a:1", pendingId = null, hasPlaybackError = true))
    }
    @Test fun `the backup notice shows while the switch is on its way and while the backup plays`() {
        assertTrue("switching", GuidePlaybackInteractionPolicy.showBackupNotice("b:1", playingId = "a:1", pendingId = "b:1", hasPlaybackError = true))
        assertTrue("playing", GuidePlaybackInteractionPolicy.showBackupNotice("b:1", playingId = "b:1", pendingId = null, hasPlaybackError = false))
        assertFalse("no failover", GuidePlaybackInteractionPolicy.showBackupNotice(null, playingId = "a:1", pendingId = null, hasPlaybackError = false))
    }
}
