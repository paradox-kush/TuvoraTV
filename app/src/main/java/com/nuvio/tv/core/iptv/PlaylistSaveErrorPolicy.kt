package com.nuvio.tv.core.iptv

import java.io.IOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException

/** Why saving (adding / editing) a playlist failed, in the categories the viewer can act on. */
enum class PlaylistSaveError {
    /** A required field is truly empty. */
    MISSING_XTREAM_FIELDS,

    /** The server address can't be parsed (bad port, stray characters). */
    INVALID_ADDRESS,

    /** DNS, timeout, connection refused — or a server that answered with something that isn't a panel. */
    UNREACHABLE,

    /** The panel answered and refused the credentials (Xtream auth != 1, HTTP 401). */
    WRONG_CREDENTIALS,

    /** The provider's firewall turned this device away (HTTP 403/419/429/451/456); the server is up. */
    PROVIDER_BLOCKED,

    /** The HTTPS/TLS handshake or certificate check failed (B23 class). */
    SECURE_CONNECTION_FAILED,

    /** The credentials are right but the panel reports the account as not active (e.g. Expired). */
    ACCOUNT_INACTIVE,

    /** The device-source guard refused: the playlist is turned off on this device (B224). Not a network problem. */
    SOURCE_DISABLED_ON_DEVICE,

    /** The account turned the playlist off (it is off for every device). */
    SOURCE_DISABLED_FOR_ACCOUNT,

    /** Sign-in had not settled, so the device's choices could not be read: nothing is turned off. */
    SIGNING_IN,
}

/** The `save_error` value of the first-run summary: the enum name lower-cased (a code, never the message text). */
fun PlaylistSaveError.funnelKind(): String = name.lowercase()

/** The panel answered `user_info.auth != 1`: it refused the username/password. */
class XtreamAuthRejectedException : IllegalStateException("Authentication failed")

/** The panel accepted the credentials but reports a non-active account [status] (e.g. "Expired"). */
class XtreamAccountInactiveException(val status: String?) : IllegalStateException("Account status: $status")

/**
 * UX11 / UX20 / UX21 — the one place that turns a playlist add/edit failure into the sentence the
 * viewer sees (TV twin of the KMP `PlaylistSaveErrorPolicy`, same categories and wording).
 *
 * Before: an invalid port said "Enter a server URL, username and password" although all three were
 * filled; an unreachable host said "Authentication failed" or showed the raw socket text
 * ("Failed to connect to /10.0.2.2:8999"), including in the save-anyway warning on an edited row.
 *
 * Pure and type-driven: classifies by exception TYPE along the cause chain (never by parsing a
 * message) and holds no Context, so it tests without Android or a panel. The mapped sentence never
 * contains exception text — except [PlaylistSaveError.ACCOUNT_INACTIVE], which names the status the
 * panel itself reported.
 */
object PlaylistSaveErrorPolicy {

    const val MISSING_FIELDS_MESSAGE = "Enter a server URL, username and password"
    const val INVALID_ADDRESS_MESSAGE = "That server address isn't valid"
    const val UNREACHABLE_MESSAGE = "Couldn't reach the server — check the address"
    const val WRONG_CREDENTIALS_MESSAGE = "Wrong username or password"
    /** Same first sentence as the hub's shipped iptv_hub_error_blocked. */
    const val PROVIDER_BLOCKED_MESSAGE = "This provider is blocking us"
    const val SOURCE_DISABLED_MESSAGE = "This playlist is turned off on this device — turn it on under Playlists on this device"
    const val SOURCE_DISABLED_ACCOUNT_MESSAGE = "This playlist is turned off on your account — turn it on in your playlist settings, then try again"
    const val SIGNING_IN_MESSAGE = "Still signing in — try again in a moment"
    const val SECURE_CONNECTION_MESSAGE = "Secure connection failed — try http:// or check the certificate"

    /**
     * The manual Xtream form's own check, before any network: null when the three fields make a
     * usable account, else [PlaylistSaveError.MISSING_XTREAM_FIELDS] (something truly empty) or
     * [PlaylistSaveError.INVALID_ADDRESS] (everything filled, the address doesn't parse).
     */
    fun formError(serverUrl: String, username: String, password: String): PlaylistSaveError? {
        if (serverUrl.isBlank() || username.isBlank() || password.isBlank()) return PlaylistSaveError.MISSING_XTREAM_FIELDS
        return if (xtreamAccountFromFields(serverUrl, username, password) == null) PlaylistSaveError.INVALID_ADDRESS else null
    }

