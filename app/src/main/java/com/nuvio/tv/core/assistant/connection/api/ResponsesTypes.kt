package com.nuvio.tv.core.assistant.connection.api

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One function tool; sent inside the `tuvora` namespace (verified shape, probe item 2). */
data class AssistantFunctionTool(
    val name: String,
    val description: String,
    /** JSON Schema of the arguments. */
    val parameters: JsonObject,
    val strict: Boolean = true,
)

/**
 * One `POST /v1/responses` turn. Always `store:false` + `stream:true`; no `previous_response_id` — the caller
 * replays the history in [input] (see [ResponsesInput]).
 */
data class ResponsesRequest(
    val model: String,
    val instructions: String,
    val input: List<JsonObject>,
    val functions: List<AssistantFunctionTool> = emptyList(),
    val webSearch: Boolean = false,
    val namespaceDescription: String = "Tuvora account tools",
)

/** Builders for input items, so callers never hand-write protocol JSON. */
object ResponsesInput {
    fun userText(text: String): JsonObject = buildJsonObject {
        put("role", "user")
        put("content", text)
    }

    fun assistantText(text: String): JsonObject = buildJsonObject {
        put("role", "assistant")
        put("content", text)
    }

    /** The result of a `function_call`, sent back with the call item itself (round trip, probe item 2). */
    fun functionCallOutput(callId: String, output: String): JsonObject = buildJsonObject {
        put("type", "function_call_output")
        put("call_id", callId)
        put("output", output)
    }

    /**
     * The model's output items worth replaying on the next request: `function_call`, `reasoning` and `message`
     * (exactly what the probe's verified round trip sent back).
     */
    fun replayable(outputItems: List<JsonObject>): List<JsonObject> =
        outputItems.filter { (it["type"] as? JsonPrimitive)?.content in REPLAYED }

    private val REPLAYED = setOf("function_call", "reasoning", "message")
}

/** Neutral stream events. A turn ends with exactly one [Completed] or [Failed]. */
sealed interface AssistantStreamEvent {
    data class TextDelta(val itemId: String?, val delta: String) : AssistantStreamEvent

    /** A finished output item, raw, for replay on the next request. */
    data class OutputItemDone(val item: JsonObject) : AssistantStreamEvent

    /** The model wants a tool run. [arguments] is the JSON string the model wrote. */
    data class FunctionCall(
        val callId: String,
        val name: String,
        val namespace: String?,
        val arguments: String,
    ) : AssistantStreamEvent

    data class WebSearchProgress(val itemId: String?, val phase: Phase) : AssistantStreamEvent {
        enum class Phase { IN_PROGRESS, SEARCHING, COMPLETED }
    }

    /** A `url_citation` annotation on a finished message. Indices are into that message's text. */
    data class Citation(
        val url: String,
        val title: String?,
        val startIndex: Int?,
        val endIndex: Int?,
    ) : AssistantStreamEvent

    data class Completed(val usage: ResponseUsage?) : AssistantStreamEvent

    data class Failed(val error: ConnectionError) : AssistantStreamEvent
}
