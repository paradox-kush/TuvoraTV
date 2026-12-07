package com.nuvio.tv.playback.ui

/**
 * B301 / lab P9 (owner decision 2026-12-07): while a new tune has no picture yet, the surface still holds the
 * PREVIOUS channel's last frame, which read as "the new channel froze". Dim it under the spinner until the new
 * picture arrives — never clear it to black. A tune is an open phase (RESOLVING / STARTING / HANDING_OFF);
 * a failure covers the frame itself, and a reconnect or a stall of the SAME channel is not dimmed.
 *
 * Neutral playback UI policy: the live player and the IPTV guide preview both read it here.
 */
object PreviousFrameDimPolicy {
    fun dim(status: LivePlaybackUiStatusCode?, hasPlaybackError: Boolean): Boolean =
        !hasPlaybackError && (
            status == LivePlaybackUiStatusCode.RESOLVING ||
                status == LivePlaybackUiStatusCode.STARTING ||
                status == LivePlaybackUiStatusCode.HANDING_OFF
            )

    /** How dark the dim is: the old frame stays recognisable as "something was here" but plainly not playing. */
    const val ALPHA = 0.6f
}
