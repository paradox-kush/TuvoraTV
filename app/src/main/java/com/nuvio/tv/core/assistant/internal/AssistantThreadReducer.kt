package com.nuvio.tv.core.assistant.internal

import com.nuvio.tv.core.assistant.api.AnswerBlock
import com.nuvio.tv.core.assistant.api.AnswerPhase
import com.nuvio.tv.core.assistant.api.AssistantThread
import com.nuvio.tv.core.assistant.api.CutReason
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.PreviewNotice
import com.nuvio.tv.core.assistant.api.PreviewStatus
import com.nuvio.tv.core.assistant.api.Reply
import com.nuvio.tv.core.assistant.api.RetryRule
import com.nuvio.tv.core.assistant.api.StopReason
import com.nuvio.tv.core.assistant.api.ThreadEffect
import com.nuvio.tv.core.assistant.api.ThreadEvent
import com.nuvio.tv.core.assistant.api.ThreadStep
import com.nuvio.tv.core.assistant.api.Turn
import com.nuvio.tv.core.assistant.api.TurnResult
import com.nuvio.tv.core.assistant.api.ValidatedAnswer

/**
 * The thread machine of PATTERN §2.2, as one pure function. What it proves (§2.5, tested on both runners):
 *  - at most one turn is running (Working or a streaming Answer);
 *  - at most one preview is applicable or writing; a newer preview turns every older applicable one `Replaced` (D42);
 *  - Apply on anything but the applicable preview changes nothing and calls nothing;
 *  - Stop, then a late result, leaves `Stopped`;
 *  - Retry re-runs the same turn in place and adds no message;
 *  - a stall or the cap ends a running reply (`Failed`, or `Cut` when blocks are already on screen) — never a spinner,
 *    never an empty answer.
 *
 * A refused event returns the SAME thread instance and no effects.
 */
object AssistantThreadReducer {
    /** A preview older than this is re-previewed on Apply (§2.2; the server re-checks the hash anyway). */
    const val PREVIEW_FRESH_MS: Long = 10 * 60_000L

    /** Undo stays on the Done line this long (D44). */
    const val UNDO_WINDOW_MS: Long = 10 * 60_000L

    fun reduce(thread: AssistantThread, event: ThreadEvent): ThreadStep = when (event) {
        is ThreadEvent.DraftChanged -> ThreadStep(thread.copy(draft = event.text))
        is ThreadEvent.Send -> send(thread, event)
        is ThreadEvent.Progress -> onRunning(thread, event.turnId, event.nowMs) { reply ->
            when (reply) {
                is Reply.Working -> step(reply.copy(deadline = AssistantTurnBudget.progressed(reply.deadline, event.nowMs)))
                is Reply.Answer -> {
                    val phase = reply.phase as AnswerPhase.Streaming
                    step(reply.copy(phase = AnswerPhase.Streaming(AssistantTurnBudget.progressed(phase.deadline, event.nowMs))))
                }
                else -> null
            }
        }
        is ThreadEvent.ToolCallRequested -> toolCall(thread, event)
        is ThreadEvent.BlockSettled -> onRunning(thread, event.turnId, event.nowMs) { reply ->
            when (reply) {
                // Working ends at the first settled block (§3.3 "How it fits").
                is Reply.Working -> step(
                    Reply.Answer(
                        blocks = listOf(event.block),
                        phase = AnswerPhase.Streaming(AssistantTurnBudget.progressed(reply.deadline, event.nowMs)),
                    ),
                )
                is Reply.Answer -> {
                    val phase = reply.phase as AnswerPhase.Streaming
                    step(
                        reply.copy(
                            blocks = reply.blocks + event.block,
                            phase = AnswerPhase.Streaming(AssistantTurnBudget.progressed(phase.deadline, event.nowMs)),
                        ),
                    )
                }
                else -> null
            }
        }
        is ThreadEvent.AnswerEnded -> onRunning(thread, event.turnId, event.nowMs) {
            when (val answer = event.answer) {
                is ValidatedAnswer.Laid -> step(Reply.Answer(answer.blocks, AnswerPhase.Complete, event.criteria))
                // Nothing passed and nothing readable: G1, never an empty answer.
                is ValidatedAnswer.Unusable -> step(Reply.Failed(AssistantErrorPolicy.scrambled()))
            }
        }
        is ThreadEvent.Settled -> settled(thread, event)
        is ThreadEvent.TurnFailed -> onRunning(thread, event.turnId, event.nowMs) { reply ->
            if (reply is Reply.Answer && reply.blocks.isNotEmpty() && event.failure.copy == FailureCopy.E6_STALLED) {
                step(reply.copy(phase = AnswerPhase.Cut(CutReason.STALLED)))
            } else {
                step(Reply.Failed(event.failure))
            }
        }
        is ThreadEvent.Tick -> tick(thread, event.nowMs)
        is ThreadEvent.Stop -> stop(thread, StopReason.USER, event.nowMs)
        is ThreadEvent.AppBackgrounded -> stop(thread, StopReason.LEFT_APP, event.nowMs)
        is ThreadEvent.TryAgain -> tryAgain(thread, event)
        is ThreadEvent.Apply -> apply(thread, event)
        is ThreadEvent.ApplySucceeded -> applySucceeded(thread, event)
        is ThreadEvent.ApplyFailed -> onPreview(thread, event.turnId, PreviewStatus.APPLYING) {
            it.copy(status = PreviewStatus.APPLY_FAILED, failure = event.failure)
        }
        is ThreadEvent.ApplyStale -> applyStale(thread, event)
        is ThreadEvent.Keep -> {
            val preview = previewOf(thread, event.turnId)
            if (preview == null || preview.status != PreviewStatus.LIVE || !preview.card.destructive) ThreadStep(thread)
            else onPreview(thread, event.turnId, PreviewStatus.LIVE) { it.copy(status = PreviewStatus.KEPT) }
        }
        is ThreadEvent.Undo -> undo(thread, event)
        is ThreadEvent.UndoSucceeded -> onPreview(thread, event.turnId, PreviewStatus.UNDOING) {
            it.copy(status = PreviewStatus.UNDONE, undoUntilMs = null, failure = null)
        }
        is ThreadEvent.UndoFailed -> onPreview(thread, event.turnId, PreviewStatus.UNDOING) {
            it.copy(status = PreviewStatus.APPLIED, failure = event.failure)
        }
    }

