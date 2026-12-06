package com.nuvio.tv.core.assistant.internal.pairing

/** What the TV's `assistant_pairing_take` answered (§2), or that the call itself failed. */
internal enum class TakeStatus { WAITING, DELIVERED, EXPIRED, NOT_FOUND, FAILED;
    companion object {
        /** The server's `status` string; anything unknown is a failure, never "waiting". */
        fun parse(status: String?): TakeStatus = when (status) {
            "waiting" -> WAITING
            "delivered" -> DELIVERED
            "expired" -> EXPIRED
            "not_found" -> NOT_FOUND
            else -> FAILED
        }
    }
}

internal sealed interface PairingWaitDecision {
    /** Call `take` again after [delayMs]. */
    data class PollAfter(val delayMs: Long) : PairingWaitDecision

    /** The envelope arrived: stop polling and open it. */
    data object Delivered : PairingWaitDecision

    /** Terminal: "That code ran out. Nothing was connected." + New code. */
    data object Expired : PairingWaitDecision

    /** Terminal: 3 failures in a row. "Lost touch with Tuvora's server" + Retry. Never shown as waiting. */
    data object LostTouch : PairingWaitDecision
}

/**
 * Pure decision for the TV's wait (§5): when to call `take` next, or why to stop. The caller owns the clock and the
 * lifecycle (poll only while the Connect screen is visible; leaving cancels the pairing).
 *
 * Cadence 3 s for the first minute, then 5 s, never past `expires_at` (5:00 after creation); when nothing is
 * pending the answer is a stop, so the screen never polls without a deadline.
 */
internal object PairingWaitPolicy {
    const val TTL_MS = 5 * 60_000L
    const val FAST_PHASE_MS = 60_000L
    const val FAST_INTERVAL_MS = 3_000L
    const val SLOW_INTERVAL_MS = 5_000L
    const val MAX_CONSECUTIVE_FAILURES = 3

    /**
     * @param elapsedMs time since the pairing was created (monotonic, from the caller's clock)
     * @param last the answer of the most recent `take`, or null before the first call
     * @param consecutiveFailures `take` calls that failed in a row up to and including [last]
     */
    fun next(elapsedMs: Long, last: TakeStatus?, consecutiveFailures: Int): PairingWaitDecision {
        when (last) {
            TakeStatus.DELIVERED -> return PairingWaitDecision.Delivered
            TakeStatus.EXPIRED, TakeStatus.NOT_FOUND -> return PairingWaitDecision.Expired
            else -> Unit
        }
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return PairingWaitDecision.LostTouch
        val remaining = TTL_MS - elapsedMs
        if (remaining <= 0) return PairingWaitDecision.Expired
        val cadence = if (elapsedMs < FAST_PHASE_MS) FAST_INTERVAL_MS else SLOW_INTERVAL_MS
        return PairingWaitDecision.PollAfter(minOf(cadence, remaining))
    }
}
