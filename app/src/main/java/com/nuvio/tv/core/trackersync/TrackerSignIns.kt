package com.nuvio.tv.core.trackersync

/**
 * What the tracker sign-in code (TraktAuthService, SimklAuthRepository) tells the "Keep tracker sign-ins in my Tuvora
 * account" feature, through a static port so the auth classes take no new constructor dependency (no DI cycle, no
 * graph built in a headless process). Twin of NuvioMobile core/contracts/TrackerSignIns.kt. The auth code calls
 * [TrackerSignInEventsAccess.current] at four points (signed in, refreshed, signed out, token rejected); the feature
 * decides — per profile, opt-in, default off — whether anything is uploaded or restored.
 *
 * No-op default: with nothing registered (tests, previews, a build without the feature) every call does nothing,
 * which is exactly the "setting off" behaviour.
 *
 * Tokens never go to logs or telemetry: [TrackerSignIn.toString] is redacted.
 */
enum class TrackerKind(val wire: String) {
    TRAKT("trakt"),
    SIMKL("simkl"),
    ;

    companion object {
        fun fromWire(value: String?): TrackerKind? = entries.firstOrNull { it.wire == value }
    }
}

/** One tracker sign-in as the app holds it. Times are epoch seconds; [issuedAtEpochSec] is the tracker's clock when known. */
class TrackerSignIn(
    val accessToken: String,
    val refreshToken: String?,
    val issuedAtEpochSec: Long?,
    val expiresInSec: Long?,
    val userId: String? = null,
    val username: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is TrackerSignIn &&
        accessToken == other.accessToken && refreshToken == other.refreshToken &&
        issuedAtEpochSec == other.issuedAtEpochSec && expiresInSec == other.expiresInSec &&
        userId == other.userId && username == other.username

    override fun hashCode(): Int = accessToken.hashCode() * 31 + (refreshToken?.hashCode() ?: 0)

    /** Redacted: a sign-in must never reach a log line, crash report or telemetry event. */
    override fun toString(): String = "TrackerSignIn(redacted, issuedAt=$issuedAtEpochSec, expiresIn=$expiresInSec)"
}

interface TrackerSignInEvents {
    /** The user just signed in on this device (or a TV received phone-approved tokens). */
    fun signedIn(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn)

    /** This device refreshed [previousRefreshToken] into [signIn]. */
    fun refreshed(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn, previousRefreshToken: String)

    /** The user signed out of the tracker on this device. */
    fun signedOut(kind: TrackerKind, profileId: Int)

    /**
     * The tracker rejected this device's sign-in (revoked, or its refresh token was already used by another
     * device) and the device has dropped it. The feature may restore a DIFFERENT, newer sign-in from the account.
     */
    fun rejected(kind: TrackerKind, profileId: Int, rejectedAccessToken: String)
}

object TrackerSignInEventsAccess {
    private object NoOp : TrackerSignInEvents {
        override fun signedIn(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn) = Unit
        override fun refreshed(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn, previousRefreshToken: String) = Unit
        override fun signedOut(kind: TrackerKind, profileId: Int) = Unit
        override fun rejected(kind: TrackerKind, profileId: Int, rejectedAccessToken: String) = Unit
    }

    @Volatile
    private var events: TrackerSignInEvents = NoOp

    fun register(e: TrackerSignInEvents) {
        events = e
    }

    fun current(): TrackerSignInEvents = events
}
