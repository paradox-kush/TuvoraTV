package com.nuvio.tv.core.recordings.api

import com.nuvio.tv.core.recordings.internal.RecordingRulePolicy

/** What kind of rule a line of the Rules list is. */
enum class RuleKind { SERIES, REPEATING, KEYWORD }

/**
 * One line of the Recordings page's Rules list. [title] is the show, the slot's label or the keyword; [channelName]
 * is null for a keyword rule on any channel. [upcoming] counts the waiting airings it made.
 */
data class RuleRow(
    val id: String,
    val kind: RuleKind,
    val title: String,
    val channelName: String?,
    /** Keyword rules limited to channels: how many (the first is [channelName]). */
    val channelCount: Int = if (channelName == null) 0 else 1,
    val cadence: RepeatCadence? = null,
    val weekday: Int = 0,
    /** A repeating rule's slot on today's local date, for the screen to format in the viewer's clock style. */
    val slotAtMs: Long? = null,
    val onlyNew: Boolean = false,
    val upcoming: Int,
    val evaluation: RuleEvaluation?,
)

/** The Rules list, derived from the port's state and the runner's last results. Pure. */
object RecordingRulesPagePolicy {
    fun rows(
        state: RecordingsState,
        results: Map<String, RuleEvaluation>,
        nowMs: Long,
        calendar: com.nuvio.tv.core.recordings.internal.RuleCalendar = com.nuvio.tv.core.recordings.internal.JavaTimeRuleCalendar(),
    ): List<RuleRow> {
        val today = calendar.localEpochDay(nowMs)
        val waiting = state.schedules.groupingBy { it.seriesRuleId }.eachCount()
        val series = state.series.sortedBy { it.title.lowercase() }.map {
            RuleRow(
                id = it.id, kind = RuleKind.SERIES, title = it.title, channelName = it.channel.name,
                onlyNew = it.onlyNew, upcoming = waiting[it.id] ?: 0, evaluation = results[it.id],
            )
        }
        val others = state.rules.map { rule ->
            when (rule) {
                is RepeatingRule -> RuleRow(
                    id = rule.id, kind = RuleKind.REPEATING, title = rule.label, channelName = rule.channel.name,
                    cadence = rule.cadence, weekday = rule.weekday, slotAtMs = calendar.instantOf(today, rule.startMinute),
                    upcoming = waiting[rule.id] ?: 0, evaluation = results[rule.id],
                )
                is KeywordRule -> RuleRow(
                    id = rule.id, kind = RuleKind.KEYWORD, title = rule.keyword, channelName = rule.channels.firstOrNull()?.name,
                    channelCount = rule.channels.size, onlyNew = rule.onlyNew,
                    upcoming = waiting[rule.id] ?: 0, evaluation = results[rule.id],
                )
            }
        }.sortedWith(compareBy<RuleRow> { it.kind }.thenBy { it.title.lowercase() })
        return series + others
    }
}

/**
 * Builds the rules a screen offers from a programme, so the id formulas and local-time maths stay in one place.
 * Local time comes from the device's zone ([com.nuvio.tv.core.recordings.internal.JavaTimeRuleCalendar]).
 */
object RecordingRuleFactory {
    /** "Record this time slot": the programme's local start time and length, every day / weekday / its weekday. */
    fun repeating(channel: RecordingChannel, title: String, startMs: Long, endMs: Long, cadence: RepeatCadence): RepeatingRule {
        val cal = com.nuvio.tv.core.recordings.internal.JavaTimeRuleCalendar()
        val day = cal.localEpochDay(startMs)
        val minute = cal.localMinuteOfDay(startMs)
        val weekday = RecordingRulePolicy.weekdayOf(day)
        val minutes = ((endMs - startMs) / 60_000L).toInt().coerceAtLeast(1)
        return RepeatingRule(
            id = com.nuvio.tv.core.recordings.internal.RecordingRuleIds.repeating(channel.key, cadence, weekday, minute),
            channel = channel, cadence = cadence, startMinute = minute, durationMinutes = minutes,
            label = title.trim(), weekday = weekday,
        )
    }

    /** The local weekday (0 = Monday) [startMs] falls on: the day a weekly rule made from it repeats. */
    fun weekdayOf(startMs: Long): Int =
        RecordingRulePolicy.weekdayOf(com.nuvio.tv.core.recordings.internal.JavaTimeRuleCalendar().localEpochDay(startMs))

    /** "Record anything called [keyword]", on [channels] only (empty = any channel). Null for a blank keyword. */
    fun keyword(keyword: String, channels: List<RecordingChannel>, onlyNew: Boolean): KeywordRule? {
        val k = keyword.trim()
        if (RecordingRulePolicy.searchTokens(k).isEmpty()) return null
        return KeywordRule(
            id = com.nuvio.tv.core.recordings.internal.RecordingRuleIds.keyword(k, channels.map { it.key }),
            keyword = k, channels = channels, onlyNew = onlyNew,
        )
    }
}
