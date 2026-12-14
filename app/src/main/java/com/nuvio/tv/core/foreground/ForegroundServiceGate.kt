package com.nuvio.tv.core.foreground

import android.content.ComponentName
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
 * `startForeground` needs the FOREGROUND_SERVICE permission, and from API 34 also the permission of each foreground
 * type the service runs as (FOREGROUND_SERVICE_DATA_SYNC, FOREGROUND_SERVICE_MEDIA_PLAYBACK, ...). AOSP's
 * `ActiveServices.setServiceForegroundInnerLocked` enforces them *before* it clears the foreground-required flag:
 * catching the SecurityException does not cancel the contract, so the crash still lands.
 *
 * So a service is started in the foreground only when all of these hold, read at runtime from the installed package
 * (normal permissions are granted at install exactly when the merged manifest declares them, so this cannot drift
 * from the manifest of whichever flavor is running):
 *  - the service is declared and enabled in this build (a flavor may remove it: playstore drops
 *    ExternalPlaybackKeepAliveService);
 *  - FOREGROUND_SERVICE is granted;
 *  - on API 34+, the permission of every foreground type the service declares is granted.
 * Otherwise it is started plainly (its own `startForeground` then fails, it says so and stops — no contract to
 * break), and WorkManager workers skip `setForeground`.
 */
object ForegroundServiceGate {
    enum class StartMode { FOREGROUND, PLAIN }

    /** What the installed package says about one service. [foregroundTypes]: the manifest's ServiceInfo type bits. */
    data class ServiceFacts(
        val declared: Boolean,
        val foregroundTypes: Int,
        val typePermissionsGranted: Boolean,
    ) {
        companion object {
            /** A declared service with no foreground type (or a caller that does not name one). */
            val DECLARED_UNTYPED = ServiceFacts(declared = true, foregroundTypes = 0, typePermissionsGranted = true)
            val NOT_DECLARED = ServiceFacts(declared = false, foregroundTypes = 0, typePermissionsGranted = false)
        }
    }

    private const val FOREGROUND_SERVICE_PERMISSION = "android.permission.FOREGROUND_SERVICE"
    private const val PERMISSION_REQUIRED_FROM_SDK = 28 // Build.VERSION_CODES.P
    private const val FOREGROUND_START_FROM_SDK = 26 // Build.VERSION_CODES.O: startForegroundService exists
    private const val TYPE_PERMISSION_REQUIRED_FROM_SDK = 34 // Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** WorkManager's foreground host: `setForeground` starts it with startForegroundService. */
    const val WORK_MANAGER_FOREGROUND_SERVICE = "androidx.work.impl.foreground.SystemForegroundService"

    /**
     * ServiceInfo.FOREGROUND_SERVICE_TYPE_* bit -> the permission API 34 requires for it. Literal values (stable
     * platform constants) keep this pure. Types with no permission (shortService) are absent.
     */
    private val TYPE_PERMISSIONS: Map<Int, String> = mapOf(
        1 to "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
        2 to "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
        4 to "android.permission.FOREGROUND_SERVICE_PHONE_CALL",
        8 to "android.permission.FOREGROUND_SERVICE_LOCATION",
        16 to "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
        32 to "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
        64 to "android.permission.FOREGROUND_SERVICE_CAMERA",
        128 to "android.permission.FOREGROUND_SERVICE_MICROPHONE",
        256 to "android.permission.FOREGROUND_SERVICE_HEALTH",
        512 to "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING",
        1024 to "android.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED",
        8192 to "android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING",
        (1 shl 30) to "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    )

    /** Pure: the permissions API 34 checks for a service declaring [foregroundTypes]. */
    fun typePermissions(foregroundTypes: Int): List<String> =
        TYPE_PERMISSIONS.filterKeys { bit -> foregroundTypes and bit != 0 }.values.toList()

    /** Pure: can a service of this app call startForeground without a SecurityException (base permission only). */
    fun canEnterForeground(sdkInt: Int, permissionGranted: Boolean): Boolean =
        sdkInt < PERMISSION_REQUIRED_FROM_SDK || permissionGranted

    /** Pure: can [service] be held in the foreground: declared, base permission, and (34+) its type permissions. */
    fun canEnterForeground(sdkInt: Int, permissionGranted: Boolean, service: ServiceFacts): Boolean =
        service.declared &&
            canEnterForeground(sdkInt, permissionGranted) &&
            (sdkInt < TYPE_PERMISSION_REQUIRED_FROM_SDK || service.typePermissionsGranted)

    /** Pure: how to start a service that would like to be in the foreground. */
    fun startMode(sdkInt: Int, permissionGranted: Boolean, wantsForeground: Boolean): StartMode =
        startMode(sdkInt, permissionGranted, wantsForeground, ServiceFacts.DECLARED_UNTYPED)

    fun startMode(sdkInt: Int, permissionGranted: Boolean, wantsForeground: Boolean, service: ServiceFacts): StartMode =
        if (wantsForeground && sdkInt >= FOREGROUND_START_FROM_SDK && canEnterForeground(sdkInt, permissionGranted, service)) {
            StartMode.FOREGROUND
        } else {
            StartMode.PLAIN
        }

    /** Whether the service [component] may be held in the foreground in this build, on this device. */
    fun canEnterForeground(context: Context, component: ComponentName): Boolean =
        canEnterForeground(Build.VERSION.SDK_INT, permissionGranted(context), facts(context, component))

    /** For a WorkManager worker about to call `setForeground` (which starts [WORK_MANAGER_FOREGROUND_SERVICE]). */
    fun canWorkerEnterForeground(context: Context): Boolean =
        canEnterForeground(context, ComponentName(context.packageName, WORK_MANAGER_FOREGROUND_SERVICE))

    /**
     * Starts [intent]'s service, with `startForegroundService` only when [wantsForeground] and that service may enter
     * the foreground. Throws what `startService` / `startForegroundService` throw (background-start limits); callers
     * keep their existing handling.
     */
    fun start(context: Context, intent: Intent, wantsForeground: Boolean): StartMode {
        val facts = intent.component?.let { facts(context, it) } ?: ServiceFacts.NOT_DECLARED
        val mode = startMode(Build.VERSION.SDK_INT, permissionGranted(context), wantsForeground, facts)
        when (mode) {
            StartMode.FOREGROUND -> ContextCompat.startForegroundService(context, intent)
            StartMode.PLAIN -> context.startService(intent)
        }
        return mode
    }

    /** The foreground types [component] declares in the installed manifest; null when unknown (pre-29 or not found). */
    fun declaredForegroundTypes(context: Context, component: ComponentName): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            context.packageManager.getServiceInfo(component, 0).foregroundServiceType
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun facts(context: Context, component: ComponentName): ServiceFacts {
        val pm = context.packageManager
        val info = try {
            pm.getServiceInfo(component, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return ServiceFacts.NOT_DECLARED
        }
        val enabled = when (pm.getComponentEnabledSetting(component)) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> info.enabled
            else -> false
        }
        if (!enabled) return ServiceFacts.NOT_DECLARED
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.foregroundServiceType else 0
        val granted = typePermissions(types).all { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
        return ServiceFacts(declared = true, foregroundTypes = types, typePermissionsGranted = granted)
    }

    private fun permissionGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, FOREGROUND_SERVICE_PERMISSION) == PackageManager.PERMISSION_GRANTED
}
