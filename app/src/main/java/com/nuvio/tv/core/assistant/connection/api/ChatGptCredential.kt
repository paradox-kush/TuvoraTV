package com.nuvio.tv.core.assistant.connection.api

import kotlinx.serialization.Serializable

/**
 * One signed-in ChatGPT plan session on this device (Sign in with ChatGPT, plan usage).
 *
 * Holds live tokens: [toString] never prints them, and nothing in this feature logs one. The record is what the
 * credential store seals and what "Connect a TV" hands over (with the receiver's own [extAgentHostId]).
 */
@Serializable
data class ChatGptCredential(
    /** The issued `oaiapp_…` client id (never `dynamic_agent_client`). */
    val clientId: String,
    /** `urn:uuid:…`, one per install; a handed-over record takes the receiver's. */
    val extAgentHostId: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val idToken: String? = null,
    /** Access-token expiry, epoch seconds. */
    val expiresAtEpochSeconds: Long,
    /** `earliest_refresh_at` from the token response when it was a number (epoch seconds); unused otherwise. */
    val earliestRefreshAtEpochSeconds: Long? = null,
    val scopes: List<String> = emptyList(),
    val email: String? = null,
    val subject: String? = null,
    val issuer: String? = null,
) {
    override fun toString(): String =
        "ChatGptCredential(clientId=${clientId.take(7)}…, host=${extAgentHostId.take(13)}…, " +
            "expiresAt=$expiresAtEpochSeconds, scopes=$scopes, tokens=<redacted>)"
}

/**
 * Per-install, non-secret identity: the stable `ext_agent_host_id`, and the client id OpenAI issued on the first
 * sign-in. It outlives Sign out and hand-over so a later sign-in reuses the client (no second consent screen).
 */
@Serializable
data class SiwcInstallRecord(
    val extAgentHostId: String,
    val issuedClientId: String? = null,
)

/** What a model list entry looks like to the rest of the app. */
data class ChatGptModel(
    val slug: String,
    val displayName: String?,
    /** `visibility == "list"` (or no visibility given): offered in pickers. */
    val listed: Boolean,
)

/** Token use reported on `response.completed`. */
data class ResponseUsage(
    val inputTokens: Int?,
    val outputTokens: Int?,
    val totalTokens: Int?,
    val cachedInputTokens: Int?,
)
