package com.nuvio.tv.core.assistant.connection.api

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * The assistant's connection to the user's ChatGPT plan. One instance per app process; it owns the session's
 * single-flight refresh, so every caller shares it.
 */
interface ChatGptConnection {
    /** Signed-in state as stored on this device (no network). */
    suspend fun status(): ConnectionStatus

    /** Revokes the refresh token (bounded retries) and deletes the tokens. The install record stays. */
    suspend fun signOut(): SignOutOutcome

    suspend fun listModels(): ConnectionResult<List<ChatGptModel>>

    /** One streamed turn. Cold: the request starts on collection. Ends with Completed or Failed. */
    fun respond(request: ResponsesRequest): Flow<AssistantStreamEvent>

    /**
     * Takes a record handed over by another device (TV pairing, PAIRING_CONTRACT 1.5): re-validates its ID token as a
     * sign-in does (signature, issuer, audience, expiry; the nonce belongs to the signer's attempt, so it is not
     * checked), then stores it under this install's own host id. From then on this device owns every refresh.
     */
    suspend fun acceptHandover(record: ChatGptHandoverRecord): ConnectionResult<Unit>
}

/** A tiny result type so errors stay typed (kotlin.Result only carries Throwable). */
sealed interface ConnectionResult<out T> {
    data class Ok<T>(val value: T) : ConnectionResult<T>
    data class Err(val error: ConnectionError) : ConnectionResult<Nothing>
}

sealed interface ConnectionStatus {
    data object SignedOut : ConnectionStatus

    /** [email] for the "Signed in as" line; nothing secret. */
    data class SignedIn(val email: String?, val clientIdPrefix: String) : ConnectionStatus
}

data class SignOutOutcome(
    /** False when revocation never got a 200 (network/5xx after retries); the local tokens are deleted anyway. */
    val revoked: Boolean,
)

/**
 * The credential record as it travels between devices. It carries no host id: the receiver uses its own.
 * Live tokens inside — [toString] is redacted, and the transport must be end-to-end protected.
 */
@Serializable
data class ChatGptHandoverRecord(
    val version: Int = 1,
    val clientId: String,
    val accessToken: String,
    val refreshToken: String?,
    val idToken: String? = null,
    val expiresAtEpochSeconds: Long,
    val scopes: List<String> = emptyList(),
    val email: String? = null,
    val subject: String? = null,
    val issuer: String? = null,
) {
    override fun toString(): String = "ChatGptHandoverRecord(v$version, clientId=${clientId.take(7)}…, tokens=<redacted>)"
}
