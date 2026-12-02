package com.nuvio.tv.core.torrent

/** What the player does when the torrent engine reports an error. */
enum class TorrentErrorAction {
    /** Restart the torrent stream at the current position, without showing an error. */
    RETRY,

    /** Stop playback and show the terminal error with Retry. */
    FAIL
}

/**
 * Fork (B296): decides how a torrent engine error is handled once playback has started.
 *
 * A mid-stream error gets one silent restart. The restart does not reset the budget; only stable
 * playback progress ([onStableProgress]) or the viewer's own Retry ([onUserRetry]) does, so a later
 * error gets its own restart while an error that follows a failed restart ends in [TorrentErrorAction.FAIL].
 * An error before the first frame keeps the startup behaviour: fail with Retry.
 */
class TorrentErrorRecoveryPolicy(private val maxRestarts: Int = MAX_RESTARTS) {
    private var restartsSinceStableProgress = 0

    fun onError(hasRenderedFirstFrame: Boolean): TorrentErrorAction {
        if (!hasRenderedFirstFrame) return TorrentErrorAction.FAIL
        if (restartsSinceStableProgress >= maxRestarts) return TorrentErrorAction.FAIL
        restartsSinceStableProgress++
        return TorrentErrorAction.RETRY
    }

    fun onStableProgress() {
        restartsSinceStableProgress = 0
    }

    fun onUserRetry() {
        restartsSinceStableProgress = 0
    }

    companion object {
        const val MAX_RESTARTS = 1
    }
}
