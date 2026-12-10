package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.XtreamProgram
import com.nuvio.tv.core.iptv.stalker.StalkerReplayOutcome

/** The replay the guide's notice re-runs on Retry: the same channel and programme. */
data class GuideReplayRetry(val channel: GuideChannel, val programme: XtreamProgram)

/**
 * UX281 / DR-65: one sentence shape for every replay failure: what failed, then why, then Retry only when a retry
 * can change the answer. The screen resolves the words from the string table ([title] and [reason] are the only
 * variables); [english] is the same text for tests and logs.
 */
sealed interface GuideReplayMessage {
    val title: String
    val retryable: Boolean

    /** The request failed or timed out: "Couldn't open 'x'. The provider didn't answer in time." */
    data class Failed(override val title: String) : GuideReplayMessage { override val retryable get() = true }

    /** The provider refused for a stated reason (never a host, URL or status code). */
    data class Refused(override val title: String, val reason: String) : GuideReplayMessage { override val retryable get() = true }

    /** The provider kept no recording: nothing a second try would change. */
    data class NoRecording(override val title: String) : GuideReplayMessage { override val retryable get() = false }

    fun english(): String = when (this) {
        is Failed -> "Couldn’t open ‘$title’. The provider didn’t answer in time."
        is Refused -> "Couldn’t open ‘$title’. $reason"
        is NoRecording -> "The provider has no recording of ‘$title’"
    }

    companion object {
        /** A refusal with a blank reason reads as a plain failure. */
        fun refused(title: String, reason: String?): GuideReplayMessage =
            if (reason.isNullOrBlank()) Failed(title) else Refused(title, reason.trim())

        /** The portal's mapped failure, as the one message shape. */
        fun from(failure: StalkerReplayOutcome.Failure, title: String): GuideReplayMessage = when (failure.kind) {
            StalkerReplayOutcome.Kind.NOTHING_TO_PLAY -> NoRecording(title)
            StalkerReplayOutcome.Kind.NO_ANSWER, StalkerReplayOutcome.Kind.OPEN_FAILED -> Failed(title)
            else -> refused(title, failure.message)
        }
    }
}

/**
 * UX277 (TV): the attempt shows while a replay opens. The open is a [com.nuvio.tv.core.iptv.BoundedLoad] on
 * LIVE_RESOLVE, so the status carries its own deadline; "Opening replay…" appears after [SHOW_AFTER_MS] so a fast
 * open never flashes it, and never outlives the deadline (the Retry notice follows).
 */
internal object GuideReplayOpenPolicy {
    const val SHOW_AFTER_MS = 1_000L

    fun showsOpening(status: LoadStatus, nowMs: Long): Boolean =
        status is LoadStatus.Loading && nowMs - status.startedAtMs >= SHOW_AFTER_MS && nowMs < status.deadlineAtMs

    /** Milliseconds until [showsOpening] turns true for a Loading [status]; null when it is not Loading. */
    fun showDelayMs(status: LoadStatus, nowMs: Long): Long? =
        (status as? LoadStatus.Loading)?.let { (it.startedAtMs + SHOW_AFTER_MS - nowMs).coerceAtLeast(0L) }
}

/**
 * How the guide's replay notice is raised and cleared. Pure, so it tests without Compose.
 * A replay that failed to open (a portal refusal, a request failure) carries Retry; a programme the
 * provider simply has no recording of does not - there is nothing a second try would change.
 */
internal object GuideReplayNoticePolicy {
    /**
     * How long the Retry notice waits for the viewer: until they dismiss it (BACK or any arrow). It used to let go
     * after 20 s, so a later OK fell through to the channel row and started an unwanted live preview (UX278). A
     * dismissal puts focus back in the guide; the notice never hands its keys to the row on its own.
     */
    const val RETRY_NOTICE_MS = Long.MAX_VALUE

    fun refused(state: LiveGuideUiState, message: String, channel: GuideChannel, programme: XtreamProgram): LiveGuideUiState =
        state.copy(actionError = message, replayRetry = GuideReplayRetry(channel, programme), replayMessage = null)

    fun noRecording(state: LiveGuideUiState, message: String): LiveGuideUiState =
        state.copy(actionError = message, replayRetry = null, replayMessage = null)

    /** UX281: raise [message]: Retry only when [GuideReplayMessage.retryable]. */
    fun show(state: LiveGuideUiState, message: GuideReplayMessage, channel: GuideChannel, programme: XtreamProgram): LiveGuideUiState =
        state.copy(
            actionError = message.english(),
            replayRetry = if (message.retryable) GuideReplayRetry(channel, programme) else null,
            replayMessage = message,
        )

    fun dismiss(state: LiveGuideUiState): LiveGuideUiState = state.copy(actionError = null, replayRetry = null, replayMessage = null)

    /**
     * UX281: the red "no recording" line belongs to the cell it was raised on; it clears when the inspected
     * programme changes or focus leaves the lane (it used to clear on a channel change only). A Retry notice is not
     * touched: it stays until the viewer acts (DR-12).
     */
    fun clearNoRecording(state: LiveGuideUiState): LiveGuideUiState =
        if (state.replayRetry == null && state.replayMessage is GuideReplayMessage.NoRecording) dismiss(state) else state
}
