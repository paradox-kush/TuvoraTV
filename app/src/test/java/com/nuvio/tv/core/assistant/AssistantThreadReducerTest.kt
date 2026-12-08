package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.AnswerPhase
import com.nuvio.tv.core.assistant.api.ApplyCall
import com.nuvio.tv.core.assistant.api.AssistantThread
import com.nuvio.tv.core.assistant.api.CutReason
import com.nuvio.tv.core.assistant.api.DropReason
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.PreviewCard
import com.nuvio.tv.core.assistant.api.PreviewKind
import com.nuvio.tv.core.assistant.api.PreviewNotice
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.api.StopReason
import com.nuvio.tv.core.assistant.api.ThreadEffect
import com.nuvio.tv.core.assistant.api.ThreadEvent
import com.nuvio.tv.core.assistant.api.ThreadStep
import com.nuvio.tv.core.assistant.api.TurnResult
import com.nuvio.tv.core.assistant.api.ValidatedAnswer
import com.nuvio.tv.core.assistant.internal.AssistantErrorPolicy
import com.nuvio.tv.core.assistant.internal.AssistantThreadReducer
import com.nuvio.tv.core.assistant.internal.AssistantTurnBudget
import org.junit.Test
import org.junit.Assert.assertEquals
import kotlin.test.assertIs
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue

class AssistantThreadReducerTest {
    private val t0 = 1_000_000L

    private fun empty() = AssistantThread(id = "c1", profileId = "p1", createdAtMs = t0, lastActiveAtMs = t0)

    private fun AssistantThread.on(event: ThreadEvent): ThreadStep = AssistantThreadReducer.reduce(this, event)

    private fun card(caption: String, at: Long = t0, destructive: Boolean = false, kind: PreviewKind = PreviewKind.COLLECTION, target: String? = null) =
        PreviewCard(kind, caption, "1 collection created", apply = applyCall(caption, at), destructive = destructive, createdAtMs = at, undoSupported = true, target = target)

    private fun applyCall(caption: String, at: Long) =
        ApplyCall("tuvora_apply_collection_changes", "{\"preview_hash\":\"h-$caption\"}", confirm = "tok-$caption", expiresAtMs = at + 15 * 60_000)

    /** Sends [text] and settles the turn with [result]; returns the thread. */
    private fun AssistantThread.turn(text: String, result: TurnResult, at: Long = t0): AssistantThread {
        val sent = on(ThreadEvent.Send(text, at)).thread
        return sent.on(ThreadEvent.Settled(sent.turns.last().id, result, at + 1)).thread
    }

    private fun AssistantThread.reply(i: Int) = turns[i].reply

    private fun applicableOrWriting(thread: AssistantThread) =
        thread.turns.count { (it.reply as? Reply.Preview)?.status?.let { s -> s.isApplicable || s.isWriting } == true }

    @Test
    fun `send starts one working turn and asks the loop to run it`() {
        val step = empty().on(ThreadEvent.Send("  make a Korean thrillers collection ", t0))
        val turn = step.thread.turns.single()
        assertEquals("message is trimmed", "make a Korean thrillers collection", turn.message)
        assertIs<Reply.Working>(turn.reply)
        assertEquals("one StartTurn", listOf<ThreadEffect>(ThreadEffect.StartTurn(turn.id, turn.message!!)), step.effects)
        assertEquals("the box is emptied", "", step.thread.draft)
    }

    @Test
    fun `at most one turn works - a second send while working is refused`() {
        val working = empty().on(ThreadEvent.Send("first", t0)).thread
        val step = working.on(ThreadEvent.Send("second", t0 + 10))
        assertSame("refused event returns the same thread", working, step.thread)
        assertTrue("nothing is called", step.effects.isEmpty())
    }

