package com.nuvio.tv.core.assistant.connection.internal

import com.nuvio.tv.core.assistant.connection.api.AuthCrypto
import com.nuvio.tv.core.assistant.connection.api.ConnectionError

/** Every endpoint, scope and parameter below was verified live by the Phase 0 probe (probe.py, 2026-12-04). */
internal object Siwc {
    const val AUTHORIZE = "https://auth.openai.com/api/accounts/authorize"
    const val TOKEN = "https://auth.openai.com/api/accounts/oauth/token"
    /** Fallback when discovery does not name a `revocation_endpoint` (this one returned 200 in the probe). */
    const val REVOKE = "https://auth.openai.com/api/accounts/oauth/revoke"
    const val DISCOVERY = "https://auth.openai.com/.well-known/openid-configuration"
    const val API = "https://api.openai.com/v1"
    const val RESOURCE = "https://api.openai.com/v1"
    const val SCOPE = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
    const val PORT = 1455
    const val CALLBACK_PATH = "/auth/callback"
    const val REDIRECT_URI = "http://127.0.0.1:$PORT$CALLBACK_PATH"
    const val DYNAMIC_CLIENT = "dynamic_agent_client"
    const val AGENT_NAME = "Tuvora"
}

/**
 * TV hand-port: Android TV never signs in to ChatGPT itself (no browser that works for it, PATTERN 4.5); a phone or
 * Desktop signs in for it and hands the record over (PAIRING_CONTRACT.md). So the authorize-URL builder and the
 * loopback-callback validator of the KMP file are not ported; the constants, the host id and Base64Url are.
 */
internal object SiwcAuthorize {
    /** RFC 3986 unreserved set kept, everything else %XX (Python's `quote` with safe="" for these values). */
    fun percentEncode(value: String): String = buildString {
        for (b in value.encodeToByteArray()) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
                append(ch)
            } else {
                append('%').append(HEX[c shr 4]).append(HEX[c and 0x0f])
            }
        }
    }

    private const val HEX = "0123456789ABCDEF"

    fun newHostId(crypto: AuthCrypto): String {
        val b = crypto.secureRandomBytes(16)
        b[6] = ((b[6].toInt() and 0x0f) or 0x40).toByte() // version 4
        b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte() // IETF variant
        val hex = b.joinToString("") { ((it.toInt() and 0xff) + 0x100).toString(16).substring(1) }
        return "urn:uuid:${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20)}"
    }
}

internal object CallbackValidator {
    fun constantTimeEquals(a: String, b: String): Boolean {
        val x = a.encodeToByteArray()
        val y = b.encodeToByteArray()
        var diff = x.size xor y.size
        for (i in 0 until maxOf(x.size, y.size)) {
            diff = diff or ((x.getOrElse(i) { 0 }.toInt()) xor (y.getOrElse(i) { 0 }.toInt()))
        }
        return diff == 0
    }
}

internal object Base64Url {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encode(bytes: ByteArray): String = buildString((bytes.size * 4 + 2) / 3) {
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xff
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xff else -1
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xff else -1
            append(ALPHABET[b0 ushr 2])
            append(ALPHABET[((b0 and 0x03) shl 4) or (if (b1 < 0) 0 else b1 ushr 4)])
            if (b1 >= 0) append(ALPHABET[((b1 and 0x0f) shl 2) or (if (b2 < 0) 0 else b2 ushr 6)])
            if (b2 >= 0) append(ALPHABET[b2 and 0x3f])
            i += 3
        }
    }

    /** Decodes base64url with or without padding (also accepts `+` and `/`). Null when malformed. */
    fun decode(text: String): ByteArray? {
        val clean = text.trimEnd('=')
        val out = ArrayList<Byte>(clean.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '-', '+' -> 62
                '_', '/' -> 63
                else -> return null
            }
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xff).toByte())
            }
        }
        if (clean.length % 4 == 1) return null
        return out.toByteArray()
    }
}
