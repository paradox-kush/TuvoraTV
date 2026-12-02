package com.nuvio.tv.core.torrent

import org.junit.Assert.assertEquals
import org.junit.Test

/** B296: a torrent error mid-playback restarted nothing and showed an error over still-playing video. */
class TorrentErrorRecoveryPolicyTest {

    @Test
    fun firstMidStreamErrorRetries() {
        assertEquals("first error after first frame restarts", TorrentErrorAction.RETRY,
            TorrentErrorRecoveryPolicy().onError(hasRenderedFirstFrame = true))
    }

    @Test
    fun secondErrorBeforeStableProgressFails() {
        val policy = TorrentErrorRecoveryPolicy()
        policy.onError(hasRenderedFirstFrame = true)
        assertEquals("the restart did not recover", TorrentErrorAction.FAIL,
            policy.onError(hasRenderedFirstFrame = true))
    }

    @Test
    fun errorAfterStableProgressRetriesAgain() {
        val policy = TorrentErrorRecoveryPolicy()
        policy.onError(hasRenderedFirstFrame = true)
        policy.onStableProgress()
        assertEquals("recovered playback earns a new retry", TorrentErrorAction.RETRY,
            policy.onError(hasRenderedFirstFrame = true))
    }

    @Test
    fun startupErrorFailsAndKeepsTheBudget() {
        val policy = TorrentErrorRecoveryPolicy()
        assertEquals("before the first frame is terminal", TorrentErrorAction.FAIL,
            policy.onError(hasRenderedFirstFrame = false))
        assertEquals("a startup failure spends nothing", TorrentErrorAction.RETRY,
            policy.onError(hasRenderedFirstFrame = true))
    }

    @Test
    fun errorDuringTheRestartStartupFails() {
        val policy = TorrentErrorRecoveryPolicy()
        policy.onError(hasRenderedFirstFrame = true)
        assertEquals("restart has not rendered a frame yet", TorrentErrorAction.FAIL,
            policy.onError(hasRenderedFirstFrame = false))
    }

    @Test
    fun userRetryResetsTheBudget() {
        val policy = TorrentErrorRecoveryPolicy()
        policy.onError(hasRenderedFirstFrame = true)
        policy.onUserRetry()
        assertEquals("Retry gives a fresh restart", TorrentErrorAction.RETRY,
            policy.onError(hasRenderedFirstFrame = true))
    }
}
