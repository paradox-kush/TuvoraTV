package com.nuvio.tv.core.assistant.internal.pairing

/**
 * The 4-character pairing code (PAIRING_CONTRACT §2, §4): Crockford base32 without I L O U, upper case. The code
 * only lets a person match the TV on screen with the one on the signer, and lets Desktop type it; the server
 * makes it.
 */
internal object PairingCodes {
    const val LENGTH = 4
    const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** What a person typed, folded to canonical form (Crockford: O is 0, I and L are 1), or null when it is no code. */
    fun normalize(typed: String): String? {
        val folded = typed.filterNot { it.isWhitespace() || it == '-' }.uppercase().map {
            when (it) {
                'O' -> '0'
                'I', 'L' -> '1'
                else -> it
            }
        }.joinToString("")
        return folded.takeIf { isValid(it) }
    }

    /** Exactly [LENGTH] characters, all from [ALPHABET]. */
    fun isValid(code: String): Boolean = code.length == LENGTH && code.all { it in ALPHABET }
}
