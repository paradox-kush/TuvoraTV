package com.nuvio.tv.playback.core

/**
 * Two deadlines for a live picture that stopped moving, independent of the engine and of the reconnect ladder.
 *
 * Lab 2026-11-25..12-07 and the tracker (B315, B300, B309, B272, UX353, UX402, P4-T3b, P9): a frozen or stalled
 * live picture sat on screen with no spinner, reconnect line or error for 4-29 s, and a dead provider took
 * 150-217 s to reach Failed. The runtime-window freeze detector (5 s windows, [LiveFreezePolicy]) and the reconnect loop
 * decide what to DO about a freeze; nothing decided what the viewer SEES while
 * they work, and a stream that plays a few seconds after every reconnect (B272) reset the ladder each time, so
 * nothing bounded the wait. This watch owns exactly those two promises:
 *
 *  1. **Shown.** No picture progress for [INDICATOR_AFTER_MS] while the viewer wants playback: [Verdict.Stalled],
 *     and the surface shows its buffering / reconnecting state (QA bar: visible within 3 s). It clears on the
 *     sample where the picture moves again, so it can never sit over a picture that plays (UX396 / UX326).
 *  2. **Ends.** A stall opens an incident; only [SUSTAINED_PLAYBACK_MS] of uninterrupted playback closes it.
 *     If the incident is [FAIL_AFTER_MS] old and nothing at all is moving, [Verdict.Failed]: the surface shows
 *     its error with Retry (QA bar: by 90 s). Terminal until [reset] (a zap or the viewer's Retry).
 *
 * "Picture progress" is the video output counter once it has proven it moves on this tune ([VIDEO_PROVEN_SAMPLES]
 * advancing samples); before that, or for a stream with no picture (radio, a still cover image), the playhead /
 * audio. A video-only freeze (audio plays on) is shown, but never failed: failing it would cut the part that works,
 * and the reconnect ladder already answers it.
 *
 * Only watched time counts: a break longer than [MAX_COUNTED_GAP_MS] between samples that want to play is a pause or the
 * app away (backgrounded, or its process frozen by the OS), so the clocks skip it. Counting it against an incident
 * still open from before failed the channel seconds after the viewer came back (support report 6CGW8YVP).
 *
 * Arms on the tune's first progress: the open itself is bounded by the startup budget, not here. A reconnect of
 * the same tune does NOT re-arm or reset it, which is the point — the incident runs across reconnects.
 *
 * Pure and clock-free (the caller passes `nowMs`), so it tests without a player (house pattern). Same rules, same numbers as the KMP twin
 * (NuvioMobile / NuvioDesktop `core/analytics/LiveStallWatch.kt`, which phone, iPhone, desktop and Apple TV use).
 */
