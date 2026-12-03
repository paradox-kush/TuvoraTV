package com.nuvio.tv.core.sound

import com.nuvio.tv.ui.screens.player.AUDIO_DELAY_HOLD_FAST_STEP_MS
import com.nuvio.tv.ui.screens.player.AUDIO_DELAY_HOLD_FAST_THRESHOLD_MS
import com.nuvio.tv.ui.screens.player.AUDIO_DELAY_HOLD_REPEAT_INTERVAL_MS
import com.nuvio.tv.ui.screens.player.AUDIO_DELAY_HOLD_STEP_MS
import com.nuvio.tv.ui.screens.player.AUDIO_DELAY_HOLD_THRESHOLD_MS
import com.nuvio.tv.ui.screens.player.AudioDelayRangePolicy
import kotlin.math.abs

/**
 * B268 prototype: every decision of the "Line up sound" feature, without Compose, Android or I/O
 * (the house pattern: LivePlaybackFreezePolicy). Sign convention everywhere: positive = sound plays later.
 */
internal object LiveSoundTimingPolicy {
    const val COARSE_STEP_MS = 1000
    const val FINE_STEP_MS = 50

    /** ExoPlayer's limit for both engines: a value saved under mpv must stay valid when ExoPlayer plays it. */
    val MAX_ABS_MS: Int = AudioDelayRangePolicy.maxAbsDelayMs(usingMpv = false)

    /** The pipeline is told this long after the LAST press (one debounce for all four buttons). */
    const val DEBOUNCE_MS = 400L

    const val NOTICE_SETTLE_MS = 8_000L
    const val FIXED_NOTICE_SETTLE_MS = 10_000L
    const val AFTER_OTHER_UI_SETTLE_MS = 2_000L
    const val MAX_DISMISSALS = 2

    const val COARSE_HOLD_START_MS = 500L
    const val COARSE_HOLD_INTERVAL_MS = 300L

    fun clamp(ms: Int): Int = ms.coerceIn(-MAX_ABS_MS, MAX_ABS_MS)

    fun step(currentMs: Int, deltaMs: Int): Int = clamp(currentMs + deltaMs)

    /** A step that would not move the value (already at the limit that way) is not offered. */
    fun canStep(currentMs: Int, deltaMs: Int): Boolean = step(currentMs, deltaMs) != currentMs

    /** Engine delay from the hidden debug fake and the channel delay; the session adds the device setting and clamps again. */
    fun engineOffsetMs(fakeMs: Int, channelDelayMs: Int): Int = clamp(fakeMs + channelDelayMs)

    /** `debug.tuvora.fake_audio_timing`: an integer in ms; anything else is off. */
    fun parseFakeMs(raw: String?): Int = clamp(raw?.trim()?.toIntOrNull() ?: 0)

    // --- the notice ---

    enum class NoticeKind { NONE, BROKEN, FIXED }

    /**
     * Which notice (if any) this channel is due. BROKEN: the channel is repaired and the viewer has
     * neither decided nor said "not now" twice. FIXED: a delay was set while the channel was repaired,
     * the repair no longer triggers, and the viewer was not told yet. At most once per session.
     */
    fun noticeKind(record: LiveSoundRecord, repaired: Boolean, shownThisSession: Boolean): NoticeKind = when {
        shownThisSession -> NoticeKind.NONE
        repaired ->
            if (!record.decided && record.noticeDismissals < MAX_DISMISSALS) NoticeKind.BROKEN else NoticeKind.NONE
        record.setWhileRepaired && record.delayMs != 0 && !record.fixedNoticeShown -> NoticeKind.FIXED
        else -> NoticeKind.NONE
    }

    /**
     * How much longer to hold the notice back. [sinceChannelStartMs]: how long this channel has played;
     * [otherUiSeen]: the bar, banner or another panel was up since it started (then 2 s more are needed).
     */
    fun settleRemainingMs(kind: NoticeKind, sinceChannelStartMs: Long, otherUiSeen: Boolean): Long {
        val settle = when (kind) {
            NoticeKind.NONE -> return Long.MAX_VALUE
            NoticeKind.BROKEN -> NOTICE_SETTLE_MS
            NoticeKind.FIXED -> FIXED_NOTICE_SETTLE_MS
        }
        val base = (settle - sinceChannelStartMs).coerceAtLeast(0L)
        return if (otherUiSeen) maxOf(base, AFTER_OTHER_UI_SETTLE_MS) else base
    }

    fun afterNoticeDismissed(record: LiveSoundRecord): LiveSoundRecord =
        record.copy(noticeDismissals = (record.noticeDismissals + 1).coerceAtMost(MAX_DISMISSALS))

    // --- the record ---

    fun afterChange(record: LiveSoundRecord, newDelayMs: Int, repaired: Boolean): LiveSoundRecord =
        record.copy(
            delayMs = clamp(newDelayMs),
            setWhileRepaired = record.setWhileRepaired || (repaired && newDelayMs != 0),
        )

    /** Done always decides; Back decides only if the value changed at least once. */
    fun afterClose(record: LiveSoundRecord, changedThisOpen: Boolean, done: Boolean): LiveSoundRecord =
        if (done || changedThisOpen) record.copy(decided = true) else record

