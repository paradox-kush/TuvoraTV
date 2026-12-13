package com.nuvio.tv.core.recordings

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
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
        shadowOf(app).grantPermissions(FOREGROUND_SERVICE)
        val context = CallLog(app)
        RecordingServiceLaunch.start(context, RecordingService.fireIntent(context, "s1"), RecordingStartOrigin.ALARM)
        assertEquals("alarm keeps startForegroundService where it is allowed", listOf("foreground-start"), context.calls)
    }

    private class CallLog(base: Context) : ContextWrapper(base) {
        val calls = mutableListOf<String>()
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName? { calls += "start"; return service.component }
        override fun startForegroundService(service: Intent): ComponentName? { calls += "foreground-start"; return service.component }
    }

    private companion object {
        const val FOREGROUND_SERVICE = "android.permission.FOREGROUND_SERVICE"
    }
}
