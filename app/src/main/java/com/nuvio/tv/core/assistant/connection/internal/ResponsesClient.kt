package com.nuvio.tv.core.assistant.connection.internal

import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent
import com.nuvio.tv.core.assistant.connection.api.ChatGptModel
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ConnectionResult
import com.nuvio.tv.core.assistant.connection.api.ResponsesRequest
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.get
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * `POST /v1/responses` (streamed) and `GET /v1/models` on the user's plan.
 *
 * Deadlines (BoundedLoad intent): a *stall* deadline — no stream progress (headers or an SSE line) for
 * [stallMillis] ends the turn with [ConnectionError.StreamStalled]. The probe measured a max gap of 3.2 s, web
 * search included, so 25 s needs no exception. There is no whole-call limit on the stream (an answer may be long);
 * the models list carries the 60 s text-request limit.
 */
internal class ResponsesClient(
    private val http: HttpClient,
    private val tokens: SessionTokens,
    private val stallMillis: Long = DEFAULT_STALL_MILLIS,
    private val textCallTimeoutMillis: Long = 60_000,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun stream(request: ResponsesRequest): Flow<AssistantStreamEvent> = channelFlow {
        val body = requestBody(request).toString()
        var lease = tokens.lease()
        var retriedAuth = false
        while (true) {
            val ready = when (val l = lease) {
                is TokenLease.Unavailable -> {
                    send(AssistantStreamEvent.Failed(l.error))
                    return@channelFlow
                }
                is TokenLease.Ready -> l
            }
            val outcome = streamOnce(ready.accessToken, body)
            if (outcome.unauthorized && !retriedAuth) {
                retriedAuth = true
                lease = tokens.afterUnauthorized(ready.accessToken)
                continue
            }
            if (outcome.unauthorized) {
                send(AssistantStreamEvent.Failed(ErrorClassifier.classifyCode(outcome.code, null) ?: ConnectionError.SignInExpired(outcome.code)))
            }
            return@channelFlow
        }
    }

    /** How one HTTP attempt ended: everything but a 401 has already been sent downstream. */
    private class Attempt {
        var unauthorized = false
        var code: String? = null
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun ProducerScope<AssistantStreamEvent>.streamOnce(accessToken: String, body: String): Attempt {
        val progress = MutableStateFlow(0L)
        var stalled = false
        val result = Attempt()
        val work = launch {
            try {
                http.preparePost("${Siwc.API}/responses") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    header(HttpHeaders.Accept, "text/event-stream")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }.execute { response ->
                    progress.value++
                    val status = response.status.value
                    if (status == 401) {
                        result.code = ErrorClassifier.parseBody(runCatching { response.bodyAsText() }.getOrNull()).code
                        result.unauthorized = true
                        return@execute
                    }
                    if (status !in 200..299) {
                        val err = ErrorClassifier.parseBody(runCatching { response.bodyAsText() }.getOrNull())
                        send(AssistantStreamEvent.Failed(ErrorClassifier.classifyHttp(status, err)))
                        return@execute
                    }
                    val channel = response.bodyAsChannel()
                    val parser = SseLineParser()
                    val mapper = ResponseEventMapper()
                    while (!mapper.terminal) {
                        val line = channel.readUTF8Line()
                        progress.value++
                        val event = if (line == null) parser.finish() else parser.feed(line)
                        event?.let { mapper.map(it).forEach { e -> send(e) } }
                        if (line == null) break
                    }
                    if (!mapper.terminal) send(AssistantStreamEvent.Failed(ConnectionError.StreamEndedEarly))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never the exception's message: it can carry a host. The type is enough.
                send(AssistantStreamEvent.Failed(ConnectionError.Network))
            }
        }
        val watchdog = launch {
            progress.collectLatest {
                delay(stallMillis)
                stalled = true
                work.cancel()
            }
        }
        work.join()
        watchdog.cancel()
        if (stalled) send(AssistantStreamEvent.Failed(ConnectionError.StreamStalled))
        return result
    }

    suspend fun listModels(): ConnectionResult<List<ChatGptModel>> {
        var lease = tokens.lease()
        repeat(2) { attempt ->
            val ready = when (val l = lease) {
                is TokenLease.Unavailable -> return ConnectionResult.Err(l.error)
                is TokenLease.Ready -> l
            }
            val (status, text) = try {
                val response = http.get("${Siwc.API}/models") {
                    header(HttpHeaders.Authorization, "Bearer ${ready.accessToken}")
                    bounded()
                }
                response.status.value to response.bodyAsText()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return ConnectionResult.Err(ConnectionError.Network)
            }
            if (status == 401 && attempt == 0) {
                lease = tokens.afterUnauthorized(ready.accessToken)
                return@repeat
            }
            if (status != 200) return ConnectionResult.Err(ErrorClassifier.classifyHttp(status, ErrorClassifier.parseBody(text)))
            return ConnectionResult.Ok(parseModels(text))
        }
        return ConnectionResult.Err(ConnectionError.SignInExpired(null))
    }

    /** `{"models":[…]}` or `{"data":[…]}`; each entry has `slug` or `id` (probe: the account saw both shapes' fields). */
    fun parseModels(text: String): List<ChatGptModel> {
        val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return emptyList()
        val items = (root["models"] as? JsonArray) ?: (root["data"] as? JsonArray) ?: return emptyList()
        return items.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val slug = o.str("slug") ?: o.str("id") ?: return@mapNotNull null
            val visibility = o.str("visibility")
            ChatGptModel(slug, o.str("display_name"), listed = visibility == null || visibility == "list")
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun HttpRequestBuilder.bounded() {
        if (http.pluginOrNull(HttpTimeout) != null) timeout { requestTimeoutMillis = textCallTimeoutMillis }
    }

    companion object {
        const val DEFAULT_STALL_MILLIS = 25_000L

        /** The request body, exactly the verified shape: functions inside namespace `tuvora`, optional `web_search`. */
        fun requestBody(r: ResponsesRequest): JsonObject = buildJsonObject {
            put("model", r.model)
            put("store", false)
            put("stream", true)
            put("instructions", r.instructions)
            put("input", JsonArray(r.input))
            if (r.functions.isNotEmpty() || r.webSearch) {
                put("tools", buildJsonArray {
                    if (r.functions.isNotEmpty()) addJsonObject {
                        put("type", "namespace")
                        put("name", "tuvora")
                        put("description", r.namespaceDescription)
                        put("tools", buildJsonArray {
                            r.functions.forEach { f ->
                                addJsonObject {
                                    put("type", "function")
                                    put("name", f.name)
                                    put("description", f.description)
                                    put("parameters", f.parameters)
                                    put("strict", f.strict)
                                }
                            }
                        })
                    }
                    if (r.webSearch) addJsonObject { put("type", "web_search") }
                })
            }
        }
    }
}