    @Test
    fun `a newer preview replaces the older live one and only the newest can be applied`() {
        val thread = empty()
            .turn("collection of thrillers", TurnResult.Preview(card("A")))
            .turn("what is on tonight", TurnResult.Question("Which country?", listOf("UK", "US")))
            .turn("UK", TurnResult.NothingToDo)
        // Answers and questions in between do not replace a preview (§2.2).
        assertEquals("still live after a question", PreviewStatus.LIVE, (thread.reply(0) as Reply.Preview).status)

        val after = thread.turn("rearrange home rows", TurnResult.Preview(card("B", kind = PreviewKind.HOME_LAYOUT)))
        assertEquals("by time not by topic (Q3)", PreviewStatus.REPLACED, (after.reply(0) as Reply.Preview).status)
        assertEquals("newest is live", PreviewStatus.LIVE, (after.reply(3) as Reply.Preview).status)
        assertEquals("one applicable preview", 1, applicableOrWriting(after))

        val step = after.on(ThreadEvent.Apply(after.turns[0].id, t0 + 100))
        assertSame("Apply on a Replaced card changes nothing", after, step.thread)
        assertTrue("and calls nothing", step.effects.isEmpty())
    }

    @Test
    fun `apply sends the card's apply call and marks the card applying - a stale preview is re-previewed first`() {
        val thread = empty().turn("make it", TurnResult.Preview(card("A")))
        val id = thread.turns[0].id
        val fresh = thread.on(ThreadEvent.Apply(id, t0 + 60_000))
        assertEquals("applying", PreviewStatus.APPLYING, (fresh.thread.reply(0) as Reply.Preview).status)
        assertEquals("apply with token", listOf<ThreadEffect>(ThreadEffect.CallApply(id, applyCall("A", t0), rePreviewFirst = false)), fresh.effects)

        val old = thread.on(ThreadEvent.Apply(id, t0 + AssistantThreadReducer.PREVIEW_FRESH_MS + 1))
        assertEquals("older than 10 min", listOf<ThreadEffect>(ThreadEffect.CallApply(id, applyCall("A", t0), rePreviewFirst = true)), old.effects)
    }

    @Test
    fun `a preview with nothing to apply has no Apply`() {
        val thread = empty().turn("make it", TurnResult.Preview(card("A").copy(apply = null)))
        val step = thread.on(ThreadEvent.Apply(thread.turns[0].id, t0 + 5))
        assertSame("refused", thread, step.thread)
        assertTrue("nothing called", step.effects.isEmpty())
    }

    @Test
    fun `apply is refused while a turn is working and send is refused while applying`() {
        val thread = empty().turn("make it", TurnResult.Preview(card("A")))
        val working = thread.on(ThreadEvent.Send("and another", t0 + 5)).thread
        val refused = working.on(ThreadEvent.Apply(thread.turns[0].id, t0 + 6))
        assertSame("no apply mid-turn", working, refused.thread)

        val applying = thread.on(ThreadEvent.Apply(thread.turns[0].id, t0 + 5)).thread
        val send = applying.on(ThreadEvent.Send("next", t0 + 6))
        assertSame("Send is off during Applying", applying, send.thread)
    }

    @Test
    fun `after apply the card is applied with undo for ten minutes`() {
        val thread = empty().turn("make it", TurnResult.Preview(card("A")))
        val id = thread.turns[0].id
        val applied = thread.on(ThreadEvent.Apply(id, t0 + 10)).thread
            .on(ThreadEvent.ApplySucceeded(id, undoAvailable = true, nowMs = t0 + 20)).thread
        val preview = applied.reply(0) as Reply.Preview
        assertEquals("applied", PreviewStatus.APPLIED, preview.status)
        assertEquals("undo window", t0 + 20 + AssistantThreadReducer.UNDO_WINDOW_MS, preview.undoUntilMs)

        val undo = applied.on(ThreadEvent.Undo(id, t0 + 30))
        assertEquals("undo calls the server", listOf<ThreadEffect>(ThreadEffect.CallUndo(id)), undo.effects)
        val undone = undo.thread.on(ThreadEvent.UndoSucceeded(id, t0 + 40)).thread
        assertEquals("undone", PreviewStatus.UNDONE, (undone.reply(0) as Reply.Preview).status)

        val late = applied.on(ThreadEvent.Undo(id, t0 + 20 + AssistantThreadReducer.UNDO_WINDOW_MS))
        assertSame("undo after the window is refused", applied, late.thread)
    }

