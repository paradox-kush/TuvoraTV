package com.nuvio.tv.core.assistant.internal.pairing

/**
 * "Good for 4:32" on the Connect ChatGPT screen (PATTERN §4.5). Pure: the screen passes its own monotonic clock, the
 * same one [TvPairingController] stamped the code with, so a TV whose wall clock is wrong still counts down 5:00.
 */
object PairingCountdown {
    fun remainingMs(expiresAtMs: Long, nowMs: Long): Long = (expiresAtMs - nowMs).coerceAtLeast(0L)

    /** m:ss, rounded up, so the last second on screen is 0:01 and 0:00 only ever means "ran out". */
    fun format(remainingMs: Long): String {
        val totalSeconds = ((remainingMs.coerceAtLeast(0L) + 999L) / 1000L)
        return String.format(java.util.Locale.ROOT, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    /** How long until the shown value changes: the next whole-second boundary, never 0 (no busy loop). */
    fun nextTickMs(remainingMs: Long): Long = (remainingMs % 1_000L).takeIf { it > 0L } ?: 1_000L
}
