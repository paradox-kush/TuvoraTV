package com.nuvio.tv.core.assistant.internal.pairing

import com.nuvio.tv.core.assistant.api.PairingCrypto
import com.nuvio.tv.core.assistant.api.PairingKeyPair
import com.nuvio.tv.core.assistant.connection.internal.Base64Url
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal sealed interface EnvelopeResult<out T> {
    data class Ok<T>(val value: T) : EnvelopeResult<T>
    data class Refused(val reason: EnvelopeRefusal) : EnvelopeResult<Nothing>
}

internal enum class EnvelopeRefusal { BAD_PAIRING_ID, BAD_PUBLIC_KEY, TOO_LARGE, MALFORMED, UNSUPPORTED_VERSION, AUTH_FAILED }

/**
 * The pairing envelope (PAIRING_CONTRACT §3): ECDH P-256 → HKDF-SHA256 (salt = pairing id bytes, info =
 * `tuvora-tv-pairing.v1`, 32 bytes) → AES-256-GCM (12-byte nonce, AAD = `tuvora-tv-pairing.v1|<pairing id>`).
 * The envelope is base64url of the UTF-8 JSON `{"v":1,"epk":…,"n":…,"ct":…}` in exactly that key order.
 * Pure: every primitive comes from the [PairingCrypto] port.
 */
internal object PairingEnvelope {
    const val VERSION = 1
    const val INFO = "tuvora-tv-pairing.v1"
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    /** The relay refuses more than 16 KiB (`invalid_envelope`). */
    const val MAX_ENVELOPE_CHARS = 16 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    /** Signer side: seal [plaintext] to the TV's public key (base64url). One fresh ephemeral key pair per delivery. */
    fun seal(
        crypto: PairingCrypto,
        tvPublicKey: String,
        pairingId: String,
        plaintext: String,
        signerKey: PairingKeyPair = crypto.generateKeyPair(),
        nonce: ByteArray = crypto.randomBytes(NONCE_BYTES),
    ): EnvelopeResult<String> {
        val id = idBytes(pairingId) ?: return EnvelopeResult.Refused(EnvelopeRefusal.BAD_PAIRING_ID)
        val tvKey = PairingKeyCheck.decodePublicKey(tvPublicKey) ?: return EnvelopeResult.Refused(EnvelopeRefusal.BAD_PUBLIC_KEY)
        if (nonce.size != NONCE_BYTES) return EnvelopeResult.Refused(EnvelopeRefusal.MALFORMED)
        val key = deriveKey(crypto, signerKey, tvKey, id) ?: return EnvelopeResult.Refused(EnvelopeRefusal.BAD_PUBLIC_KEY)
        val ct = crypto.aesGcmSeal(key, nonce, aad(pairingId), plaintext.encodeToByteArray())
        val inner = "{\"v\":$VERSION,\"epk\":\"${Base64Url.encode(signerKey.publicKey)}\"," +
            "\"n\":\"${Base64Url.encode(nonce)}\",\"ct\":\"${Base64Url.encode(ct)}\"}"
        val envelope = Base64Url.encode(inner.encodeToByteArray())
        if (envelope.length > MAX_ENVELOPE_CHARS) return EnvelopeResult.Refused(EnvelopeRefusal.TOO_LARGE)
        return EnvelopeResult.Ok(envelope)
    }

    /** TV side: open [envelope] with the TV's own key pair. Any failure refuses; nothing partial is returned. */
    fun open(crypto: PairingCrypto, tvKey: PairingKeyPair, pairingId: String, envelope: String): EnvelopeResult<String> {
        val id = idBytes(pairingId) ?: return EnvelopeResult.Refused(EnvelopeRefusal.BAD_PAIRING_ID)
        if (envelope.length > MAX_ENVELOPE_CHARS) return EnvelopeResult.Refused(EnvelopeRefusal.TOO_LARGE)
        val raw = Base64Url.decode(envelope)?.decodeToString() ?: return EnvelopeResult.Refused(EnvelopeRefusal.MALFORMED)
        val obj: JsonObject = try {
            json.parseToJsonElement(raw).jsonObject
        } catch (_: Exception) {
            return EnvelopeResult.Refused(EnvelopeRefusal.MALFORMED)
        }
        val v = obj["v"]?.jsonPrimitive?.intOrNull ?: return EnvelopeResult.Refused(EnvelopeRefusal.MALFORMED)
        if (v != VERSION) return EnvelopeResult.Refused(EnvelopeRefusal.UNSUPPORTED_VERSION)
        val epk = obj["epk"]?.jsonPrimitive?.contentOrNull?.let(PairingKeyCheck::decodePublicKey)
            ?: return EnvelopeResult.Refused(EnvelopeRefusal.BAD_PUBLIC_KEY)
        val nonce = obj["n"]?.jsonPrimitive?.contentOrNull?.let(Base64Url::decode)?.takeIf { it.size == NONCE_BYTES }
            ?: return EnvelopeResult.Refused(EnvelopeRefusal.MALFORMED)
        val ct = obj["ct"]?.jsonPrimitive?.contentOrNull?.let(Base64Url::decode)?.takeIf { it.size >= TAG_BYTES }
            ?: return EnvelopeResult.Refused(EnvelopeRefusal.MALFORMED)
        val key = deriveKey(crypto, tvKey, epk, id) ?: return EnvelopeResult.Refused(EnvelopeRefusal.BAD_PUBLIC_KEY)
        val plain = crypto.aesGcmOpen(key, nonce, aad(pairingId), ct) ?: return EnvelopeResult.Refused(EnvelopeRefusal.AUTH_FAILED)
        return EnvelopeResult.Ok(plain.decodeToString())
    }

    /** HKDF-SHA256 (RFC 5869) over the ECDH secret; salt is the 16 pairing-id bytes. */
    internal fun deriveKey(crypto: PairingCrypto, own: PairingKeyPair, peerPublic: ByteArray, salt: ByteArray): ByteArray? {
        val shared = crypto.agree(own, peerPublic) ?: return null
        return hkdfSha256(crypto, shared, salt, INFO.encodeToByteArray(), 32)
    }

    internal fun hkdfSha256(crypto: PairingCrypto, ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = crypto.hmacSha256(salt, ikm)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            previous = crypto.hmacSha256(prk, previous + info + byteArrayOf(counter.toByte()))
            val n = minOf(previous.size, length - written)
            previous.copyInto(out, written, 0, n)
            written += n
            counter++
        }
        return out
    }

    private fun aad(pairingId: String): ByteArray = "$INFO|${pairingId.lowercase()}".encodeToByteArray()

    /** The 16 bytes of the uuid text, or null when it is not a uuid. */
    internal fun idBytes(pairingId: String): ByteArray? {
        if (!PairingKeyCheck.isPairingId(pairingId)) return null
        val hex = pairingId.replace("-", "")
        return ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
