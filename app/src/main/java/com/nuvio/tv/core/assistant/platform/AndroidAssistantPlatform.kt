package com.nuvio.tv.core.assistant.platform

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.nuvio.tv.core.assistant.api.PairingRelayErrors
import com.nuvio.tv.core.assistant.api.PairingRelayException
import com.nuvio.tv.core.assistant.api.PairingRelayPort
import com.nuvio.tv.core.assistant.api.PairingTake
import com.nuvio.tv.core.assistant.api.PairingTelemetryPort
import com.nuvio.tv.core.assistant.api.PairingTicket
import com.nuvio.tv.core.assistant.connection.api.AuthCrypto
import com.nuvio.tv.core.assistant.connection.api.ChatGptCredential
import com.nuvio.tv.core.assistant.connection.api.ChatGptCredentialStore
import com.nuvio.tv.core.assistant.connection.api.JwsSignatureVerifier
import com.nuvio.tv.core.assistant.connection.api.SecureStorageUnavailableException
import com.nuvio.tv.core.assistant.connection.api.SiwcInstallRecord
import com.nuvio.tv.core.assistant.connection.api.SiwcInstallStore
import com.nuvio.tv.core.network.SyncBackendSupabaseProvider
import com.posthog.PostHog
import io.github.jan.supabase.exceptions.RestException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.time.OffsetDateTime
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/*
 * Android TV mechanisms behind the assistant's connection ports. Each is the OS's own facility, never an emulation
 * of another platform's (repo-root CLAUDE.md, "parity is of behaviour"):
 *  - tokens sealed with an AES-256-GCM key held in Android Keystore (the house pattern of ProtectedProfilePreferences),
 *  - SecureRandom / SHA-256 / SHA256withRSA from the JCA,
 *  - the pairing relay over the app's Supabase session.
 */

/**
 * The ChatGPT session on this TV: one record, sealed with a non-exportable Keystore AES-GCM key, stored in its own
 * private SharedPreferences file. No plaintext fallback: if Keystore cannot seal, [save] throws
 * [SecureStorageUnavailableException] and the connection is refused (the TV says so). A record that will not open
 * (the key was lost, e.g. after a restore) is deleted and reads as signed out.
 */
class KeystoreChatGptCredentialStore(context: Context) : ChatGptCredentialStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun load(): ChatGptCredential? = withContext(Dispatchers.IO) {
        val stored = prefs.getString(KEY, null) ?: return@withContext null
        try {
            val parts = stored.split('.', limit = 2)
            require(parts.size == 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, decode(parts[0])))
            cipher.updateAAD(AAD)
            json.decodeFromString(ChatGptCredential.serializer(), cipher.doFinal(decode(parts[1])).toString(Charsets.UTF_8))
        } catch (_: Exception) {
            prefs.edit().remove(KEY).commit()
            null
        }
    }

    override suspend fun save(credential: ChatGptCredential) = withContext(Dispatchers.IO) {
        val sealed = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            cipher.updateAAD(AAD)
            val body = cipher.doFinal(json.encodeToString(ChatGptCredential.serializer(), credential).toByteArray(Charsets.UTF_8))
            "${encode(cipher.iv)}.${encode(body)}"
        } catch (e: Exception) {
            throw SecureStorageUnavailableException("Android Keystore could not seal the session: ${e.javaClass.simpleName}")
        }
        if (!prefs.edit().putString(KEY, sealed).commit()) throw SecureStorageUnavailableException("could not write")
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        prefs.edit().remove(KEY).commit()
        Unit
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    private fun encode(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)

    private companion object {
        const val PREFS = "assistant_chatgpt"
        const val KEY = "session"
        const val ALIAS = "tuvora_assistant_chatgpt"
        val AAD = "tuvora_assistant_chatgpt:session".toByteArray(Charsets.UTF_8)
    }
}

/** The non-secret install record (host id + issued client id): plain private prefs, it survives sign-out. */
class PrefsSiwcInstallStore(context: Context) : SiwcInstallStore {
    private val prefs = context.applicationContext.getSharedPreferences("assistant_install", Context.MODE_PRIVATE)

    override suspend fun read(): SiwcInstallRecord? = withContext(Dispatchers.IO) {
        prefs.getString("host_id", null)?.let { SiwcInstallRecord(it, prefs.getString("client_id", null)) }
    }

