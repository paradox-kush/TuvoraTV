package com.nuvio.tv.playback.core

import com.nuvio.tv.playback.core.LiveDisplaySwitchPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Fork (B316). JUnit order: assertEquals(message, expected, actual).
class LiveDisplaySwitchPolicyTest {
    private fun input(
        app: LiveFrameRateSetting = LiveFrameRateSetting.FOLLOW_DEVICE,
        device: DeviceMatchPreference = DeviceMatchPreference.ALWAYS,
        currentHz: Float? = 60f,
        fps: Float? = 25f,
        guide: Boolean = false,
        seamless: Boolean? = false,
    ) = LiveDisplaySwitchPolicy.Input(app, device, currentHz, fps, guide, seamless)

    @Test
    fun `device Never blocks the switch even when the app setting is On`() {
        // The B316 regression: the old code switched anyway.
        for (app in listOf(LiveFrameRateSetting.ON_START, LiveFrameRateSetting.ON_START_STOP, LiveFrameRateSetting.FOLLOW_DEVICE)) {
            assertEquals(
                app.name,
                Decision.SKIPPED_DEVICE_NEVER,
                LiveDisplaySwitchPolicy.decide(input(app = app, device = DeviceMatchPreference.NEVER)),
            )
        }
    }

    @Test
    fun `app Off blocks the switch whatever the device says`() {
        for (device in DeviceMatchPreference.entries) {
            assertEquals(
                device.name,
                Decision.SKIPPED_SETTING_OFF,
                LiveDisplaySwitchPolicy.decide(input(app = LiveFrameRateSetting.OFF, device = device)),
            )
        }
    }

    @Test
    fun `follow with device Always switches`() {
        assertEquals(
            "follow + always",
            Decision.SWITCH,
            LiveDisplaySwitchPolicy.decide(input(device = DeviceMatchPreference.ALWAYS)),
        )
    }

    @Test
    fun `follow on Android 11 and older switches only when seamless`() {
        // B316: Android 11 has no "Match content frame rate" setting to follow, so a switch that blanks
        // the screen needs the user to ask for it in Tuvora.
        assertEquals(
            "pre-31, not seamless",
            Decision.SKIPPED_PRE31_NOT_SEAMLESS,
            LiveDisplaySwitchPolicy.decide(input(device = DeviceMatchPreference.PRE_31, seamless = false)),
        )
        assertEquals(
            "pre-31, cannot tell",
            Decision.SKIPPED_PRE31_NOT_SEAMLESS,
            LiveDisplaySwitchPolicy.decide(input(device = DeviceMatchPreference.PRE_31, seamless = null)),
        )
        assertEquals(
            "pre-31, seamless",
            Decision.SWITCH,
            LiveDisplaySwitchPolicy.decide(input(device = DeviceMatchPreference.PRE_31, seamless = true)),
        )
    }

    @Test
    fun `an explicit On still switches on Android 11 and older`() {
        for (setting in listOf(LiveFrameRateSetting.ON_START, LiveFrameRateSetting.ON_START_STOP)) {
            assertEquals(
                setting.name,
                Decision.SWITCH,
                LiveDisplaySwitchPolicy.decide(
                    input(app = setting, device = DeviceMatchPreference.PRE_31, seamless = false),
                ),
            )
        }
    }

    @Test
    fun `follow on a box whose setting cannot be read still switches`() {
        assertEquals(
            "unknown",
            Decision.SWITCH,
            LiveDisplaySwitchPolicy.decide(input(device = DeviceMatchPreference.UNKNOWN)),
        )
    }

    @Test
    fun `seamless only switches only when the target is seamless`() {
        assertEquals(
            "seamless",
            Decision.SWITCH,
            LiveDisplaySwitchPolicy.decide(input(device = DeviceMatchPreference.SEAMLESS_ONLY, seamless = true)),
        )
        assertEquals(
            "not seamless",
            Decision.SKIPPED_DEVICE_SEAMLESS_ONLY,
            LiveDisplaySwitchPolicy.decide(input(device = DeviceMatchPreference.SEAMLESS_ONLY, seamless = false)),
        )
        assertEquals(
            "cannot tell",
            Decision.SKIPPED_DEVICE_SEAMLESS_ONLY,
            LiveDisplaySwitchPolicy.decide(input(device = DeviceMatchPreference.SEAMLESS_ONLY, seamless = null)),
        )
    }

    @Test
    fun `25 fps on a 50 Hz output is skipped`() {
        assertEquals(
            "25 on 50",
            Decision.SKIPPED_ALREADY_MULTIPLE,
            LiveDisplaySwitchPolicy.decide(input(currentHz = 50f, fps = 25f)),
        )
    }

