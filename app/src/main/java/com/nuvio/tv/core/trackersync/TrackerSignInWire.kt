package com.nuvio.tv.core.trackersync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** RPC names and the JSON both ends agree on (nuvio-backend 20261210170000_tracker_sign_in_guard.sql). */
internal object TrackerSignInWire {
    const val GET = "get_tracker_sign_ins"
    const val PUT = "put_tracker_sign_in"
    const val CLEAR = "clear_tracker_tokens"
    const val SET_STORAGE = "set_tracker_token_storage"
    const val START_PHONE = "start_tracker_tv_login_session"
    const val POLL_PHONE = "poll_tracker_tv_login_session"

    fun getParams(profileId: Int): JsonObject = buildJsonObject { put("p_profile_id", profileId) }

    fun putParams(
        profileId: Int,
        kind: TrackerKind,
        mode: PutMode,
        signIn: TrackerSignIn,
        previousRefreshToken: String?,
    ): JsonObject = buildJsonObject {
        put("p_profile_id", profileId)
        put("p_tracker", kind.wire)
        put("p_mode", mode.wire)
        put("p_access_token", signIn.accessToken)
        put("p_refresh_token", signIn.refreshToken)
        put("p_expires_in_seconds", signIn.expiresInSec?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt())
        put("p_issued_at_epoch", signIn.issuedAtEpochSec)
        put("p_previous_refresh_token", previousRefreshToken)
        put("p_tracker_user_id", signIn.userId)
        put("p_username", signIn.username)
    }

    fun clearParams(profileId: Int, kind: TrackerKind): JsonObject = buildJsonObject {
        put("p_profile_id", profileId)
        put("p_tracker", kind.wire)
    }

    fun setStorageParams(profileId: Int, enabled: Boolean): JsonObject = buildJsonObject {
        put("p_profile_id", profileId)
        put("p_enabled", enabled)
    }

    fun startPhoneParams(kind: TrackerKind, nonce: String, approvePage: String): JsonObject = buildJsonObject {
        put("p_tracker", kind.wire)
        put("p_device_nonce", nonce)
        put("p_redirect_base_url", approvePage)
    }

    fun pollPhoneParams(kind: TrackerKind, code: String, nonce: String): JsonObject = buildJsonObject {
        put("p_tracker", kind.wire)
        put("p_code", code)
        put("p_device_nonce", nonce)
    }

    fun decodeGet(element: JsonElement): RemoteSignIns {
        val obj = element as? JsonObject ?: return RemoteSignIns(enabled = false, signIns = emptyList())
        val enabled = obj.bool("enabled") ?: false
        val rows = (obj["sign_ins"] as? JsonArray).orEmpty().mapNotNull { row ->
            val r = row as? JsonObject ?: return@mapNotNull null
            val kind = TrackerKind.fromWire(r.str("tracker")) ?: return@mapNotNull null
            val access = r.str("access_token")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            StoredSignIn(
                kind = kind,
                signIn = storedToSignIn(
                    accessToken = access,
                    refreshToken = r.str("refresh_token"),
                    issuedAtEpochSec = r.long("issued_at"),
                    expiresAtEpochSec = r.long("expires_at"),
                    userId = r.str("tracker_user_id"),
                    username = r.str("username"),
                ),
                revision = r.long("revision") ?: 0L,
            )
        }
        return RemoteSignIns(enabled, rows)
    }

    fun decodePut(element: JsonElement): PutOutcome {
        val obj = element as? JsonObject ?: return PutOutcome.Failed
        if (obj.bool("applied") == true) return PutOutcome.Stored(obj.long("revision") ?: 0L)
        return when (obj.str("reason")) {
            "off" -> PutOutcome.Off
            "stale" -> PutOutcome.Stale
            "absent" -> PutOutcome.Absent
            "exists" -> PutOutcome.Exists
            else -> PutOutcome.Failed
        }
    }

    /** `returns table` comes back as an array of one row. */
    fun decodeStartPhone(element: JsonElement): PhoneStart? {
        val row = firstRow(element) ?: return null
        val code = row.str("code")?.takeIf { it.isNotBlank() } ?: return null
        val url = row.str("web_url")?.takeIf { it.startsWith("https://") } ?: return null
        return PhoneStart(code, url, row.int("poll_interval_seconds"))
    }

    fun decodePollPhone(element: JsonElement): PhonePoll? {
        val row = firstRow(element) ?: return null
        val status = row.str("status") ?: return null
        val access = row.str("access_token")?.takeIf { it.isNotBlank() }
        return PhonePoll(
            status = if (status == "ready" && access == null) "expired" else status,
            signIn = access?.let {
                TrackerSignIn(
                    accessToken = it,
                    refreshToken = row.str("refresh_token")?.takeIf { r -> r.isNotBlank() },
                    issuedAtEpochSec = null,
                    expiresInSec = row.long("expires_in"),
                    userId = row.str("user_id"),
                    username = row.str("username"),
                )
            },
            intervalSeconds = row.int("poll_interval_seconds"),
        )
    }

    private fun firstRow(element: JsonElement): JsonObject? = when (element) {
        is JsonArray -> element.firstOrNull() as? JsonObject
        is JsonObject -> element
        else -> null
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull
}

internal data class PhoneStart(val code: String, val url: String, val intervalSeconds: Int?)

/** A poll result. [signIn] is set only when [status] is "ready". Its toString is redacted (TrackerSignIn). */
internal data class PhonePoll(val status: String, val signIn: TrackerSignIn?, val intervalSeconds: Int?)
