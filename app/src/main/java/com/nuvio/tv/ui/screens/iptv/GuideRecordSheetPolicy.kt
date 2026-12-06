package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.XtreamCatchUp.ProgrammeAction
import com.nuvio.tv.core.iptv.XtreamProgram
import com.nuvio.tv.core.recordings.api.CaptureMode
import com.nuvio.tv.core.recordings.api.RecordOffer
import com.nuvio.tv.core.recordings.api.RecordUnavailable
import com.nuvio.tv.core.recordings.api.SeriesOffer

/**
 * What the guide's programme sheet shows and says about recording. Pure: the sheet draws the answer.
 * The facts come from `ProgrammeRecordPolicy`; this maps them to rows, one-line reasons and the
 * confirmation sheet's rows.
 */
internal object GuideRecordSheetPolicy {

    enum class Primary { RECORD, CANCEL, STOP }

    /** A one-line reason shown instead of a row that cannot work. */
    enum class Note { ALREADY_SAVED, BAD_TIMES, NEEDS_CATCH_UP, PROGRAMME_OVER }

    data class Plan(
        val primary: Primary?,
        val scheduleId: String?,
        val mode: CaptureMode?,
        val recordSeries: Boolean,
        /** The rule behind "Stop series recording", when one exists for this title on this channel. */
        val stopSeriesRuleId: String?,
        val notes: List<Note>,
        /** DR-42: "Remind me" beside Record, for a programme that has not started. */
        val remind: Boolean = false,
    )

    fun plan(offer: RecordOffer, series: SeriesOffer, startMs: Long? = null, nowMs: Long = 0L): Plan {
        val notes = ArrayList<Note>(2)
        var primary: Primary? = null
        var scheduleId: String? = null
        var mode: CaptureMode? = null
        when (offer) {
            is RecordOffer.Record -> { primary = Primary.RECORD; mode = offer.mode }
            is RecordOffer.Scheduled -> {
                primary = if (offer.capturing) Primary.STOP else Primary.CANCEL
                scheduleId = offer.scheduleId
            }
            RecordOffer.AlreadySaved -> notes += Note.ALREADY_SAVED
            is RecordOffer.Unavailable -> notes += when (offer.reason) {
                RecordUnavailable.BAD_TIMES -> Note.BAD_TIMES
                RecordUnavailable.NEEDS_CATCH_UP -> Note.NEEDS_CATCH_UP
                RecordUnavailable.PROGRAMME_OVER -> Note.PROGRAMME_OVER
            }
        }
        return Plan(
            primary, scheduleId, mode,
            recordSeries = series is SeriesOffer.Record,
            stopSeriesRuleId = (series as? SeriesOffer.Active)?.ruleId,
            notes = notes,
            remind = startMs != null && com.nuvio.tv.core.reminders.ProgrammeReminderPolicy.canRemind(startMs, nowMs),
        )
    }

    /** The "More ways to record" choices (R2 recording rules), in the order the sheet lists them. */
    enum class MoreRule { SERIES_NEW_ONLY, DAILY, WEEKDAYS, WEEKLY, TITLE_THIS_CHANNEL, TITLE_ANY_CHANNEL }

    /**
     * What "More ways to record" offers: nothing where rules cannot run or the channel cannot be recorded (no series
     * offer either way); "New episodes only" only while the series is not on yet (an existing rule offers Stop).
     */
    fun moreRules(plan: Plan, rulesAvailable: Boolean): List<MoreRule> {
        if (!rulesAvailable) return emptyList()
        if (!plan.recordSeries && plan.stopSeriesRuleId == null) return emptyList()
        return buildList {
            if (plan.recordSeries) add(MoreRule.SERIES_NEW_ONLY)
            add(MoreRule.DAILY); add(MoreRule.WEEKDAYS); add(MoreRule.WEEKLY)
            add(MoreRule.TITLE_THIS_CHANNEL); add(MoreRule.TITLE_ANY_CHANNEL)
        }
    }

    /** "Start over" is only for the airing programme on a channel that kept its beginning. */
    fun showsStartOver(action: ProgrammeAction): Boolean = action == ProgrammeAction.START_OVER

    /** "Watch live" is for an airing programme. */
    fun showsWatchLive(action: ProgrammeAction): Boolean =
        action == ProgrammeAction.START_OVER || action == ProgrammeAction.PLAY_LIVE

    /** A programme that has not started: nothing to play, but it can be recorded. */
    fun isUpcoming(programme: XtreamProgram, nowMs: Long): Boolean =
        programme.startMs > nowMs && programme.endMs > programme.startMs
}