    /** The category of a failed provider check ([XtreamClient.verify] result). */
    fun classify(error: Throwable): PlaylistSaveError {
        val chain = generateSequence(error) { it.cause.takeIf { c -> c !== it } }.take(MAX_CAUSE_DEPTH).toList()
        // Typed refusal first: it is a CancellationException and would otherwise read as "unreachable" (B224).
        chain.filterIsInstance<com.nuvio.tv.core.sources.SourceDisabledOnDeviceException>().firstOrNull()?.let {
            return when (it.scope) {
                com.nuvio.tv.core.sources.RefusalScope.ACCOUNT -> PlaylistSaveError.SOURCE_DISABLED_FOR_ACCOUNT
                com.nuvio.tv.core.sources.RefusalScope.SIGNING_IN -> PlaylistSaveError.SIGNING_IN
                com.nuvio.tv.core.sources.RefusalScope.DEVICE -> PlaylistSaveError.SOURCE_DISABLED_ON_DEVICE
            }
        }
        // Order matters: SSLException IS an IOException, and a 401 is not "unreachable".
        chain.firstOrNull { it is XtreamAuthRejectedException }?.let { return PlaylistSaveError.WRONG_CREDENTIALS }
        // Step 0.3: the failover probe's definitive refusal (auth=0 / banned) is the same answer on every server.
        chain.firstOrNull { it is FailoverAuthRejectedException }?.let { return PlaylistSaveError.WRONG_CREDENTIALS }
        chain.firstOrNull { it is XtreamAccountInactiveException }?.let { return PlaylistSaveError.ACCOUNT_INACTIVE }
        chain.filterIsInstance<HttpStatusException>().firstOrNull()?.let { http ->
            // The provider's edge turned us away (server up): not a password problem.
            if (IptvLoadFailurePolicy.isBlockingStatus(http.status)) return PlaylistSaveError.PROVIDER_BLOCKED
            if (http.status == 401) return PlaylistSaveError.WRONG_CREDENTIALS
        }
        if (chain.any { it is SSLException || it is CertificateException }) return PlaylistSaveError.SECURE_CONNECTION_FAILED
        if (chain.any { it is IOException }) return PlaylistSaveError.UNREACHABLE
        // Anything else is a server that answered with something that isn't a working panel
        // (HTTP 5xx/404, an empty or non-JSON body): from the viewer's side, the address is wrong.
        return PlaylistSaveError.UNREACHABLE
    }

    /** The viewer-facing sentence for [error]; [cause] only supplies the reported account status. */
    fun message(error: PlaylistSaveError, cause: Throwable? = null): String = when (error) {
        PlaylistSaveError.MISSING_XTREAM_FIELDS -> MISSING_FIELDS_MESSAGE
        PlaylistSaveError.INVALID_ADDRESS -> INVALID_ADDRESS_MESSAGE
        PlaylistSaveError.UNREACHABLE -> UNREACHABLE_MESSAGE
        PlaylistSaveError.WRONG_CREDENTIALS -> WRONG_CREDENTIALS_MESSAGE
        PlaylistSaveError.PROVIDER_BLOCKED -> PROVIDER_BLOCKED_MESSAGE
        PlaylistSaveError.SECURE_CONNECTION_FAILED -> SECURE_CONNECTION_MESSAGE
        PlaylistSaveError.SOURCE_DISABLED_ON_DEVICE -> SOURCE_DISABLED_MESSAGE
        PlaylistSaveError.SOURCE_DISABLED_FOR_ACCOUNT -> SOURCE_DISABLED_ACCOUNT_MESSAGE
        PlaylistSaveError.SIGNING_IN -> SIGNING_IN_MESSAGE
        PlaylistSaveError.ACCOUNT_INACTIVE -> {
            val status = generateSequence(cause) { it.cause.takeIf { c -> c !== it } }.take(MAX_CAUSE_DEPTH)
                .filterIsInstance<XtreamAccountInactiveException>().firstOrNull()?.status?.trim()
            if (status.isNullOrEmpty()) "Account status: inactive" else "Account status: $status"
        }
    }

    /** [classify] + [message] for a failed provider check. */
    fun messageFor(error: Throwable): String = message(classify(error), error)

    private const val MAX_CAUSE_DEPTH = 8
}
