package com.nuvio.tv.core.assistant.internal.chat

import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.internal.PreviewCardPolicy

/**
 * What the Done line under an applied change shows on a TV (D44, DR-50). Desktop lets the Undo button disappear when
 * its time is up and shows the manual route instead; on a TV nothing leaves by itself without saying so, so a lapsed
 * Undo turns into the words "Undo is no longer available" followed by where to change it by hand.
 *
 * Pure: the panel reads it with the current time and redraws once at [Line.ShowUndo.untilMs].
 */
object UndoLinePolicy {
    const val NO_LONGER_AVAILABLE = "Undo is no longer available."

    sealed interface Line {
        /** The Undo button, until [untilMs]. */
        data class ShowUndo(val untilMs: Long) : Line
        /** The change is being put back. */
        data object PuttingBack : Line
        /** Words only: [text]. */
        data class Words(val text: String) : Line
        data object Nothing : Line
    }

    fun line(reply: Reply.Preview, undoOffered: Boolean, nowMs: Long): Line {
        val kind = reply.card.kind
        return when (reply.status) {
            PreviewStatus.UNDOING -> Line.PuttingBack
            PreviewStatus.APPLIED -> {
                val until = reply.undoUntilMs
                val undoRefused = reply.failure?.copy == FailureCopy.U1_UNDO_CHANGED
                when {
                    until != null && nowMs < until && !undoRefused -> Line.ShowUndo(until)
                    // It had an Undo and the time ran out (or it was refused): say so, then the manual route.
                    undoOffered || until != null ->
                        Line.Words("$NO_LONGER_AVAILABLE ${PreviewCardPolicy.doneFollowUp(kind, undoWasOffered = true)}")
                    else -> Line.Words(PreviewCardPolicy.doneFollowUp(kind, undoWasOffered = false))
                }
            }
            else -> Line.Nothing
        }
    }
}
