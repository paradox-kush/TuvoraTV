package com.nuvio.tv.core.trackersync


/** How a device's write asks the server to order it (put_tracker_sign_in). */
internal enum class PutMode(val wire: String) {
    /** A new sign-in: always stored. */
    SIGN_IN("sign_in"),

    /** A refresh: stored only if it extends what the server holds (newest refresh of a token wins). */
    REFRESH("refresh"),

    /** A sign-in that predates the setting: stored only into an empty slot. */
    SEED("seed"),
}

internal sealed interface PutOutcome {
    data class Stored(val revision: Long) : PutOutcome

    /** The profile does not keep sign-ins on the server. */
    data object Off : PutOutcome

    /** Another device's newer write won. */
    data object Stale : PutOutcome

    /** A refresh for a sign-in the server no longer holds (signed out elsewhere). */
    data object Absent : PutOutcome

    /** A seed, but another device's sign-in is already kept. */
    data object Exists : PutOutcome

    data object Failed : PutOutcome
}

internal data class StoredSignIn(val kind: TrackerKind, val signIn: TrackerSignIn, val revision: Long)

internal data class RemoteSignIns(val enabled: Boolean, val signIns: List<StoredSignIn>) {
    fun of(kind: TrackerKind): StoredSignIn? = signIns.firstOrNull { it.kind == kind }
}

internal enum class PutFollowUp {
    NONE,

    /** Learned the setting is off: stop uploading until it is turned on. */
    REMEMBER_OFF,

    /** Lost the race: read the server's copy and use it if it is usable and different. */
    ADOPT_SERVER,

    /** The server keeps something else (or nothing): this device keeps its own sign-in. */
    KEEP_LOCAL,
}

/**
 * The decisions, pure (no network, no storage), so they test without the trackers or Supabase.
 * "enabled" is what this process knows about the profile's setting: true, false, or null = not asked yet.
 */
internal object TrackerSignInPolicy {
    /** Seconds before expiry at which an access token with no refresh token is treated as unusable. */
    const val EXPIRY_SKEW_SEC = 60L

    /** Known-off: no request at all. Unknown: try — the server answers "off" softly and we remember it. */
    fun shouldUpload(enabled: Boolean?): Boolean = enabled != false

    /** A sign-out clears the server copy while the setting is on (or not yet known: clearing nothing is harmless). */
    fun shouldClearOnSignOut(enabled: Boolean?): Boolean = enabled != false

    fun afterPut(outcome: PutOutcome): PutFollowUp = when (outcome) {
        is PutOutcome.Stored -> PutFollowUp.NONE
        PutOutcome.Off -> PutFollowUp.REMEMBER_OFF
        PutOutcome.Stale -> PutFollowUp.ADOPT_SERVER
        PutOutcome.Absent, PutOutcome.Exists -> PutFollowUp.KEEP_LOCAL
        // Not retried in a loop: the next sign-in / refresh event tries again.
        PutOutcome.Failed -> PutFollowUp.KEEP_LOCAL
    }

    /** Is it worth asking the server at all (one small call, on an event — never on a timer)? */
    fun shouldCheckServer(accountReady: Boolean, missing: Set<TrackerKind>, enabled: Boolean?): Boolean =
        accountReady && missing.isNotEmpty() && enabled != false

    /**
     * A device with no local session uses the kept one, unless the tracker already rejected that very token on
     * this device (adopting it again would loop: adopt -> 401 -> drop -> adopt) or it is plainly dead.
     */
    fun shouldRestore(local: TrackerSignIn?, remote: StoredSignIn?, rejected: Set<String>, nowEpochSec: Long): Boolean =
        local == null && remote != null && remote.signIn.accessToken !in rejected && isUsable(remote.signIn, nowEpochSec)

    /** After losing a refresh race: take the server's copy if it is a different, usable sign-in. */
    fun shouldAdoptAfterStale(local: TrackerSignIn?, remote: StoredSignIn?, rejected: Set<String>, nowEpochSec: Long): Boolean =
        remote != null && remote.signIn.accessToken != local?.accessToken &&
            remote.signIn.accessToken !in rejected && isUsable(remote.signIn, nowEpochSec)

    /** Usable = refreshable, or not expiring yet. */
    fun isUsable(signIn: TrackerSignIn, nowEpochSec: Long): Boolean {
        if (!signIn.refreshToken.isNullOrBlank()) return true
        val issued = signIn.issuedAtEpochSec ?: return true
        val expiresIn = signIn.expiresInSec ?: return true
        return nowEpochSec < issued + expiresIn - EXPIRY_SKEW_SEC
    }

