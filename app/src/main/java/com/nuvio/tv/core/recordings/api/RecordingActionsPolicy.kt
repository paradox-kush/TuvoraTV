package com.nuvio.tv.core.recordings.api

enum class RecordingAction { PLAY, CANCEL, RETRY, DELETE, SKIP }

/** Which buttons a row (and its details sheet) offers. Pure. */
object RecordingActionsPolicy {
    /** [fileAvailable]: the file for a DONE row is on disk and can be opened. */
    fun actionsFor(row: RecordingRow, fileAvailable: Boolean): List<RecordingAction> = when (row.status) {
        // A waiting airing a rule made is skipped: a plain cancel would come back with the next guide refresh.
        RecordingStatus.SCHEDULED -> if (row.ruleId != null) listOf(RecordingAction.SKIP) else listOf(RecordingAction.CANCEL)
        RecordingStatus.RECORDING -> listOf(RecordingAction.CANCEL)
        RecordingStatus.DONE -> if (fileAvailable) listOf(RecordingAction.PLAY, RecordingAction.DELETE) else listOf(RecordingAction.DELETE)
        RecordingStatus.FAILED, RecordingStatus.CANCELLED ->
            if (row.canRetry) listOf(RecordingAction.RETRY, RecordingAction.DELETE) else listOf(RecordingAction.DELETE)
    }
}