    @Test
    fun `integer multiples are recognised within tolerance and others are not`() {
        assertTrue("30 on 60", LiveDisplaySwitchPolicy.isIntegerMultiple(60f, 30f))
        assertTrue("29.97 on 59.94", LiveDisplaySwitchPolicy.isIntegerMultiple(59.94f, 29.97f))
        assertTrue("29.97 on 60", LiveDisplaySwitchPolicy.isIntegerMultiple(60f, 29.97f))
        assertTrue("23.976 on 47.952", LiveDisplaySwitchPolicy.isIntegerMultiple(47.952f, 23.976f))
        assertTrue("25 on 100", LiveDisplaySwitchPolicy.isIntegerMultiple(100f, 25f))
        assertTrue("50 on 50", LiveDisplaySwitchPolicy.isIntegerMultiple(50f, 50f))
        assertFalse("25 on 60", LiveDisplaySwitchPolicy.isIntegerMultiple(60f, 25f))
        assertFalse("24 on 60 is pulldown", LiveDisplaySwitchPolicy.isIntegerMultiple(60f, 24f))
        assertFalse("50 on 25 is slower", LiveDisplaySwitchPolicy.isIntegerMultiple(25f, 50f))
    }

    @Test
    fun `guide never switches`() {
        assertEquals(
            "guide",
            Decision.GUIDE_NEVER_SWITCHES,
            LiveDisplaySwitchPolicy.decide(input(app = LiveFrameRateSetting.ON_START, guide = true)),
        )
    }

    @Test
    fun `missing rates are unsupported`() {
        assertEquals("no content rate", Decision.SKIPPED_UNSUPPORTED, LiveDisplaySwitchPolicy.decide(input(fps = null)))
        assertEquals("no output rate", Decision.SKIPPED_UNSUPPORTED, LiveDisplaySwitchPolicy.decide(input(currentHz = null)))
    }

    @Test
    fun `seamless needs the target in the current mode's alternatives`() {
        assertTrue(LiveDisplaySwitchPolicy.isSeamless(50f, listOf(50f, 24f)))
        assertFalse(LiveDisplaySwitchPolicy.isSeamless(50f, emptyList()))
    }

    @Test
    fun `platform preference maps the DisplayManager constants`() {
        assertEquals(DeviceMatchPreference.PRE_31, DeviceMatchPreference.fromPlatform(30, 2))
        assertEquals(DeviceMatchPreference.NEVER, DeviceMatchPreference.fromPlatform(31, 0))
        assertEquals(DeviceMatchPreference.SEAMLESS_ONLY, DeviceMatchPreference.fromPlatform(34, 1))
        assertEquals(DeviceMatchPreference.ALWAYS, DeviceMatchPreference.fromPlatform(34, 2))
        assertEquals(DeviceMatchPreference.UNKNOWN, DeviceMatchPreference.fromPlatform(34, -1))
        assertEquals(DeviceMatchPreference.UNKNOWN, DeviceMatchPreference.fromPlatform(34, null))
    }

    @Test
    fun `stored setting falls back to follow`() {
        assertEquals(LiveFrameRateSetting.FOLLOW_DEVICE, LiveFrameRateSetting.fromStored(null))
        assertEquals(LiveFrameRateSetting.FOLLOW_DEVICE, LiveFrameRateSetting.fromStored("garbage"))
        assertEquals(LiveFrameRateSetting.OFF, LiveFrameRateSetting.fromStored("OFF"))
        assertEquals(LiveFrameRateSetting.ON_START_STOP, LiveFrameRateSetting.fromStored("ON_START_STOP"))
    }

    // ---- telemetry helpers ----

    @Test
    fun `freeze correlation reports the switch inside 60 s and nothing outside`() {
        assertNull("no switch", LiveDisplaySwitchCorrelation.within(null, null, 10_000))
        val inside = LiveDisplaySwitchCorrelation.within(1_000, LiveSwitchOutcome.VERIFIED, 5_000)
        assertEquals(4_000L, inside?.msSinceSwitch)
        assertEquals(
            mapOf("ms_since_display_switch" to 4_000L, "display_switch_outcome" to "verified"),
            inside?.toProperties(),
        )
        assertNull("exactly past the window", LiveDisplaySwitchCorrelation.within(0, LiveSwitchOutcome.TIMEOUT, 60_001))
        assertEquals(60_000L, LiveDisplaySwitchCorrelation.within(0, LiveSwitchOutcome.TIMEOUT, 60_000)?.msSinceSwitch)
    }

