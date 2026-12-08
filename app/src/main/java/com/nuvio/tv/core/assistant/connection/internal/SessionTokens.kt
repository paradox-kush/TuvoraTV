package com.nuvio.tv.core.assistant.connection.internal

import com.nuvio.tv.core.assistant.connection.api.ChatGptCredential
import com.nuvio.tv.core.assistant.connection.api.ChatGptCredentialStore
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.SecureStorageUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * When to refresh. OpenAI says "near access-token expiry" with no margin; we refresh [marginSeconds] ahead so a
 * turn that starts just before expiry never meets a 401 mid-stream. `earliest_refresh_at` (undocumented) only
 * holds a refresh back while the token is still valid.
 */
internal object RefreshPolicy {
    const val DEFAULT_MARGIN_SECONDS = 300L

    fun shouldRefresh(c: ChatGptCredential, nowEpochSeconds: Long, marginSeconds: Long = DEFAULT_MARGIN_SECONDS): Boolean {
        if (nowEpochSeconds >= c.expiresAtEpochSeconds) return true
        if (nowEpochSeconds < c.expiresAtEpochSeconds - marginSeconds) return false
        val earliest = c.earliestRefreshAtEpochSeconds
        return earliest == null || nowEpochSeconds >= earliest
    }

    /** A usable expiry when the server omits `expires_in` (documented as 3600). */
    const val DEFAULT_EXPIRES_IN = 3600L
}

internal sealed interface TokenLease {
    data class Ready(val accessToken: String, val credential: ChatGptCredential) : TokenLease {
        override fun toString() = "Ready(<redacted>)"
    }

    data class Unavailable(val error: ConnectionError) : TokenLease
}

/**
 * The session's tokens, with ONE refresh in flight at a time (single-flight via [mutex]): a caller that waited
 * behind a refresh sees the new token and does not refresh again. Rotation: the newest refresh token is stored
 * before anyone can use the new access token. Terminal refresh errors clear the store; transient ones keep it.
 */
internal class SessionTokens(
    private val store: ChatGptCredentialStore,
    private val endpoint: SiwcTokenEndpoint,
    private val nowEpochSeconds: () -> Long,
    private val marginSeconds: Long = RefreshPolicy.DEFAULT_MARGIN_SECONDS,
) {
    private val mutex = Mutex()
    private var cached: ChatGptCredential? = null
    private var loaded = false

    /** A valid access token, refreshing first when [RefreshPolicy] says so. */
    suspend fun lease(): TokenLease = mutex.withLock {
        val c = currentLocked() ?: return@withLock TokenLease.Unavailable(ConnectionError.NotSignedIn)
        if (!RefreshPolicy.shouldRefresh(c, nowEpochSeconds(), marginSeconds)) return@withLock TokenLease.Ready(c.accessToken, c)
        refreshLocked(c, allowStaleOnTransient = true)
    }

    /**
     * After a 401 with [rejectedAccessToken]: refresh only if nobody already replaced that token (a second caller
     * that got the same 401 reuses the first caller's refresh instead of spending the refresh token twice).
     */
    suspend fun afterUnauthorized(rejectedAccessToken: String): TokenLease = mutex.withLock {
        val c = currentLocked() ?: return@withLock TokenLease.Unavailable(ConnectionError.NotSignedIn)
        if (c.accessToken != rejectedAccessToken) return@withLock TokenLease.Ready(c.accessToken, c)
        refreshLocked(c, allowStaleOnTransient = false)
    }

    suspend fun current(): ChatGptCredential? = mutex.withLock { currentLocked() }

    /** Stores a fresh sign-in (or a received hand-over). */
    suspend fun install(credential: ChatGptCredential) = mutex.withLock {
        store.save(credential)
        cached = credential
        loaded = true
    }

    /** Runs [block] with the lock held, so no refresh can rotate the token under it (sign-out, hand-over). */
    suspend fun <T> exclusive(block: suspend (ChatGptCredential?) -> T): T = mutex.withLock { block(currentLocked()) }

    /** Call only from inside [exclusive]. */
    suspend fun clearLocked() {
        store.clear()
        cached = null
        loaded = true
    }

    private suspend fun currentLocked(): ChatGptCredential? {
        if (!loaded) {
            cached = store.load()
            loaded = true
        }
        return cached
    }

    private suspend fun refreshLocked(c: ChatGptCredential, allowStaleOnTransient: Boolean): TokenLease {
        val refreshToken = c.refreshToken
        if (refreshToken.isNullOrBlank()) {
            if (nowEpochSeconds() < c.expiresAtEpochSeconds && allowStaleOnTransient) return TokenLease.Ready(c.accessToken, c)
            clearLocked()
            return TokenLease.Unavailable(ConnectionError.SignInExpired(null))
        }
        return when (val call = endpoint.refresh(c.clientId, refreshToken)) {
            is TokenCall.Granted -> {
                val now = nowEpochSeconds()
                val next = c.copy(
                    accessToken = call.grant.accessToken,
                    // Rotation: always keep the NEWEST refresh token; reuse the old one only if none was returned.
                    refreshToken = call.grant.refreshToken ?: refreshToken,
                    idToken = call.grant.idToken ?: c.idToken,
                    expiresAtEpochSeconds = now + (call.grant.expiresInSeconds ?: RefreshPolicy.DEFAULT_EXPIRES_IN),
                    earliestRefreshAtEpochSeconds = call.grant.earliestRefreshAtEpochSeconds,
                    scopes = call.grant.scope?.split(' ')?.filter { it.isNotBlank() } ?: c.scopes,
                )
                try {
                    store.save(next)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: SecureStorageUnavailableException) {
                    // The secure store went away mid-session (a locked keyring). The old refresh token may already be
                    // spent, so keep the new one in memory for this run; the next launch asks for a sign-in.
                }
                cached = next
                TokenLease.Ready(next.accessToken, next)
            }
            is TokenCall.Refused -> when (val failure = ErrorClassifier.classifyRefresh(call.status, call.body)) {
                is RefreshFailure.Terminal -> {
                    clearLocked()
                    TokenLease.Unavailable(failure.error)
                }
                is RefreshFailure.Transient ->
                    if (allowStaleOnTransient && nowEpochSeconds() < c.expiresAtEpochSeconds) {
                        TokenLease.Ready(c.accessToken, c)
                    } else {
                        TokenLease.Unavailable(failure.error)
                    }
            }
        }
    }
}
