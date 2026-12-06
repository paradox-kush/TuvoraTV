package com.nuvio.tv.core.assistant.chat

import com.nuvio.tv.core.assistant.api.AssistantFailure
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.PreviewCard
import com.nuvio.tv.core.assistant.api.PreviewKind
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.internal.PreviewCardPolicy
import com.nuvio.tv.core.assistant.internal.chat.UndoLinePolicy
import com.nuvio.tv.core.assistant.internal.chat.UndoLinePolicy.Line
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UndoLinePolicyTest {
    private val card = PreviewCard(
        kind = PreviewKind.COLLECTION,
        caption = "Korean thrillers",
        summary = "",
        apply = null,
        destructive = false,
        createdAtMs = 0L,
        undoSupported = true,
    )

    private fun applied(undoUntilMs: Long?, failure: AssistantFailure? = null) =
        Reply.Preview(card, PreviewStatus.APPLIED, appliedAtMs = 0L, undoUntilMs = undoUntilMs, failure = failure)

    @Test
    fun `Undo shows until its time is up`() {
        assertEquals("the button, with its deadline", Line.ShowUndo(600_000L), UndoLinePolicy.line(applied(600_000L), undoOffered = true, nowMs = 599_999L))
    }

    @Test
    fun `DR-50 a lapsed Undo becomes words that say so instead of vanishing`() {
        val line = UndoLinePolicy.line(applied(600_000L), undoOffered = true, nowMs = 600_000L)
        val words = (line as Line.Words).text
        assertTrue("names that Undo is gone: $words", words.startsWith(UndoLinePolicy.NO_LONGER_AVAILABLE))
        assertTrue("then the manual route: $words", words.endsWith(PreviewCardPolicy.manualRoute(PreviewKind.COLLECTION)))
    }

    @Test
    fun `a refused Undo is no longer available even before its deadline`() {
        val refused = AssistantFailure(FailureCopy.U1_UNDO_CHANGED, emptyList(), reason = "undo_changed")
        val line = UndoLinePolicy.line(applied(600_000L, refused), undoOffered = true, nowMs = 1_000L)
        assertTrue("no button after U1", (line as Line.Words).text.startsWith(UndoLinePolicy.NO_LONGER_AVAILABLE))
    }

    @Test
    fun `a change that never had Undo says so plainly`() {
        assertEquals(
            Line.Words(PreviewCardPolicy.noUndo(PreviewKind.COLLECTION)),
            UndoLinePolicy.line(applied(null), undoOffered = false, nowMs = 0L),
        )
    }

    @Test
    fun `putting back and other states`() {
        assertEquals(Line.PuttingBack, UndoLinePolicy.line(Reply.Preview(card, PreviewStatus.UNDOING), undoOffered = true, nowMs = 0L))
        assertEquals(Line.Nothing, UndoLinePolicy.line(Reply.Preview(card, PreviewStatus.UNDONE), undoOffered = true, nowMs = 0L))
    }
}
