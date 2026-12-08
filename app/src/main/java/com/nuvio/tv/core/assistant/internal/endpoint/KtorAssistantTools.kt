package com.nuvio.tv.core.assistant.internal.endpoint

import com.nuvio.tv.core.assistant.api.AssistantToolsPort
import com.nuvio.tv.core.assistant.api.ToolCallResponse
import com.nuvio.tv.core.assistant.api.ToolManifest
import com.nuvio.tv.core.assistant.api.ToolsError
import com.nuvio.tv.core.assistant.api.ToolsResult
import com.nuvio.tv.core.assistant.api.TuvoraSessionPort
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import com.nuvio.tv.core.assistant.internal.AssistantDeadlines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * `/api/assistant/tools` over Ktor. Every call carries its own whole-call limit (DR-53, never client-wide): 20 s for
 * Apply and Undo (a call with a confirm token), 60 s for reads, the text-request rule. The limit is also held here,
 * around the call, so a client without the timeout plugin still ends the wait. A 401 refreshes the Tuvora session once and retries once. The manifest is
 * cached for the process (the server says `max-age=3600`; it changes only with a nuvio-web deploy).
 */
internal class KtorAssistantTools(
    private val http: HttpClient,
    private val session: TuvoraSessionPort,
) : AssistantToolsPort {
    private var cachedManifest: ToolManifest? = null

    override suspend fun manifest(): ToolsResult<ToolManifest> {
        cachedManifest?.let { return ToolsResult.Ok(it) }
        val limitMs = AssistantDeadlines.toolCallMs(confirm = null)
        return authed(limitMs) { token ->
            http.get(url()) {
                header(HttpHeaders.Authorization, "Bearer $token")
                limit(limitMs)
            }
        }.then { status, body, retryAfter ->
            if (status != 200) return@then ToolsResult.Err(ToolsWire.httpError(status, body, retryAfter))
            ToolsWire.manifest(body)?.let { cachedManifest = it; ToolsResult.Ok(it) }
                ?: ToolsResult.Err(ToolsError.Unavailable(status))
        }
    }

    override suspend fun call(tool: String, argumentsJson: String, confirm: String?): ToolsResult<ToolCallResponse> {
        val body = ToolsWire.requestBody(tool, argumentsJson, confirm)
        val limitMs = AssistantDeadlines.toolCallMs(confirm)
        return authed(limitMs) { token ->
            http.post(url()) {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(body)
                limit(limitMs)
            }
        }.then { status, text, retryAfter ->
            if (status != 200) return@then ToolsResult.Err(ToolsWire.httpError(status, text, retryAfter))
            ToolsWire.callResponse(text)?.let { ToolsResult.Ok(it) } ?: ToolsResult.Err(ToolsError.Unavailable(status))
        }
    }

    private fun url() = session.webBaseUrl().trimEnd('/') + "/api/assistant/tools"

    private fun io.ktor.client.request.HttpRequestBuilder.limit(limitMs: Long) {
        if (http.pluginOrNull(HttpTimeout) != null) timeout { requestTimeoutMillis = limitMs }
    }

    private class Raw(val status: Int, val body: String, val retryAfter: String?)

    private sealed interface Sent {
        data class Done(val raw: Raw) : Sent
        data class Failed(val error: ToolsError) : Sent
    }

    /** The whole call, refresh and retry included, ends within [limitMs]; past it the call failed (no answer). */
    private suspend fun authed(limitMs: Long, send: suspend (String) -> HttpResponse): Sent =
        withTimeoutOrNull(limitMs) { authedOnce(send) } ?: Sent.Failed(ToolsError.Network)

    private suspend fun authedOnce(send: suspend (String) -> HttpResponse): Sent {
        val token = session.accessToken() ?: return Sent.Failed(ToolsError.NotSignedInToTuvora)
        val first = attempt(token, send)
        if (first !is Sent.Done || first.raw.status != 401) return first
        // One refresh, one retry; a second 401 is "not signed in to Tuvora".
        if (!session.refresh()) return first
        val fresh = session.accessToken() ?: return first
        return attempt(fresh, send)
    }

    private suspend fun attempt(token: String, send: suspend (String) -> HttpResponse): Sent = try {
        val response = send(token)
        Sent.Done(Raw(response.status.value, response.bodyAsText(), response.headers[HttpHeaders.RetryAfter]))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        Sent.Failed(ToolsError.Network)
    }

    private inline fun <T> Sent.then(block: (Int, String, String?) -> ToolsResult<T>): ToolsResult<T> = when (this) {
        is Sent.Failed -> ToolsResult.Err(error)
        is Sent.Done -> block(raw.status, raw.body, raw.retryAfter)
    }
}
