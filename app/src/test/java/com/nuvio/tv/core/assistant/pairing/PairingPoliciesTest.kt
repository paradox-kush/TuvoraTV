package com.nuvio.tv.core.assistant.pairing

import com.nuvio.tv.core.assistant.connection.api.ChatGptHandoverRecord
import com.nuvio.tv.core.assistant.connection.internal.Base64Url
import com.nuvio.tv.core.assistant.internal.pairing.PairingCodes
import com.nuvio.tv.core.assistant.internal.pairing.PairingCredentialJson
import com.nuvio.tv.core.assistant.internal.pairing.PairingKeyCheck
import com.nuvio.tv.core.assistant.internal.pairing.PairingLink
import com.nuvio.tv.core.assistant.internal.pairing.PairingWaitDecision
import com.nuvio.tv.core.assistant.internal.pairing.PairingWaitPolicy
import com.nuvio.tv.core.assistant.internal.pairing.TakeStatus
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class PairingPoliciesTest {
    // --- PairingWaitPolicy (§5) ---

    @Test
    fun `polls every 3 s in the first minute then every 5 s`() {
        assertEquals(PairingWaitDecision.PollAfter(3_000), PairingWaitPolicy.next(0, null, 0))
        assertEquals(PairingWaitDecision.PollAfter(3_000), PairingWaitPolicy.next(59_999, TakeStatus.WAITING, 0))
        assertEquals(PairingWaitDecision.PollAfter(5_000), PairingWaitPolicy.next(60_000, TakeStatus.WAITING, 0))
    }

    @Test
    fun `never polls past expiry`() {
        assertEquals(PairingWaitDecision.PollAfter(2_000), PairingWaitPolicy.next(298_000, TakeStatus.WAITING, 0))
        assertEquals(PairingWaitDecision.Expired, PairingWaitPolicy.next(300_000, TakeStatus.WAITING, 0))
        assertEquals(PairingWaitDecision.Expired, PairingWaitPolicy.next(400_000, null, 0))
    }

    @Test
    fun `server answers end the wait`() {
        assertEquals(PairingWaitDecision.Delivered, PairingWaitPolicy.next(10_000, TakeStatus.DELIVERED, 0))
        assertEquals(PairingWaitDecision.Expired, PairingWaitPolicy.next(10_000, TakeStatus.EXPIRED, 0))
        assertEquals(PairingWaitDecision.Expired, PairingWaitPolicy.next(10_000, TakeStatus.NOT_FOUND, 0))
    }

    @Test
    fun `three failures in a row lose touch and are never shown as waiting`() {
        assertEquals(PairingWaitDecision.PollAfter(3_000), PairingWaitPolicy.next(10_000, TakeStatus.FAILED, 2))
        assertEquals(PairingWaitDecision.LostTouch, PairingWaitPolicy.next(10_000, TakeStatus.FAILED, 3))
    }

    @Test
    fun `unknown take status parses as a failure`() {
        assertEquals(TakeStatus.WAITING, TakeStatus.parse("waiting"))
        assertEquals(TakeStatus.DELIVERED, TakeStatus.parse("delivered"))
        assertEquals(TakeStatus.FAILED, TakeStatus.parse("surprise"))
        assertEquals(TakeStatus.FAILED, TakeStatus.parse(null))
    }

    // --- Code alphabet (§2) ---

    @Test
    fun `code alphabet is Crockford base32 without I L O U`() {
        assertEquals(32, PairingCodes.ALPHABET.length)
        assertEquals(32, PairingCodes.ALPHABET.toSet().size)
        listOf('I', 'L', 'O', 'U').forEach { assertFalse("$it", it in PairingCodes.ALPHABET) }
        assertTrue(PairingCodes.isValid("7KQ2"))
        assertFalse(PairingCodes.isValid("7KQ"))
        assertFalse(PairingCodes.isValid("7KQ2X"))
        assertFalse(PairingCodes.isValid("7kq2"))
        assertFalse(PairingCodes.isValid("7KU2"))
    }

    @Test
    fun `typed codes fold to canonical form`() {
        assertEquals("7KQ2", PairingCodes.normalize(" 7k-q2 "))
        assertEquals("1100", PairingCodes.normalize("ilOo"))
        assertNull(PairingCodes.normalize("7KU2"))
        assertNull(PairingCodes.normalize("12345"))
    }

    // --- QR key vs server key (§4) ---

    private val key = PairingGoldenVectors.TV_PUBLIC

    @Test
    fun `QR key must equal the server key`() {
        assertTrue(PairingKeyCheck.qrMatchesServer(key, key))
        assertFalse(PairingKeyCheck.qrMatchesServer(key, PairingGoldenVectors.SIGNER_PUBLIC))
        assertFalse(PairingKeyCheck.qrMatchesServer("garbage", "garbage"))
        assertFalse(PairingKeyCheck.qrMatchesServer(key, key.dropLast(2)))
    }

    @Test
    fun `QR link parses only our link with a uuid and a P-256 key`() {
        val id = PairingGoldenVectors.PAIRING_ID
        assertEquals(PairingLink(id, key), PairingKeyCheck.parseLink("https://tuvora.co/pair?p=$id&k=$key"))
        assertEquals(PairingLink(id, key), PairingKeyCheck.parseLink("https://tuvora.co/pair?k=$key&p=${id.uppercase()}"))
        assertNull(PairingKeyCheck.parseLink("https://evil.example/pair?p=$id&k=$key"))
        assertNull(PairingKeyCheck.parseLink("http://tuvora.co/pair?p=$id&k=$key"))
        assertNull(PairingKeyCheck.parseLink("https://tuvora.co/pair?p=nope&k=$key"))
        assertNull(PairingKeyCheck.parseLink("https://tuvora.co/pair?p=$id&k=${Base64Url.encode(ByteArray(33))}"))
        assertNull(PairingKeyCheck.parseLink("https://tuvora.co/pair?p=$id"))
    }

    // --- Credential record JSON (§3) ---

    private val record = ChatGptHandoverRecord(
        clientId = "oaiapp_123",
        accessToken = "at",
        refreshToken = "rt",
        idToken = "id.tok.en",
        expiresAtEpochSeconds = 1_800_000_000,
        scopes = listOf("openid", "offline_access"),
        email = "a@example.com",
        subject = "sub",
        issuer = "https://auth.openai.com",
    )

    @Test
    fun `credential record round-trips with snake case keys`() {
        val text = PairingCredentialJson.encode(record)
        assertTrue(text, text.startsWith("{\"v\":1,\"client_id\":\"oaiapp_123\",\"access_token\":\"at\""))
        assertTrue(text, "\"issuer\":\"https://auth.openai.com\"" in text)
        assertEquals(record, PairingCredentialJson.decode(text))
    }

    @Test
    fun `credential record keeps nulls null`() {
        val bare = ChatGptHandoverRecord(clientId = "c", accessToken = "a", refreshToken = null, expiresAtEpochSeconds = 1)
        assertEquals(bare, PairingCredentialJson.decode(PairingCredentialJson.encode(bare)))
    }

    @Test
    fun `credential record without required fields or of another version is refused`() {
        assertNull(PairingCredentialJson.decode("{\"v\":1,\"access_token\":\"a\",\"expires_at\":1}"))
        assertNull(PairingCredentialJson.decode("{\"v\":1,\"client_id\":\"c\",\"expires_at\":1}"))
        assertNull(PairingCredentialJson.decode("{\"v\":1,\"client_id\":\"c\",\"access_token\":\"a\"}"))
        assertNull(PairingCredentialJson.decode("{\"v\":2,\"client_id\":\"c\",\"access_token\":\"a\",\"expires_at\":1}"))
        assertNull(PairingCredentialJson.decode("not json"))
    }

    @Test
    fun `credential record ignores unknown keys`() {
        val decoded = PairingCredentialJson.decode("{\"v\":1,\"client_id\":\"c\",\"access_token\":\"a\",\"expires_at\":5,\"future\":true}")
        assertEquals("c", decoded?.clientId)
        assertEquals(5L, decoded?.expiresAtEpochSeconds)
    }
}
