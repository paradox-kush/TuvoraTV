package com.nuvio.tv.core.assistant.pairing

import com.nuvio.tv.core.assistant.api.PairingKeyPair
import com.nuvio.tv.core.assistant.connection.internal.Base64Url
import com.nuvio.tv.core.assistant.internal.pairing.EnvelopeResult
import com.nuvio.tv.core.assistant.internal.pairing.PairingEnvelope
import com.nuvio.tv.core.assistant.platform.JcaPairingCrypto
import java.math.BigInteger
import java.security.KeyFactory
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The TV's real crypto (JCA) against the PAIRING_CONTRACT 3 golden vector shared with NuvioMobile, Desktop and
 * Apple TV ([PairingCryptoConformance], hand-ported from the KMP test). Runs on the JVM's SunEC / SunJCE, the same
 * standard algorithm names the Android providers implement.
 */
class JcaPairingCryptoTest {

    /** Adds the test-only scalar import: public point by plain affine double-and-add (never used in production). */
    private class VectorCrypto : JcaPairingCrypto() {
        override fun importKeyPair(privateScalar: ByteArray): PairingKeyPair {
            val d = BigInteger(1, privateScalar)
            val private = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(d, params))
            return PairingKeyPair(encodePoint(multiply(d, params.generator)), private)
        }

        private fun multiply(k: BigInteger, g: ECPoint): ECPoint {
            var result: ECPoint = ECPoint.POINT_INFINITY
            var addend = g
            for (i in 0 until k.bitLength()) {
                if (k.testBit(i)) result = add(result, addend)
                addend = add(addend, addend)
            }
            return result
        }

        private fun add(a: ECPoint, b: ECPoint): ECPoint {
            if (a == ECPoint.POINT_INFINITY) return b
            if (b == ECPoint.POINT_INFINITY) return a
            val p = P
            if (a.affineX == b.affineX && (a.affineY + b.affineY).mod(p) == BigInteger.ZERO) return ECPoint.POINT_INFINITY
            val lambda = if (a == b) {
                a.affineX.pow(2).multiply(BigInteger.valueOf(3)).subtract(BigInteger.valueOf(3))
                    .multiply(a.affineY.shiftLeft(1).modInverse(p)).mod(p)
            } else {
                (b.affineY - a.affineY).multiply((b.affineX - a.affineX).modInverse(p)).mod(p)
            }
            val x = (lambda.pow(2) - a.affineX - b.affineX).mod(p)
            val y = (lambda.multiply(a.affineX - x) - a.affineY).mod(p)
            return ECPoint(x, y)
        }
    }

    @Test
    fun `JCA reproduces the shared golden vector`() {
        PairingCryptoConformance.checkAll(VectorCrypto())
    }

    @Test
    fun `a fresh key pair round-trips an envelope with the production class`() {
        val crypto = JcaPairingCrypto()
        val tv = crypto.generateKeyPair()
        val id = "00112233-4455-6677-8899-aabbccddeeff"
        val sealed = PairingEnvelope.seal(crypto, Base64Url.encode(tv.publicKey), id, "{\"v\":1}")
        val envelope = (sealed as EnvelopeResult.Ok).value
        assertEquals("the TV opens what was sealed to it", EnvelopeResult.Ok("{\"v\":1}"), PairingEnvelope.open(crypto, tv, id, envelope))
        assertEquals("65-byte uncompressed point", 65, tv.publicKey.size)
    }

    @Test
    fun `a point off the curve is refused before the provider sees it`() {
        val crypto = JcaPairingCrypto()
        val tv = crypto.generateKeyPair()
        val bogus = byteArrayOf(0x04) + ByteArray(32) { 1 } + ByteArray(32) { 2 }
        assertNull("off-curve point", crypto.agree(tv, bogus))
        assertNull("compressed point", crypto.agree(tv, byteArrayOf(0x02) + ByteArray(32) { 1 }))
    }

    @Test
    fun `production refuses the test-only scalar import`() {
        val refused = runCatching { JcaPairingCrypto().importKeyPair(ByteArray(32)) }.exceptionOrNull()
        assertEquals("never a silent fake", UnsupportedOperationException::class.java, refused?.javaClass)
    }

    private companion object {
        val P: BigInteger = JcaPairingCrypto.P
    }
}
