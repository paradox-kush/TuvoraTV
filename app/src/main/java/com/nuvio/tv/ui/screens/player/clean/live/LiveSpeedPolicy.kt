package com.nuvio.tv.ui.screens.player.clean.live

import com.nuvio.tv.core.contracts.LivePausePhase
import com.nuvio.tv.core.contracts.LivePauseView

/**
 * F58: playback speed in the clean live player, only while the channel is time-shifted (paused or
 * rewound into its saved window), never at the live edge.
 *
 * At the edge there is nothing ahead to play faster through: faster than 1x drains the buffer into a
 * stall, slower drifts behind "live" while the badge still says LIVE. Media3 also stops its own live
 * speed control whenever the user speed is not exactly 1.0 (`ExoPlayerImplInternal` adjusts only while
 * `playbackParameters.speed == 1f`). Behind the edge the saved window is a recording, so any speed works
 * until a fast speed catches up with the newest media; then it drops back to 1x.
 *
 * Catch-up replays play in the VOD player, which keeps its own speed dialog. The same rule lives in
 * NuvioMobile/NuvioDesktop `LivePlaybackSpeedPolicy` (phone, desktop, Apple TV).
 */
internal object LiveSpeedPolicy {

    const val NORMAL = 1f

    /** How close to the live edge a faster-than-1x playhead may come before it drops to 1x. */
    const val EDGE_HEADROOM_MS = 5_000L

    /** The speeds offered (the VOD player's list). */
    val SPEEDS: List<Float> = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

    /** The Speed button shows only while time-shifted. */
    fun offered(view: LivePauseView): Boolean = offered(view.phase)

    fun offered(phase: LivePausePhase): Boolean = phase == LivePausePhase.SHIFTED

    /**
     * The speed the engine should run at for [requested] in [view]. Not time-shifted (live edge, Go live,
     * a zap, a failure) is 1x; a faster speed within [EDGE_HEADROOM_MS] of the edge is 1x; else [requested].
     */
    fun effectiveSpeed(requested: Float, view: LivePauseView): Float {
        if (!offered(view)) return NORMAL
        if (requested > NORMAL + EPSILON && view.behindLiveMs <= EDGE_HEADROOM_MS) return NORMAL
        return requested
    }

    /**
     * The VOD player (add-on live streams, catch-up replays): speed for VOD and replays, never for a
     * live stream it plays at the edge (it has no time-shift window of its own).
     */
    fun vodPlayerOffers(isLive: Boolean, isCatchUp: Boolean): Boolean = !isLive || isCatchUp

    private const val EPSILON = 0.01f
}
