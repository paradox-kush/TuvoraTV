package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.text.format.DateFormat
import com.nuvio.tv.R
import java.util.Date
import java.util.Locale

/**
 * UX280 (DR-66): the two clock-block lines of a catch-up replay, localized. Kept out of upstream's
 * `PlayerScreen.kt` so the upstream diff is a parameter and one branch. Day names come from string
 * resources (Today shows the time alone, Yesterday its own string) or the viewer's locale (weekday).
 */
internal fun catchUpClockLines(
    context: Context,
    programmeStartMs: Long,
    nowMs: Long,
    programmeLengthMs: Long,
    positionMs: Long,
    speed: Float,
): Pair<String, String> {
    val locale = Locale.getDefault()
    val time = DateFormat.getTimeFormat(context).format(Date(programmeStartMs))
    val aired = CatchUpClockLabelPolicy.aired(programmeStartMs, nowMs)
    val when_ = when (aired.day) {
        CatchUpClockLabelPolicy.AiredDay.TODAY -> time
        CatchUpClockLabelPolicy.AiredDay.YESTERDAY -> context.getString(R.string.player_replay_yesterday_at, time)
        CatchUpClockLabelPolicy.AiredDay.EARLIER -> {
            val pattern = DateFormat.getBestDateTimePattern(locale, "EEE")
            val weekday = java.text.SimpleDateFormat(pattern, locale).format(Date(programmeStartMs))
            context.getString(R.string.player_replay_day_time, weekday, time)
        }
    }
    val left = when (val l = CatchUpClockLabelPolicy.left(programmeLengthMs, positionMs, speed)) {
        CatchUpClockLabelPolicy.Left.LessThanMinute -> context.getString(R.string.player_replay_less_than_minute)
        is CatchUpClockLabelPolicy.Left.Minutes ->
            context.resources.getQuantityString(R.plurals.player_replay_left, l.minutes, l.minutes)
    }
    return context.getString(R.string.player_replay_aired, when_) to left
}