    // ------------------------------------------------------------------ turns

    private fun send(thread: AssistantThread, event: ThreadEvent.Send): ThreadStep {
        val text = event.text.trim()
        // One turn at a time per device; Send is off while a write is in flight (§2.2).
        if (text.isEmpty() || thread.workingTurn != null || thread.applyingTurn != null) return ThreadStep(thread)
        val earlier = thread.turns.map { turn ->
            val reply = when (val r = turn.reply) {
                // A pick shows with a tick; anything else sent just closes the card.
                is Reply.Question -> if (r.quiet) r else r.copy(quiet = true, picked = r.choices.firstOrNull { it == text })
                // Chips sit under the newest reply only (D43).
                is Reply.Answer -> r.copy(blocks = r.blocks.filterNot { it is AnswerBlock.Chips })
                else -> r
            }
            turn.copy(reply = reply, chips = emptyList())
        }
        val id = "t${thread.nextTurnSeq}"
        val turn = Turn(id = id, message = text, reply = Reply.Working(AssistantTurnBudget.start(event.nowMs)))
        return ThreadStep(
            thread.copy(turns = earlier + turn, draft = "", nextTurnSeq = thread.nextTurnSeq + 1, lastActiveAtMs = event.nowMs),
            listOf(ThreadEffect.StartTurn(id, text)),
        )
    }

    private fun toolCall(thread: AssistantThread, event: ThreadEvent.ToolCallRequested): ThreadStep {
        val turn = thread.turns.firstOrNull { it.id == event.turnId } ?: return ThreadStep(thread)
        val working = turn.reply as? Reply.Working ?: return ThreadStep(thread)
        val deadline = AssistantTurnBudget.progressed(working.deadline, event.nowMs)
        return when (AssistantTurnBudget.onToolCall(working.toolCalls, working.finishing)) {
            ToolCallDecision.Run -> ThreadStep(
                replace(thread, turn.id, working.copy(deadline = deadline, toolCalls = working.toolCalls + 1)),
                listOf(ThreadEffect.RunTool(turn.id)),
            )
            ToolCallDecision.FinishWithWhatItHas -> ThreadStep(
                replace(thread, turn.id, working.copy(deadline = deadline, finishing = true)),
                listOf(ThreadEffect.FinishWithoutTools(turn.id)),
            )
            ToolCallDecision.TooBig -> ThreadStep(
                replace(thread, turn.id, Reply.Failed(AssistantErrorPolicy.tooBig())),
                listOf(ThreadEffect.CancelTurn(turn.id)),
            )
        }.let { it.copy(thread = it.thread.copy(lastActiveAtMs = event.nowMs)) }
    }

