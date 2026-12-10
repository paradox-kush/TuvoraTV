package com.nuvio.tv.core.profile

import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey

/** Which key spec is being asked for: [STANDARD] is the house spec, [SIMPLIFIED] drops every optional property. */
enum class KeyAttempt { STANDARD, SIMPLIFIED }

/** Where the keystore gave up. Enum + exception class name only: it is reported as telemetry, never a message or value. */
enum class KeystoreStage { LOOKUP, GENERATE, CIPHER }

data class KeystoreFailure(val stage: KeystoreStage, val errorClass: String)

sealed interface KeyOutcome {
    data class Ready(val key: SecretKey) : KeyOutcome
    data class Unavailable(val failure: KeystoreFailure) : KeyOutcome
}

/**
 * Hands out the sealing key and decides what happens when the platform keystore is broken.
 *
 * Cheap Android TV boxes ship a keystore whose key generation throws ProviderException / KeyStoreException
 * (3 crashes in a day on one 1.29.1 box). The decision, with no Android types so it tests on the JVM:
 *  1. look the key up (an existing key is always preferred: existing data stays readable);
 *  2. if absent, generate with the STANDARD spec, then once more with the SIMPLIFIED spec;
 *  3. if that also fails, remember the failure for the life of the process and answer [KeyOutcome.Unavailable]
 *     from then on. Never a retry loop: a broken keystore costs at most one lookup and two generations per launch.
 * Any [Exception] counts (ProviderException is a RuntimeException, KeyStoreException a GeneralSecurityException,
 * `load(null)` can throw IOException); nothing here escapes to the caller.
 */
class KeystoreKeySource(
    private val lookup: () -> SecretKey?,
    private val generate: (KeyAttempt) -> SecretKey,
) {
    private var key: SecretKey? = null
    private var failure: KeystoreFailure? = null

    @Synchronized
    fun obtain(): KeyOutcome {
        key?.let { return KeyOutcome.Ready(it) }
        failure?.let { return KeyOutcome.Unavailable(it) }
        var lookupError: Exception? = null
        try {
            lookup()?.let { found -> key = found; return KeyOutcome.Ready(found) }
        } catch (e: Exception) {
            lookupError = e
        }
        var last: Exception? = null
        for (attempt in KeyAttempt.values()) {
            try {
                val made = generate(attempt)
                key = made
                return KeyOutcome.Ready(made)
            } catch (e: Exception) {
                last = e
            }
        }
        val cause = last ?: lookupError
        val stage = if (lookupError != null && last == null) KeystoreStage.LOOKUP else KeystoreStage.GENERATE
        return KeyOutcome.Unavailable(KeystoreFailure(stage, cause?.javaClass?.simpleName ?: "Unknown")).also { failure = it.failure }
    }

    /** A key was handed out but the cipher refused it: stop using it for this process. */
    @Synchronized
    fun markBroken(cause: Exception): KeystoreFailure {
        key = null
        return KeystoreFailure(KeystoreStage.CIPHER, cause.javaClass.simpleName).also { failure = it }
    }
}

sealed interface SealResult {
    class Sealed(val iv: ByteArray, val ciphertext: ByteArray) : SealResult
    data class Unavailable(val failure: KeystoreFailure) : SealResult
}

sealed interface OpenResult {
    data class Opened(val plain: ByteArray) : OpenResult
    /** The stored bytes do not belong to this key / AAD (tampered, copied, key replaced): drop them. */
    object Corrupt : OpenResult
    /** The keystore could not be used: the stored bytes may be perfectly good, so they are KEPT. */
    data class KeyUnavailable(val failure: KeystoreFailure) : OpenResult
}

/** AES-GCM seal/open over a [KeystoreKeySource]; never throws, reports the keystore trouble as a result. */
class KeystoreSealer(
    private val keys: KeystoreKeySource,
    private val cipherFactory: () -> javax.crypto.Cipher = { javax.crypto.Cipher.getInstance("AES/GCM/NoPadding") },
) {
    fun seal(aad: ByteArray, plain: ByteArray): SealResult {
        val key = when (val outcome = keys.obtain()) {
            is KeyOutcome.Ready -> outcome.key
            is KeyOutcome.Unavailable -> return SealResult.Unavailable(outcome.failure)
        }
        return try {
            val cipher = cipherFactory()
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            val body = cipher.doFinal(plain)
            SealResult.Sealed(cipher.iv, body)
        } catch (e: Exception) {
            SealResult.Unavailable(keys.markBroken(e))
        }
    }

    fun open(aad: ByteArray, iv: ByteArray, ciphertext: ByteArray): OpenResult {
        val key = when (val outcome = keys.obtain()) {
            is KeyOutcome.Ready -> outcome.key
            is KeyOutcome.Unavailable -> return OpenResult.KeyUnavailable(outcome.failure)
        }
        return try {
            val cipher = cipherFactory()
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            OpenResult.Opened(cipher.doFinal(ciphertext))
        } catch (_: AEADBadTagException) {
            OpenResult.Corrupt
        } catch (_: javax.crypto.BadPaddingException) {
            OpenResult.Corrupt
        } catch (_: javax.crypto.IllegalBlockSizeException) {
            OpenResult.Corrupt
        } catch (_: java.security.InvalidAlgorithmParameterException) {
            OpenResult.Corrupt
        } catch (e: GeneralSecurityException) {
            OpenResult.KeyUnavailable(keys.markBroken(e))
        } catch (e: Exception) {
            OpenResult.KeyUnavailable(keys.markBroken(e))
        }
    }
}

/** For stores that cannot fall back to unsealed storage: the key, or a clear exception after the retry. */
class SecureKeyUnavailableException(val failure: KeystoreFailure) :
    java.io.IOException("Android Keystore unavailable (${failure.stage.name.lowercase()}: ${failure.errorClass})")

fun KeystoreKeySource.requireKey(): SecretKey = when (val o = obtain()) {
    is KeyOutcome.Ready -> o.key
    is KeyOutcome.Unavailable -> throw SecureKeyUnavailableException(o.failure)
}