class LiveStallWatch(
    private val indicatorAfterMs: Long = INDICATOR_AFTER_MS,
    private val failAfterMs: Long = FAIL_AFTER_MS,
    private val sustainedPlaybackMs: Long = SUSTAINED_PLAYBACK_MS,
) {

    sealed interface Verdict {
        /** Playing, paused by the viewer, not yet started, or a hiccup shorter than the indicator deadline. */
        data object Healthy : Verdict

        /**
         * The picture has not moved for [stalledForMs]; show the buffering / reconnecting state. [pictureOnly] is a
         * video-only freeze: the audio or the playhead still moves. [incidentAgeMs] runs from the first stall that
         * no sustained playback has closed.
         */
        data class Stalled(val stalledForMs: Long, val incidentAgeMs: Long, val pictureOnly: Boolean) : Verdict

        /** The incident outlived [FAIL_AFTER_MS] and nothing is moving: Failed with Retry. Sticky until [reset]. */
        data object Failed : Verdict
    }

    private var armed = false
    private var failed = false
    private var videoAdvances = 0
    private var lastPictureProgressAtMs = 0L
    private var lastAnyProgressAtMs = 0L
    private var incidentStartedAtMs: Long? = null
    private var healthySinceMs: Long? = null
    private var lastWantedAtMs = 0L

    /** Whether the watch has seen this tune play. */
    val isArmed: Boolean get() = armed

    /** Whether [Verdict.Failed] was reached; only [reset] clears it. */
    val hasFailed: Boolean get() = failed

    /** A zap or the viewer's Retry: a new tune, a new incident budget. Never called for an automatic reconnect. */
    fun reset() {
        armed = false
        failed = false
        videoAdvances = 0
        lastPictureProgressAtMs = 0L
        lastAnyProgressAtMs = 0L
        incidentStartedAtMs = null
        healthySinceMs = null
        lastWantedAtMs = 0L
    }

    /** Moves every clock past the part of a break in which nobody was watching. */
    private fun skipTimeAway(nowMs: Long) {
        val awayMs = nowMs - lastWantedAtMs - MAX_COUNTED_GAP_MS
        lastWantedAtMs = nowMs
        if (awayMs <= 0L) return
        lastPictureProgressAtMs = minOf(nowMs, lastPictureProgressAtMs + awayMs)
        lastAnyProgressAtMs = minOf(nowMs, lastAnyProgressAtMs + awayMs)
        incidentStartedAtMs = incidentStartedAtMs?.let { minOf(nowMs, it + awayMs) }
        healthySinceMs = healthySinceMs?.let { minOf(nowMs, it + awayMs) }
    }

    /**
     * One sample. [videoAdvanced]: the video output counter moved since the previous sample (null when the stream
     * has no picture or the engine cannot say). [playheadAdvanced]: the playhead or the audio output moved FORWARD
     * (a backward jump is a reconnect rebasing its clock, never progress). [wantsToPlay]: false while the viewer
     * has paused, which is never a stall.
     */
    fun onSample(nowMs: Long, wantsToPlay: Boolean, videoAdvanced: Boolean?, playheadAdvanced: Boolean): Verdict {
        if (failed) return Verdict.Failed
        val anyProgress = videoAdvanced == true || playheadAdvanced
        if (!armed) {
            if (!anyProgress) return Verdict.Healthy
            armed = true
            lastPictureProgressAtMs = nowMs
            lastAnyProgressAtMs = nowMs
            healthySinceMs = nowMs
            lastWantedAtMs = nowMs
            if (videoAdvanced == true) videoAdvances = 1
            return Verdict.Healthy
        }
        if (videoAdvanced == true) videoAdvances += 1
        val judgeVideo = videoAdvanced != null && videoAdvances >= VIDEO_PROVEN_SAMPLES
        val pictureProgress = if (judgeVideo) videoAdvanced == true else anyProgress

        if (!wantsToPlay) {
            // A pause is the viewer's choice: the clocks restart when playback resumes.
            lastPictureProgressAtMs = nowMs
            lastAnyProgressAtMs = nowMs
            return Verdict.Healthy
        }
        skipTimeAway(nowMs)
        if (anyProgress) lastAnyProgressAtMs = nowMs
        if (pictureProgress) {
            lastPictureProgressAtMs = nowMs
            val since = healthySinceMs ?: nowMs.also { healthySinceMs = it }
            if (incidentStartedAtMs != null && nowMs - since >= sustainedPlaybackMs) incidentStartedAtMs = null
            return Verdict.Healthy
        }

        val stalledForMs = nowMs - lastPictureProgressAtMs
        if (stalledForMs < indicatorAfterMs) return Verdict.Healthy
        healthySinceMs = null
        val incidentStart = incidentStartedAtMs ?: lastPictureProgressAtMs.also { incidentStartedAtMs = it }
        val incidentAgeMs = nowMs - incidentStart
        val nothingMoves = nowMs - lastAnyProgressAtMs >= indicatorAfterMs
        if (incidentAgeMs >= failAfterMs && nothingMoves) {
            failed = true
            return Verdict.Failed
        }
        return Verdict.Stalled(stalledForMs = stalledForMs, incidentAgeMs = incidentAgeMs, pictureOnly = !nothingMoves)
    }

    /**
     * The surface's backstop while no engine sample can arrive (a re-mint waiting out its backoff, an engine being
     * rebuilt): the same as a sample where nothing moved. Without it the incident clock stops exactly when the
     * pipeline is torn down, and Failed is never reached (bounded-load rule 3).
     */
    fun onTick(nowMs: Long): Verdict =
        if (!armed || failed) (if (failed) Verdict.Failed else Verdict.Healthy)
        else onSample(nowMs, wantsToPlay = true, videoAdvanced = null, playheadAdvanced = false)

    companion object {
        /** No picture progress for this long shows the stall (QA bar: within 3 s; an ordinary GOP hiccup stays under it). */
        const val INDICATOR_AFTER_MS = 2_000L

        /** An unresolved incident ends in Failed + Retry this long after it began (QA bar: by 90 s). */
        const val FAIL_AFTER_MS = 60_000L

        /** Uninterrupted playback that closes an incident. A stream that dies a few seconds after every reconnect (B272) never reaches it. */
        const val SUSTAINED_PLAYBACK_MS = 20_000L

        /** A longer break is a pause or the app away, not the viewer waiting (same rule as `StartDeadlineClock`). */
        const val MAX_COUNTED_GAP_MS = 5_000L

        /** Advancing video samples before the counter is trusted to judge the picture (a still cover image moves once). */
        const val VIDEO_PROVEN_SAMPLES = 3
    }
}

/**
 * [LiveStallWatch] fed straight from an engine's raw counters, so a surface keeps no progress state of its own. The
 * video counter (ignored without a picture) and the playhead count only when they move FORWARD: a reconnect's new
 * engine starts both again from zero, which rebases them and is never progress.
 */
class LiveStallCounters(private val watch: LiveStallWatch = LiveStallWatch()) {
    private var lastTicks = -1L
    private var lastPositionMs = -1L

    val isArmed: Boolean get() = watch.isArmed
    val hasFailed: Boolean get() = watch.hasFailed

    fun sample(nowMs: Long, wantsToPlay: Boolean, hasVideoTrack: Boolean, videoTicks: Long, positionMs: Long): LiveStallWatch.Verdict {
        val videoAdvanced = if (!hasVideoTrack || videoTicks < 0L) null else lastTicks in 0 until videoTicks
        val playheadAdvanced = lastPositionMs in 0 until positionMs
        lastTicks = videoTicks
        lastPositionMs = positionMs
        return watch.onSample(nowMs, wantsToPlay, videoAdvanced, playheadAdvanced)
    }

    fun tick(nowMs: Long): LiveStallWatch.Verdict = watch.onTick(nowMs)

    fun reset() {
        watch.reset()
        lastTicks = -1L
        lastPositionMs = -1L
    }
}
