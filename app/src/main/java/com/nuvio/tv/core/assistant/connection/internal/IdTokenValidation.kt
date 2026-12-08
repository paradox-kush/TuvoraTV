package com.nuvio.tv.core.assistant.connection.internal

import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.JwsSignatureVerifier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** A JWT split into its parts. Decoding only; trust comes from [IdTokenValidator]. */
internal class Jwt private constructor(
    val header: JsonObject,
    val claims: JsonObject,
    val signingInput: ByteArray,
    val signature: ByteArray,
) {
    fun claim(name: String): String? = (claims[name] as? JsonPrimitive)?.contentOrNull
    fun longClaim(name: String): Long? = (claims[name] as? JsonPrimitive)?.longOrNull

    /** `aud` may be a string or an array (RFC 7519). */
    fun audiences(): List<String> = when (val aud = claims["aud"]) {
        is JsonPrimitive -> listOfNotNull(aud.contentOrNull)
        is JsonArray -> aud.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        else -> emptyList()
    }

    override fun toString() = "Jwt(<redacted>)"

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(token: String): Jwt? {
            val parts = token.split('.')
            if (parts.size != 3) return null
            val header = decodeObject(parts[0]) ?: return null
            val claims = decodeObject(parts[1]) ?: return null
            val sig = Base64Url.decode(parts[2]) ?: return null
            return Jwt(header, claims, "${parts[0]}.${parts[1]}".encodeToByteArray(), sig)
        }

        private fun decodeObject(part: String): JsonObject? = runCatching {
            val bytes = Base64Url.decode(part) ?: return null
            json.parseToJsonElement(bytes.decodeToString()).jsonObject
        }.getOrNull()
    }
}

/** One RSA key from the JWKS. */
internal data class Jwk(val kid: String?, val modulus: ByteArray, val exponent: ByteArray) {
    override fun equals(other: Any?) = other is Jwk && kid == other.kid && modulus.contentEquals(other.modulus) && exponent.contentEquals(other.exponent)
    override fun hashCode() = (kid?.hashCode() ?: 0) * 31 + modulus.contentHashCode()

    companion object {
        fun parseSet(jwks: JsonElement): List<Jwk> = runCatching {
            (jwks.jsonObject["keys"] as? JsonArray).orEmpty().mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                if ((o["kty"] as? JsonPrimitive)?.contentOrNull != "RSA") return@mapNotNull null
                val use = (o["use"] as? JsonPrimitive)?.contentOrNull
                if (use != null && use != "sig") return@mapNotNull null
                val n = (o["n"] as? JsonPrimitive)?.contentOrNull?.let(Base64Url::decode) ?: return@mapNotNull null
                val e = (o["e"] as? JsonPrimitive)?.contentOrNull?.let(Base64Url::decode) ?: return@mapNotNull null
                Jwk((o["kid"] as? JsonPrimitive)?.contentOrNull, n, e)
            }
        }.getOrDefault(emptyList())
    }
}

/** What the sign-in learns from a verified ID token. */
internal data class IdTokenFacts(val email: String?, val subject: String?, val issuer: String?)

/**
 * The ID-token checks OpenAI's sign-in page requires: signature against the published JWKS (RS256), issuer,
 * audience = the issued client id, not expired, and our nonce. Plus the plan scope on the grant — "a valid ID token
 * alone does not authorize ChatGPT plan usage".
 */
internal class IdTokenValidator(
    private val verifier: JwsSignatureVerifier,
    private val clockSkewSeconds: Long = 300,
) {
    fun validate(
        idToken: String?,
        /** Null only for a handed-over record: the nonce was the signer's attempt (TV pairing). */
        expectedNonce: String?,
        clientId: String,
        expectedIssuer: String,
        keys: List<Jwk>,
        nowEpochSeconds: Long,
    ): Pair<IdTokenFacts?, ConnectionError.SignIn?> {
        val jwt = idToken?.let(Jwt::parse) ?: return null to ConnectionError.SignIn.MissingIdToken
        val alg = (jwt.header["alg"] as? JsonPrimitive)?.contentOrNull
        if (alg != "RS256") return null to ConnectionError.SignIn.SignatureInvalid("alg")
        val kid = (jwt.header["kid"] as? JsonPrimitive)?.contentOrNull
        val candidates = if (kid != null) keys.filter { it.kid == kid } else keys
        if (candidates.isEmpty()) return null to ConnectionError.SignIn.SignatureInvalid("no matching key")
        if (candidates.none { verifier.verifyRs256(jwt.signingInput, jwt.signature, it.modulus, it.exponent) }) {
            return null to ConnectionError.SignIn.SignatureInvalid("signature")
        }
        if (jwt.claim("iss") != expectedIssuer) return null to ConnectionError.SignIn.IssuerMismatch
        if (clientId !in jwt.audiences()) return null to ConnectionError.SignIn.AudienceMismatch
        val exp = jwt.longClaim("exp") ?: return null to ConnectionError.SignIn.IdTokenExpired
        if (exp + clockSkewSeconds < nowEpochSeconds) return null to ConnectionError.SignIn.IdTokenExpired
        val nonce = jwt.claim("nonce")
        if (expectedNonce != null && (nonce == null || !CallbackValidator.constantTimeEquals(nonce, expectedNonce))) {
            return null to ConnectionError.SignIn.NonceMismatch
        }
        return IdTokenFacts(jwt.claim("email"), jwt.claim("sub"), jwt.claim("iss")) to null
    }

    /**
     * The access token is opaque to us by contract; when it IS a readable JWT, its `aud` must name the API
     * resource (probe: `aud = https://api.openai.com/v1`) and any `client_id` claim must be ours.
     */
    fun accessTokenAudienceOk(accessToken: String, clientId: String): Boolean {
        val jwt = Jwt.parse(accessToken) ?: return true
        val aud = jwt.audiences()
        if (aud.isNotEmpty() && Siwc.RESOURCE !in aud) return false
        val cid = jwt.claim("client_id")
        return cid == null || cid == clientId
    }
}
