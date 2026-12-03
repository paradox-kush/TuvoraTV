package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.XtreamCatchUp.ProgrammeAction
import com.nuvio.tv.core.recordings.api.CaptureMode
import com.nuvio.tv.core.recordings.api.RecordOffer
import com.nuvio.tv.core.recordings.api.RecordUnavailable
import com.nuvio.tv.core.recordings.api.SeriesOffer
import com.nuvio.tv.ui.screens.iptv.GuideRecordSheetPolicy.Note
import com.nuvio.tv.ui.screens.iptv.GuideRecordSheetPolicy.Primary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideRecordSheetPolicyTest {

    private val noSeries = SeriesOffer.Unavailable

    @Test
    fun `a recordable programme offers Record with its capture mode`() {
        val plan = GuideRecordSheetPolicy.plan(RecordOffer.Record(CaptureMode.CATCH_UP), noSeries)
        assertEquals("primary", Primary.RECORD, plan.primary)
        assertEquals("mode", CaptureMode.CATCH_UP, plan.mode)
        assertTrue("no reason line when it can be recorded", plan.notes.isEmpty())
    }

    @Test
    fun `a waiting schedule offers Cancel recording and carries the schedule id`() {
        val plan = GuideRecordSheetPolicy.plan(RecordOffer.Scheduled("s1", capturing = false), noSeries)
        assertEquals(Primary.CANCEL, plan.primary)
        assertEquals("s1", plan.scheduleId)
    }

    @Test
    fun `a running capture offers Stop recording not Cancel`() {
        assertEquals(Primary.STOP, GuideRecordSheetPolicy.plan(RecordOffer.Scheduled("s1", capturing = true), noSeries).primary)
    }

    @Test
    fun `an already saved airing hides Record and says so`() {
        val plan = GuideRecordSheetPolicy.plan(RecordOffer.AlreadySaved, noSeries)
        assertNull("no record row", plan.primary)
        assertEquals(listOf(Note.ALREADY_SAVED), plan.notes)
    }

    @Test
    fun `each unavailable reason becomes its own one line note and no Record row`() {
        val expected = mapOf(
            RecordUnavailable.BAD_TIMES to Note.BAD_TIMES,
            RecordUnavailable.NEEDS_CATCH_UP to Note.NEEDS_CATCH_UP,
            RecordUnavailable.PROGRAMME_OVER to Note.PROGRAMME_OVER,
        )
        RecordUnavailable.entries.forEach { reason ->
            val plan = GuideRecordSheetPolicy.plan(RecordOffer.Unavailable(reason), noSeries)
            assertNull("$reason has no record row", plan.primary)
            assertEquals("$reason", listOf(expected.getValue(reason)), plan.notes)
        }
    }

    @Test
    fun `Record series shows whenever a rule can be made even if this airing cannot be saved`() {
        val plan = GuideRecordSheetPolicy.plan(RecordOffer.Unavailable(RecordUnavailable.PROGRAMME_OVER), SeriesOffer.Record)
        assertTrue(plan.recordSeries)
        assertNull(plan.primary)
    }

    @Test
    fun `Record series hides when the channel cannot be saved or the rule exists and an existing rule offers Stop`() {
        assertFalse(GuideRecordSheetPolicy.plan(RecordOffer.Record(CaptureMode.CATCH_UP), SeriesOffer.Unavailable).recordSeries)
        val active = GuideRecordSheetPolicy.plan(RecordOffer.Record(CaptureMode.CATCH_UP), SeriesOffer.Active("series:x"))
        assertFalse(active.recordSeries)
        assertEquals("series:x", active.stopSeriesRuleId)
        assertTrue("no static note replaces the action", active.notes.isEmpty())
        assertNull(GuideRecordSheetPolicy.plan(RecordOffer.Record(CaptureMode.CATCH_UP), SeriesOffer.Record).stopSeriesRuleId)
    }

    @Test
    fun `Start over and Watch live follow the programme action`() {
        assertTrue(GuideRecordSheetPolicy.showsStartOver(ProgrammeAction.START_OVER))
        assertFalse(GuideRecordSheetPolicy.showsStartOver(ProgrammeAction.PLAY_LIVE))
        assertFalse(GuideRecordSheetPolicy.showsStartOver(ProgrammeAction.NONE))
        assertTrue(GuideRecordSheetPolicy.showsWatchLive(ProgrammeAction.START_OVER))
        assertTrue(GuideRecordSheetPolicy.showsWatchLive(ProgrammeAction.PLAY_LIVE))
        assertFalse("a programme not on air has no live", GuideRecordSheetPolicy.showsWatchLive(ProgrammeAction.NONE))
        assertFalse(GuideRecordSheetPolicy.showsWatchLive(ProgrammeAction.REPLAY))
    }

    @Test
    fun `More ways to record offers new episodes only while the series is not on`() {
        val plan = GuideRecordSheetPolicy.plan(RecordOffer.Record(CaptureMode.LIVE), SeriesOffer.Record)
        assertEquals(
            "every choice, new-only first",
            GuideRecordSheetPolicy.MoreRule.entries.toList(),
            GuideRecordSheetPolicy.moreRules(plan, rulesAvailable = true),
        )
        val active = GuideRecordSheetPolicy.plan(RecordOffer.Record(CaptureMode.LIVE), SeriesOffer.Active("r1"))
        assertFalse(
            "an existing series rule offers Stop, not a second rule",
            GuideRecordSheetPolicy.MoreRule.SERIES_NEW_ONLY in GuideRecordSheetPolicy.moreRules(active, rulesAvailable = true),
        )
    }

    @Test
    fun `More ways to record is hidden where rules cannot run or the channel cannot be recorded`() {
        val plan = GuideRecordSheetPolicy.plan(RecordOffer.Record(CaptureMode.LIVE), SeriesOffer.Record)
        assertTrue("no rules runner", GuideRecordSheetPolicy.moreRules(plan, rulesAvailable = false).isEmpty())
        val unrecordable = GuideRecordSheetPolicy.plan(RecordOffer.Unavailable(RecordUnavailable.NEEDS_CATCH_UP), noSeries)
        assertTrue("channel cannot be saved", GuideRecordSheetPolicy.moreRules(unrecordable, rulesAvailable = true).isEmpty())
    }
}
