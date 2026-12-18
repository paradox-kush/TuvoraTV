package com.nuvio.tv.ui.screens.player

/**
 * Whether a play/pause/seek/speed change goes to the watch party, and only then what the player says. Pure.
 *
 * TV-P (SHIELD ANR on a remote key): publishPartyPlayback's default arguments read the player (position, rate, play intent)
 * before it checked for a party, on every play/pause/seek. On mpv each read is a native property call on Main; outside a
 * party none of it is needed. Readers are called only for a synced party and only for values the caller did not supply.
 */
internal object PartyPlaybackPublishPolicy {

    data class Update(val paused: Boolean, val positionMs: Long, val rate: Float)

    fun resolve(
        synced: Boolean,
        paused: Boolean?,
        positionMs: Long?,
        rate: Float?,
        readPaused: () -> Boolean,
        readPositionMs: () -> Long?,
        readRate: () -> Float,
    ): Update? {
        if (!synced) return null
        return Update(
            paused = paused ?: readPaused(),
            positionMs = positionMs ?: readPositionMs() ?: 0L,
            rate = rate ?: readRate(),
        )
    }
}