    private fun settled(thread: AssistantThread, event: ThreadEvent.Settled): ThreadStep {
        val turn = thread.turns.firstOrNull { it.id == event.turnId } ?: return ThreadStep(thread)
        if (turn.reply !is Reply.Working) return ThreadStep(thread) // late, stopped or already settled
        val (reply, chips) = when (val r = event.result) {
            is TurnResult.Question -> Reply.Question(r.text, r.choices) to emptyList()
            is TurnResult.Preview -> Reply.Preview(r.card, PreviewStatus.LIVE) to r.chips
            TurnResult.NothingToDo -> Reply.NothingToDo to emptyList()
            is TurnResult.NoMatches -> Reply.NoMatches(r.criteria) to r.chips
        }
        val base = if (reply is Reply.Preview) supersede(thread) else thread
        val updated = base.copy(
            turns = base.turns.map { if (it.id == turn.id) it.copy(reply = reply, chips = chips) else it },
            lastActiveAtMs = event.nowMs,
        )
        return ThreadStep(updated)
    }

    private fun tick(thread: AssistantThread, nowMs: Long): ThreadStep {
        val turn = thread.workingTurn ?: return ThreadStep(thread)
        return when (val reply = turn.reply) {
            is Reply.Working -> when (AssistantTurnBudget.expired(reply.deadline, nowMs)) {
                null -> ThreadStep(thread)
                CutReason.STALLED -> ended(thread, turn.id, Reply.Failed(AssistantErrorPolicy.stalled()))
                CutReason.TOO_LONG -> ended(thread, turn.id, Reply.Failed(AssistantErrorPolicy.tooBig()))
            }
            // Blocks already on screen stay; one line is added ("That's as far as it got.").
            is Reply.Answer -> when (val why = AssistantTurnBudget.expired(reply.phase, nowMs)) {
                null -> ThreadStep(thread)
                else -> ended(thread, turn.id, reply.copy(phase = AnswerPhase.Cut(why)))
            }
            else -> ThreadStep(thread)
        }
    }

    private fun ended(thread: AssistantThread, turnId: String, reply: Reply) =
        ThreadStep(replace(thread, turnId, reply), listOf(ThreadEffect.CancelTurn(turnId)))

    private fun stop(thread: AssistantThread, reason: StopReason, nowMs: Long): ThreadStep {
        val turn = thread.workingTurn ?: return ThreadStep(thread)
        val step = ended(thread, turn.id, Reply.Stopped(reason))
        return step.copy(thread = step.thread.copy(lastActiveAtMs = nowMs))
    }

    private fun tryAgain(thread: AssistantThread, event: ThreadEvent.TryAgain): ThreadStep {
        val last = thread.turns.lastOrNull() ?: return ThreadStep(thread)
        val message = last.message
        val retryable = when (val r = last.reply) {
            is Reply.Failed -> r.failure.retry != RetryRule.Never
            is Reply.Answer -> r.phase is AnswerPhase.Cut
            else -> false
        }
        // Only the newest turn, only from an error card or a cut answer, never while anything runs or writes.
        if (last.id != event.turnId || message == null || !retryable || thread.workingTurn != null || thread.applyingTurn != null) {
            return ThreadStep(thread)
        }
        return ThreadStep(
            replace(thread, last.id, Reply.Working(AssistantTurnBudget.start(event.nowMs))).copy(lastActiveAtMs = event.nowMs),
            listOf(ThreadEffect.StartTurn(last.id, message)),
        )
    }

    // ------------------------------------------------------------------ previews

    /** D42: every older applicable preview becomes Replaced. An Applied card is never replaced. */
    private fun supersede(thread: AssistantThread): AssistantThread = thread.copy(
        turns = thread.turns.map { turn ->
            val preview = turn.reply as? Reply.Preview
            if (preview != null && preview.status.isApplicable) {
                turn.copy(reply = preview.copy(status = PreviewStatus.REPLACED))
            } else {
                turn
            }
        },
    )

    private fun apply(thread: AssistantThread, event: ThreadEvent.Apply): ThreadStep {
        val preview = previewOf(thread, event.turnId)
        // Only the Live card; not while a turn runs (its preview would supersede this one mid-save) or another write runs.
        if (preview == null || preview.status != PreviewStatus.LIVE || thread.workingTurn != null || thread.applyingTurn != null) {
            return ThreadStep(thread)
        }
        val call = preview.card.apply ?: return ThreadStep(thread)
        val stale = event.nowMs - preview.card.createdAtMs > PREVIEW_FRESH_MS || event.nowMs >= call.expiresAtMs
        return ThreadStep(
            replace(thread, event.turnId, preview.copy(status = PreviewStatus.APPLYING, failure = null)).copy(lastActiveAtMs = event.nowMs),
            listOf(ThreadEffect.CallApply(event.turnId, call, rePreviewFirst = stale)),
        )
    }

