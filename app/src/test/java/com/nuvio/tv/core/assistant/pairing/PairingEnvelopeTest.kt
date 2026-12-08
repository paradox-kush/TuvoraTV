package com.nuvio.tv.core.assistant.pairing

import com.nuvio.tv.core.assistant.connection.internal.Base64Url
import com.nuvio.tv.core.assistant.internal.pairing.EnvelopeRefusal
import com.nuvio.tv.core.assistant.internal.pairing.EnvelopeResult
import com.nuvio.tv.core.assistant.internal.pairing.PairingEnvelope
import org.junit.Test
import org.junit.Assert.assertEquals
import kotlin.test.assertIs
import org.junit.Assert.assertTrue

class PairingEnvelopeTest {
    private val crypto = FakePairingCrypto()
    private val id = PairingGoldenVectors.PAIRING_ID
    private val tv = crypto.generateKeyPair()
    private val tvPublic = Base64Url.encode(tv.publicKey)

    private fun sealOk(plain: String = "secret record"): String {
        val r = PairingEnvelope.seal(crypto, tvPublic, id, plain)
        assertIs<EnvelopeResult.Ok<String>>(r)
        return r.value
    }

    @Test
    fun `seal then open returns the plaintext`() {
        assertEquals(EnvelopeResult.Ok("secret record"), PairingEnvelope.open(crypto, tv, id, sealOk()))
    }

    @Test
    fun `envelope is base64url JSON with keys in contract order`() {
        val json = Base64Url.decode(sealOk())!!.decodeToString()
        assertTrue(json, json.startsWith("{\"v\":1,\"epk\":\""))
        assertTrue(json, json.indexOf("\"epk\"") < json.indexOf("\"n\"") && json.indexOf("\"n\"") < json.indexOf("\"ct\""))
        assertTrue("no plaintext in the envelope", !json.contains("secret"))
    }

    @Test
    fun `wrong pairing id is refused as an auth failure`() {
        val other = "00112233-4455-6677-8899-aabbccddeef0"
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.AUTH_FAILED), PairingEnvelope.open(crypto, tv, other, sealOk()))
    }

    @Test
    fun `wrong TV key is refused`() {
        val stranger = crypto.generateKeyPair()
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.AUTH_FAILED), PairingEnvelope.open(crypto, stranger, id, sealOk()))
    }

    @Test
    fun `tampered ciphertext is refused`() {
        val json = Base64Url.decode(sealOk())!!.decodeToString()
        val ct = json.substringAfter("\"ct\":\"").substringBefore('"')
        val flipped = (if (ct[0] == 'A') 'B' else 'A') + ct.drop(1)
        val tampered = Base64Url.encode(json.replace(ct, flipped).encodeToByteArray())
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.AUTH_FAILED), PairingEnvelope.open(crypto, tv, id, tampered))
    }

    @Test
    fun `unknown version malformed JSON and bad ids are refused`() {
        val v2 = Base64Url.encode(Base64Url.decode(sealOk())!!.decodeToString().replace("{\"v\":1", "{\"v\":2").encodeToByteArray())
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.UNSUPPORTED_VERSION), PairingEnvelope.open(crypto, tv, id, v2))
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.MALFORMED), PairingEnvelope.open(crypto, tv, id, Base64Url.encode("not json".encodeToByteArray())))
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.MALFORMED), PairingEnvelope.open(crypto, tv, id, "!!!"))
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.BAD_PAIRING_ID), PairingEnvelope.open(crypto, tv, "abc", sealOk()))
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.BAD_PAIRING_ID), PairingEnvelope.seal(crypto, tvPublic, "abc", "x"))
    }

    @Test
    fun `a TV key that is not an uncompressed P-256 point is refused before sealing`() {
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.BAD_PUBLIC_KEY), PairingEnvelope.seal(crypto, "AAAA", id, "x"))
        val compressed = Base64Url.encode(byteArrayOf(0x02) + ByteArray(64))
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.BAD_PUBLIC_KEY), PairingEnvelope.seal(crypto, compressed, id, "x"))
    }

    @Test
    fun `an envelope over 16 KiB is refused`() {
        assertEquals(EnvelopeResult.Refused(EnvelopeRefusal.TOO_LARGE), PairingEnvelope.seal(crypto, tvPublic, id, "x".repeat(16 * 1024)))
    }

    @Test
    fun `pairing id bytes are the uuid bytes`() {
        assertEquals(
            PairingGoldenVectors.hex("00112233445566778899aabbccddeeff").toList(),
            PairingEnvelope.idBytes(PairingGoldenVectors.PAIRING_ID)!!.toList())
    }

    @Test
    fun `golden envelope decodes to the documented JSON`() {
        assertEquals(PairingGoldenVectors.ENVELOPE_JSON, Base64Url.decode(PairingGoldenVectors.ENVELOPE)!!.decodeToString())
    }
}
