package com.nuvio.tv.playback.mpv

/**
 * B299 (lab P5-T4a/T4b): a single-use link (every Stalker live link) whose token the provider has
 * killed was requested 52-156 times on a real box, because FFmpeg's HLS demuxer keeps re-requesting the
 * dead token's playlist and segments (socket-level reconnect is already off for these links). Every
 * request can spend a connection slot, so the load must be declared dead after a few refusals and the
 * session must mint a fresh link instead. Pure: counts refusals, performs no I/O.
 */
internal object SingleUseDeadLinkPolicy {
    /** Refusals of one load's link after which it is dead. The lab tolerates 4 requests past the token's death. */
    const val MAX_REFUSED_REQUESTS = 3

    /** Statuses a provider answers to a spent or over-limit token: auth refusal, firewall, connection limits. */
    private val REFUSALS = setOf(401, 403, 429, 456, 458, 509)

    data class Decision(val refusedRequests: Int, val linkDead: Boolean)

    fun isRefusal(status: Int): Boolean = status in REFUSALS

    /** [refusedSoFar]: refusals already counted for this load. A non-refusal status never counts. */
    fun onHttpStatus(refusedSoFar: Int, status: Int): Decision {
        if (!isRefusal(status)) return Decision(refusedSoFar, linkDead = refusedSoFar >= MAX_REFUSED_REQUESTS)
        val count = refusedSoFar + 1
        return Decision(count, linkDead = count >= MAX_REFUSED_REQUESTS)
    }
}