    /** The repair triggers again: the one-time "looks fixed" notice may show again later. */
    fun afterRepairReturned(record: LiveSoundRecord): LiveSoundRecord =
        if (record.fixedNoticeShown) record.copy(fixedNoticeShown = false) else record

    // --- the control ---

    enum class ControlPlacement { MAIN_ROW, MORE_TRAY }

    fun placement(repaired: Boolean, delayMs: Int): ControlPlacement =
        if (repaired || delayMs != 0) ControlPlacement.MAIN_ROW else ControlPlacement.MORE_TRAY

    // --- the panel ---

    enum class StepButton(val deltaMs: Int, val coarse: Boolean) {
        MINUS_COARSE(-COARSE_STEP_MS, true),
        MINUS_FINE(-FINE_STEP_MS, false),
        PLUS_FINE(FINE_STEP_MS, false),
        PLUS_COARSE(COARSE_STEP_MS, true),
    }

    enum class PanelFocus { PLUS_COARSE, PLUS_FINE, RESET }

    fun initialFocus(delayMs: Int, fromFixedNotice: Boolean): PanelFocus = when {
        fromFixedNotice && delayMs != 0 -> PanelFocus.RESET
        delayMs == 0 -> PanelFocus.PLUS_COARSE
        else -> PanelFocus.PLUS_FINE
    }

    fun enabled(button: StepButton, valueMs: Int): Boolean = canStep(valueMs, button.deltaMs)

    /** When the focused button goes disabled: its inner neighbour first, then the others; null = go to Done. */
    fun focusFallback(from: StepButton, valueMs: Int): StepButton? {
        val order = when (from) {
            StepButton.PLUS_COARSE -> listOf(StepButton.PLUS_FINE, StepButton.MINUS_FINE, StepButton.MINUS_COARSE)
            StepButton.PLUS_FINE -> listOf(StepButton.MINUS_FINE, StepButton.PLUS_COARSE, StepButton.MINUS_COARSE)
            StepButton.MINUS_FINE -> listOf(StepButton.PLUS_FINE, StepButton.MINUS_COARSE, StepButton.PLUS_COARSE)
            StepButton.MINUS_COARSE -> listOf(StepButton.MINUS_FINE, StepButton.PLUS_FINE, StepButton.PLUS_COARSE)
        }
        return order.firstOrNull { enabled(it, valueMs) }
    }

    fun showsReset(valueMs: Int): Boolean = valueMs != 0

    /** Held OK on a step button: when repeats start, how often, and how big each one is. */
    fun holdStartMs(button: StepButton): Long =
        if (button.coarse) COARSE_HOLD_START_MS else AUDIO_DELAY_HOLD_THRESHOLD_MS

    fun holdIntervalMs(button: StepButton): Long =
        if (button.coarse) COARSE_HOLD_INTERVAL_MS else AUDIO_DELAY_HOLD_REPEAT_INTERVAL_MS

    /** Signed step for one repeat, [heldMs] after the press started. */
    fun holdStepMs(button: StepButton, heldMs: Long): Int {
        val size = when {
            button.coarse -> COARSE_STEP_MS
            heldMs >= AUDIO_DELAY_HOLD_FAST_THRESHOLD_MS -> AUDIO_DELAY_HOLD_FAST_STEP_MS
            else -> AUDIO_DELAY_HOLD_STEP_MS
        }
        return if (button.deltaMs < 0) -size else size
    }

    enum class Status { NONE, SAVED, APPLYING, BACK_TO_NORMAL, AT_LIMIT }

    /**
     * The panel's header status. [pending]: a press whose debounce has not fired. [engineBusy]: the
     * channel is not playing right now (an engine hand-off or reconnect after a change).
     */
    fun status(valueMs: Int, pending: Boolean, changedThisOpen: Boolean, engineBusy: Boolean): Status = when {
        abs(valueMs) >= MAX_ABS_MS -> Status.AT_LIMIT
        pending || (changedThisOpen && engineBusy) -> Status.APPLYING
        changedThisOpen -> if (valueMs == 0) Status.BACK_TO_NORMAL else Status.SAVED
        valueMs != 0 -> Status.SAVED
        else -> Status.NONE
    }

    // --- text ---

    /** Always signed with two decimals: `0.00 s`, `+6.00 s`, `-0.35 s` (ASCII minus, forced LTR by the caller). */
    fun valueText(ms: Int): String {
        val sign = when {
            ms > 0 -> "+"
            ms < 0 -> "-"
            else -> ""
        }
        return sign + magnitudeText(ms)
    }

    /** `6.00 s`, without a sign. */
    fun magnitudeText(ms: Int): String {
        val v = abs(ms)
        return "${v / 1000}.${((v % 1000) / 10).toString().padStart(2, '0')} s"
    }

    enum class Direction { AS_SENT, LATER, EARLIER }

    fun direction(ms: Int): Direction = when {
        ms > 0 -> Direction.LATER
        ms < 0 -> Direction.EARLIER
        else -> Direction.AS_SENT
    }
}
