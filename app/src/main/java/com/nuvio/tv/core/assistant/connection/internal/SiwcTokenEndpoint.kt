package com.nuvio.tv.core.assistant.connection.internal

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** A successful token-endpoint answer. Holds tokens: redacted [toString]. */
internal class TokenGrant(
    val accessToken: String,
    val refreshToken: String?,
    val idToken: String?,
    val expiresInSeconds: Long?,
    val scope: String?,
    /** Only when the server sent a number; the field is listed but undefined in OpenAI's docs. */
    val earliestRefreshAtEpochSeconds: Long?,
) {
    override fun toString() = "TokenGrant(expiresIn=$expiresInSeconds, scope=$scope, tokens=<redacted>)"
}

internal sealed interface TokenCall {
    data class Granted(val grant: TokenGrant) : TokenCall

    /** [status] null = no HTTP answer (network). */
    data class Refused(val status: Int?, val body: ErrorBody) : TokenCall
}

internal data class OidcConfig(val issuer: String, val jwksUri: String, val revocationEndpoint: String?)

/**
 * The auth.openai.com side: code exchange, refresh, revoke, discovery and JWKS. Every call carries its own
 * whole-call limit (60 s, as the house rule for text requests) — never a client-wide timeout, because the same
 * client also carries long-lived Responses streams.
 */
internal class SiwcTokenEndpoint(
    private val http: HttpClient,
    private val callTimeoutMillis: Long = 60_000,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun exchangeCode(clientId: String, code: String, codeVerifier: String): TokenCall = form(
        Siwc.TOKEN,
        "grant_type" to "authorization_code",
        "client_id" to clientId,
        "code" to code,
        "code_verifier" to codeVerifier,
        "redirect_uri" to Siwc.REDIRECT_URI,
        "resource" to Siwc.RESOURCE,
    )

    /** `scope` is omitted on purpose (OpenAI's refresh guidance). */
    suspend fun refresh(clientId: String, refreshToken: String): TokenCall = form(
        Siwc.TOKEN,
        "grant_type" to "refresh_token",
        "client_id" to clientId,
        "refresh_token" to refreshToken,
        "resource" to Siwc.RESOURCE,
    )

    /** HTTP status, or null when nothing answered. 200 (empty) also for an already-dead token. */
    suspend fun revoke(endpoint: String, clientId: String, refreshToken: String): Int? = try {
        http.submitForm(
            url = endpoint,
            formParameters = parameters {
                append("token", refreshToken)
                append("token_type_hint", "refresh_token")
                append("client_id", clientId)
            },
        ) { bounded() }.status.value
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun discovery(): OidcConfig? = getJson(Siwc.DISCOVERY)?.let { o ->
        val issuer = o.string("issuer") ?: return@let null
        val jwks = o.string("jwks_uri") ?: return@let null
        OidcConfig(issuer, jwks, o.string("revocation_endpoint"))
    }

    suspend fun jwks(uri: String): List<Jwk>? = getJson(uri)?.let(Jwk::parseSet)

    private suspend fun getJson(url: String): JsonObject? = try {
        val response = http.get(url) { bounded() }
        if (response.status.value != 200) null else json.parseToJsonElement(response.bodyAsText()) as? JsonObject
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun form(url: String, vararg fields: Pair<String, String>): TokenCall = try {
        val response = http.submitForm(url = url, formParameters = parameters { fields.forEach { (k, v) -> append(k, v) } }) { bounded() }
        val text = response.bodyAsText()
        if (response.status.value == 200) {
            parseGrant(text)?.let { TokenCall.Granted(it) } ?: TokenCall.Refused(200, ErrorBody("malformed_token_response", null))
        } else {
            TokenCall.Refused(response.status.value, ErrorClassifier.parseBody(text))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        TokenCall.Refused(null, ErrorBody(null, null))
    }

    private fun parseGrant(text: String): TokenGrant? {
        val o = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        val access = o.string("access_token") ?: return null
        return TokenGrant(
            accessToken = access,
            refreshToken = o.string("refresh_token"),
            idToken = o.string("id_token"),
            expiresInSeconds = (o["expires_in"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() },
            scope = o.string("scope"),
            earliestRefreshAtEpochSeconds = (o["earliest_refresh_at"] as? JsonPrimitive)?.longOrNull,
        )
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun HttpRequestBuilder.bounded() {
        if (http.pluginOrNull(HttpTimeout) != null) timeout { requestTimeoutMillis = callTimeoutMillis }
    }
}
