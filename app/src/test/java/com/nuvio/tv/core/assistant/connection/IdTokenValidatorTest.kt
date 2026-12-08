package com.nuvio.tv.core.assistant.connection

import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.internal.IdTokenFacts
import com.nuvio.tv.core.assistant.connection.internal.IdTokenValidator
import com.nuvio.tv.core.assistant.connection.internal.Jwk
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class IdTokenValidatorTest {
    private val validator = IdTokenValidator(FakeJws)
    private val keys = Jwk.parseSet(Json.parseToJsonElement(TestJwt.JWKS))

    private fun check(token: String?, nonce: String = "N1", client: String = "oaiapp_test") =
        validator.validate(token, nonce, client, TestJwt.ISSUER, keys, TestJwt.NOW)

    @Test
    fun aGoodTokenYieldsItsFacts() {
        val (facts, error) = check(TestJwt.idToken(nonce = "N1"))
        assertNull(error)
        assertEquals(IdTokenFacts("viewer@example.test", "user-1", TestJwt.ISSUER), facts)
    }

    @Test
    fun aBadNonceIsRejected() {
        assertEquals(ConnectionError.SignIn.NonceMismatch, check(TestJwt.idToken(nonce = "OTHER")).second)
    }

    @Test
    fun anotherAudienceIsRejectedButAnAudienceArrayContainingOursIsAccepted() {
        assertEquals(ConnectionError.SignIn.AudienceMismatch, check(TestJwt.idToken(nonce = "N1", aud = "oaiapp_other")).second)
        val arrayAud = TestJwt.make("""{"iss":"${TestJwt.ISSUER}","aud":["x","oaiapp_test"],"exp":${TestJwt.NOW + 60},"nonce":"N1"}""")
        assertNull(check(arrayAud).second)
    }

    @Test
    fun anotherIssuerOrAnExpiredTokenIsRejected() {
        assertEquals(ConnectionError.SignIn.IssuerMismatch, check(TestJwt.idToken(nonce = "N1", iss = "https://evil.example")).second)
        assertEquals(ConnectionError.SignIn.IdTokenExpired, check(TestJwt.idToken(nonce = "N1", exp = TestJwt.NOW - 3600)).second)
    }

    @Test
    fun theSignatureIsCheckedBeforeAnyClaimIsBelieved() {
        val forged = TestJwt.make("""{"iss":"${TestJwt.ISSUER}","aud":"oaiapp_test","exp":${TestJwt.NOW + 60},"nonce":"N1"}""", signature = "bad")
        assertEquals(ConnectionError.SignIn.SignatureInvalid("signature"), check(forged).second)
        val none = TestJwt.make("""{"nonce":"N1"}""", headerJson = """{"alg":"none"}""")
        assertEquals(ConnectionError.SignIn.SignatureInvalid("alg"), check(none).second)
        val otherKid = TestJwt.make("""{"nonce":"N1"}""", headerJson = """{"alg":"RS256","kid":"k9"}""")
        assertEquals(ConnectionError.SignIn.SignatureInvalid("no matching key"), check(otherKid).second)
    }

    @Test
    fun aMissingOrMalformedTokenIsReported() {
        assertEquals(ConnectionError.SignIn.MissingIdToken, check(null).second)
        assertEquals(ConnectionError.SignIn.MissingIdToken, check("not-a-jwt").second)
    }

    @Test
    fun aReadableAccessTokenMustBeForTheApiAndOurClient() {
        assertTrue("opaque tokens are not ours to judge", validator.accessTokenAudienceOk("opaque-token", "oaiapp_test"))
        assertTrue(validator.accessTokenAudienceOk(TestJwt.make("""{"aud":"https://api.openai.com/v1","client_id":"oaiapp_test"}"""), "oaiapp_test"))
        assertFalse(validator.accessTokenAudienceOk(TestJwt.make("""{"aud":"https://other.example"}"""), "oaiapp_test"))
        assertFalse(validator.accessTokenAudienceOk(TestJwt.make("""{"aud":"https://api.openai.com/v1","client_id":"oaiapp_x"}"""), "oaiapp_test"))
    }

    @Test
    fun theJwksKeepsOnlyRsaSigningKeys() {
        val set = Jwk.parseSet(Json.parseToJsonElement("""{"keys":[{"kty":"EC","kid":"e"},{"kty":"RSA","use":"enc","n":"AQ","e":"AQAB"},{"kty":"RSA","kid":"r","n":"AQ","e":"AQAB"}]}"""))
        assertEquals(listOf("r"), set.map { it.kid })
    }
}
