package com.nuvio.tv.core.recordings.internal

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * [RuleCalendar] over java.time (desugared below API 26). [zone] is read on every call, so a rule set at "21:00"
 * follows the box when it changes time zone or DST, as a wall-clock slot should. A DST gap resolves forward and
 * an overlap to the earlier instant ([ZonedDateTime.of]'s own rule), matching the KMP apps.
 */
class JavaTimeRuleCalendar(private val zone: () -> ZoneId = { ZoneId.systemDefault() }) : RuleCalendar {
    override fun localEpochDay(epochMs: Long): Long =
        Instant.ofEpochMilli(epochMs).atZone(zone()).toLocalDate().toEpochDay()

    override fun localMinuteOfDay(epochMs: Long): Int =
        Instant.ofEpochMilli(epochMs).atZone(zone()).let { it.hour * 60 + it.minute }

    override fun instantOf(epochDay: Long, minuteOfDay: Int): Long =
        ZonedDateTime.of(LocalDate.ofEpochDay(epochDay), LocalTime.of(minuteOfDay / 60, minuteOfDay % 60), zone())
            .toInstant().toEpochMilli()
}
