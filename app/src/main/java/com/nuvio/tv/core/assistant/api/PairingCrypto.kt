package com.nuvio.tv.core.assistant.api

/**
 * Port: the cryptographic primitives TV pairing needs (PAIRING_CONTRACT §3). Shared code owns the envelope format,
 * the HKDF and every decision; a platform supplies only these primitives from its OS library — never hand-rolled.
 *
 *  - Android TV / Android phone / Desktop (JVM): `java.security` + `javax.crypto` (EC / ECDH / HmacSHA256 / AES/GCM).
 *  - iOS / Apple TV: CryptoKit through the Swift bridge (`P256.KeyAgreement`, `HMAC<SHA256>`, `AES.GCM`).
 *
 * No implementation lives in `commonMain`, and none is wired yet: a platform without one must say so
 * ("not available on this platform yet"), never fall back to a fake.
 */
interface PairingCrypto {
    /** A fresh ephemeral P-256 key pair from the OS CSPRNG. */
    fun generateKeyPair(): PairingKeyPair

    /**
     * The key pair for a given 32-byte big-endian P-256 scalar, public point derived. For golden vectors and tests
     * only; production code uses [generateKeyPair].
     */
    fun importKeyPair(privateScalar: ByteArray): PairingKeyPair

    /**
     * ECDH on P-256: the 32-byte shared secret (the x coordinate, big-endian). Null when [peerPublicKey] is not a
     * valid uncompressed P-256 point (never throws for bad peer input).
     */
    fun agree(own: PairingKeyPair, peerPublicKey: ByteArray): ByteArray?

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray

    /** AES-256-GCM with a 12-byte [nonce] and a 128-bit tag. Returns ciphertext followed by the tag. */
    fun aesGcmSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray

    /** The plaintext, or null when the tag does not verify (tampered ciphertext, wrong AAD or wrong key). */
    fun aesGcmOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray?

    fun randomBytes(size: Int): ByteArray
}

/**
 * An ephemeral P-256 key pair. [publicKey] is the 65-byte uncompressed point (`0x04 ‖ X ‖ Y`); [handle] is whatever
 * the platform needs to use the private half, opaque to shared code. Never stored, never logged.
 */
class PairingKeyPair(val publicKey: ByteArray, val handle: Any) {
    override fun toString(): String = "PairingKeyPair(<redacted>)"
}
