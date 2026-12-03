package com.nuvio.tv.core.sound

import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.ControlPlacement
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.Direction
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.NoticeKind
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.PanelFocus
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.Status
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy.StepButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B268: every decision of the sound-timing feature, without Compose or I/O. Positive = sound plays later. */
class LiveSoundTimingPolicyTest {

    private val fresh = LiveSoundRecord()

    // --- steps and range ---

    @Test
    fun `range is plus or minus ten seconds, the ExoPlayer limit`() {
        assertEquals("max", 10_000, LiveSoundTimingPolicy.MAX_ABS_MS)
        assertEquals("clamp high", 10_000, LiveSoundTimingPolicy.clamp(25_000))
        assertEquals("clamp low", -10_000, LiveSoundTimingPolicy.clamp(-25_000))
    }

    @Test
    fun `coarse step is one second and fine step is fifty milliseconds`() {
        assertEquals("coarse", 6_000, LiveSoundTimingPolicy.step(5_000, StepButton.PLUS_COARSE.deltaMs))
        assertEquals("fine", 5_050, LiveSoundTimingPolicy.step(5_000, StepButton.PLUS_FINE.deltaMs))
        assertEquals("fine earlier", 4_950, LiveSoundTimingPolicy.step(5_000, StepButton.MINUS_FINE.deltaMs))
        assertEquals("coarse earlier", 4_000, LiveSoundTimingPolicy.step(5_000, StepButton.MINUS_COARSE.deltaMs))
    }

    @Test
    fun `six presses of plus one second reach six seconds`() {
        var v = 0
        repeat(6) { v = LiveSoundTimingPolicy.step(v, StepButton.PLUS_COARSE.deltaMs) }
        assertEquals(6_000, v)
    }

    @Test
    fun `a step past the limit is not offered`() {
        assertFalse("plus at max", LiveSoundTimingPolicy.enabled(StepButton.PLUS_COARSE, 10_000))
        assertFalse("fine plus at max", LiveSoundTimingPolicy.enabled(StepButton.PLUS_FINE, 10_000))
        assertTrue("minus at max", LiveSoundTimingPolicy.enabled(StepButton.MINUS_COARSE, 10_000))
        assertFalse("minus at min", LiveSoundTimingPolicy.enabled(StepButton.MINUS_FINE, -10_000))
        assertTrue("all in the middle", StepButton.entries.all { LiveSoundTimingPolicy.enabled(it, 0) })
    }

    @Test
    fun `a coarse step that would overshoot lands on the limit, and is still offered`() {
        assertEquals(10_000, LiveSoundTimingPolicy.step(9_500, 1_000))
        assertTrue(LiveSoundTimingPolicy.enabled(StepButton.PLUS_COARSE, 9_500))
    }

    @Test
    fun `engine offset is the hidden fake plus the channel delay, clamped`() {
        assertEquals("fake only", 6_000, LiveSoundTimingPolicy.engineOffsetMs(6_000, 0))
        assertEquals("brought back", 0, LiveSoundTimingPolicy.engineOffsetMs(6_000, -6_000))
        assertEquals("clamped", 10_000, LiveSoundTimingPolicy.engineOffsetMs(9_000, 9_000))
        assertEquals("no fake", -350, LiveSoundTimingPolicy.engineOffsetMs(0, -350))
    }

    @Test
    fun `the fake property is an integer in ms, anything else is off`() {
        assertEquals(6_000, LiveSoundTimingPolicy.parseFakeMs("6000"))
        assertEquals(-6_000, LiveSoundTimingPolicy.parseFakeMs(" -6000\n"))
        assertEquals(0, LiveSoundTimingPolicy.parseFakeMs(""))
        assertEquals(0, LiveSoundTimingPolicy.parseFakeMs(null))
        assertEquals(0, LiveSoundTimingPolicy.parseFakeMs("six"))
        assertEquals(10_000, LiveSoundTimingPolicy.parseFakeMs("99999"))
    }

    // --- the notice ---

    @Test
    fun `a repaired channel never decided gets the broken notice`() {
        assertEquals(NoticeKind.BROKEN, LiveSoundTimingPolicy.noticeKind(fresh, repaired = true, shownThisSession = false))
    }

    @Test
    fun `a channel that is not repaired gets no notice`() {
        assertEquals(NoticeKind.NONE, LiveSoundTimingPolicy.noticeKind(fresh, repaired = false, shownThisSession = false))
    }

    @Test
    fun `a decided channel never gets the notice again`() {
        val decided = fresh.copy(decided = true)
        assertEquals(NoticeKind.NONE, LiveSoundTimingPolicy.noticeKind(decided, repaired = true, shownThisSession = false))
    }

