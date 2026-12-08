package com.nuvio.tv.core.assistant.connection

import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent
import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent.WebSearchProgress.Phase
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ResponseUsage
import com.nuvio.tv.core.assistant.connection.internal.ResponseEventMapper
import com.nuvio.tv.core.assistant.connection.internal.SseEvent
import com.nuvio.tv.core.assistant.connection.internal.SseLineParser
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Hand-made fixtures in the event shapes the Phase 0 probe recorded live (text, function call, web search with
 * url_citation, failures). No tokens, no real prompts.
 */
class ResponsesSseTest {
    private fun parse(stream: String): List<AssistantStreamEvent> {
        val parser = SseLineParser()
        val mapper = ResponseEventMapper()
        val out = mutableListOf<AssistantStreamEvent>()
        for (line in stream.split('\n')) parser.feed(line)?.let { out += mapper.map(it) }
        parser.finish()?.let { out += mapper.map(it) }
        return out
    }

    @Test
    fun framingHandlesCrlfCommentsMultiLineDataAndAMissingFinalBlankLine() {
        val p = SseLineParser()
        val events = mutableListOf<SseEvent>()
        listOf(": keep-alive", "event: a\r", "data: {\"x\":", "data: 1}", "", "data:no-space", "id: 7").forEach { l -> p.feed(l)?.let { events += it } }
        p.finish()?.let { events += it }
        assertEquals(listOf(SseEvent("a", "{\"x\":\n1}"), SseEvent(null, "no-space")), events)
    }

    @Test
    fun aPlainTextAnswer() {
        val events = parse(
            sseOf(
                """{"type":"response.created","response":{"id":"resp_1","status":"in_progress"}}""",
                """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"Hello"}""",
                """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":" from Tuvora."}""",
                """{"type":"response.output_item.done","output_index":0,"item":{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"output_text","text":"Hello from Tuvora.","annotations":[]}]}}""",
                """{"type":"response.completed","response":{"id":"resp_1","status":"completed","usage":{"input_tokens":31,"input_tokens_details":{"cached_tokens":0},"output_tokens":6,"total_tokens":37}}}""",
            ) + "data: [DONE]\n\n",
        )
        assertEquals(
            listOf(AssistantStreamEvent.TextDelta("msg_1", "Hello"), AssistantStreamEvent.TextDelta("msg_1", " from Tuvora.")),
            events.filterIsInstance<AssistantStreamEvent.TextDelta>())
        assertEquals(AssistantStreamEvent.Completed(ResponseUsage(31, 6, 37, 0)), events.last())
        assertEquals(1, events.filterIsInstance<AssistantStreamEvent.OutputItemDone>().size)
    }

    @Test
    fun aFunctionCallInTheTuvoraNamespace() {
        val events = parse(
            sseOf(
                """{"type":"response.output_item.added","output_index":0,"item":{"id":"rs_1","type":"reasoning","summary":[]}}""",
                """{"type":"response.output_item.done","output_index":0,"item":{"id":"rs_1","type":"reasoning","summary":[]}}""",
                """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{\"title\""}""",
                """{"type":"response.output_item.done","output_index":1,"item":{"id":"fc_1","type":"function_call","status":"completed","namespace":"tuvora","name":"tuvora_preview_collection_changes","call_id":"call_abc","arguments":"{\"title\":\"Korean thrillers\",\"tabs\":[\"Films\",\"Series\"]}"}}""",
                """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":120,"output_tokens":40,"total_tokens":160}}}""",
            ),
        )
        assertEquals(
            listOf(
                AssistantStreamEvent.FunctionCall(
                    "call_abc", "tuvora_preview_collection_changes", "tuvora",
                    """{"title":"Korean thrillers","tabs":["Films","Series"]}""",
                ),
            ),
            events.filterIsInstance<AssistantStreamEvent.FunctionCall>())
        assertEquals(listOf("reasoning", "function_call"), events.filterIsInstance<AssistantStreamEvent.OutputItemDone>().map { it.item["type"].toString().trim('"') })
        assertTrue(events.last() is AssistantStreamEvent.Completed)
    }

    @Test
    fun webSearchProgressAndUrlCitations() {
        val events = parse(
            sseOf(
                """{"type":"response.web_search_call.in_progress","output_index":0,"item_id":"ws_1"}""",
                """{"type":"response.web_search_call.searching","output_index":0,"item_id":"ws_1"}""",
                """{"type":"response.web_search_call.completed","output_index":0,"item_id":"ws_1"}""",
                """{"type":"response.output_text.delta","item_id":"msg_2","delta":"Severance streams on Apple TV+."}""",
                """{"type":"response.output_item.done","output_index":1,"item":{"id":"msg_2","type":"message","role":"assistant","content":[{"type":"output_text","text":"Severance streams on Apple TV+.","annotations":[{"type":"url_citation","start_index":21,"end_index":30,"url":"https://example.test/severance","title":"Where to watch"}]}]}}""",
                """{"type":"response.completed","response":{"status":"completed"}}""",
            ),
        )
        assertEquals(
            listOf(Phase.IN_PROGRESS, Phase.SEARCHING, Phase.COMPLETED),
            events.filterIsInstance<AssistantStreamEvent.WebSearchProgress>().map { it.phase })
        assertEquals(
            listOf(AssistantStreamEvent.Citation("https://example.test/severance", "Where to watch", 21, 30)),
            events.filterIsInstance<AssistantStreamEvent.Citation>())
        assertEquals(AssistantStreamEvent.Completed(null), events.last())
    }

    @Test
    fun failuresAreTerminalAndTyped() {
        val failed = parse(sseOf("""{"type":"response.failed","response":{"status":"failed","error":{"code":"subscription_sharing_usage_limit_exceeded","message":"m"}}}"""))
        assertEquals(listOf(AssistantStreamEvent.Failed(ConnectionError.UsageLimitReached)), failed)

        val incomplete = parse(sseOf("""{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}"""))
        assertEquals(listOf(AssistantStreamEvent.Failed(ConnectionError.Incomplete("max_output_tokens"))), incomplete)

        val flatError = parse(sseOf("""{"type":"error","code":"server_error","message":"m","param":null}"""))
        assertEquals(listOf(AssistantStreamEvent.Failed(ConnectionError.ResponseFailed("server_error"))), flatError)

        val nestedError = parse(sseOf("""{"type":"error","error":{"code":"subscription_sharing_unsupported_capability","param":"tools"}}"""))
        assertEquals(listOf(AssistantStreamEvent.Failed(ConnectionError.UnsupportedCapability("tools"))), nestedError)
    }

    @Test
    fun theEventNameIsUsedWhenThePayloadHasNoTypeAndJunkIsIgnored() {
        val events = parse("event: response.output_text.delta\ndata: {\"delta\":\"hi\"}\n\ndata: not json\n\n")
        assertEquals(listOf(AssistantStreamEvent.TextDelta(null, "hi")), events)
    }
}
