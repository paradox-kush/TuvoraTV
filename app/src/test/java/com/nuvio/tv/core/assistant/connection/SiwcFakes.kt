package com.nuvio.tv.core.assistant.connection

import com.nuvio.tv.core.assistant.connection.api.AuthCrypto
import com.nuvio.tv.core.assistant.connection.api.ChatGptCredential
import com.nuvio.tv.core.assistant.connection.api.ChatGptCredentialStore
import com.nuvio.tv.core.assistant.connection.api.JwsSignatureVerifier
import com.nuvio.tv.core.assistant.connection.api.SecureStorageUnavailableException
import com.nuvio.tv.core.assistant.connection.api.SiwcInstallRecord
import com.nuvio.tv.core.assistant.connection.api.SiwcInstallStore
import com.nuvio.tv.core.assistant.connection.internal.Base64Url
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel

/*
 * Test doubles for the ChatGPT connection. No real tokens anywhere: every "token" is an obviously fake string,
 * and the ID tokens are signed with the literal bytes "good" that [FakeJws] accepts.
 */

/** Deterministic "random" bytes (a counter) and a recognisable non-cryptographic "hash" that records its input. */
internal class FakeCrypto : AuthCrypto {
    private var next = 0
    val hashed = mutableListOf<String>()
    override fun secureRandomBytes(size: Int): ByteArray = ByteArray(size) { (next++).toByte() }
    override fun sha256(data: ByteArray): ByteArray {
        hashed += data.decodeToString()
        return ByteArray(32) { (data.sumOf { b -> b.toInt() } + it).toByte() }
    }
}

/** Accepts exactly the signature bytes "good" made with key "k1"'s modulus. */
internal object FakeJws : JwsSignatureVerifier {
    val MODULUS = byteArrayOf(1, 2, 3)
    override fun verifyRs256(signingInput: ByteArray, signature: ByteArray, modulus: ByteArray, exponent: ByteArray) =
        signature.decodeToString() == "good" && modulus.contentEquals(MODULUS)
}

internal class MemoryCredentialStore(var value: ChatGptCredential? = null, var failSaves: Boolean = false) : ChatGptCredentialStore {
    var saves = 0
    var clears = 0
    override suspend fun load() = value
    override suspend fun save(credential: ChatGptCredential) {
        if (failSaves) throw SecureStorageUnavailableException("test")
        saves++
        value = credential
    }
    override suspend fun clear() {
        clears++
        value = null
    }
}

internal class MemoryInstallStore(var value: SiwcInstallRecord? = null) : SiwcInstallStore {
    override suspend fun read() = value
    override suspend fun write(record: SiwcInstallRecord) { value = record }
}

internal object TestJwt {
    fun make(claimsJson: String, headerJson: String = """{"alg":"RS256","kid":"k1"}""", signature: String = "good"): String =
        listOf(headerJson, claimsJson, signature).joinToString(".") { Base64Url.encode(it.encodeToByteArray()) }

    fun idToken(
        nonce: String,
        aud: String = "oaiapp_test",
        iss: String = ISSUER,
        exp: Long = NOW + 3600,
        email: String = "viewer@example.test",
    ) = make("""{"iss":"$iss","aud":"$aud","exp":$exp,"nonce":"$nonce","sub":"user-1","email":"$email"}""")

    const val ISSUER = "https://auth.openai.com"
    const val NOW = 1_800_000_000L
    val JWKS = """{"keys":[{"kty":"RSA","use":"sig","kid":"k1","n":"${Base64Url.encode(FakeJws.MODULUS)}","e":"AQAB"}]}"""
    val DISCOVERY = """{"issuer":"$ISSUER","jwks_uri":"https://auth.openai.com/jwks","revocation_endpoint":"https://auth.openai.com/revoke"}"""
}

internal fun credential(
    access: String = "access-1",
    refresh: String? = "refresh-1",
    expiresAt: Long = TestJwt.NOW + 3600,
) = ChatGptCredential(
    clientId = "oaiapp_test",
    extAgentHostId = "urn:uuid:00000000-0000-4000-8000-000000000001",
    accessToken = access,
    refreshToken = refresh,
    expiresAtEpochSeconds = expiresAt,
    scopes = listOf("openid", "chatgpt.tokens.use.direct"),
    email = "viewer@example.test",
)

internal fun HttpRequestData.form(): Map<String, String> =
    (body as? FormDataContent)?.formData?.entries()?.associate { it.key to it.value.first() }.orEmpty()

internal fun MockRequestHandleScope.json(text: String, status: HttpStatusCode = HttpStatusCode.OK): HttpResponseData =
    respond(ByteReadChannel(text), status, headersOf(HttpHeaders.ContentType, "application/json"))

internal fun MockRequestHandleScope.sse(text: String): HttpResponseData =
    respond(ByteReadChannel(text), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))

/** SSE fixture helper: one `event:` + `data:` block per JSON payload. */
internal fun sseOf(vararg payloads: String): String = payloads.joinToString("") { p ->
    val type = Regex(""""type"\s*:\s*"([^"]+)"""").find(p)?.groupValues?.get(1)
    (if (type != null) "event: $type\n" else "") + "data: $p\n\n"
}