    @Test
    fun `two dismissals without deciding end the notice for the channel`() {
        var r = fresh
        r = LiveSoundTimingPolicy.afterNoticeDismissed(r)
        assertEquals("after one", NoticeKind.BROKEN, LiveSoundTimingPolicy.noticeKind(r, true, false))
        r = LiveSoundTimingPolicy.afterNoticeDismissed(r)
        assertEquals("after two", NoticeKind.NONE, LiveSoundTimingPolicy.noticeKind(r, true, false))
        r = LiveSoundTimingPolicy.afterNoticeDismissed(r)
        assertEquals("never past the cap", 2, r.noticeDismissals)
    }

    @Test
    fun `the notice shows at most once per channel per app session`() {
        assertEquals(NoticeKind.NONE, LiveSoundTimingPolicy.noticeKind(fresh, repaired = true, shownThisSession = true))
    }

    @Test
    fun `the fixed notice needs a delay set while repaired, no repair now, and not shown before`() {
        val set = fresh.copy(delayMs = 6_000, setWhileRepaired = true)
        assertEquals(NoticeKind.FIXED, LiveSoundTimingPolicy.noticeKind(set, repaired = false, shownThisSession = false))
        assertEquals("shown before", NoticeKind.NONE,
            LiveSoundTimingPolicy.noticeKind(set.copy(fixedNoticeShown = true), false, false))
        assertEquals("delay set on a never-repaired channel (soundbar lag)", NoticeKind.NONE,
            LiveSoundTimingPolicy.noticeKind(fresh.copy(delayMs = 200), false, false))
        assertEquals("delay back at 0", NoticeKind.NONE,
            LiveSoundTimingPolicy.noticeKind(fresh.copy(setWhileRepaired = true), false, false))
    }

    @Test
    fun `the notice waits eight seconds on the channel, ten for the fixed one`() {
        assertEquals(8_000L, LiveSoundTimingPolicy.settleRemainingMs(NoticeKind.BROKEN, 0, otherUiSeen = false))
        assertEquals(3_000L, LiveSoundTimingPolicy.settleRemainingMs(NoticeKind.BROKEN, 5_000, otherUiSeen = false))
        assertEquals(0L, LiveSoundTimingPolicy.settleRemainingMs(NoticeKind.BROKEN, 20_000, otherUiSeen = false))
        assertEquals(10_000L, LiveSoundTimingPolicy.settleRemainingMs(NoticeKind.FIXED, 0, otherUiSeen = false))
    }

    @Test
    fun `after the bar or a panel was up, two more seconds are needed`() {
        assertEquals(2_000L, LiveSoundTimingPolicy.settleRemainingMs(NoticeKind.BROKEN, 20_000, otherUiSeen = true))
        assertEquals("the longer wait still wins", 6_000L,
            LiveSoundTimingPolicy.settleRemainingMs(NoticeKind.BROKEN, 2_000, otherUiSeen = true))
    }

    // --- the record ---

    @Test
    fun `a change made while repaired is remembered as such`() {
        val r = LiveSoundTimingPolicy.afterChange(fresh, 6_000, repaired = true)
        assertEquals(6_000, r.delayMs)
        assertTrue(r.setWhileRepaired)
        val soundbar = LiveSoundTimingPolicy.afterChange(fresh, 200, repaired = false)
        assertFalse("a soundbar fix is not a repair fix", soundbar.setWhileRepaired)
    }

    @Test
    fun `done always decides, back decides only after a change`() {
        assertTrue("done at 0 means it sounds right", LiveSoundTimingPolicy.afterClose(fresh, changedThisOpen = false, done = true).decided)
        assertFalse("back with no change", LiveSoundTimingPolicy.afterClose(fresh, changedThisOpen = false, done = false).decided)
        assertTrue("back after a change", LiveSoundTimingPolicy.afterClose(fresh, changedThisOpen = true, done = false).decided)
    }

    @Test
    fun `the fixed notice is allowed again when the repair triggers again`() {
        val shown = fresh.copy(fixedNoticeShown = true)
        assertFalse(LiveSoundTimingPolicy.afterRepairReturned(shown).fixedNoticeShown)
        assertEquals(fresh, LiveSoundTimingPolicy.afterRepairReturned(fresh))
    }

    // --- the control ---

    @Test
    fun `the control is in the main row on a repaired channel or one carrying a correction`() {
        assertEquals(ControlPlacement.MAIN_ROW, LiveSoundTimingPolicy.placement(repaired = true, delayMs = 0))
        assertEquals(ControlPlacement.MAIN_ROW, LiveSoundTimingPolicy.placement(repaired = false, delayMs = -350))
        assertEquals(ControlPlacement.MORE_TRAY, LiveSoundTimingPolicy.placement(repaired = false, delayMs = 0))
    }

    // --- the panel ---