    override suspend fun write(record: SiwcInstallRecord) = withContext(Dispatchers.IO) {
        prefs.edit().putString("host_id", record.extAgentHostId).putString("client_id", record.issuedClientId).commit()
        Unit
    }
}

object JcaAuthCrypto : AuthCrypto {
    private val random = SecureRandom()
    override fun secureRandomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)
    override fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
}

/** RS256 = SHA256withRSA over the JWS signing input, with the JWKS key's modulus and exponent. */
object JcaJwsVerifier : JwsSignatureVerifier {
    override fun verifyRs256(signingInput: ByteArray, signature: ByteArray, modulus: ByteArray, exponent: ByteArray): Boolean =
        try {
            val key = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(BigInteger(1, modulus), BigInteger(1, exponent)))
            Signature.getInstance("SHA256withRSA").run {
                initVerify(key)
                update(signingInput)
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
}

/**
 * `assistant_pairing_*` over the app's own Supabase session (nuvio-backend `20261206130000_assistant_pairings.sql`).
 * PostgREST returns a `returns table` RPC as a JSON array of one object; a refusal of `create` arrives as an error
 * whose message is the code string (`too_many_pairings`, …), which becomes [PairingRelayException].
 */
class SupabasePairingRelay(private val supabase: SyncBackendSupabaseProvider) : PairingRelayPort {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun create(tvLabel: String, tvPublicKey: String): Result<PairingTicket> = call {
        val row = firstRow(
            supabase.postgrest.rpc(
                "assistant_pairing_create",
                buildJsonObject {
                    put("p_tv_label", tvLabel)
                    put("p_tv_public_key", tvPublicKey)
                },
            ).data,
        )
        PairingTicket(
            id = row.str("id") ?: error("no id"),
            code = row.str("code") ?: error("no code"),
            expiresAtMs = row.str("expires_at")?.let(::parsePostgresTimestamp) ?: error("no expiry"),
        )
    }

    override suspend fun take(pairingId: String): Result<PairingTake> = call {
        val row = firstRow(supabase.postgrest.rpc("assistant_pairing_take", buildJsonObject { put("p_id", pairingId) }).data)
        PairingTake(status = row.str("status") ?: error("no status"), envelope = row.str("envelope"))
    }

    override suspend fun cancel(pairingId: String): Result<Unit> = call {
        supabase.postgrest.rpc("assistant_pairing_cancel", buildJsonObject { put("p_id", pairingId) })
        Unit
    }

    private suspend fun <T> call(block: suspend () -> T): Result<T> = try {
        Result.success(withContext(Dispatchers.IO) { block() })
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        val code = PairingRelayErrors.codeFor((e as? RestException)?.statusCode, e.message)
        Result.failure(if (code != null) PairingRelayException(code) else e)
    }

    private fun firstRow(body: String): JsonObject = when (val el = json.parseToJsonElement(body)) {
        is JsonArray -> el.firstOrNull() as? JsonObject ?: error("empty answer")
        is JsonObject -> el
        else -> error("unexpected answer")
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}

/** `assistant_connected` {platform, method} (`AssistantConnectedTelemetry`): the connection's PostHog sink. */
object PostHogConnectedTelemetry {
    fun emit(event: String, properties: Map<String, Any>) {
        runCatching { PostHog.capture(event = event, properties = properties) }
    }
}

/** `assistant_tv_pairing` {outcome, surface, seconds}: no ids, no codes, no tokens (PAIRING_CONTRACT 5). */
object PostHogPairingTelemetry : PairingTelemetryPort {
    override fun pairingEnded(outcome: String, seconds: Long) {
        runCatching {
            PostHog.capture(
                event = "assistant_tv_pairing",
                properties = mapOf("outcome" to outcome, "surface" to "android_tv", "seconds" to seconds),
            )
        }
    }
}

/**
 * `timestamptz` as PostgREST sends it (`2026-12-06T10:00:00.123+00:00`), or as psql prints it
 * (`2026-12-06 10:00:00.123+00`), to epoch milliseconds. Null when it is neither.
 */
internal fun parsePostgresTimestamp(text: String): Long? = runCatching {
    var iso = text.trim().replace(' ', 'T')
    if (Regex("""[+-]\d\d$""").containsMatchIn(iso)) iso += ":00"
    OffsetDateTime.parse(iso).toInstant().toEpochMilli()
}.getOrNull()