    @Test
    fun `asking something else keeps undo but another change to the same thing ends it`() {
        val first = empty().turn("make it", TurnResult.Preview(card("A", target = "col-1")))
        val id = first.turns[0].id
        val applied = first.on(ThreadEvent.Apply(id, t0 + 10)).thread.on(ThreadEvent.ApplySucceeded(id, true, t0 + 20)).thread
        val chatted = applied.turn("what can you do", TurnResult.NothingToDo, at = t0 + 30)
        assertEquals("an Applied card is never replaced", PreviewStatus.APPLIED, (chatted.reply(0) as Reply.Preview).status)
        assertTrue("chat goes on, undo stays", (chatted.reply(0) as Reply.Preview).undoUntilMs != null)

        val second = chatted.turn("rename it", TurnResult.Preview(card("B", target = "col-1")), at = t0 + 40)
        val id2 = second.turns.last().id
        val both = second.on(ThreadEvent.Apply(id2, t0 + 50)).thread.on(ThreadEvent.ApplySucceeded(id2, true, t0 + 60)).thread
        assertNull("same thing changed again: first undo gone", (both.reply(0) as Reply.Preview).undoUntilMs)
        assertTrue("newest keeps its undo", (both.turns.last().reply as Reply.Preview).undoUntilMs != null)
    }

    @Test
    fun `a stale apply replaces the card and adds a fresh live one below without a message`() {
        val thread = empty().turn("make it", TurnResult.Preview(card("A")))
        val id = thread.turns[0].id
        val stale = thread.on(ThreadEvent.Apply(id, t0 + 10)).thread
            .on(ThreadEvent.ApplyStale(id, card("A2", at = t0 + 20), t0 + 20)).thread
        assertEquals("old card replaced", PreviewStatus.REPLACED, (stale.reply(0) as Reply.Preview).status)
        val fresh = stale.turns.last()
        assertNull("no second copy of a message", fresh.message)
        assertEquals("A1 notice on top", PreviewNotice.REFRESHED_AFTER_STALE, (fresh.reply as Reply.Preview).notice)
        assertEquals("one applicable preview", 1, applicableOrWriting(stale))
    }

    @Test
    fun `keep it only exists on a destructive card`() {
        val plain = empty().turn("make it", TurnResult.Preview(card("A")))
        assertSame("no Keep on a plain card", plain, plain.on(ThreadEvent.Keep(plain.turns[0].id, t0 + 5)).thread)
        val destructive = empty().turn("delete the playlist", TurnResult.Preview(card("D", destructive = true, kind = PreviewKind.DELETE)))
        val kept = destructive.on(ThreadEvent.Keep(destructive.turns[0].id, t0 + 5)).thread
        assertEquals("kept", PreviewStatus.KEPT, (kept.reply(0) as Reply.Preview).status)
        assertTrue("a Kept card cannot be applied", kept.on(ThreadEvent.Apply(kept.turns[0].id, t0 + 6)).effects.isEmpty())
    }

    @Test
    fun `stop then a late result leaves stopped and nothing is retried`() {
        val working = empty().on(ThreadEvent.Send("suggest a thriller", t0)).thread
        val id = working.turns[0].id
        val stop = working.on(ThreadEvent.Stop(t0 + 100))
        assertEquals("stopped", Reply.Stopped(StopReason.USER), stop.thread.reply(0))
        assertEquals("cancelled", listOf<ThreadEffect>(ThreadEffect.CancelTurn(id)), stop.effects)
        val late = stop.thread.on(ThreadEvent.Settled(id, TurnResult.Preview(card("late")), t0 + 200))
        assertSame("late result ignored", stop.thread, late.thread)
        val lateBlock = stop.thread.on(ThreadEvent.BlockSettled(id, AnswerBlock.Text("hi"), t0 + 200))
        assertSame("late block ignored", stop.thread, lateBlock.thread)
    }

