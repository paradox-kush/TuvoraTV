package com.nuvio.tv.core.assistant.api

import com.nuvio.tv.core.iptv.LoadStatus

/**
 * The Thread machine of PATTERN §2.2 (chat model, D40–D46): one chat = an ordered list of turns plus a draft.
 * Pure values; the transitions live in `internal/AssistantThreadReducer`.
 */
data class AssistantThread(
    val id: String,
    val profileId: String,
    val turns: List<Turn> = emptyList(),
    val draft: String = "",
    val createdAtMs: Long,
    /** The last time anything happened in this chat. Decides "same chat or new chat" on reopen (10 minutes). */
    val lastActiveAtMs: Long,
    /** Restored or trimmed: the thread starts with "Earlier messages were removed to save space." */
    val earlierTurnsRemoved: Boolean = false,
    val nextTurnSeq: Int = 1,
) {
    val workingTurn: Turn? get() = turns.lastOrNull { it.reply.isRunning }
    val applyingTurn: Turn? get() = turns.firstOrNull { (it.reply as? Reply.Preview)?.status?.isWriting == true }
}

/** One message and its reply. [message] is null only for a reply the device added by itself (a fresh preview after A1). */
data class Turn(
    val id: String,
    val message: String?,
    val reply: Reply,
    /** Local chips (preview refine, error, empty chat). Kept under the newest reply only (D43). */
    val chips: List<String> = emptyList(),
)

/** The two deadlines every running reply carries: the 25 s stall (via BoundedLoad) and the 120 s whole-turn cap. */
data class TurnDeadline(val stall: LoadStatus.Loading, val capAtMs: Long)

sealed interface Reply {
    /** A reply still on its way: [Working], or an [Answer] whose blocks are still streaming. */
    val isRunning: Boolean get() = this is Working || (this is Answer && phase is AnswerPhase.Streaming)

    /**
     * Thinking or calling tools. [toolCalls] counts the tool calls this turn has run; [finishing] is true once the
     * per-turn cap was reached and the loop asked the model to answer with what it has.
     */
    data class Working(
        val deadline: TurnDeadline,
        val toolCalls: Int = 0,
        val finishing: Boolean = false,
    ) : Reply

    data class Question(
        val text: String,
        val choices: List<String>,
        /** The choice the user picked (shown with a tick), or null. */
        val picked: String? = null,
        /** Quiet once anything was sent after it: its buttons are gone. */
        val quiet: Boolean = false,
    ) : Reply

    /**
     * A generated answer (PATTERN §3.3). It is `Suggestions` when at least one Posters row survived. [criteria] is the
     * device-built tags line for suggestions (SuggestionCriteriaPolicy), empty otherwise.
     */
    data class Answer(
        val blocks: List<AnswerBlock>,
        val phase: AnswerPhase,
        val criteria: List<String> = emptyList(),
    ) : Reply {
        val isSuggestions: Boolean get() = blocks.any { it is AnswerBlock.Posters }
    }

    data class Preview(
        val card: PreviewCard,
        val status: PreviewStatus,
        val appliedAtMs: Long? = null,
        /** Undo is offered until this time (10 minutes, D44), cleared when another change lands on the same thing. */
        val undoUntilMs: Long? = null,
        /** ApplyFailed (A2/A3) or a failed Undo. */
        val failure: AssistantFailure? = null,
        val notice: PreviewNotice? = null,
    ) : Reply

    data object NothingToDo : Reply

    /** The title tools answered and nothing fits. A tool that FAILED is [Failed], never this. */
    data class NoMatches(val criteria: List<String>) : Reply

    data class Failed(val failure: AssistantFailure) : Reply

    data class Stopped(val reason: StopReason) : Reply
}

sealed interface AnswerPhase {
    data class Streaming(val deadline: TurnDeadline) : AnswerPhase
    data object Complete : AnswerPhase
    /** "That's as far as it got." + Retry; the blocks on screen stay. */
    data class Cut(val reason: CutReason) : AnswerPhase
}

enum class CutReason { STALLED, TOO_LONG }

enum class StopReason {
    /** "Stopped. Nothing was changed." (S1) */
    USER,
    /** "Stopped when you left. Nothing was changed." (S2) */
    LEFT_APP,
}

enum class PreviewKind { COLLECTION, HOME_LAYOUT, FAVOURITES, PLAYLISTS, LIVE_TV, DELETE }

/**
 * The preview as the server returned it. [apply] (the server's `card.apply`, holding the `preview_hash` inside its
 * arguments and the confirm token) lives in memory on this card only: it is never stored (§2.4) and never sent to
 * the model. Null: nothing to apply. [target] names "the same thing" for Undo (e.g. a collection id); null = the whole
 * surface of [kind].
 */
data class PreviewCard(
    val kind: PreviewKind,
    val caption: String,
    val summary: String,
    val apply: ApplyCall?,
    val destructive: Boolean,
    val createdAtMs: Long,
    val undoSupported: Boolean,
    val target: String? = null,
)

/**
 * What the Apply control sends, verbatim, as `{ tool, arguments, confirm }` (nuvio-web
 * `src/lib/server/mcp/assistant/endpoint.ts` `PreviewCard.apply`, S3). [confirm] is the server-minted HMAC token
 * (15-minute TTL, bound to the user, the apply tool and these arguments). It is device-only: it never reaches the
 * model's context, the stored chats, logs or telemetry — [toString] withholds it.
 */
