package com.nuvio.tv.core.assistant.internal.pairing

import com.nuvio.tv.core.assistant.connection.internal.Base64Url

/** The QR link (§4): `https://tuvora.co/pair?p=<pairing id>&k=<TV public key, base64url>`. */
internal data class PairingLink(val pairingId: String, val tvPublicKey: String)

/**
 * The signer's checks before anything is sent (§4). The QR path takes the key from the QR and refuses unless it
 * equals the server's `tv_public_key`, so even our server could not swap it. The code path has no such proof.
 */
internal object PairingKeyCheck {
    const val PUBLIC_KEY_BYTES = 65
    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** Base64url of a 65-byte uncompressed P-256 point (`0x04` first); null when it is not one. */
    fun decodePublicKey(b64: String): ByteArray? {
        val bytes = Base64Url.decode(b64) ?: return null
        return bytes.takeIf { it.size == PUBLIC_KEY_BYTES && it[0] == 0x04.toByte() }
    }

    /** True only when both keys are well-formed and byte-identical. Anything else refuses. */
    fun qrMatchesServer(qrKey: String, serverKey: String): Boolean {
        val a = decodePublicKey(qrKey) ?: return false
        val b = decodePublicKey(serverKey) ?: return false
        return constantTimeEquals(a, b)
    }

    fun isPairingId(id: String): Boolean = UUID.matches(id)

    /** The pairing link from a scanned QR, or null when it is not ours or is malformed. */
    fun parseLink(url: String): PairingLink? {
        val prefix = "https://tuvora.co/pair?"
        if (!url.startsWith(prefix)) return null
        val params = url.substring(prefix.length).substringBefore('#').split('&').mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()
        val id = params["p"]?.lowercase()?.takeIf { isPairingId(it) } ?: return null
        val key = params["k"]?.takeIf { decodePublicKey(it) != null } ?: return null
        return PairingLink(id, key)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }
}
