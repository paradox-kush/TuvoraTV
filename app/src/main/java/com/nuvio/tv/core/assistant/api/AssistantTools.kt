package com.nuvio.tv.core.assistant.api

import com.nuvio.tv.core.assistant.connection.api.AssistantFunctionTool
import kotlinx.serialization.json.JsonObject

/**
 * Port: Tuvora's assistant tools on nuvio-web (`/api/assistant/tools`, branch `claude/assistant-tools-e84e09`,
 * `src/lib/server/mcp/assistant/endpoint.ts`). Authed with the app's own Supabase session; the ChatGPT token never
 * goes there. Provided at the composition root.
 *
 * What may reach the model: [ToolManifest.tools] + [ToolManifest.rules] and [ToolCallResponse.modelOutput] — nothing
 * else. A [ToolCard] is UI-only, and its confirm token leaves the device only through [call] with `confirm`.
 */
interface AssistantToolsPort {
    /** GET: the model-facing tool list (read + preview tools only), the rules line and every tool's kind. */
    suspend fun manifest(): ToolsResult<ToolManifest>

    /**
     * POST one call. [confirm] is sent only by the Apply control (a preview card's token); everything the model
     * asks for goes without it, so the server refuses a model-initiated write (`confirm_required`).
     */
    suspend fun call(tool: String, argumentsJson: String, confirm: String? = null): ToolsResult<ToolCallResponse>
}

sealed interface ToolsResult<out T> {
    data class Ok<T>(val value: T) : ToolsResult<T>
    data class Err(val error: ToolsError) : ToolsResult<Nothing>
}

/** HTTP-level refusals of the endpoint (a 200 with `is_error` is a [ToolCallResponse], not this). */
sealed interface ToolsError {
    /** No Tuvora sign-in (or it expired and one refresh did not help). Never signs the user out of ChatGPT. */
    data object NotSignedInToTuvora : ToolsError
    data class RateLimited(val retryAfterSeconds: Int?) : ToolsError
    /** 503 `verifier_unavailable`, 5xx, or the endpoint switched off (`ASSISTANT_TOOLS_ENABLED` unset → 404). */
    data class Unavailable(val status: Int) : ToolsError
    /** 403 `confirm_invalid` / `confirm_required`: the token is too old or does not match — ask for a fresh preview. */
    data class ConfirmRefused(val code: String) : ToolsError
    /** 400/413/415 `unknown_tool` / `bad_request`: our request, not the user's. */
    data class BadRequest(val status: Int, val code: String?) : ToolsError
    /** No connection, DNS, TLS, or the 60 s call limit. Never carries a host or message. */
    data object Network : ToolsError
}

enum class ToolKind { READ, PREVIEW, APPLY }

data class ToolManifest(
    /** The `tuvora` namespace's functions, sent to the model as-is. */
    val tools: List<AssistantFunctionTool>,
    /** The server's rules text for the system prompt. */
    val rules: String,
    val kinds: Map<String, ToolKind>,
    val version: String,
)

data class ToolCallResponse(
    val tool: String,
    val kind: ToolKind,
    val isError: Boolean,
    /** Hand this, unchanged, back to the model as `function_call_output` (through `ModelContextPolicy`). */
    val modelOutput: String,
    /** The structured result (success only): becomes a `TurnToolFacts` handle for the answer's facts. */
    val output: JsonObject?,
    val errorCode: String?,
    val retryAfterSeconds: Int?,
    val card: ToolCard?,
)

/** The UI-only half of a tool response. Never given to the model. */
sealed interface ToolCard {
    data class Preview(
        val preview: JsonObject,
        /** Null: nothing to apply (`no_changes`). */
        val apply: ApplyCall?,
        val destructive: Boolean,
        /** An apply found its preview out of date and this is the fresh one (A1). */
        val stale: Boolean,
        /** S1, collection previews only: the collections as they would be saved. */
        val collections: List<CollectionPreview>,
    ) : ToolCard

    /**
     * An apply landed. [undo] (D44) is the server-issued inverse — e.g. deleting the collection this apply created —
     * with its own confirm token, sent only by the Done line's Undo button. Device-only, like any [ApplyCall]. Null:
     * this change has no Undo.
     */
    data class Done(val result: JsonObject, val undo: ApplyCall? = null) : ToolCard
}

data class CollectionPreview(
    val id: String,
    val title: String,
    val isNew: Boolean,
    val tabs: List<CollectionTabPreview>,
)

data class CollectionTabPreview(
    val id: String,
    val title: String,
    val coverImageUrl: String?,
    val coverEmoji: String?,
    /** The cover URL does not resolve until the apply lands: draw the title-only tile. */
    val coverRendersOnApply: Boolean,
)
