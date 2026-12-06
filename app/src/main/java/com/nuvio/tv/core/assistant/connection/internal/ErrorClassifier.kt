package com.nuvio.tv.core.assistant.connection.internal

import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** `error.code` / `error.param` pulled from any of the three body shapes OpenAI uses. */
internal data class ErrorBody(val code: String?, val param: String?)

/**
 * HTTP status + OpenAI error code → [ConnectionError], per developers.openai.com/siwc "Errors and recovery"
 * (fetched 2026-12-04). Raw classification only; lane A owns the words.
 */
internal object ErrorClassifier {
    private val json = Json { ignoreUnknownKeys = true }

    /** Refresh / token codes that mean "clear tokens and sign in again with the saved client id". */
    val TERMINAL_TOKEN_CODES = setOf(
        "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
        "refresh_token_invalidated", "refresh_token_reused",
    )

    /**
     * Reads `{"error":{"code","param"}}` (API), `{"error":"invalid_grant"}` (OAuth) or `{"detail":"…"}` (admission;
     * diagnostic text, never a code). Unparseable → no code.
     */
    fun parseBody(body: String?): ErrorBody {
        if (body.isNullOrBlank()) return ErrorBody(null, null)
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return ErrorBody(null, null)
        return fromErrorElement(root["error"]) ?: ErrorBody(null, null)
    }

    fun fromErrorElement(error: JsonElement?): ErrorBody? = when (error) {
        is JsonObject -> ErrorBody(
            code = (error["code"] as? JsonPrimitive)?.contentOrNull ?: (error["type"] as? JsonPrimitive)?.contentOrNull,
            param = (error["param"] as? JsonPrimitive)?.contentOrNull,
        )
        is JsonPrimitive -> ErrorBody(error.contentOrNull, null)
        else -> null
    }

    /** An HTTP error from `/v1/responses` or `/v1/models`, before any stream event. */
    fun classifyHttp(status: Int, body: ErrorBody): ConnectionError =
        classifyCode(body.code, body.param) ?: when (status) {
            401 -> ConnectionError.SignInExpired(body.code)
            403 -> ConnectionError.Forbidden(body.code)
            429 -> ConnectionError.RateLimited(body.code)
            503 -> ConnectionError.PlanUnavailable(body.code)
            in 500..599 -> ConnectionError.ServerError(status)
            else -> ConnectionError.BadRequest(status, body.code, body.param)
        }

    /** A code that means the same thing whatever status (or stream event) carried it; null when unknown. */
    fun classifyCode(code: String?, param: String?): ConnectionError? = when (code) {
        null -> null
        "subscription_sharing_user_not_eligible" -> ConnectionError.NotEligible
        "subscription_sharing_usage_limit_exceeded" -> ConnectionError.UsageLimitReached
        "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" -> ConnectionError.PlanUnavailable(code)
        "subscription_sharing_unsupported_capability" -> ConnectionError.UnsupportedCapability(param)
        "subscription_sharing_route_not_supported" -> ConnectionError.RouteNotSupported
        "subscription_sharing_invalid_user" -> ConnectionError.SignInExpired(code)
        "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context", "invalid_client" ->
            ConnectionError.ClientMisconfigured(code)
        in TERMINAL_TOKEN_CODES -> ConnectionError.SignInExpired(code)
        else -> null
    }

    /** A streamed `response.failed` / `error` event. */
    fun classifyStreamError(code: String?, param: String?): ConnectionError =
        classifyCode(code, param) ?: ConnectionError.ResponseFailed(code)

    /** The token endpoint on refresh: terminal codes end the session; the rest is transient. */
    fun classifyRefresh(status: Int?, body: ErrorBody): RefreshFailure = when {
        status == null -> RefreshFailure.Transient(ConnectionError.Network)
        body.code in TERMINAL_TOKEN_CODES -> RefreshFailure.Terminal(ConnectionError.SignInExpired(body.code))
        body.code == "invalid_client" -> RefreshFailure.Terminal(ConnectionError.ClientMisconfigured(body.code))
        status == 400 || status == 401 -> RefreshFailure.Terminal(ConnectionError.SignInExpired(body.code))
        status == 429 -> RefreshFailure.Transient(ConnectionError.RateLimited(body.code))
        status >= 500 -> RefreshFailure.Transient(ConnectionError.ServerError(status))
        else -> RefreshFailure.Transient(ConnectionError.BadRequest(status, body.code, body.param))
    }
}

internal sealed interface RefreshFailure {
    val error: ConnectionError

    /** The refresh token is dead: tokens are cleared. */
    data class Terminal(override val error: ConnectionError) : RefreshFailure

    /** Retry later; the stored tokens are kept. */
    data class Transient(override val error: ConnectionError) : RefreshFailure
}
