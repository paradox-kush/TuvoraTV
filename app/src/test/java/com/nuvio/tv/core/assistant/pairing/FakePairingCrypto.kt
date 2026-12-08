package com.nuvio.tv.core.assistant.pairing

import com.nuvio.tv.core.assistant.api.PairingCrypto
import com.nuvio.tv.core.assistant.api.PairingKeyPair

/**
 * NOT cryptography: a deterministic stand-in with the same SHAPE as the real primitives (symmetric agreement, a tag
 * that binds key, nonce, AAD and ciphertext), so the envelope's pure logic tests without a platform. The real
 * primitives are checked by [PairingCryptoConformance] on each platform.
 */
class FakePairingCrypto : PairingCrypto {
    private var counter = 0

    override fun generateKeyPair(): PairingKeyPair = importKeyPair(ByteArray(32) { (it * 7 + ++counter).toByte() })

    override fun importKeyPair(privateScalar: ByteArray): PairingKeyPair {
        require(privateScalar.size == 32)
        return PairingKeyPair(byteArrayOf(0x04) + privateScalar + privateScalar.reversedArray(), privateScalar.copyOf())
    }

    override fun agree(own: PairingKeyPair, peerPublicKey: ByteArray): ByteArray? {
        if (peerPublicKey.size != 65 || peerPublicKey[0] != 0x04.toByte()) return null
        val peer = peerPublicKey.copyOfRange(1, 33)
        if (!peerPublicKey.copyOfRange(33, 65).contentEquals(peer.reversedArray())) return null // "off curve"
        val mine = own.handle as ByteArray
        return ByteArray(32) { (mine[it].toInt() xor peer[it].toInt()).toByte() }
    }

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = mix(key, data)

    override fun aesGcmSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val stream = keystream(key, nonce, plaintext.size)
        val ct = ByteArray(plaintext.size) { (plaintext[it].toInt() xor stream[it].toInt()).toByte() }
        return ct + mix(key, nonce + aad + ct).copyOf(16)
    }

    override fun aesGcmOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (sealed.size < 16) return null
        val ct = sealed.copyOf(sealed.size - 16)
        if (!mix(key, nonce + aad + ct).copyOf(16).contentEquals(sealed.copyOfRange(sealed.size - 16, sealed.size))) return null
        val stream = keystream(key, nonce, ct.size)
        return ByteArray(ct.size) { (ct[it].toInt() xor stream[it].toInt()).toByte() }
    }

    override fun randomBytes(size: Int): ByteArray = ByteArray(size) { (it + ++counter).toByte() }

    private fun keystream(key: ByteArray, nonce: ByteArray, size: Int): ByteArray {
        val out = ArrayList<Byte>()
        var block = 0
        while (out.size < size) out += mix(key, nonce + byteArrayOf(block++.toByte())).toList()
        return out.take(size).toByteArray()
    }

    /** 32 bytes of FNV-style mixing; deterministic and input-sensitive, nothing more. */
    private fun mix(key: ByteArray, data: ByteArray): ByteArray {
        val out = ByteArray(32)
        var h = 0x811C9DC5.toInt()
        for (round in 0 until 32) {
            for (b in key) h = (h xor b.toInt()) * 0x01000193
            for (b in data) h = (h xor b.toInt()) * 0x01000193
            h = (h xor round) * 0x01000193
            out[round] = (h ushr 24).toByte()
        }
        return out
    }
}
