package com.nuvio.tv.core.assistant.platform

import com.nuvio.tv.core.assistant.api.PairingCrypto
import com.nuvio.tv.core.assistant.api.PairingKeyPair
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Android TV's [PairingCrypto]: the platform's own JCA providers, nothing hand-rolled (PAIRING_CONTRACT 3).
 * Verified against developer.android.com reference tables on 2026-12-06, all below NuvioTV's minSdk 24:
 * `KeyPairGenerator` "EC" 11+, `KeyFactory` "EC" 11+, `KeyAgreement` "ECDH" 11+, `Mac` "HmacSHA256" 1+,
 * `Cipher` "AES/GCM/NoPadding" 10+.
 *
 * The TV's key pair is ephemeral and in memory only, one per code: Android Keystore can only hold an ECDH key from
 * API 31 (`PURPOSE_AGREE_KEY`), and the contract wants a throwaway key anyway. The credential it unlocks is what goes
 * into Keystore-backed storage ([KeystoreChatGptCredentialStore]).
 *
 * The same code runs in JVM unit tests (SunEC / SunJCE), where [PairingCryptoConformance] checks it against the
 * shared golden vector.
 */
open class JcaPairingCrypto(private val random: SecureRandom = SecureRandom()) : PairingCrypto {

    protected val params: ECParameterSpec by lazy {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE))
        (generator.generateKeyPair().public as ECPublicKey).params
    }

    override fun generateKeyPair(): PairingKeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE), random)
        val pair = generator.generateKeyPair()
        return PairingKeyPair(encodePoint((pair.public as ECPublicKey).w), pair.private)
    }

    /**
     * For golden vectors only. Deriving a public point from a raw scalar is not something JCA offers, and production
     * never needs it (keys come from [generateKeyPair]), so this build refuses; the JVM test subclass provides it.
     */
    override fun importKeyPair(privateScalar: ByteArray): PairingKeyPair =
        throw UnsupportedOperationException("importKeyPair is for golden-vector tests only")

    override fun agree(own: PairingKeyPair, peerPublicKey: ByteArray): ByteArray? {
        val point = decodePoint(peerPublicKey) ?: return null
        return try {
            val peer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
            KeyAgreement.getInstance("ECDH").run {
                init(own.handle as PrivateKey)
                doPhase(peer, true)
                generateSecret()
            }
        } catch (_: Exception) {
            null // a provider that rejects the point: refused, never thrown
        }
    }

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            // RFC 2104: an empty key is a key of zero bytes; SecretKeySpec refuses an empty array, so pad to one block.
            init(SecretKeySpec(if (key.isEmpty()) ByteArray(64) else key, "HmacSHA256"))
            doFinal(data)
        }

    override fun aesGcmSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(aad)
            doFinal(plaintext)
        }

    override fun aesGcmOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? = try {
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(aad)
            doFinal(sealed)
        }
    } catch (_: AEADBadTagException) {
        null
    } catch (_: java.security.GeneralSecurityException) {
        null
    }

    override fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    /** `0x04 ‖ X ‖ Y`, each coordinate 32 bytes big-endian. */
    protected fun encodePoint(w: ECPoint): ByteArray = byteArrayOf(0x04) + fixed32(w.affineX) + fixed32(w.affineY)

    /**
     * An uncompressed point that lies on P-256, or null. The on-curve check is done here on public data
     * (y² = x³ − 3x + b mod p), so a provider that would accept an invalid point (an invalid-curve attack) never sees it.
     */
    private fun decodePoint(bytes: ByteArray): ECPoint? {
        if (bytes.size != 65 || bytes[0] != 0x04.toByte()) return null
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        if (x >= P || y >= P) return null
        val left = y.multiply(y).mod(P)
        val right = x.pow(3).subtract(x.multiply(THREE)).add(B).mod(P)
        if (left != right) return null
        return ECPoint(x, y)
    }

    private fun fixed32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }

    companion object {
        const val CURVE = "secp256r1"
        const val TAG_BITS = 128

        /** P-256 domain parameters (FIPS 186-4 D.1.2.3 / SEC 2), public constants for the on-curve check. */
        val P = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
        val B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
        private val THREE = BigInteger.valueOf(3)
    }
}
