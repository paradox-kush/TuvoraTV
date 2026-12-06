package com.nuvio.tv.core.assistant.pairing

import com.nuvio.tv.core.assistant.api.PairingCrypto
import com.nuvio.tv.core.assistant.connection.internal.Base64Url
import com.nuvio.tv.core.assistant.internal.pairing.EnvelopeRefusal
import com.nuvio.tv.core.assistant.internal.pairing.EnvelopeResult
import com.nuvio.tv.core.assistant.internal.pairing.PairingEnvelope
import kotlin.test.assertContentEquals
import org.junit.Assert.assertEquals

/**
 * PAIRING_CONTRACT §3 golden vector. Computed 2026-12-06 with an independent reference (JDK 17 JCA: `ECDH` on
 * secp256r1, `HmacSHA256`, `AES/GCM/NoPadding`, public points from plain BigInteger scalar multiplication; the two
 * ECDH directions agreed). The HKDF used there reproduces RFC 5869 test case A.1 exactly.
 *
 * NuvioTV carries the same numbers in its own JUnit test; Apple TV checks them through tvosCore.
 */
object PairingGoldenVectors {
    const val TV_PRIVATE_HEX = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
    const val SIGNER_PRIVATE_HEX = "2122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f40"
    const val TV_PUBLIC = "BFFcPW6545a5BNP-yn9U_c0MwemXvzddylFa0KbDtANfRTa-OlDzGPv5pUdZAqIhUCvvDVfgjFOyzApW8X2fk1Q"
    const val SIGNER_PUBLIC = "BB8UAUa_sbJR-E9N2-DUzc_Xev2YSpUg41eUAh-DErue7JlaCLH6dwTfPcwLUKlmUmP7dxH5X5-KRJxQluR8iSs"
    const val SHARED_HEX = "4fe243908f378aa1c2a69538822e6ed908c3225d8692575507c649901245150a"
    const val KEY_HEX = "80a4a51b36de52010f7ccbe0d1a493fb1570e8b6497eed12e9a19bb07237b0f3"
    const val PAIRING_ID = "00112233-4455-6677-8899-aabbccddeeff"
    const val NONCE_HEX = "a0a1a2a3a4a5a6a7a8a9aaab"
    const val PLAINTEXT = "{\"hello\":\"tv\",\"n\":1}"
    const val ENVELOPE_JSON = "{\"v\":1,\"epk\":\"$SIGNER_PUBLIC\",\"n\":\"oKGio6Slpqeoqaqr\"," +
        "\"ct\":\"VSIAGqYrH5H4MdW7fsOMKmKz73f6tuGnygqWd-1PGkDg4P0_\"}"
    const val ENVELOPE = "eyJ2IjoxLCJlcGsiOiJCQjhVQVVhX3NiSlItRTlOMi1EVXpjX1hldjJZU3BVZzQxZVVBaC1ERXJ1ZTdKbGFDTEg2ZHdUZlBjd0xVS2xtVW1QN2R4SDVYNS1LUkp4UWx1UjhpU3MiLCJuIjoib0tHaW82U2xwcWVvcWFxciIsImN0IjoiVlNJQUdxWXJINUg0TWRXN2ZzT01LbUt6NzNmNnR1R255Z3FXZC0xUEdrRGc0UDBfIn0"

    // RFC 5869 Appendix A.1.
    const val RFC5869_IKM_HEX = "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"
    const val RFC5869_SALT_HEX = "000102030405060708090a0b0c"
    const val RFC5869_INFO_HEX = "f0f1f2f3f4f5f6f7f8f9"
    const val RFC5869_OKM_HEX = "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/**
 * The golden-vector conformance check for a REAL [PairingCrypto]. Not run in commonTest (there is no real
 * implementation here): each platform's own test calls [checkAll] with its implementation —
 * Android/Desktop (JVM) in androidHostTest/desktopTest, iOS in iosTest, Apple TV in tvosCore's tests.
 * A plain object, not an abstract test class, so it behaves the same on JVM and Kotlin/Native runners.
 */
object PairingCryptoConformance {
    fun checkAll(crypto: PairingCrypto) {
        val v = PairingGoldenVectors
        val tv = crypto.importKeyPair(v.hex(v.TV_PRIVATE_HEX))
        val signer = crypto.importKeyPair(v.hex(v.SIGNER_PRIVATE_HEX))
        assertEquals("TV public point from scalar", v.TV_PUBLIC, Base64Url.encode(tv.publicKey))
        assertEquals("signer public point from scalar", v.SIGNER_PUBLIC, Base64Url.encode(signer.publicKey))

        assertContentEquals(v.hex(v.SHARED_HEX), crypto.agree(signer, tv.publicKey), "ECDH signer side")
        assertContentEquals(v.hex(v.SHARED_HEX), crypto.agree(tv, signer.publicKey), "ECDH TV side")

        val okm = PairingEnvelope.hkdfSha256(crypto, v.hex(v.RFC5869_IKM_HEX), v.hex(v.RFC5869_SALT_HEX), v.hex(v.RFC5869_INFO_HEX), 42)
        assertContentEquals(v.hex(v.RFC5869_OKM_HEX), okm, "HKDF RFC 5869 A.1")
        assertContentEquals(
            v.hex(v.KEY_HEX),
            PairingEnvelope.deriveKey(crypto, tv, signer.publicKey, PairingEnvelope.idBytes(v.PAIRING_ID)!!),
            "pairing key",
        )

        val sealed = PairingEnvelope.seal(crypto, v.TV_PUBLIC, v.PAIRING_ID, v.PLAINTEXT, signerKey = signer, nonce = v.hex(v.NONCE_HEX))
        assertEquals("seal reproduces the golden envelope byte for byte", EnvelopeResult.Ok(v.ENVELOPE), sealed)
        assertEquals("envelope JSON shape", v.ENVELOPE_JSON, Base64Url.decode(v.ENVELOPE)!!.decodeToString())
        assertEquals("TV opens it", EnvelopeResult.Ok(v.PLAINTEXT), PairingEnvelope.open(crypto, tv, v.PAIRING_ID, v.ENVELOPE))

        // Wrong AAD (another pairing id), wrong key and tampered ciphertext are all refused.
        assertEquals(
            "wrong pairing id", EnvelopeResult.Refused(EnvelopeRefusal.AUTH_FAILED), PairingEnvelope.open(crypto, tv, "00112233-4455-6677-8899-aabbccddeef0", v.ENVELOPE))
        assertEquals(
            "wrong TV key", EnvelopeResult.Refused(EnvelopeRefusal.AUTH_FAILED), PairingEnvelope.open(crypto, crypto.generateKeyPair(), v.PAIRING_ID, v.ENVELOPE))
        val tampered = v.ENVELOPE_JSON.replace("\"ct\":\"V", "\"ct\":\"W")
        assertEquals(
            "tampered ciphertext", EnvelopeResult.Refused(EnvelopeRefusal.AUTH_FAILED), PairingEnvelope.open(crypto, tv, v.PAIRING_ID, Base64Url.encode(tampered.encodeToByteArray())))
        // An off-curve peer point is refused, never thrown.
        val offCurve = v.hex(v.SHARED_HEX).let { byteArrayOf(0x04) + it + it }
        assertEquals("off-curve point", null, crypto.agree(tv, offCurve))
    }
}