    /** Which mode a local event uploads with. A refresh of a sign-in that never reached the server seeds instead. */
    fun modeFor(event: LocalEvent): PutMode = when (event) {
        LocalEvent.SIGNED_IN -> PutMode.SIGN_IN
        LocalEvent.REFRESHED -> PutMode.REFRESH
        LocalEvent.ALREADY_SIGNED_IN -> PutMode.SEED
    }

    internal enum class LocalEvent { SIGNED_IN, REFRESHED, ALREADY_SIGNED_IN }
}

/** Server stored-sign-in -> the app's sign-in (expires_at becomes a duration from the tracker's issue time). */
internal fun storedToSignIn(
    accessToken: String,
    refreshToken: String?,
    issuedAtEpochSec: Long?,
    expiresAtEpochSec: Long?,
    userId: String?,
    username: String?,
): TrackerSignIn = TrackerSignIn(
    accessToken = accessToken,
    refreshToken = refreshToken?.takeIf { it.isNotBlank() },
    issuedAtEpochSec = issuedAtEpochSec,
    expiresInSec = if (issuedAtEpochSec != null && expiresAtEpochSec != null) {
        (expiresAtEpochSec - issuedAtEpochSec).coerceAtLeast(0L)
    } else {
        null
    },
    userId = userId,
    username = username,
)

/** Next step of the TV's wait for the phone. */
internal sealed interface PhonePollStep {
    data object SignIn : PhonePollStep
    data class Continue(val delayMs: Long) : PhonePollStep
    data class Fail(val reason: PhoneLoginFailure) : PhonePollStep
}

/**
 * The TV's bounded wait (repo CLAUDE.md: every loading state has a deadline and a terminal outcome). The wait ends at
 * the server's expiry or [MAX_WAIT_MS] after it started, whichever is first; repeated network failures end it early
 * with NETWORK. Every end offers Retry; nothing restarts by itself.
 */
internal object TrackerPhoneLoginPolicy {
    const val MAX_WAIT_MS = 5 * 60_000L
    const val MIN_INTERVAL_MS = 2_000L
    const val MAX_INTERVAL_MS = 10_000L
    const val MAX_CONSECUTIVE_FAILURES = 3
    const val CALL_TIMEOUT_MS = 20_000L

    fun deadline(startedAtMs: Long, serverExpiresAtEpochSec: Long?): Long {
        val local = startedAtMs + MAX_WAIT_MS
        return serverExpiresAtEpochSec?.let { minOf(local, it * 1_000L) } ?: local
    }

    fun intervalMs(serverSeconds: Int?): Long =
        ((serverSeconds ?: 3).toLong() * 1_000L).coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    /** [status] is the poll's status, or null when the call failed. */
    fun onPoll(status: String?, nowMs: Long, deadlineMs: Long, consecutiveFailures: Int, intervalMs: Long): PhonePollStep =
        when {
            status == "ready" -> PhonePollStep.SignIn
            status == "expired" -> PhonePollStep.Fail(PhoneLoginFailure.EXPIRED)
            status == null && consecutiveFailures >= MAX_CONSECUTIVE_FAILURES -> PhonePollStep.Fail(PhoneLoginFailure.NETWORK)
            nowMs >= deadlineMs -> PhonePollStep.Fail(PhoneLoginFailure.EXPIRED)
            else -> PhonePollStep.Continue(minOf(intervalMs, (deadlineMs - nowMs).coerceAtLeast(0L)))
        }

    /** A failed start, by Postgres code. */
    fun startFailure(sqlState: String?): PhoneLoginFailure = when (sqlState) {
        "54000" -> PhoneLoginFailure.TOO_MANY
        "28000", "42501" -> PhoneLoginFailure.NOT_SIGNED_IN
        else -> PhoneLoginFailure.NETWORK
    }

    /** "https://tuvora.co/link/tracker?code=…" -> "tuvora.co/link/tracker" for the text under the QR. */
    fun shortUrl(url: String): String = url.substringBefore('?').removePrefix("https://").removePrefix("http://")

    /** The page the phone opens; the server appends ?code=…&t=… itself. */
    fun approvePage(webBaseUrl: String): String = webBaseUrl.trimEnd('/') + "/link/tracker"

    /** 32 hex characters of device secret; it never leaves this TV except as the poll argument. */
    fun nonce(randomBytes: ByteArray): String = randomBytes.joinToString("") { b ->
        val v = b.toInt() and 0xff
        HEX[v shr 4].toString() + HEX[v and 0x0f]
    }

    private const val HEX = "0123456789abcdef"
}
