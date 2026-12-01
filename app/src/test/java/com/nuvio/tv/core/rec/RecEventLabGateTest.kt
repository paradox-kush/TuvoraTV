package com.nuvio.tv.core.rec

import android.app.Application
import com.nuvio.tv.core.telemetry.TelemetryLabGate
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** QA lab: recommendation usage events leave the device too, so under the lab they are never collected or sent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class RecEventLabGateTest {
    @After
    fun reset() = TelemetryLabGate.setActiveForTest(false)

    private fun freshSettings(): RecEventSettings {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("nuvio_rec_events", 0).edit().clear().commit()
        return RecEventSettings(context, RecEventIdentity(context))
    }

    @Test
    fun recEventsRunForAUserWhoLeftTheSwitchOn() {
        TelemetryLabGate.setActiveForTest(false)
        assertTrue("user, default on", freshSettings().isActive(Long.MAX_VALUE))
    }

    @Test
    fun recEventsNeverRunUnderTheLab() {
        val settings = freshSettings()
        TelemetryLabGate.setActiveForTest(true)
        assertFalse("lab, switch on", settings.isActive(Long.MAX_VALUE))
    }
}
