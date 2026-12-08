package com.nuvio.tv.core.assistant.connection.api

/*
 * The OS-touching half of the ChatGPT connection, as ports. Shared code (sign-in policy, refresh, the Responses
 * client) depends only on these; Android TV feeds them from `AndroidAssistantPlatform` (Keystore, JCA).
 * TV hand-port: the browser, loopback and hand-over-SENDING ports of the KMP file are not here; a TV only receives.
 */

/** Where the session's tokens live: the OS secure store, never plaintext. Implementations never log values. */
interface ChatGptCredentialStore {
    suspend fun load(): ChatGptCredential?

    /** Throws [SecureStorageUnavailableException] when no secure store can hold it; never falls back silently. */
    suspend fun save(credential: ChatGptCredential)

    suspend fun clear()
}

class SecureStorageUnavailableException(message: String) : Exception(message)

/** The non-secret install record (host id + issued client id). */
interface SiwcInstallStore {
    suspend fun read(): SiwcInstallRecord?
    suspend fun write(record: SiwcInstallRecord)
}

/** Cryptographic primitives the platform provides (a CSPRNG and SHA-256). */
interface AuthCrypto {
    fun secureRandomBytes(size: Int): ByteArray
    fun sha256(data: ByteArray): ByteArray
}

/** RS256 check of an ID token against one JWKS key (modulus and exponent, unsigned big-endian bytes). */
fun interface JwsSignatureVerifier {
    fun verifyRs256(signingInput: ByteArray, signature: ByteArray, modulus: ByteArray, exponent: ByteArray): Boolean
}
