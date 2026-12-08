package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.api.ApplyCall
import com.nuvio.tv.core.assistant.api.AssistantThread
import com.nuvio.tv.core.assistant.api.PreviewCard
import com.nuvio.tv.core.assistant.api.PreviewKind
import com.nuvio.tv.core.assistant.api.ThreadEvent
import com.nuvio.tv.core.assistant.api.TurnResult
import com.nuvio.tv.core.assistant.internal.AssistantThreadReducer
import com.nuvio.tv.core.assistant.internal.ModelContextPolicy
import com.nuvio.tv.core.assistant.internal.ModelRole
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** S3 (nuvio-web confirm.ts): the server's confirm token is device-only — never in model-bound input. */
class ModelContextPolicyTest {
    private val t0 = 1_000_000L
    private val token = "eyJ2IjoxfQ.c2lnbmF0dXJl-confirm"

    private fun thread(previews: Int): AssistantThread {
        var thread = AssistantThread(id = "c1", profileId = "p1", createdAtMs = t0, lastActiveAtMs = t0)
        repeat(previews) { i ->
            thread = AssistantThreadReducer.reduce(thread, ThreadEvent.Send("make collection $i", t0 + i * 10L)).thread
            val card = PreviewCard(
                PreviewKind.COLLECTION, "Korean thrillers $i", "1 collection created",
                apply = ApplyCall("tuvora_apply_collection_changes", "{\"preview_hash\":\"ph-$i\"}", confirm = "$token-$i", expiresAtMs = t0 + 900_000),
                destructive = false, createdAtMs = t0, undoSupported = true,
            )
            thread = AssistantThreadReducer.reduce(thread, ThreadEvent.Settled(thread.turns.last().id, TurnResult.Preview(card), t0 + i * 10L + 1)).thread
        }
        return thread
    }

    @Test
    fun `the confirm token never appears in model-bound input`() {
        val thread = thread(previews = 2)
        val history = ModelContextPolicy.history(thread)
        val everything = history.joinToString("\n") { it.text }
        assertFalse("no confirm token in history", everything.contains(token))
        assertFalse("no apply arguments in history", everything.contains("ph-"))
        assertTrue("the newest preview is described in full", everything.contains("Korean thrillers 1"))
        assertTrue("older card as one line", everything.contains("previewed: Korean thrillers 0 — replaced"))

        // Even if a tool output echoed a token by mistake, it is withheld before it reaches the model.
        val echoed = """{"ok":true,"note":"confirm $token-1"}"""
        val forModel = ModelContextPolicy.toolOutputForModel(echoed, thread)
        assertFalse("token withheld from function_call_output", forModel.contains(token))
        assertTrue("marked withheld", forModel.contains(ModelContextPolicy.WITHHELD))
    }

    @Test
    fun `the apply call never prints its token`() {
        val call = ApplyCall("tuvora_apply_collection_changes", "{}", confirm = token, expiresAtMs = t0)
        assertFalse("toString withholds the token (logs, crash reports)", call.toString().contains(token))
    }

    @Test
    fun `only the last 20 user messages go in full`() {
        var thread = AssistantThread(id = "c1", profileId = "p1", createdAtMs = t0, lastActiveAtMs = t0)
        repeat(25) { i ->
            thread = AssistantThreadReducer.reduce(thread, ThreadEvent.Send("message $i", t0 + i)).thread
            thread = AssistantThreadReducer.reduce(thread, ThreadEvent.Settled(thread.turns.last().id, TurnResult.NothingToDo, t0 + i)).thread
        }
        val users = ModelContextPolicy.history(thread).filter { it.role == ModelRole.USER }.map { it.text }
        assertEquals("20 user messages", 20, users.size)
        assertEquals("oldest five left out", "message 5", users.first())
    }
}
