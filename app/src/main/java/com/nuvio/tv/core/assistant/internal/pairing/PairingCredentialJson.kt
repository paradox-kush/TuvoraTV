package com.nuvio.tv.core.assistant.internal.pairing

import com.nuvio.tv.core.assistant.connection.api.ChatGptHandoverRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.intOrNull

/**
 * The envelope plaintext (PAIRING_CONTRACT §3): the credential record the TV needs, as JSON with stable snake_case
 * keys that Android TV (its own codebase) reads identically. It holds live tokens: never log it. The TV re-validates
 * the id token exactly as a normal sign-in does (`IdTokenValidator`) and refuses the record when that fails.
 */
internal object PairingCredentialJson {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(record: ChatGptHandoverRecord): String = buildMap<String, JsonElement> {
        put("v", JsonPrimitive(record.version))
        put("client_id", JsonPrimitive(record.clientId))
        put("access_token", JsonPrimitive(record.accessToken))
        put("refresh_token", record.refreshToken?.let(::JsonPrimitive) ?: JsonNull)
        put("id_token", record.idToken?.let(::JsonPrimitive) ?: JsonNull)
        put("expires_at", JsonPrimitive(record.expiresAtEpochSeconds))
        put("scopes", JsonArray(record.scopes.map(::JsonPrimitive)))
        put("email", record.email?.let(::JsonPrimitive) ?: JsonNull)
        put("subject", record.subject?.let(::JsonPrimitive) ?: JsonNull)
        put("issuer", record.issuer?.let(::JsonPrimitive) ?: JsonNull)
    }.let { JsonObject(it).toString() }

    /** The record, or null when the JSON is malformed, a version we do not know, or lacks a required field. */
    fun decode(text: String): ChatGptHandoverRecord? = try {
        val o = json.parseToJsonElement(text).jsonObject
        if (o["v"]?.jsonPrimitive?.intOrNull != 1) null else {
            fun str(k: String): String? = (o[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
            val clientId = str("client_id")?.takeIf { it.isNotBlank() }
            val access = str("access_token")?.takeIf { it.isNotBlank() }
            val expires = (o["expires_at"] as? JsonPrimitive)?.longOrNull
            if (clientId == null || access == null || expires == null) null else ChatGptHandoverRecord(
                version = 1,
                clientId = clientId,
                accessToken = access,
                refreshToken = str("refresh_token"),
                idToken = str("id_token"),
                expiresAtEpochSeconds = expires,
                scopes = (o["scopes"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList(),
                email = str("email"),
                subject = str("subject"),
                issuer = str("issuer"),
            )
        }
    } catch (_: Exception) {
        null
    }
}
