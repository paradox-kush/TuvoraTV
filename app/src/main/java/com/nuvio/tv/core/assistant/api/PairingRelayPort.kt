package com.nuvio.tv.core.assistant.api

/**
 * Port: the TV half of the pairing relay (PAIRING_CONTRACT 2, nuvio-backend `assistant_pairing_*`). Every call is
 * scoped by the backend to the signed-in Tuvora user; the relay only ever carries ciphertext.
 *
 * Each call returns a [Result]: a failure is a failure (a dropped connection, an error from the server), never read
 * as "waiting" or "not found" (repo-root CLAUDE.md, "a failure is never empty").
 */
interface PairingRelayPort {
    /** `assistant_pairing_create(p_tv_label, p_tv_public_key)`. The server's refusal code is [PairingRelayException.code]. */
    suspend fun create(tvLabel: String, tvPublicKey: String): Result<PairingTicket>

    /** `assistant_pairing_take(p_id)`: the raw `status` string and, only when delivered, the envelope. */
    suspend fun take(pairingId: String): Result<PairingTake>

    /** `assistant_pairing_cancel(p_id)`: the TV left the screen or asked for a new code. Best effort. */
    suspend fun cancel(pairingId: String): Result<Unit>
}

/** What `create` answered. [expiresAtMs] is the server's `expires_at`, as epoch milliseconds. */
data class PairingTicket(val id: String, val code: String, val expiresAtMs: Long)

/** What `take` answered: `waiting`, `delivered` (+ envelope), `expired` or `not_found`. */
data class PairingTake(val status: String, val envelope: String?) {
    override fun toString(): String = "PairingTake(status=$status, envelope=${if (envelope == null) "none" else "<ciphertext>"})"
}

/** A refusal the relay named (`too_many_pairings`, `invalid_label`, `invalid_public_key`, `not_authenticated`). */
class PairingRelayException(val code: String) : Exception(code)

/** Closed-vocabulary outcome reporting for `assistant_tv_pairing` (PAIRING_CONTRACT 5): no ids, codes or tokens. */
fun interface PairingTelemetryPort {
    fun pairingEnded(outcome: String, seconds: Long)
}

/** Turns what the relay call threw into the code the pairing screen understands. */
object PairingRelayErrors {
    val KNOWN_CODES = listOf("too_many_pairings", "invalid_label", "invalid_public_key", "not_authenticated")

    /**
     * A code the server named in its message wins. Otherwise an HTTP 401 is "not_authenticated": PostgREST answers a
     * missing or dead session with a 401 whose message names no code (F14), and reading that as a generic failure
     * told a signed-out TV "couldn't get a code" with a Retry that can never work.
     */
    fun codeFor(statusCode: Int?, message: String?): String? =
        KNOWN_CODES.firstOrNull { message?.contains(it) == true } ?: if (statusCode == 401) "not_authenticated" else null
}
