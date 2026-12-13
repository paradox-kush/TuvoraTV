package com.nuvio.tv.core.foreground

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * The one place the app starts a service with `startForegroundService` (enforced by ForegroundServiceContractTest).
 *
 * `startForegroundService` obliges the service to call `startForeground` within seconds, or Android kills the whole
 * app (ForegroundServiceDidNotStartInTimeException / "did not then call Service.startForeground()"). From API 28,
 * `startForeground` needs the FOREGROUND_SERVICE permission, and AOSP's `ActiveServices.setServiceForegroundInnerLocked`
 * enforces it *before* it clears the foreground-required flag: catching the SecurityException does not cancel the
 * contract, so the crash still lands. The playstore flavor strips FOREGROUND_SERVICE from its manifest, so there a
 * foreground start is always a delayed crash. When the app cannot enter the foreground, a service is started plainly
 * instead (its own `startForeground` then fails, it says so and stops — no contract to break), and WorkManager
 * workers skip `setForeground`.
 *
 * The decision reads the installed permission at runtime (a normal permission: granted at install exactly when the
 * merged manifest declares it), so it cannot drift from the manifest of whichever flavor is running.
 */
object ForegroundServiceGate {
    enum class StartMode { FOREGROUND, PLAIN }

    private const val FOREGROUND_SERVICE_PERMISSION = "android.permission.FOREGROUND_SERVICE"
    private const val PERMISSION_REQUIRED_FROM_SDK = 28 // Build.VERSION_CODES.P
    private const val FOREGROUND_START_FROM_SDK = 26 // Build.VERSION_CODES.O: startForegroundService exists

    /** Pure: can a service of this app call startForeground without a SecurityException. */
    fun canEnterForeground(sdkInt: Int, permissionGranted: Boolean): Boolean =
        sdkInt < PERMISSION_REQUIRED_FROM_SDK || permissionGranted

    /** Pure: how to start a service that would like to be in the foreground. */
    fun startMode(sdkInt: Int, permissionGranted: Boolean, wantsForeground: Boolean): StartMode =
        if (wantsForeground && sdkInt >= FOREGROUND_START_FROM_SDK && canEnterForeground(sdkInt, permissionGranted)) {
            StartMode.FOREGROUND
        } else {
            StartMode.PLAIN
        }

    fun canEnterForeground(context: Context): Boolean =
        canEnterForeground(Build.VERSION.SDK_INT, permissionGranted(context))

    /**
     * Starts [intent]'s service, with `startForegroundService` only when [wantsForeground] and the app may enter the
     * foreground. Throws what `startService` / `startForegroundService` throw (background-start limits); callers keep
     * their existing handling.
     */
    fun start(context: Context, intent: Intent, wantsForeground: Boolean): StartMode {
        val mode = startMode(Build.VERSION.SDK_INT, permissionGranted(context), wantsForeground)
        when (mode) {
            StartMode.FOREGROUND -> ContextCompat.startForegroundService(context, intent)
            StartMode.PLAIN -> context.startService(intent)
        }
        return mode
    }

    private fun permissionGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, FOREGROUND_SERVICE_PERMISSION) == PackageManager.PERMISSION_GRANTED
}