    @Test
    fun `the switch log feeds correlation and forgets after the window`() {
        var now = 1_000L
        LiveDisplaySwitchLog.resetForTest()
        LiveDisplaySwitchLog.clockMs = { now }
        try {
            assertEquals(emptyMap<String, Any>(), LiveDisplaySwitchLog.correlationProperties())
            LiveDisplaySwitchLog.recordSwitch(LiveSwitchOutcome.TIMEOUT)
            now += 2_500
            assertEquals(
                mapOf("ms_since_display_switch" to 2_500L, "display_switch_outcome" to "timeout"),
                LiveDisplaySwitchLog.correlationProperties(),
            )
            now += 70_000
            assertEquals(emptyMap<String, Any>(), LiveDisplaySwitchLog.correlationProperties())
        } finally {
            LiveDisplaySwitchLog.resetForTest()
        }
    }

    @Test
    fun `report properties carry wire values and rounded rates only`() {
        val props = LiveDisplaySwitchReport(
            decision = Decision.SWITCH,
            fromHz = 60f,
            toHz = 50f,
            contentFps = 23.976f,
            devicePref = DeviceMatchPreference.ALWAYS,
            appSetting = LiveFrameRateSetting.ON_START,
            outcome = LiveSwitchOutcome.VERIFIED,
            switchMs = 1_400,
            paused = true,
        ).toProperties()
        assertEquals("switched", props["decision"])
        assertEquals(60.0, props["from_hz"])
        assertEquals(50.0, props["to_hz"])
        assertEquals(23.976, props["content_fps"])
        assertEquals("always", props["device_pref"])
        assertEquals("start", props["app_setting"])
        assertEquals("verified", props["outcome"])
        assertEquals(1_400L, props["switch_ms"])
        assertEquals(true, props["paused"])
        val skipped = LiveDisplaySwitchReport(
            Decision.SKIPPED_DEVICE_NEVER, 60f, 60f, 25f, DeviceMatchPreference.NEVER, LiveFrameRateSetting.FOLLOW_DEVICE,
        ).toProperties()
        assertFalse("no outcome for a skip", skipped.containsKey("outcome"))
        assertEquals("skipped_device_never", skipped["decision"])
    }

    @Test
    fun `at most one report per tune and skips are capped`() {
        val limiter = LiveDisplaySwitchReportLimiter(maxSkipsPerHour = 2)
        assertTrue(limiter.shouldReport(1, Decision.SKIPPED_DEVICE_NEVER, 0))
        assertFalse("same tune", limiter.shouldReport(1, Decision.SWITCH, 10))
        assertTrue(limiter.shouldReport(2, Decision.SKIPPED_SETTING_OFF, 20))
        assertFalse("skip cap", limiter.shouldReport(3, Decision.SKIPPED_ALREADY_MULTIPLE, 30))
        assertTrue("a switch is always reported", limiter.shouldReport(4, Decision.SWITCH, 40))
        assertFalse("guide is never reported", limiter.shouldReport(5, Decision.GUIDE_NEVER_SWITCHES, 50))
    }

    // ---- watchdog suspension ----

    @Test
    fun `watchdog windows are ignored during the hold and for the window plus settle after it`() {
        assertTrue("hold active", DisplaySwitchWatchdogPolicy.shouldIgnoreWindow(true, null, 1_000, 5_000))
        assertFalse("never held", DisplaySwitchWatchdogPolicy.shouldIgnoreWindow(false, null, 1_000, 5_000))
        assertTrue("window overlaps the hold end", DisplaySwitchWatchdogPolicy.shouldIgnoreWindow(false, 10_000, 14_000, 5_000))
        assertTrue("settle grace", DisplaySwitchWatchdogPolicy.shouldIgnoreWindow(false, 10_000, 17_999, 5_000))
        assertFalse("a clean window after it", DisplaySwitchWatchdogPolicy.shouldIgnoreWindow(false, 10_000, 18_000, 5_000))
    }

    @Test
    fun `leaving Live TV restores for every choice except On when a channel starts`() {
        fun restores(setting: LiveFrameRateSetting?) =
            LiveExitRestorePolicy.restoreOnRelease(setting, ActiveWorkReleaseReason.STOP)
        assertTrue("start+stop restores on exit", restores(LiveFrameRateSetting.ON_START_STOP))
        assertFalse("start keeps the switched mode on exit", restores(LiveFrameRateSetting.ON_START))
        assertTrue("follow device is unchanged", restores(LiveFrameRateSetting.FOLLOW_DEVICE))
        assertTrue("off is unchanged", restores(LiveFrameRateSetting.OFF))
        assertTrue("VOD is unchanged", restores(null))
    }

    @Test
    fun `backgrounding the app restores even for On when a channel starts`() {
        assertTrue(
            "a box left on a content rate outside the app is worse than one re-sync",
            LiveExitRestorePolicy.restoreOnRelease(
                LiveFrameRateSetting.ON_START,
                ActiveWorkReleaseReason.LIFECYCLE_INACTIVE,
            ),
        )
    }
}
