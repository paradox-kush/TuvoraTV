package com.nuvio.tv.core.profile

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Per-profile secrets sealed with an AES-GCM key held in the Android Keystore.
 *
 * A broken keystore (cheap TV boxes: key generation throws ProviderException) never reaches the caller. Order:
 * the existing key, a freshly generated key, a simplified-spec key ([KeystoreKeySource]); if all fail the value is
 * stored UNSEALED in the same private preferences file (key `plain.<profile>`) and the downgrade is recorded
 * ([isDegraded]) and counted once through [onDegraded] (PostHog `keystore_degraded`: store name, stage, exception
 * class, SDK int; no values). Be plain about it: in degraded mode the value is NOT encrypted at rest, only app-private.
 * Credentials are plaintext in the cloud sync anyway (see the privacy notes); never describe this store as encrypted
 * without the keystore.
 *
 * Existing sealed data is never deleted because the keystore is unavailable: only bytes that fail authentication
 * (tampered, copied to another profile, key replaced) are dropped.
 */
class ProtectedProfilePreferences(
    context: Context,
    name: String,
    private val keyAlias: String,
    keySource: KeystoreKeySource = androidKeySource(keyAlias),
    private val onDegraded: (store: String, failure: KeystoreFailure) -> Unit = { store, failure -> reportDegradedToPostHog(store, failure) },
) {
    private val storeName = name
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val health = context.applicationContext.getSharedPreferences("keystore_health", Context.MODE_PRIVATE)
    private val sealer = KeystoreSealer(keySource)
    private val lock = Any()

    /** True once any value of this store had to be kept unsealed on this device. */
    val isDegraded: Boolean get() = synchronized(lock) { health.getBoolean("degraded.$storeName", false) }

    fun read(profileId: Int): String? = synchronized(lock) {
        val key = "profile.$profileId"
        val value = preferences.getString(key, null)
        if (value != null) {
            val parts = value.split('.', limit = 2)
            val iv = parts.getOrNull(0)?.let(::decodeOrNull)
            val body = parts.getOrNull(1)?.let(::decodeOrNull)
            if (iv == null || body == null) return@synchronized dropCorrupt(key)
            when (val opened = sealer.open(aad(key), iv, body)) {
                is OpenResult.Opened -> return@synchronized opened.plain.toString(Charsets.UTF_8)
                OpenResult.Corrupt -> return@synchronized dropCorrupt(key)
                // The keystore is down, the bytes are not proven bad: keep them, fall through to any unsealed copy.
                is OpenResult.KeyUnavailable -> noteDegraded(opened.failure)
            }
        }
        preferences.getString("plain.$profileId", null)
    }

    fun write(profileId: Int, value: String?) = synchronized(lock) {
        val key = "profile.$profileId"
        val plainKey = "plain.$profileId"
        val editor = preferences.edit()
        if (value == null) {
            editor.remove(key).remove(plainKey)
        } else {
            when (val sealed = sealer.seal(aad(key), value.toByteArray(Charsets.UTF_8))) {
                is SealResult.Sealed -> editor.putString(key, "${encode(sealed.iv)}.${encode(sealed.ciphertext)}").remove(plainKey)
                is SealResult.Unavailable -> {
                    noteDegraded(sealed.failure)
                    editor.putString(plainKey, value).remove(key)
                }
            }
        }
        if (!editor.commit()) throw IOException("Unable to save protected credentials")
    }

    fun hasAny(): Boolean = synchronized(lock) { preferences.all.keys.any { it.startsWith("profile.") || it.startsWith("plain.") } }

    fun clear() = synchronized(lock) {
        if (!preferences.edit().clear().commit()) throw IOException("Unable to clear protected credentials")
    }

    private fun dropCorrupt(key: String): String? {
        if (!preferences.edit().remove(key).commit()) throw IOException("Unable to clear protected credentials")
        return null
    }

    /** Records the downgrade and fires the one-time telemetry for this store. Never throws. */
    private fun noteDegraded(failure: KeystoreFailure) {
        runCatching {
            val first = !health.getBoolean("degraded.$storeName", false)
            if (first) health.edit().putBoolean("degraded.$storeName", true).commit()
            if (!health.getBoolean("reported.$storeName", false)) {
                health.edit().putBoolean("reported.$storeName", true).commit()
                onDegraded(storeName, failure)
            }
        }
    }

    private fun aad(key: String) = "$keyAlias:$key".toByteArray(Charsets.UTF_8)
    private fun encode(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun decodeOrNull(value: String): ByteArray? = try { Base64.decode(value, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { null }

    companion object {
        /** The shared Android keystore key source: look up, generate STANDARD, generate SIMPLIFIED. */
        fun androidKeySource(alias: String, keySizeBits: Int? = null) = KeystoreKeySource(
            lookup = { (androidKeyStore().getKey(alias, null) as? SecretKey) },
            generate = { attempt -> generateAndroidKey(alias, attempt, keySizeBits) },
        )

        private fun androidKeyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        fun generateAndroidKey(alias: String, attempt: KeyAttempt, keySizeBits: Int? = null): SecretKey {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .apply {
                    // STANDARD is the spec every shipped key was made with; SIMPLIFIED states nothing optional
                    // beyond the 128-bit size every keymaster implements.
                    if (attempt == KeyAttempt.STANDARD) keySizeBits?.let(::setKeySize) else setKeySize(128)
                }
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(spec)
                generateKey()
            }
        }

        private fun reportDegradedToPostHog(store: String, failure: KeystoreFailure) {
            runCatching {
                com.posthog.PostHog.capture(
                    event = "keystore_degraded",
                    properties = mapOf(
                        "store" to store,
                        "stage" to failure.stage.name.lowercase(),
                        "error" to failure.errorClass,
                        "sdk" to Build.VERSION.SDK_INT,
                    ),
                )
            }
        }
    }
}
