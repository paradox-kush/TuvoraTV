package com.nuvio.tv.ui.screens.assistant

import com.nuvio.tv.core.assistant.api.AssistantFailure
import com.nuvio.tv.core.assistant.api.FailureAction
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.internal.chat.ConnectFailure
import com.nuvio.tv.core.assistant.internal.chat.UndoLinePolicy
import com.nuvio.tv.core.assistant.internal.pairing.CreateFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner's copy decisions of 2026-12-06 (DR-46, DR-48, DR-49, DR-50, DR-51) on Android TV. Hand-ported from
 * NuvioDesktop `AssistantCopyRulesTest` (kotlin.test → JUnit: the message moves first), plus the TV-only lines
 * (pairing, the lapsed Undo) and a sweep over every fixed string.
 */
class AssistantCopyRulesTest {

    private val failureTexts: List<String> = FailureCopy.entries.flatMap { copy ->
        listOf(AssistantCopy.failureTitle(copy), AssistantCopy.failureBody(copy, AssistantFailure(copy, emptyList(), reason = "test")))
    } + ConnectFailure.entries.flatMap { AssistantCopy.connectFailure(it).toList() } +
        CreateFailure.entries.map(AssistantCopy::createFailed) +
        listOf(AssistantCopy.CODE_EXPIRED, AssistantCopy.LOST_TOUCH, AssistantCopy.REFUSED) +
        FailureAction.entries.map(AssistantCopy::action)

    private val everything = AssistantCopy.allFixed() + UndoLinePolicy.NO_LONGER_AVAILABLE

    @Test
    fun `a failure offers Retry and never says try again`() {
        assertEquals("Retry", AssistantCopy.action(FailureAction.RETRY))
        everything.forEach { assertFalse("DR-46: \"$it\"", it.contains("try again", ignoreCase = true)) }
    }

    @Test
    fun `error titles carry no jokes`() {
        val playful = listOf("tiger", "no worries", "having a moment", "went quiet", "scrambled", "turned us away", "on us", "in the way", "oops")
        failureTexts.forEach { text -> playful.forEach { assertFalse("DR-49: \"$text\"", text.contains(it, ignoreCase = true)) } }
    }

    @Test
    fun `on screen the assistant is called Ask`() {
        assertEquals("Ask", AssistantCopy.PANEL_TITLE)
        assertEquals("Ask", AssistantCopy.ENTRY_LABEL)
        everything.forEach { assertFalse("DR-51: \"$it\"", it.contains("Tuvora Assistant")) }
    }

    @Test
    fun `a delete is a plain confirm with no typed word`() {
        assertEquals("Delete", AssistantCopy.DELETE)
        assertFalse("DR-48: no typed word", AssistantCopy.DESTRUCTIVE_FOOTNOTE.contains("type", ignoreCase = true))
        assertTrue(AssistantCopy.DESTRUCTIVE_FOOTNOTE.contains("Delete"))
    }

    @Test
    fun `a failed Undo does not send people to one screen, since it can follow a playlist delete`() {
        val body = AssistantCopy.failureBody(FailureCopy.U1_UNDO_CHANGED, null)
        assertFalse(body, body.contains("Collections"))
        assertTrue(body, body.contains("Nothing was changed"))
    }

    @Test
    fun `DR-50 a lapsed Undo is named in words`() {
        assertEquals("Undo is no longer available.", UndoLinePolicy.NO_LONGER_AVAILABLE)
    }

    @Test
    fun `the TV copy speaks of this TV, never this computer`() {
        everything.filterNot { it.contains("On your computer") || it.contains("on a computer") || it.contains("phone or computer") }
            .forEach { assertFalse("TV wording: \"$it\"", it.contains("this computer", ignoreCase = true)) }
    }
}
