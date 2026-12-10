package com.nuvio.tv.core.trackersync

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * "Keep tracker sign-ins in my Tuvora account" + "Sign in from your phone" — NuvioTV twin of NuvioMobile
 * features/trackersync (same policy, wire, coordinator, phone-login controller; Android Log instead of Kermit; the
 * local-session read is suspend because TV's stores are DataStore). Backend: nuvio-backend
 * 20261210160000_tracker_tokens.sql + 20261210170000_tracker_sign_in_guard.sql. Tokens are kept on the server as
 * plaintext columns like every other credential there — never claim encryption; never log or URL a token.
 *
 * What the feature needs from the app, adapted in [TrackerSignInService].
 */
class TrackerSignInPorts(
    /** The device's own sign-ins: read the current one, install one restored from the account. */
    val local: TrackerLocalSessions,
    /** One RPC on the signed-in Supabase client. Throws [TrackerRpcError] on any failure. */
    val rpc: TrackerRpc,
    /** The active profile while a real (non-anonymous) account is signed in on a backend with these RPCs; else null. */
    val activeProfile: StateFlow<Int?>,
    /** tuvora.co base, e.g. "https://tuvora.co" (the approve page is <base>/link/tracker). */
    val webBaseUrl: () -> String,
    val nowEpochMs: () -> Long,
)

interface TrackerLocalSessions {
    suspend fun current(kind: TrackerKind, profileId: Int): TrackerSignIn?

    /** Install [signIn] as this device's sign-in for [kind] on [profileId] WITHOUT reporting it back as a new sign-in. */
    suspend fun install(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn)
}

fun interface TrackerRpc {
    suspend fun call(name: String, params: JsonObject): JsonElement
}

/** An RPC failure. [sqlState] is the Postgres code when the server sent one (e.g. 54000 = too many sign-ins). */
class TrackerRpcError(val sqlState: String?, cause: Throwable? = null) : Exception("tracker rpc failed", cause)

/** The settings row. */
interface TrackerSignInSettings {
    val view: StateFlow<TrackerKeepView>

    /** Re-read the setting for the active profile (opening the screen, or Retry). */
    fun refresh()

    fun setEnabled(enabled: Boolean)
}

data class TrackerKeepView(
    /** False while no Tuvora account is signed in: the row explains and stays off. */
    val accountSignedIn: Boolean = false,
    val status: TrackerKeepStatus = TrackerKeepStatus.Loading,
    /** A change is being saved: the switch is disabled until it lands. */
    val saving: Boolean = false,
)

sealed interface TrackerKeepStatus {
    data object Loading : TrackerKeepStatus
    data class Ready(val enabled: Boolean) : TrackerKeepStatus

    /** Reading or saving failed: say so and offer Retry (DR-46), never show it as "off". */
    data class Failed(val whileSaving: Boolean) : TrackerKeepStatus
}

/** "Sign in from your phone": the TV shows a code / QR for tuvora.co and waits, bounded, for the phone to finish. */
interface TrackerPhoneLogin {
    val state: StateFlow<PhoneLoginState>

    fun start(kind: TrackerKind)

    /** The viewer left the screen: stop polling. */
    fun cancel()
}

sealed interface PhoneLoginState {
    data object Idle : PhoneLoginState
    data class Starting(val kind: TrackerKind) : PhoneLoginState
    data class Waiting(
        val kind: TrackerKind,
        val code: String,
        /** The approve page with the code; shown as a QR. Holds no token. */
        val url: String,
        /** Shown as text under the QR: "<host>/link/tracker". */
        val shortUrl: String,
        val deadlineEpochMs: Long,
    ) : PhoneLoginState
    data class SignedIn(val kind: TrackerKind) : PhoneLoginState
    data class Failed(val kind: TrackerKind, val reason: PhoneLoginFailure) : PhoneLoginState
}

enum class PhoneLoginFailure {
    /** The code ran out before the phone finished. */
    EXPIRED,

    /** No Tuvora account on this TV. */
    NOT_SIGNED_IN,

    /** Five sign-ins already waiting on this account. */
    TOO_MANY,

    /** Could not reach Tuvora. */
    NETWORK,
}
