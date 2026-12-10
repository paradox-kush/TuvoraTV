package com.nuvio.tv.ui.screens.iptv

/** Decisions at the guide boundary, independent of the player and Compose. */
internal object GuidePlaybackInteractionPolicy {
    /**
     * A row that has already left the list cannot take the aim: its focus callback can land a frame
     * after a hide re-aimed the guide at the neighbour (UX168), which left the aim on nothing and sent
     * the notice-expiry restore to row one.
     */
    fun focus(state: LiveGuideUiState, channelId: String): LiveGuideUiState =
        if (state.channels.none { it.contentId == channelId }) state
        else state.copy(focusedChannelId = channelId, actionError = null, replayRetry = null, replayMessage = null)

    enum class Click { TUNE, FULLSCREEN, RETRY }

    fun click(channelId: String, playingId: String?, pendingId: String?, fullscreenEnabled: Boolean): Click = when {
        channelId == pendingId -> Click.FULLSCREEN
        channelId != playingId -> Click.TUNE
        fullscreenEnabled -> Click.FULLSCREEN
        else -> Click.RETRY
    }

    fun showFocusedError(focusedId: String?, errorChannelId: String?): Boolean =
        focusedId != null && focusedId == errorChannelId

    /**
     * The guide row a playback error belongs to (null: none, a new pick is on its way). F2: after an automatic switch
     * the copy on screen ([backupId]) is often another playlist's row, which this guide does not list; its failure
     * belongs to the channel the viewer picked ([pickedId]), so the focused channel says what happened.
     */
    fun errorChannelId(playingId: String?, pendingId: String?, requestedId: String?, backupId: String?, pickedId: String?): String? {
        if (pendingId != null && pendingId != playingId) return null
        val shown = playingId ?: requestedId
        return if (backupId != null && pickedId != null && shown == backupId) pickedId else shown
    }

    /**
     * F2: "Backup · <playlist>" (a status line with its own spinner) shows while the switch is on its way and while the
     * backup plays, never over a failure: a failed or refused backup ends in the error with Retry (bounded-load rule).
     */
    fun showBackupNotice(backupId: String?, playingId: String?, pendingId: String?, hasPlaybackError: Boolean): Boolean =
        backupId != null && (pendingId == backupId || (pendingId == null && playingId == backupId && !hasPlaybackError))

    fun coverFailedFrame(hasPlaybackError: Boolean): Boolean = hasPlaybackError

    /** B301: see [com.nuvio.tv.playback.ui.PreviousFrameDimPolicy]. */
    fun dimPreviousFrame(status: com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode?, hasPlaybackError: Boolean): Boolean =
        com.nuvio.tv.playback.ui.PreviousFrameDimPolicy.dim(status, hasPlaybackError)

    const val PREVIOUS_FRAME_DIM_ALPHA = com.nuvio.tv.playback.ui.PreviousFrameDimPolicy.ALPHA
}
