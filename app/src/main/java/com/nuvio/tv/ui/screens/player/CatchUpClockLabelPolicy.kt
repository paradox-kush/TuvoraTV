package com.nuvio.tv.ui.screens.player

import java.util.Calendar

/**
 * What the player's clock block should say during a catch-up replay (UX280, proposed DR-66):
 * when the programme aired and how long is left. Pure; the strings and the wiring into upstream's
 * `PlayerClockOverlay` wait for the owner's decision on editing that upstream file.
 */
internal object CatchUpClockLabelPolicy {
    enum class AiredDay { TODAY, YESTERDAY, EARLIER }

    data class Aired(val day: AiredDay, val startMs: Long)

    sealed interface Left {
        data object LessThanMinute : Left
        data class Minutes(val minutes: Int) : Left
    }

    fun aired(programmeStartMs: Long, nowMs: Long): Aired {
        val days = dayIndex(nowMs) - dayIndex(programmeStartMs)
        val day = when {
            days <= 0L -> AiredDay.TODAY
            days == 1L -> AiredDay.YESTERDAY
            else -> AiredDay.EARLIER
        }
        return Aired(day, programmeStartMs)
    }

    /** Wall-clock time left at [speed]; under a minute is its own case, otherwise rounded up, floor 1. */
    fun left(programmeLengthMs: Long, positionMs: Long, speed: Float): Left {
        val effective = speed.takeIf { it > 0f } ?: 1f
        val remainingMediaMs = (programmeLengthMs - positionMs).coerceAtLeast(0L)
        val wallMs = kotlin.math.ceil(remainingMediaMs.toDouble() / effective.toDouble()).toLong()
        if (wallMs < 60_000L) return Left.LessThanMinute
        val minutes = ((wallMs + 59_999L) / 60_000L).toInt()
        return Left.Minutes(minutes.coerceAtLeast(1))
    }

    private fun dayIndex(ms: Long): Long {
        val c = Calendar.getInstance().apply {
            timeInMillis = ms
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        // Round to whole days so a DST shift cannot make a day 23 or 25 hours.
        return Math.round(c.timeInMillis / 86_400_000.0)
    }
}
