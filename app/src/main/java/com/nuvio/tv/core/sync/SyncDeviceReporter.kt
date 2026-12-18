package com.nuvio.tv.core.sync

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.auth.AuthManager
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.rpc
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val TAG = "SyncDeviceReporter"

/**
 * Tells the account which TV this is, so the Devices list in the web dashboard can say
 * "Living room" instead of "Android TV".
 *
 * The server already learns the device exists from the origin client id on every push; this adds the
 * human name and keeps `last_seen` fresh for a TV that stays in memory without pushing. It is the device
 * row's single writer (upstream's register_current_device is not wired). Best-effort: when
 * [DeviceReportPolicy] says it is due (sign-in, then at most every 15 min on resume), failures swallowed.
 */
@Singleton
class SyncDeviceReporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val postgrestLazy: dagger.Lazy<Postgrest>,
    private val syncClientIdentity: SyncClientIdentity,
    private val authManager: AuthManager,
) {
    // Lazy: resolving Postgrest builds the Supabase client; injection may run on Main (TV-E).
    private val postgrest: Postgrest get() = postgrestLazy.get()
    private class LastReport(val clientId: String, val atMs: Long)

    private val stateLock = Any()
    private var lastReport: LastReport? = null

    /**
     * Sends `report_device` when [DeviceReportPolicy] says it is due. Called on FullAccount and on every
     * resume; repeat calls inside the window are no-ops.
     */
    suspend fun reportIfDue(nowMs: Long = SystemClock.elapsedRealtime()) {
        // report_device is `revoke all … from public, anon`, so without a live session this is not
        // a no-op that fails quietly — it is a 42501. AuthState.FullAccount outlives the session across
        // a refresh failure, hence the separate token check; a token-less skip records nothing, so the
        // next resume reports.
        val signedIn = authManager.isAuthenticated
        val hasToken = authManager.currentAccessToken() != null
        val clientId = if (signedIn && hasToken) syncClientIdentity.currentClientId() else null
        val claim = synchronized(stateLock) {
            val last = lastReport?.takeIf { it.clientId == clientId }?.atMs
            if (clientId != null && DeviceReportPolicy.shouldReport(last, nowMs, signedIn, hasToken)) {
                LastReport(clientId, nowMs).also { lastReport = it }
            } else {
                null
            }
        } ?: return

        try {
            postgrest.rpc(
                "report_device",
                reportPayload(claim.clientId, deviceName(), BuildConfig.VERSION_NAME),
            )
            Log.d(TAG, "Reported device name")
        } catch (e: Exception) {
            // An older backend without the RPC, or no network. The device is already listed by its sync
            // traffic; forget the claim so the next resume tries again (not a retry loop).
            synchronized(stateLock) { if (lastReport === claim) lastReport = null }
            Log.d(TAG, "Device name report failed (harmless): ${e.message}")
        }
    }

    fun clearAccountState() {
        synchronized(stateLock) { lastReport = null }
    }

    /**
     * Unlike a phone, an Android TV usually has a name the owner chose during setup ("Living Room",
     * "Bedroom TV"), which is far more useful than the model. Fall back to the model when it is
     * unset or is just the model repeated.
     */
    private fun deviceName(): String {
        val configured = runCatching {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        }.getOrNull()?.trim()

        val model = Build.MODEL.orEmpty().trim()
        if (!configured.isNullOrBlank() && !configured.equals(model, ignoreCase = true)) {
            return configured
        }

        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val name = when {
            model.isEmpty() -> manufacturer
            manufacturer.isEmpty() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
        return name.ifBlank { "Android TV" }.replaceFirstChar { it.uppercase() }
    }

    companion object {
        /** `report_device` args. `p_app_version` lets the dashboard split devices by app version. */
        internal fun reportPayload(clientId: String, deviceName: String, appVersion: String): JsonObject =
            buildJsonObject {
                put("p_client_id", clientId)
                put("p_device_name", deviceName)
                put("p_platform", "tv")
                put("p_app_version", appVersion)
            }
    }
}