    @Test
    fun `focus starts on plus one second at zero, plus fine otherwise, reset from the fixed notice`() {
        assertEquals(PanelFocus.PLUS_COARSE, LiveSoundTimingPolicy.initialFocus(0, fromFixedNotice = false))
        assertEquals(PanelFocus.PLUS_FINE, LiveSoundTimingPolicy.initialFocus(6_000, fromFixedNotice = false))
        assertEquals(PanelFocus.RESET, LiveSoundTimingPolicy.initialFocus(6_000, fromFixedNotice = true))
    }

    @Test
    fun `focus falls to the next enabled button when the focused one goes disabled at a limit`() {
        // At +10 s both plus buttons are disabled: the focused one hands focus to the nearest enabled button.
        assertEquals(StepButton.MINUS_FINE, LiveSoundTimingPolicy.focusFallback(StepButton.PLUS_COARSE, 10_000))
        assertEquals(StepButton.MINUS_FINE, LiveSoundTimingPolicy.focusFallback(StepButton.PLUS_FINE, 10_000))
        assertEquals(StepButton.PLUS_FINE, LiveSoundTimingPolicy.focusFallback(StepButton.MINUS_COARSE, -10_000))
        assertEquals(StepButton.PLUS_FINE, LiveSoundTimingPolicy.focusFallback(StepButton.MINUS_FINE, -10_000))
    }

    @Test
    fun `reset is offered only when there is something to reset`() {
        assertFalse(LiveSoundTimingPolicy.showsReset(0))
        assertTrue(LiveSoundTimingPolicy.showsReset(-50))
    }

    @Test
    fun `a held coarse button repeats one second every 300 ms after 500 ms`() {
        assertEquals(500L, LiveSoundTimingPolicy.holdStartMs(StepButton.PLUS_COARSE))
        assertEquals(300L, LiveSoundTimingPolicy.holdIntervalMs(StepButton.PLUS_COARSE))
        assertEquals(1_000, LiveSoundTimingPolicy.holdStepMs(StepButton.PLUS_COARSE, 500))
        assertEquals(-1_000, LiveSoundTimingPolicy.holdStepMs(StepButton.MINUS_COARSE, 5_000))
    }

    @Test
    fun `a held fine button uses the audio delay ramp`() {
        assertEquals("starts after 1 s", 1_000L, LiveSoundTimingPolicy.holdStartMs(StepButton.PLUS_FINE))
        assertEquals(100L, LiveSoundTimingPolicy.holdIntervalMs(StepButton.PLUS_FINE))
        assertEquals("first second of repeats", 50, LiveSoundTimingPolicy.holdStepMs(StepButton.PLUS_FINE, 1_000))
        assertEquals("after 2 s", 100, LiveSoundTimingPolicy.holdStepMs(StepButton.PLUS_FINE, 2_000))
        assertEquals("earlier keeps its sign", -100, LiveSoundTimingPolicy.holdStepMs(StepButton.MINUS_FINE, 2_500))
    }

    @Test
    fun `status text follows the moment`() {
        assertEquals("opened at zero, never set", Status.NONE, LiveSoundTimingPolicy.status(0, false, false, false))
        assertEquals("opened with a saved value", Status.SAVED, LiveSoundTimingPolicy.status(6_000, false, false, false))
        assertEquals("between press and commit", Status.APPLYING, LiveSoundTimingPolicy.status(6_000, true, true, false))
        assertEquals("during a hand-off", Status.APPLYING, LiveSoundTimingPolicy.status(6_000, false, true, true))
        assertEquals("after a commit", Status.SAVED, LiveSoundTimingPolicy.status(6_000, false, true, false))
        assertEquals("returned to zero", Status.BACK_TO_NORMAL, LiveSoundTimingPolicy.status(0, false, true, false))
        assertEquals("at the limit", Status.AT_LIMIT, LiveSoundTimingPolicy.status(10_000, false, true, false))
        assertEquals("at the negative limit", Status.AT_LIMIT, LiveSoundTimingPolicy.status(-10_000, false, false, false))
    }

    // --- text ---

    @Test
    fun `the value is always signed with two decimals`() {
        assertEquals("0.00 s", LiveSoundTimingPolicy.valueText(0))
        assertEquals("+6.00 s", LiveSoundTimingPolicy.valueText(6_000))
        assertEquals("-0.35 s", LiveSoundTimingPolicy.valueText(-350))
        assertEquals("+0.05 s", LiveSoundTimingPolicy.valueText(50))
        assertEquals("-10.00 s", LiveSoundTimingPolicy.valueText(-10_000))
    }

    @Test
    fun `plain words name the direction and the size`() {
        assertEquals(Direction.AS_SENT, LiveSoundTimingPolicy.direction(0))
        assertEquals(Direction.LATER, LiveSoundTimingPolicy.direction(6_000))
        assertEquals(Direction.EARLIER, LiveSoundTimingPolicy.direction(-350))
        assertEquals("6.00 s", LiveSoundTimingPolicy.magnitudeText(-6_000))
        assertEquals("0.35 s", LiveSoundTimingPolicy.magnitudeText(-350))
    }
}