    @Test
    fun `leaving the app stops a working turn`() {
        val working = empty().on(ThreadEvent.Send("suggest a thriller", t0)).thread
        val left = working.on(ThreadEvent.AppBackgrounded(t0 + 5)).thread
        assertEquals("stopped when you left", Reply.Stopped(StopReason.LEFT_APP), left.reply(0))
    }

    @Test
    fun `try again re-runs the same turn in place without adding a message`() {
        val working = empty().on(ThreadEvent.Send("suggest a thriller", t0)).thread
        val id = working.turns[0].id
        val failed = working.on(ThreadEvent.TurnFailed(id, AssistantErrorPolicy.offline(), t0 + 5)).thread
        val retry = failed.on(ThreadEvent.TryAgain(id, t0 + 10))
        assertEquals("no second message", 1, retry.thread.turns.size)
        assertIs<Reply.Working>(retry.thread.reply(0))
        assertEquals("same message re-run", listOf<ThreadEffect>(ThreadEffect.StartTurn(id, "suggest a thriller")), retry.effects)
    }

    @Test
    fun `try again is not offered when retrying cannot help`() {
        val working = empty().on(ThreadEvent.Send("hi", t0)).thread
        val id = working.turns[0].id
        val notEligible = (AssistantErrorPolicy.onModelError(403, "subscription_sharing_user_not_eligible")
            as com.nuvio.tv.core.assistant.internal.ErrorDecision.Show).failure
        val failed = working.on(ThreadEvent.TurnFailed(id, notEligible, t0 + 5)).thread
        assertSame("E1 has no Retry", failed, failed.on(ThreadEvent.TryAgain(id, t0 + 10)).thread)
    }

    @Test
    fun `a stall ends the turn as failed never as a spinner`() {
        val working = empty().on(ThreadEvent.Send("hi", t0)).thread
        val id = working.turns[0].id
        assertSame("still within 25 s", working, working.on(ThreadEvent.Tick(t0 + 24_999)).thread)
        val stalled = working.on(ThreadEvent.Tick(t0 + 25_000))
        assertEquals("E6", FailureCopy.E6_STALLED, (stalled.thread.reply(0) as Reply.Failed).failure.copy)
        assertEquals("work cancelled", listOf<ThreadEffect>(ThreadEffect.CancelTurn(id)), stalled.effects)
    }

    @Test
    fun `progress restarts the stall but never the 120 s cap`() {
        var thread = empty().on(ThreadEvent.Send("hi", t0)).thread
        val id = thread.turns[0].id
        var now = t0
        while (now + 20_000 < t0 + AssistantTurnBudget.WHOLE_TURN_CAP_MS) {
            now += 20_000
            thread = thread.on(ThreadEvent.Progress(id, now)).thread
            assertIs<Reply.Working>(thread.on(ThreadEvent.Tick(now + 1)).thread.reply(0), "alive at $now")
        }
        val capped = thread.on(ThreadEvent.Tick(t0 + AssistantTurnBudget.WHOLE_TURN_CAP_MS)).thread
        assertEquals("E7 at the cap", FailureCopy.E7_TOO_BIG, (capped.reply(0) as Reply.Failed).failure.copy)
    }

