package com.nuvio.tv.core.assistant.internal

import com.nuvio.tv.core.assistant.api.AnswerPhase
import com.nuvio.tv.core.assistant.api.CutReason
import com.nuvio.tv.core.assistant.api.TurnDeadline
import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.LoadSurface

/**
 * The budgets of one assistant turn (PATTERN §1.1, §2.2): a 25 s STALL deadline restarted by every stream event or
 * tool reply, a 120 s whole-turn cap, and at most [MAX_TOOL_CALLS] tool calls. The stall is the house BoundedLoad
 * deadline ([LoadSurface.ASSISTANT_TURN]), not a second implementation of it.
 */
object AssistantTurnBudget {
    const val WHOLE_TURN_CAP_MS: Long = 120_000L

    /**
     * Tool calls per turn. The Phase 0 probe saw 12–16 calls on some suggestion turns (PROBE_RESULTS #5); 8 is
     * PATTERN §1.1's "8 tool steps".
     */
    const val MAX_TOOL_CALLS: Int = 8

    fun start(nowMs: Long): TurnDeadline =
        TurnDeadline(stall = BoundedLoad.begin(LoadSurface.ASSISTANT_TURN, nowMs), capAtMs = nowMs + WHOLE_TURN_CAP_MS)

    /** A stream event or tool reply: the stall deadline moves out; the cap never does. */
    fun progressed(deadline: TurnDeadline, nowMs: Long): TurnDeadline {
        val next = BoundedLoad.progressed(deadline.stall, LoadSurface.ASSISTANT_TURN, nowMs)
        return if (next is LoadStatus.Loading) deadline.copy(stall = next) else deadline
    }

    /** Null while within budget; otherwise why the turn must end now. The cap wins when both have passed. */
    fun expired(deadline: TurnDeadline, nowMs: Long): CutReason? = when {
        nowMs >= deadline.capAtMs -> CutReason.TOO_LONG
        BoundedLoad.effectiveAt(deadline.stall, nowMs) is LoadStatus.Failed -> CutReason.STALLED
        else -> null
    }

    fun expired(phase: AnswerPhase, nowMs: Long): CutReason? =
        (phase as? AnswerPhase.Streaming)?.let { expired(it.deadline, nowMs) }

    /** What to do when the model asks for one more tool call. */
    fun onToolCall(callsSoFar: Int, finishing: Boolean): ToolCallDecision = when {
        callsSoFar < MAX_TOOL_CALLS -> ToolCallDecision.Run
        // Cap reached: the turn ends with what it has — the model gets the results so far and no more tools.
        !finishing -> ToolCallDecision.FinishWithWhatItHas
        // Asked again after being told to finish: the job is too big for one turn (E7).
        else -> ToolCallDecision.TooBig
    }
}

enum class ToolCallDecision { Run, FinishWithWhatItHas, TooBig }