class ApplyCall(
    val tool: String,
    /** The apply call's arguments as canonical JSON, sent back unchanged. */
    val argumentsJson: String,
    val confirm: String,
    val expiresAtMs: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is ApplyCall && other.tool == tool && other.argumentsJson == argumentsJson &&
            other.confirm == confirm && other.expiresAtMs == expiresAtMs

    override fun hashCode(): Int = ((tool.hashCode() * 31 + argumentsJson.hashCode()) * 31 + confirm.hashCode()) * 31 + expiresAtMs.hashCode()

    override fun toString(): String = "ApplyCall(tool=$tool, confirm=<withheld>, expiresAtMs=$expiresAtMs)"
}

/** The preview life of PATTERN §2.2. */
enum class PreviewStatus {
    LIVE, APPLYING, APPLIED, APPLY_FAILED, UNDOING, UNDONE, REPLACED, KEPT, EXPIRED;

    /** A write is in flight. */
    val isWriting: Boolean get() = this == APPLYING || this == UNDOING

    /** Could still be applied: the newest preview, or one whose apply failed and may be tried again. */
    val isApplicable: Boolean get() = this == LIVE || this == APPLY_FAILED
}

enum class PreviewNotice {
    /** A1: "Something changed while we were looking" — on top of the fresh card. */
    REFRESHED_AFTER_STALE,
}

/** What happened, fed to the reducer. Every event carries the time it happened. */
sealed interface ThreadEvent {
    val nowMs: Long

    data class DraftChanged(val text: String, override val nowMs: Long) : ThreadEvent
    /** A typed or spoken message, a chip, or a pick on a question card. */
    data class Send(val text: String, override val nowMs: Long) : ThreadEvent
    /** Any stream event or tool reply: restarts the stall deadline. */
    data class Progress(val turnId: String, override val nowMs: Long) : ThreadEvent
    /** The model asked for a tool call. */
    data class ToolCallRequested(val turnId: String, override val nowMs: Long) : ThreadEvent
    /** One block of a generated answer is complete, valid and resolved, and every block before it has settled. */
    data class BlockSettled(val turnId: String, val block: AnswerBlock, override val nowMs: Long) : ThreadEvent
    /** The generated answer's stream ended and was validated as a whole. */
    data class AnswerEnded(
        val turnId: String,
        val answer: ValidatedAnswer,
        val criteria: List<String> = emptyList(),
        override val nowMs: Long,
    ) : ThreadEvent
    data class Settled(val turnId: String, val result: TurnResult, override val nowMs: Long) : ThreadEvent
    data class TurnFailed(val turnId: String, val failure: AssistantFailure, override val nowMs: Long) : ThreadEvent
    /** The UI's own clock: ends a running reply at its deadline even if the work never returns (bounded-load rule 3). */
    data class Tick(override val nowMs: Long) : ThreadEvent
    data class Stop(override val nowMs: Long) : ThreadEvent
    data class AppBackgrounded(override val nowMs: Long) : ThreadEvent
    data class TryAgain(val turnId: String, override val nowMs: Long) : ThreadEvent
    data class Apply(val turnId: String, override val nowMs: Long) : ThreadEvent
    data class ApplySucceeded(val turnId: String, val undoAvailable: Boolean, override val nowMs: Long) : ThreadEvent
    data class ApplyFailed(val turnId: String, val failure: AssistantFailure, override val nowMs: Long) : ThreadEvent
    /** A1: the server said the preview is stale and sent a fresh one. */
    data class ApplyStale(val turnId: String, val fresh: PreviewCard, override val nowMs: Long) : ThreadEvent
    /** "Keep it" on a destructive card. */
    data class Keep(val turnId: String, override val nowMs: Long) : ThreadEvent
    data class Undo(val turnId: String, override val nowMs: Long) : ThreadEvent
    data class UndoSucceeded(val turnId: String, override val nowMs: Long) : ThreadEvent
    data class UndoFailed(val turnId: String, val failure: AssistantFailure, override val nowMs: Long) : ThreadEvent
}

/** A fixed (never generated) result of a turn. */
sealed interface TurnResult {
    data class Question(val text: String, val choices: List<String>) : TurnResult
    data class Preview(val card: PreviewCard, val chips: List<String> = emptyList()) : TurnResult
    data object NothingToDo : TurnResult
    data class NoMatches(val criteria: List<String>, val chips: List<String> = emptyList()) : TurnResult
}

/** What the controller must do after a transition. An empty list means: nothing is called. */
sealed interface ThreadEffect {
    data class StartTurn(val turnId: String, val message: String) : ThreadEffect
    data class CancelTurn(val turnId: String) : ThreadEffect
    /** Run the tool the model asked for (under the per-turn cap). */
    data class RunTool(val turnId: String) : ThreadEffect
    /** Cap reached: send back what the tools returned so far and ask for the answer with tools turned off. */
    data class FinishWithoutTools(val turnId: String) : ThreadEffect
    /**
     * Send the card's [apply] call (with its confirm token) — the ONLY path the token leaves the device by.
     * [rePreviewFirst]: older than 10 minutes, or the token has expired (§2.2): preview again for a fresh card first.
     */
    data class CallApply(val turnId: String, val apply: ApplyCall, val rePreviewFirst: Boolean) : ThreadEffect
    data class CallUndo(val turnId: String) : ThreadEffect
}

data class ThreadStep(val thread: AssistantThread, val effects: List<ThreadEffect> = emptyList())
