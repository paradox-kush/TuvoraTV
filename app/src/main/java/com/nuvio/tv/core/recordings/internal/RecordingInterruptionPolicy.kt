package com.nuvio.tv.core.recordings.internal

import com.nuvio.tv.core.recordings.api.Recording
import com.nuvio.tv.core.recordings.api.RecordingProblem
import com.nuvio.tv.core.recordings.api.RecordingStatus

/** Why Android would not let a recording run, or stopped one. */
internal enum class RecordingStopCause {
    /** startForeground was refused (no exemption, or the foreground-service permission is missing). */
    FOREGROUND_REFUSED,

    /** The start itself was refused before the service existed (background-start limit on the alarm path). */
    START_REFUSED,

    /** Service.onTimeout: Android 15's daily dataSync budget (6 h per 24 h) ran out. */
    TIME_LIMIT,
}

/**
 * What happens to a recording Android would not run, or stopped. Pure: the service, the alarm receiver and the
 * repository ask it, so the reason, what is kept and what the user is told are decided (and tested) in one place.
 */
internal object RecordingInterruptionPolicy {

    fun problemFor(cause: RecordingStopCause): RecordingProblem = when (cause) {
        RecordingStopCause.FOREGROUND_REFUSED, RecordingStopCause.START_REFUSED -> RecordingProblem.BACKGROUND_NOT_ALLOWED
        RecordingStopCause.TIME_LIMIT -> RecordingProblem.TIME_LIMIT
    }

    /**
     * Whether the part written before the stop is kept as the recording. A transport stream cut anywhere still plays;
     * an MP4 written front to back has no index until it is whole, and a few KiB is not a recording
     * ([RecordingSanityGuard] would fail it on the next start anyway).
     */
    fun keepsPartial(targetPath: String, partialBytes: Long): Boolean =
        partialBytes >= RecordingSanityGuard.MIN_PLAUSIBLE_BYTES && !targetPath.lowercase().endsWith(".mp4")

    /** A notification: the programme in the title, what happened and what to do next in the text. */
    data class Notice(val title: String, val text: String)

    /**
     * What the user is told about [row] (the row the repository recorded), or null when its outcome is not one
     * Android caused. Never a joke, never an exception message; names the programme (DR-46, DR-49).
     */
    fun notice(row: Recording): Notice? = notice(row.problem, row.title, savedSomething = row.status == RecordingStatus.DONE)

    fun notice(problem: RecordingProblem?, programme: String?, savedSomething: Boolean): Notice? {
        val name = programme?.trim()?.takeIf { it.isNotEmpty() }
        return when (problem) {
            RecordingProblem.BACKGROUND_NOT_ALLOWED -> Notice(
                title = if (name != null) "Couldn't record $name" else "Recording couldn't start",
                text = "Android didn't let Tuvora record in the background. Retry it from Recordings in Tuvora.",
            )
            RecordingProblem.TIME_LIMIT -> Notice(
                title = if (name != null) "Recording of $name stopped" else "Recording stopped",
                text = if (savedSomething) {
                    "Android's daily background limit was reached. The part recorded so far is saved."
                } else {
                    "Android's daily background limit was reached before anything was saved. Retry it from Recordings in Tuvora."
                },
            )
            else -> null
        }
    }
}
