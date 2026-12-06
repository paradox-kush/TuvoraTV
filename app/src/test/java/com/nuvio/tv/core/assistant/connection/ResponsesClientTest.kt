package com.nuvio.tv.core.assistant.connection

import com.nuvio.tv.core.assistant.connection.api.AssistantFunctionTool
import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent
import com.nuvio.tv.core.assistant.connection.api.ChatGptModel
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ConnectionResult
import com.nuvio.tv.core.assistant.connection.api.ResponsesInput
import com.nuvio.tv.core.assistant.connection.api.ResponsesRequest
import com.nuvio.tv.core.assistant.connection.internal.ResponsesClient
import com.nuvio.tv.core.assistant.connection.internal.SessionTokens
import com.nuvio.tv.core.assistant.connection.internal.SiwcTokenEndpoint
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class ResponsesClientTest {
    private val now = TestJwt.NOW

    private val tool = AssistantFunctionTool(
        name = "tuvora_preview_collection_changes",
        description = "Preview a collection change. Saves nothing.",
        parameters = buildJsonObject { put("type", "object") },
    )

    private val request = ResponsesRequest(
        model = "gpt-test",
        instructions = "You are Tuvora's assistant.",
        input = listOf(ResponsesInput.userText("Make me a collection")),
        functions = listOf(tool),
        webSearch = true,
    )

    private fun client(engine: MockEngine, store: MemoryCredentialStore = MemoryCredentialStore(credential()), stallMillis: Long = 5_000): ResponsesClient {
        val http = HttpClient(engine)
        return ResponsesClient(http, SessionTokens(store, SiwcTokenEndpoint(http), { now }), stallMillis)
    }

    // Real time on Default: the stall watchdog must not see virtual time jump while the engine works on another thread.
    private fun realTime(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }

    private val completed = sseOf(
        """{"type":"response.output_text.delta","item_id":"m","delta":"Done."}""",
        """{"type":"response.completed","response":{"status":"completed"}}""",
    )

    @Test
    fun theBodyIsTheVerifiedShape() {
        val body = ResponsesClient.requestBody(request)
        val expected = Json.parseToJsonElement(
            """{"model":"gpt-test","store":false,"stream":true,"instructions":"You are Tuvora's assistant.",
               "input":[{"role":"user","content":"Make me a collection"}],
               "tools":[{"type":"namespace","name":"tuvora","description":"Tuvora account tools","tools":[
                 {"type":"function","name":"tuvora_preview_collection_changes","description":"Preview a collection change. Saves nothing.",
                  "parameters":{"type":"object"},"strict":true}]},
                 {"type":"web_search"}]}""",
        )
        assertEquals(expected, body)
        assertTrue("history is replayed, never referenced", "previous_response_id" !in body)
        val bare = ResponsesClient.requestBody(request.copy(functions = emptyList(), webSearch = false))
        assertTrue("tools" !in bare)
    }

    @Test
    fun theRoundTripReplaysTheCallAndItsOutput() {
        val call = Json.parseToJsonElement("""{"type":"function_call","call_id":"call_1","name":"n","arguments":"{}"}""").jsonObject
        val reasoning = Json.parseToJsonElement("""{"type":"reasoning","id":"rs"}""").jsonObject
        val other = Json.parseToJsonElement("""{"type":"web_search_call","id":"ws"}""").jsonObject
        val next = ResponsesInput.replayable(listOf(reasoning, call, other)) + ResponsesInput.functionCallOutput("call_1", """{"preview_id":"pv_1"}""")
        assertEquals(
            listOf<JsonObject>(
                reasoning, call,
                Json.parseToJsonElement("""{"type":"function_call_output","call_id":"call_1","output":"{\"preview_id\":\"pv_1\"}"}""").jsonObject,
            ),
            next)
    }

    @Test
    fun aStreamIsPostedWithTheBearerAndParsedToCompletion() = realTime {
        var auth: String? = null
        var sentBody: String? = null
        val engine = MockEngine { req ->
            auth = req.headers[HttpHeaders.Authorization]
            sentBody = req.body.toByteArray().decodeToString()
            assertEquals("https://api.openai.com/v1/responses", req.url.toString())
            sse(completed)
        }
        val events = client(engine).stream(request).toList()
        assertEquals("Bearer access-1", auth)
        assertEquals(ResponsesClient.requestBody(request), Json.parseToJsonElement(sentBody!!))
        assertEquals(listOf(AssistantStreamEvent.TextDelta("m", "Done."), AssistantStreamEvent.Completed(null)), events)
    }

    @Test
    fun a401RefreshesOnceAndRetriesWithTheNewToken() = realTime {
        val auths = mutableListOf<String?>()
        val engine = MockEngine { req ->
            if (req.url.toString().startsWith("https://auth.openai.com")) {
                json("""{"access_token":"access-2","refresh_token":"refresh-2","expires_in":3600}""")
            } else {
                auths += req.headers[HttpHeaders.Authorization]
                if (auths.size == 1) json("""{"error":{"code":"invalid_token"}}""", HttpStatusCode.Unauthorized) else sse(completed)
            }
        }
        val store = MemoryCredentialStore(credential())
        val events = client(engine, store).stream(request).toList()
        assertEquals<List<String?>>(listOf("Bearer access-1", "Bearer access-2"), auths)
        assertEquals(AssistantStreamEvent.Completed(null), events.last())
        assertEquals("refresh-2", store.value?.refreshToken)
    }

    @Test
    fun aSecond401EndsTheTurnAsSignInExpired() = realTime {
        val engine = MockEngine { req ->
            if (req.url.toString().startsWith("https://auth.openai.com")) json("""{"access_token":"access-2","expires_in":3600}""")
            else json("""{"error":{"code":"subscription_sharing_invalid_user"}}""", HttpStatusCode.Unauthorized)
        }
        val events = client(engine).stream(request).toList()
        assertEquals(listOf(AssistantStreamEvent.Failed(ConnectionError.SignInExpired("subscription_sharing_invalid_user"))), events)
    }

    @Test
    fun anHttpErrorBeforeTheStreamIsClassified() = realTime {
        val engine = MockEngine { json("""{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}""", HttpStatusCode.TooManyRequests) }
        assertEquals(listOf(AssistantStreamEvent.Failed(ConnectionError.UsageLimitReached)), client(engine).stream(request).toList())
    }

    @Test
    fun aStreamThatGoesQuietPastTheStallDeadlineEndsAsStalled() = realTime {
        val engine = MockEngine {
            val channel = ByteChannel(autoFlush = true)
            channel.writeStringUtf8(sseOf("""{"type":"response.output_text.delta","item_id":"m","delta":"Hel"}"""))
            respond(channel, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream")) // never closed
        }
        val events = client(engine, stallMillis = 300).stream(request).toList()
        assertEquals(listOf(AssistantStreamEvent.TextDelta("m", "Hel"), AssistantStreamEvent.Failed(ConnectionError.StreamStalled)), events)
    }

    @Test
    fun aStreamThatClosesWithoutCompletedEndsEarly() = realTime {
        val engine = MockEngine { sse(sseOf("""{"type":"response.output_text.delta","item_id":"m","delta":"Hel"}""")) }
        val events = client(engine).stream(request).toList()
        assertEquals(AssistantStreamEvent.Failed(ConnectionError.StreamEndedEarly), events.last())
    }

    @Test
    fun noSessionFailsWithoutAnyRequest() = realTime {
        val engine = MockEngine { error("no request expected") }
        assertEquals(
            listOf(AssistantStreamEvent.Failed(ConnectionError.NotSignedIn)),
            client(engine, MemoryCredentialStore(null)).stream(request).toList())
    }

    @Test
    fun theModelListReadsBothShapesAndVisibility() = realTime {
        val engine = MockEngine { req ->
            assertEquals("https://api.openai.com/v1/models", req.url.toString())
            json("""{"models":[{"slug":"gpt-a","display_name":"A","visibility":"list"},{"slug":"gpt-b","visibility":"hidden"}]}""")
        }
        assertEquals(
            ConnectionResult.Ok(listOf(ChatGptModel("gpt-a", "A", true), ChatGptModel("gpt-b", null, false))),
            client(engine).listModels())
        assertEquals(listOf(ChatGptModel("m1", null, true)), client(engine).parseModels("""{"data":[{"id":"m1"}]}"""))
    }

    @Test
    fun theModelListClassifiesNotEligible() = realTime {
        val engine = MockEngine { json("""{"error":{"code":"subscription_sharing_user_not_eligible"}}""", HttpStatusCode.Forbidden) }
        assertEquals(ConnectionResult.Err(ConnectionError.NotEligible), client(engine).listModels())
    }
}
