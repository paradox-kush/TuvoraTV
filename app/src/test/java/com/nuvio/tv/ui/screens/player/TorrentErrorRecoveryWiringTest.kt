package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.functionBody
import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.source
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B296: the controller consults the policy; only stable progress or user Retry reset it, never the restart. */
class TorrentErrorRecoveryWiringTest {
    private val torrent = source("PlayerRuntimeControllerTorrent.kt")

    @Test
    fun `the observer consults the policy and a retry shows no error`() {
        val body = functionBody(torrent, "fun PlayerRuntimeController.observeTorrentState(")
        assertTrue(body.contains("torrentErrorRecovery.onError(hasRenderedFirstFrame)"))
        assertTrue(body.contains("TorrentErrorAction.RETRY -> restartTorrentAtCurrentPosition()"))
    }

    @Test
    fun `the restart does not reset the budget`() {
        val body = functionBody(torrent, "fun PlayerRuntimeController.restartTorrentAtCurrentPosition(")
        assertFalse(body.contains("onStableProgress"))
        assertFalse(body.contains("onUserRetry"))
        assertFalse(body.contains("resetErrorRetryState"))
        assertTrue(body.contains("showRecoveryOverlay()"))
        assertTrue(body.contains("pendingSeekPosition"))
    }

    @Test
    fun `stable progress on both engines and user Retry reset the budget`() {
        val exo = functionBody(source("PlayerRuntimeControllerErrorRecovery.kt"), "fun PlayerRuntimeController.scheduleStableProgressReset(")
        val mpv = functionBody(source("PlayerRuntimeControllerMpvEvents.kt"), "fun PlayerRuntimeController.scheduleMpvStableProgressReset(")
        val retry = source("PlayerRuntimeControllerPlaybackEvents.kt")
        assertTrue(exo.contains("torrentErrorRecovery.onStableProgress()"))
        assertTrue(mpv.contains("torrentErrorRecovery.onStableProgress()"))
        assertTrue(retry.contains("torrentErrorRecovery.onUserRetry()"))
    }

    @Test
    fun `an old player error does not fight the torrent recovery`() {
        val init = source("PlayerRuntimeControllerInitialization.kt")
        assertTrue(init.contains("if (torrentRecoveryOwnsPlayerError()) return"))
    }
}
