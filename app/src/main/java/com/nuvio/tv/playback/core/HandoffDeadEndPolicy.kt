package com.nuvio.tv.playback.core

/**
 * B307 / B273: a channel whose link points at a refused port. Media3 fails to connect
 * (NETWORK_UNREACHABLE), the session hands off to libmpv, libmpv's bare "loading failed" reads as
 * DEMUX_FAILED, that engine is excluded too, and graph selection is left with nothing:
 * NO_ELIGIBLE_GRAPH. The viewer read "This channel has no compatible playback path." with no Retry
 * (the dead end is marked terminally unavailable), although nothing was ever wrong with the format
 * or the device: the provider's server never answered.
 *
 * At that dead end, a connection failure seen earlier in the same hand-off chain is the real cause,
 * as long as the last attempt received no byte (a later engine's format verdict about bytes that
 * never came is a guess). The cause is reported FATAL so the reducer ends the incident instead of
 * starting another hand-off. Any other chain (decoder, format with bytes, surface) keeps the dead
 * end and its own sentence: this policy names connection failures only.
 *
 * Multiview tiles apply the same idea to their single engine ([com.nuvio.tv.multiview.TilePlaybackMapper]).
 */
object HandoffDeadEndPolicy {
    fun isDeadEnd(failure: PlaybackFailure): Boolean =
        failure.code == FailureCode.NO_ELIGIBLE_GRAPH &&
            failure.graphRejection?.removedBy?.containsKey(GraphRejectionReason.HANDOFF_EXCLUDED) == true

    /**
     * The connection failure to report instead of [deadEnd], or null to keep the dead end.
     * [handoffCauses] are the failures that started each hand-off of this generation, oldest first.
     * [lastAttemptReceivedBytes]: the attempt that ended the chain got data from the source.
     */
    fun connectionCause(
        deadEnd: PlaybackFailure,
        handoffCauses: List<PlaybackFailure>,
        lastAttemptReceivedBytes: Boolean,
    ): PlaybackFailure? {
        if (!isDeadEnd(deadEnd) || lastAttemptReceivedBytes) return null
        val cause = handoffCauses.firstOrNull { it.code in CONNECTION_CODES } ?: return null
        return cause.copy(retryability = Retryability.FATAL)
    }

    private val CONNECTION_CODES = setOf(
        FailureCode.NETWORK_UNREACHABLE,
        FailureCode.NETWORK_TIMEOUT,
        FailureCode.TLS_HANDSHAKE_FAILED,
        // The live reconnect loop hands off on exhaustion only after a connection failure
        // (PlaybackPolicy.liveReconnectExhaustedFailure); lab P5-T4d re-run 2026-12-08.
        FailureCode.LIVE_RECONNECT_EXHAUSTED,
    )
}
