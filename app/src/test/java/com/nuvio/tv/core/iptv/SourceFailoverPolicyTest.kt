package com.nuvio.tv.core.iptv

import com.nuvio.tv.playback.core.FailureCode
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** JUnit argument order: assertEquals(message, expected, actual). Hand-ported twin of the NuvioMobile commonTest. */
class SourceFailoverPolicyTest {

    private val a1 = SourceFailoverPolicy.Source("a:1", "A", "Playlist A")
    private val a2 = SourceFailoverPolicy.Source("a:2", "A", "Playlist A")
    private val b1 = SourceFailoverPolicy.Source("b:1", "B", "Playlist B")
    private val c1 = SourceFailoverPolicy.Source("c:1", "C", "Playlist C")

    private fun input(
        sources: List<SourceFailoverPolicy.Source> = listOf(a1, a2, b1),
        failed: String = "a:1",
        tried: Set<String> = setOf("a:1"),
        switches: Int = 0,
        offline: Boolean = false,
        replay: Boolean = false,
        playlistWide: Boolean = false,
    ) = SourceFailoverPolicy.Input(sources, failed, tried, switches, offline, replay, playlistWide)

    @Test
    fun `a dead source switches to a copy on another playlist first`() {
        assertEquals("B before A's twin", SourceFailoverPolicy.Decision.SwitchTo(b1), SourceFailoverPolicy.next(input()))
    }

    @Test
    fun `a playlist-wide failure skips the other copies on that playlist`() {
        val remaining = SourceFailoverPolicy.remaining(input(sources = listOf(a1, a2), playlistWide = true))
        assertTrue("A's connection cap would refuse a2 too", remaining.isEmpty())
    }

    @Test
    fun `a channel-level failure may still try a twin on the same playlist`() {
        val decision = SourceFailoverPolicy.next(input(sources = listOf(a1, a2)))
        assertEquals("the FHD copy may live on another server", SourceFailoverPolicy.Decision.SwitchTo(a2), decision)
    }

    @Test
    fun `no copies means the ordinary error`() {
        assertEquals("nothing to switch to", SourceFailoverPolicy.Decision.ShowError, SourceFailoverPolicy.next(input(sources = listOf(a1))))
    }

    @Test
    fun `offline never fails over`() {
        assertEquals("every copy would fail", SourceFailoverPolicy.Decision.ShowError, SourceFailoverPolicy.next(input(offline = true)))
    }

    @Test
    fun `a replay never fails over`() {
        assertEquals("the dialect walk owns it", SourceFailoverPolicy.Decision.ShowError, SourceFailoverPolicy.next(input(replay = true)))
    }

    @Test
    fun `the switch budget ends the walk`() {
        val decision = SourceFailoverPolicy.next(input(switches = SourceFailoverPolicy.MAX_SWITCHES))
        assertEquals("capped per tune", SourceFailoverPolicy.Decision.ShowError, decision)
    }

    @Test
    fun `playlist-wide failure codes are the provider ones`() {
        assertTrue("connection cap", SourceFailoverPolicy.isPlaylistWide(FailureCode.PROVIDER_CONNECTION_LIMIT))
        assertFalse("a codec is per channel", SourceFailoverPolicy.isPlaylistWide(FailureCode.VIDEO_DECODER_FAILED))
        assertFalse("a missing stream is per channel", SourceFailoverPolicy.isPlaylistWide(FailureCode.SOURCE_NOT_FOUND))
        assertFalse("unknown is per channel", SourceFailoverPolicy.isPlaylistWide(null))
    }

    @Test
    fun `a session walks every copy once then gives the error`() {
        val session = SourceFailoverSession()
        session.start("a:1", listOf(a1, b1, c1))
        assertEquals("first backup", b1, session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false))
        assertEquals("second backup", c1, session.onTerminalFailure("b:1", offline = false, replay = false, playlistWide = false))
        assertNull("all spent", session.onTerminalFailure("c:1", offline = false, replay = false, playlistWide = false))
    }

    @Test
    fun `the backup on screen is named and the picked source is not`() {
        val session = SourceFailoverSession()
        session.start("a:1", listOf(a1, b1))
        assertNull("the picked source is not a backup", session.backupShown("a:1"))
        session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false)
        assertEquals("Playing from Playlist B", b1, session.backupShown("b:1"))
    }

    @Test
    fun `a viewer's pick restarts the walk`() {
        val session = SourceFailoverSession()
        session.start("a:1", listOf(a1, b1))
        session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false)
        session.start("a:1", listOf(a1, b1))
        assertEquals("Retry starts over", b1, session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false))
    }

    @Test
    fun `copies found later join without resetting what was tried`() {
        val session = SourceFailoverSession()
        session.start("a:1", listOf(a1))
        session.addSources(listOf(a1, b1))
        assertEquals("no duplicate a1", listOf(a1, b1), session.sources)
        assertEquals("the late copy is used", b1, session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false))
    }

    /**
     * Regression (12-09 TV device pass): the guide asked the player for the backup copy on another playlist, the player
     * refused it (that playlist's channel could not be selected), and nothing ever answered the switch: the preview kept
     * "Backup · <playlist>" with its spinner and never reached the error with Retry. A refused switch is a failure of
     * that copy: the walk moves on, and with nothing left it ends.
     */
    @Test
    fun `a switch the player refuses moves on to the next copy`() {
        val session = SourceFailoverSession()
        session.start("a:1", listOf(a1, b1, c1))
        session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false)
        assertEquals("b1 is on its way", "b:1", session.switching)
        assertEquals("refused b1 -> c1", SourceFailoverSession.Refusal.SwitchTo(c1), session.onSwitchRefused("b:1"))
        assertEquals("c1 is on its way", "c:1", session.switching)
    }

    @Test
    fun `a refused switch with nothing left ends the walk`() {
        val session = SourceFailoverSession()
        session.start("a:1", listOf(a1, b1))
        session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false)
        assertEquals("the walk ends", SourceFailoverSession.Refusal.Exhausted, session.onSwitchRefused("b:1"))
        assertNull("nothing is on its way", session.switching)
        assertNull("no backup is named", session.backupShown("b:1"))
    }

    @Test
    fun `a refused tune the viewer made is not a switch`() {
        val session = SourceFailoverSession()
        session.start("a:1", listOf(a1, b1))
        assertEquals("not ours", SourceFailoverSession.Refusal.NotASwitch, session.onSwitchRefused("a:1"))
        assertEquals("the walk is untouched", b1, session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false))
    }

    @Test
    fun `the switch arriving continues the walk and a viewer tune does not`() {
        val session = SourceFailoverSession()
        session.start("a:1", listOf(a1, b1))
        session.onTerminalFailure("a:1", offline = false, replay = false, playlistWide = false)
        assertFalse("another target is a viewer tune", session.onTargetChanged("c:9"))
        assertTrue("the backup arriving is the switch", session.onTargetChanged("b:1"))
        assertNull("it arrived", session.switching)
        assertFalse("a second arrival is the viewer's", session.onTargetChanged("b:1"))
    }
}