    private fun applySucceeded(thread: AssistantThread, event: ThreadEvent.ApplySucceeded): ThreadStep {
        val preview = previewOf(thread, event.turnId)
        if (preview == null || preview.status != PreviewStatus.APPLYING) return ThreadStep(thread)
        val sameThing = { other: Reply.Preview ->
            other.card.kind == preview.card.kind && other.card.target == preview.card.target
        }
        // Undo ends when another change is applied to the same thing (D44).
        val turns = thread.turns.map { turn ->
            val other = turn.reply as? Reply.Preview
            when {
                turn.id == event.turnId -> turn.copy(
                    reply = preview.copy(
                        status = PreviewStatus.APPLIED,
                        appliedAtMs = event.nowMs,
                        undoUntilMs = if (event.undoAvailable && preview.card.undoSupported) event.nowMs + UNDO_WINDOW_MS else null,
                        failure = null,
                    ),
                )
                other != null && other.status == PreviewStatus.APPLIED && sameThing(other) -> turn.copy(reply = other.copy(undoUntilMs = null))
                else -> turn
            }
        }
        return ThreadStep(thread.copy(turns = turns, lastActiveAtMs = event.nowMs))
    }

    private fun applyStale(thread: AssistantThread, event: ThreadEvent.ApplyStale): ThreadStep {
        val preview = previewOf(thread, event.turnId)
        if (preview == null || preview.status != PreviewStatus.APPLYING) return ThreadStep(thread)
        // A1: the old card becomes Replaced; the fresh one is added below with the notice on top.
        val replaced = supersede(replace(thread, event.turnId, preview.copy(status = PreviewStatus.REPLACED)))
        val fresh = Turn(
            id = "t${thread.nextTurnSeq}",
            message = null,
            reply = Reply.Preview(event.fresh, PreviewStatus.LIVE, notice = PreviewNotice.REFRESHED_AFTER_STALE),
        )
        return ThreadStep(
            replaced.copy(
                turns = replaced.turns.map { it.copy(chips = emptyList()) } + fresh,
                nextTurnSeq = thread.nextTurnSeq + 1,
                lastActiveAtMs = event.nowMs,
            ),
        )
    }

    private fun undo(thread: AssistantThread, event: ThreadEvent.Undo): ThreadStep {
        val preview = previewOf(thread, event.turnId)
        val until = preview?.undoUntilMs
        if (preview == null || preview.status != PreviewStatus.APPLIED || until == null || event.nowMs >= until ||
            thread.applyingTurn != null
        ) {
            return ThreadStep(thread)
        }
        return ThreadStep(
            replace(thread, event.turnId, preview.copy(status = PreviewStatus.UNDOING, failure = null)).copy(lastActiveAtMs = event.nowMs),
            listOf(ThreadEffect.CallUndo(event.turnId)),
        )
    }

    private fun previewOf(thread: AssistantThread, turnId: String): Reply.Preview? =
        thread.turns.firstOrNull { it.id == turnId }?.reply as? Reply.Preview

    private fun onPreview(
        thread: AssistantThread,
        turnId: String,
        expected: PreviewStatus,
        change: (Reply.Preview) -> Reply.Preview,
    ): ThreadStep {
        val preview = previewOf(thread, turnId)
        if (preview == null || preview.status != expected) return ThreadStep(thread)
        return ThreadStep(replace(thread, turnId, change(preview)))
    }

    // ------------------------------------------------------------------ helpers

    /** Applies [change] to the running reply of [turnId]; a late event for a turn that is no longer running is ignored. */
    private inline fun onRunning(thread: AssistantThread, turnId: String, nowMs: Long, change: (Reply) -> Reply?): ThreadStep {
        val turn = thread.turns.firstOrNull { it.id == turnId } ?: return ThreadStep(thread)
        if (!turn.reply.isRunning) return ThreadStep(thread)
        val next = change(turn.reply) ?: return ThreadStep(thread)
        return ThreadStep(replace(thread, turnId, next).copy(lastActiveAtMs = nowMs))
    }

    private fun step(reply: Reply): Reply = reply

    private fun replace(thread: AssistantThread, turnId: String, reply: Reply): AssistantThread =
        thread.copy(turns = thread.turns.map { if (it.id == turnId) it.copy(reply = reply) else it })
}
