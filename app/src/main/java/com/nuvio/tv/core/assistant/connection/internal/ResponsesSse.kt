package com.nuvio.tv.core.assistant.connection.internal

import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ResponseUsage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** One server-sent event: the `event:` name (may be absent) and its joined `data:` lines. */
internal data class SseEvent(val event: String?, val data: String)

/**
 * Line-at-a-time SSE framing (WHATWG): `event:` / `data:` fields, a blank line dispatches, `:` lines are comments.
 * Feed lines without their terminator; call [finish] at end of stream to flush an unterminated event.
 */
internal class SseLineParser {
    private var event: String? = null
    private val data = StringBuilder()
    private var hasData = false

    fun feed(rawLine: String): SseEvent? {
        val line = rawLine.removeSuffix("\r")
        if (line.isEmpty()) return dispatch()
        if (line.startsWith(":")) return null
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        var value = if (colon < 0) "" else line.substring(colon + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "event" -> event = value
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
        }
        return null
    }

    fun finish(): SseEvent? = dispatch()

    private fun dispatch(): SseEvent? {
        val out = if (hasData) SseEvent(event, data.toString()) else null
        event = null
        data.clear()
        hasData = false
        return out
    }
}

/**
 * Responses-API stream events → neutral [AssistantStreamEvent]s. Event names and item shapes are the ones the probe
 * recorded live; anything else is ignored. "Success" is only `response.completed`.
 */
internal class ResponseEventMapper {
    private val json = Json { ignoreUnknownKeys = true }

    /** True once a terminal event (completed / failed / incomplete / error) was mapped. */
    var terminal: Boolean = false
        private set

    fun map(sse: SseEvent): List<AssistantStreamEvent> {
        if (sse.data == "[DONE]") return emptyList()
        val d = runCatching { json.parseToJsonElement(sse.data) as? JsonObject }.getOrNull() ?: return emptyList()
        return when (d.str("type") ?: sse.event) {
            "response.output_text.delta" -> listOf(AssistantStreamEvent.TextDelta(d.str("item_id"), d.str("delta").orEmpty()))
            "response.output_item.done" -> {
                val item = d["item"] as? JsonObject ?: return emptyList()
                buildList {
                    add(AssistantStreamEvent.OutputItemDone(item))
                    when (item.str("type")) {
                        "function_call" -> {
                            val callId = item.str("call_id")
                            val name = item.str("name")
                            if (callId != null && name != null) {
                                add(AssistantStreamEvent.FunctionCall(callId, name, item.str("namespace"), item.str("arguments") ?: "{}"))
                            }
                        }
                        "message" -> addAll(citations(item))
                    }
                }
            }
            "response.web_search_call.in_progress" -> listOf(webSearch(d, AssistantStreamEvent.WebSearchProgress.Phase.IN_PROGRESS))
            "response.web_search_call.searching" -> listOf(webSearch(d, AssistantStreamEvent.WebSearchProgress.Phase.SEARCHING))
            "response.web_search_call.completed" -> listOf(webSearch(d, AssistantStreamEvent.WebSearchProgress.Phase.COMPLETED))
            "response.completed" -> {
                terminal = true
                listOf(AssistantStreamEvent.Completed(usage((d["response"] as? JsonObject)?.get("usage") as? JsonObject)))
            }
            "response.failed" -> {
                terminal = true
                val err = ErrorClassifier.fromErrorElement((d["response"] as? JsonObject)?.get("error"))
                    ?: ErrorClassifier.fromErrorElement(d["error"])
                listOf(AssistantStreamEvent.Failed(ErrorClassifier.classifyStreamError(err?.code, err?.param)))
            }
            "response.incomplete" -> {
                terminal = true
                val reason = ((d["response"] as? JsonObject)?.get("incomplete_details") as? JsonObject)?.str("reason")
                listOf(AssistantStreamEvent.Failed(ConnectionError.Incomplete(reason)))
            }
            "error" -> {
                terminal = true
                // Either {"type":"error","code":…,"param":…} or {"type":"error","error":{…}}.
                val err = ErrorClassifier.fromErrorElement(d["error"]) ?: ErrorBody(d.str("code"), d.str("param"))
                listOf(AssistantStreamEvent.Failed(ErrorClassifier.classifyStreamError(err.code, err.param)))
            }
            else -> emptyList()
        }
    }

    private fun webSearch(d: JsonObject, phase: AssistantStreamEvent.WebSearchProgress.Phase) =
        AssistantStreamEvent.WebSearchProgress(d.str("item_id"), phase)

    private fun citations(message: JsonObject): List<AssistantStreamEvent.Citation> =
        (message["content"] as? JsonArray).orEmpty().flatMap { part ->
            ((part as? JsonObject)?.get("annotations") as? JsonArray).orEmpty().mapNotNull { a ->
                val o = a as? JsonObject ?: return@mapNotNull null
                if (o.str("type") != "url_citation") return@mapNotNull null
                val url = o.str("url") ?: return@mapNotNull null
                AssistantStreamEvent.Citation(url, o.str("title"), o.int("start_index"), o.int("end_index"))
            }
        }

    private fun usage(u: JsonObject?): ResponseUsage? = u?.let {
        ResponseUsage(
            inputTokens = it.int("input_tokens"),
            outputTokens = it.int("output_tokens"),
            totalTokens = it.int("total_tokens"),
            cachedInputTokens = (it["input_tokens_details"] as? JsonObject)?.int("cached_tokens"),
        )
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
