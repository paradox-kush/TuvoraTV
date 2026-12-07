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
        else state.copy(focusedChannelId = channelId, actionError = null, replayRetry = null)

    enum class Click { TUNE, FULLSCREEN, RETRY }

    fun click(channelId: String, playingId: String?, pendingId: String?, fullscreenEnabled: Boolean): Click = when {
        channelId == pendingId -> Click.FULLSCREEN
        channelId != playingId -> Click.TUNE
        fullscreenEnabled -> Click.FULLSCREEN
        else -> Click.RETRY
    }

    fun showFocusedError(focusedId: String?, errorChannelId: String?): Boolean =
        focusedId != null && focusedId == errorChannelId

    fun coverFailedFrame(hasPlaybackError: Boolean): Boolean = hasPlaybackError

    /**
     * B301 / lab P9 (owner decision 2026-12-07): while a new tune has no picture yet, the surface still holds the
     * PREVIOUS channel's last frame, which read as "the new channel froze". Dim it under the spinner until the new
     * picture arrives — never clear it to black. A tune is an open phase (RESOLVING / STARTING / HANDING_OFF of
     * [com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode]); browsing the guide (the aim moving with no tune) is not.
     * A failure covers the frame itself ([coverFailedFrame]); a reconnect or a stall of the SAME channel is not dimmed.
     */
    fun dimPreviousFrame(status: com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode?, hasPlaybackError: Boolean): Boolean =
        !hasPlaybackError && (
            status == com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode.RESOLVING ||
                status == com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode.STARTING ||
                status == com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode.HANDING_OFF
            )

    /** How dark the dim is: the old frame stays recognisable as "something was here" but plainly not playing. */
    const val PREVIOUS_FRAME_DIM_ALPHA = 0.6f
}
