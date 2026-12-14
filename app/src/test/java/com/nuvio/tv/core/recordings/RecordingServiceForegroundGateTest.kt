package com.nuvio.tv.core.recordings

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import com.nuvio.tv.core.recordings.internal.RecordingService
import com.nuvio.tv.core.recordings.internal.RecordingServiceLaunch
import com.nuvio.tv.core.recordings.internal.RecordingStartOrigin
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Playstore strips FOREGROUND_SERVICE. A recording alarm that used startForegroundService there killed the app:
 * RecordingService's startForeground throws SecurityException before AOSP clears the foreground-required flag, so
 * catching it and stopping still breaks the contract. Without the permission the alarm path starts plainly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecordingServiceForegroundGateTest {

    @Test
    fun anAlarmWithoutTheForegroundServicePermissionStartsPlainly() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(FOREGROUND_SERVICE)
        val context = CallLog(app)
        RecordingServiceLaunch.start(context, RecordingService.fireIntent(context, "s1"), RecordingStartOrigin.ALARM)
        assertEquals("no startForegroundService without the permission", listOf("start"), context.calls)
    }

    @Test
    fun anAlarmWithThePermissionKeepsTheForegroundStart() {
        val app = RuntimeEnvironment.getApplication()
        // The base permission and the type permission of whichever type this flavor declares (full: mediaPlayback,
        // playstore: dataSync): API 34 checks both.
        shadowOf(app).grantPermissions(FOREGROUND_SERVICE, FOREGROUND_SERVICE_MEDIA_PLAYBACK, FOREGROUND_SERVICE_DATA_SYNC)
        val context = CallLog(app)
        RecordingServiceLaunch.start(context, RecordingService.fireIntent(context, "s1"), RecordingStartOrigin.ALARM)
        assertEquals("alarm keeps startForegroundService where it is allowed", listOf("foreground-start"), context.calls)
    }

    @Test
    fun aRecordingServiceThisBuildDisabledIsNeverStartedInTheForeground() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(FOREGROUND_SERVICE, FOREGROUND_SERVICE_MEDIA_PLAYBACK, FOREGROUND_SERVICE_DATA_SYNC)
        app.packageManager.setComponentEnabledSetting(
            ComponentName(app, RecordingService::class.java),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
        try {
            val context = CallLog(app)
            RecordingServiceLaunch.start(context, RecordingService.fireIntent(context, "s1"), RecordingStartOrigin.ALARM)
            assertEquals("FOREGROUND_SERVICE alone must not foreground-start a service this build lacks", listOf("start"), context.calls)
        } finally {
            app.packageManager.setComponentEnabledSetting(
                ComponentName(app, RecordingService::class.java),
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    private class CallLog(base: Context) : ContextWrapper(base) {
        val calls = mutableListOf<String>()
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName? { calls += "start"; return service.component }
        override fun startForegroundService(service: Intent): ComponentName? { calls += "foreground-start"; return service.component }
    }

    private companion object {
        const val FOREGROUND_SERVICE = "android.permission.FOREGROUND_SERVICE"
        const val FOREGROUND_SERVICE_MEDIA_PLAYBACK = "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"
        const val FOREGROUND_SERVICE_DATA_SYNC = "android.permission.FOREGROUND_SERVICE_DATA_SYNC"
    }
}
