@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.nuvio.tv.core.devices

import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * TV twin of NuvioMobile features/devices/internal/SignedInDevicesPolicy.kt (same contract, same copy).
 *
 * One row of `list_my_sessions()` (nuvio-backend 20261210180000_signed_in_devices.sql): a live auth session of
 * the account, with the device metadata the install reported (null for a session no device has reported yet).
 */
@Serializable
data class SignedInSessionRow(
    @SerialName("session_id") val sessionId: String,
    @SerialName("client_id") val clientId: String? = null,
    val platform: String = "unknown",
    @SerialName("device_name") val deviceName: String? = null,
    val label: String? = null,
    @SerialName("app_version") val appVersion: String? = null,
    @SerialName("signed_in_at") val signedInAt: String? = null,
    @SerialName("last_active_at") val lastActiveAt: String? = null,
    @SerialName("user_agent") val userAgent: String? = null,
    @SerialName("is_current") val isCurrent: Boolean = false,
)

/** What a list row shows. [detail] is "Android TV · Active 2 hours ago" or "This device". */
data class SignedInDevice(
    val sessionId: String,
    val name: String,
    val detail: String,
    val isCurrent: Boolean,
)

/** How `revoke_my_session` answered. */
enum class RevokeOutcome {
    /** The session is gone: the device's next request fails and it signs out. */
    SIGNED_OUT,
    /** Not found any more (already signed out elsewhere): refresh the list, nothing to report. */
    ALREADY_GONE,
    /** The server says it is THIS device: sign out locally instead (never revoked remotely). */
    IS_THIS_DEVICE,
}

/**
 * Words on screen, in one place, identical to the phone, desktop and Apple TV copy.
 * Style guide 12: sentence case; failures say what happened and offer Retry (DR-46); no jokes in errors (DR-49).
 */
object SignedInDevicesCopy {
    const val SECTION_TITLE = "Signed-in devices"
    const val THIS_DEVICE = "This device"
    const val SIGN_OUT = "Sign out"
    const val CANCEL = "Cancel"
    const val RETRY = "Retry"
    const val LOAD_FAILED_TITLE = "Couldn't load your devices"
    const val LOAD_FAILED_BODY = "Check your connection, then retry."
    const val LOAD_TIMED_OUT_BODY = "The server took too long to answer. Retry in a moment."
    const val EMPTY = "No other devices are signed in."
    const val REVOKE_FAILED = "Couldn't sign that device out. Retry in a moment."

    fun confirmTitle(name: String): String = "Sign out $name?"
    const val CONFIRM_BODY = "It stops syncing at once and needs to sign in again to use your account."
}

object SignedInDevicesPolicy {
    private val PLATFORM_LABELS = mapOf(
        "tv" to "Android TV",
        "tvos" to "Apple TV",
        "mobile" to "Phone or tablet",
        "desktop" to "Desktop",
        "web" to "Web browser",
    )
    const val UNKNOWN_DEVICE = "Unknown device"

    /** Same names as nuvio-web's Devices tab (src/lib/device-platform.ts), except "web" reads as a browser here. */
    fun platformLabel(platform: String?): String = PLATFORM_LABELS[platform] ?: UNKNOWN_DEVICE

    /** A session no install has reported: name the browser when its user agent says which, else unknown. */
    fun browserLabel(userAgent: String?): String? {
        val ua = userAgent ?: return null
        return when {
            "Edg/" in ua -> "Edge browser"
            "Firefox/" in ua -> "Firefox browser"
            "Chrome/" in ua || "CriOS/" in ua -> "Chrome browser"
            "Safari/" in ua && "Mozilla/" in ua -> "Safari browser"
            else -> null
        }
    }

    /** label (set by the account holder) → reported name → platform → browser → unknown. Never blank. */
    fun displayName(row: SignedInSessionRow): String =
        row.label?.trim()?.takeIf { it.isNotEmpty() }
            ?: row.deviceName?.trim()?.takeIf { it.isNotEmpty() }
            ?: PLATFORM_LABELS[row.platform]
            ?: browserLabel(row.userAgent)
            ?: UNKNOWN_DEVICE

    fun activeLabel(lastActiveEpochMs: Long?, nowEpochMs: Long): String? {
        lastActiveEpochMs ?: return null
        val minutes = ((nowEpochMs - lastActiveEpochMs).coerceAtLeast(0L)) / 60_000L
        return when {
            minutes < 2 -> "Active now"
            minutes < 60 -> "Active $minutes minutes ago"
            minutes < 60 * 24 -> (minutes / 60).let { h -> "Active $h hour${if (h == 1L) "" else "s"} ago" }
            else -> (minutes / (60 * 24)).let { d -> "Active $d day${if (d == 1L) "" else "s"} ago" }
        }
    }

    fun parseEpochMs(iso: String?): Long? =
        iso?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }

    /** Rows → list items: this device first, then most recently active (the server's order, kept stable). */
    fun toDevices(rows: List<SignedInSessionRow>, nowEpochMs: Long): List<SignedInDevice> =
        rows.sortedWith(
            compareByDescending<SignedInSessionRow> { it.isCurrent }
                .thenByDescending { parseEpochMs(it.lastActiveAt) ?: Long.MIN_VALUE },
        ).map { row ->
            val name = displayName(row)
            val parts = buildList {
                if (row.isCurrent) {
                    add(SignedInDevicesCopy.THIS_DEVICE)
                } else {
                    PLATFORM_LABELS[row.platform]?.takeIf { it != name }?.let(::add)
                    activeLabel(parseEpochMs(row.lastActiveAt), nowEpochMs)?.let(::add)
                }
            }
            SignedInDevice(
                sessionId = row.sessionId,
                name = name,
                detail = parts.joinToString(" · "),
                isCurrent = row.isCurrent,
            )
        }

    /** `revoke_my_session` returned [removed], or raised with [errorText] (lowercased message + hint). */
    fun revokeOutcome(removed: Boolean?, errorText: String?): RevokeOutcome? = when {
        removed == true -> RevokeOutcome.SIGNED_OUT
        removed == false -> RevokeOutcome.ALREADY_GONE
        errorText != null && "use_sign_out" in errorText.lowercase() -> RevokeOutcome.IS_THIS_DEVICE
        else -> null
    }
}