    @Test
    fun `a stall after some blocks keeps them and cuts the answer`() {
        val working = empty().on(ThreadEvent.Send("overview", t0)).thread
        val id = working.turns[0].id
        val streaming = working.on(ThreadEvent.BlockSettled(id, AnswerBlock.Text("Here you go."), t0 + 1_000)).thread
        val answer = streaming.reply(0) as Reply.Answer
        assertIs<AnswerPhase.Streaming>(answer.phase, "working ends at the first settled block")
        val cutThread = streaming.on(ThreadEvent.Tick(t0 + 1_000 + 25_000)).thread
        val cut = cutThread.reply(0) as Reply.Answer
        assertEquals("That's as far as it got", AnswerPhase.Cut(CutReason.STALLED), cut.phase)
        assertEquals("blocks stay", listOf<AnswerBlock>(AnswerBlock.Text("Here you go.")), cut.blocks)
        assertTrue("Retry offered", cutThread.on(ThreadEvent.TryAgain(id, t0 + 27_000)).effects.isNotEmpty())
    }

    @Test
    fun `an answer with nothing valid ends as G1 never as an empty answer`() {
        val working = empty().on(ThreadEvent.Send("overview", t0)).thread
        val id = working.turns[0].id
        val ended = working.on(ThreadEvent.AnswerEnded(id, ValidatedAnswer.Unusable(listOf(DropReason.UNKNOWN_COMPONENT)), nowMs = t0 + 5)).thread
        assertEquals("G1", FailureCopy.G1_SCRAMBLED, (ended.reply(0) as Reply.Failed).failure.copy)
    }

    @Test
    fun `the ninth tool call finishes with what it has and a tenth fails as too big`() {
        var thread = empty().on(ThreadEvent.Send("suggest Korean thrillers", t0)).thread
        val id = thread.turns[0].id
        repeat(AssistantTurnBudget.MAX_TOOL_CALLS) { i ->
            val step = thread.on(ThreadEvent.ToolCallRequested(id, t0 + i))
            assertEquals("call ${i + 1} runs", listOf<ThreadEffect>(ThreadEffect.RunTool(id)), step.effects)
            thread = step.thread
        }
        val finish = thread.on(ThreadEvent.ToolCallRequested(id, t0 + 100))
        assertEquals("cap: answer with what it has", listOf<ThreadEffect>(ThreadEffect.FinishWithoutTools(id)), finish.effects)
        assertTrue("finishing", (finish.thread.reply(0) as Reply.Working).finishing)
        val over = finish.thread.on(ThreadEvent.ToolCallRequested(id, t0 + 200))
        assertEquals("E7", FailureCopy.E7_TOO_BIG, (over.thread.reply(0) as Reply.Failed).failure.copy)
        assertEquals("cancelled", listOf<ThreadEffect>(ThreadEffect.CancelTurn(id)), over.effects)
    }

    @Test
    fun `a pick closes the question with a tick and chips stay under the newest reply only`() {
        val asked = empty().turn("what's on", TurnResult.Question("Which country?", listOf("UK", "US")))
        val withChips = asked.copy(turns = asked.turns.map { it.copy(chips = listOf("Only films")) })
        val next = withChips.on(ThreadEvent.Send("UK", t0 + 10)).thread
        val question = next.reply(0) as Reply.Question
        assertTrue("card goes quiet", question.quiet)
        assertEquals("pick shown with a tick", "UK", question.picked)
        assertTrue("earlier chips removed", next.turns[0].chips.isEmpty())

        val other = asked.on(ThreadEvent.Send("never mind", t0 + 10)).thread.reply(0) as Reply.Question
        assertTrue("a message that is not a pick just closes it", other.quiet && other.picked == null)
    }

    @Test
    fun `chips blocks of an earlier answer are removed when a new turn starts`() {
        val working = empty().on(ThreadEvent.Send("overview", t0)).thread
        val id = working.turns[0].id
        val answered = working.on(
            ThreadEvent.AnswerEnded(
                id,
                ValidatedAnswer.Laid(listOf(AnswerBlock.Text("Done."), AnswerBlock.Chips(listOf("More"))), emptyList()),
                nowMs = t0 + 5,
            ),
        ).thread
        val next = answered.on(ThreadEvent.Send("more", t0 + 10)).thread
        assertEquals("chips gone", listOf<AnswerBlock>(AnswerBlock.Text("Done.")), (next.reply(0) as Reply.Answer).blocks)
    }
}
