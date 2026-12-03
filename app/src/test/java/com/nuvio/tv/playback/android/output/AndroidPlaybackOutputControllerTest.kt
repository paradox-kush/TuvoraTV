package com.nuvio.tv.playback.android.output

import com.nuvio.tv.playback.core.ActiveWorkReleaseReason
import com.nuvio.tv.playback.core.AudioOutputPreference
import com.nuvio.tv.playback.core.BufferingPreference
import com.nuvio.tv.playback.core.DecoderPreference
import com.nuvio.tv.playback.core.EngineType
import com.nuvio.tv.playback.core.FrameRatePreference
import com.nuvio.tv.playback.core.HdrPreference
import com.nuvio.tv.playback.core.PlaybackOutputRequest
import com.nuvio.tv.playback.core.PlaybackOutputStatus
import com.nuvio.tv.playback.core.PlaybackRequirements
import com.nuvio.tv.playback.core.PlaybackResult
import com.nuvio.tv.playback.core.ResourceBudget
import com.nuvio.tv.playback.core.SessionPriority
import com.nuvio.tv.playback.core.SessionProfile
import com.nuvio.tv.playback.core.SubtitleFidelity
import com.nuvio.tv.playback.core.SurfaceMode
import com.nuvio.tv.playback.core.VideoOutputFacts
import com.nuvio.tv.playback.core.VideoQualityIntent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidPlaybackOutputControllerTest {
    @Test
    fun `apply reports policy and factual waiting states without touching Window`() = runTest {
        val host = FakeHost()
        val controller = controller(host)

        assertEquals(PlaybackOutputStatus.DISABLED, controller.apply(request(1, enabled = false)).status())
        assertEquals(PlaybackOutputStatus.WAITING_FOR_COMMIT, controller.apply(request(2, committed = false)).status())
        assertEquals(PlaybackOutputStatus.WAITING_FOR_FRAME_RATE, controller.apply(request(3, frameRate = null)).status())
        assertEquals(PlaybackOutputStatus.WAITING_FOR_FRAME_RATE, controller.apply(request(3, frameRate = 9f)).status())
        assertEquals(emptyList<Int>(), host.requests)
    }

    @Test
    fun `resolution only waits for video size then switches without inventing a frame rate`() = runTest {
        val host = FakeHost(
            modes = listOf(
                AndroidDisplayMode(1, 1920, 1080, 60f),
                AndroidDisplayMode(4, 3840, 2160, 60f),
            ),
        )
        val controller = controller(host)
        assertEquals(
            PlaybackOutputStatus.WAITING_FOR_VIDEO_SIZE,
            controller.apply(
                request(
                    generation = 1,
                    frameRate = null,
                    preference = FrameRatePreference.OFF,
                    resolutionMatching = true,
                ),
            ).status(),
        )
        assertEquals(
            PlaybackOutputStatus.APPLIED,
            controller.apply(
                request(
                    generation = 1,
                    frameRate = null,
                    preference = FrameRatePreference.OFF,
                    resolutionMatching = true,
                    dimensions = com.nuvio.tv.playback.core.VideoDimensions(3840, 2160),
                ),
            ).status(),
        )
        assertEquals(listOf(4), host.requests)
    }

    @Test
    fun `on start resolution matching waits to make one factual switch`() = runTest {
        val controller = controller(FakeHost())
        assertEquals(
            PlaybackOutputStatus.WAITING_FOR_VIDEO_SIZE,
            controller.apply(request(1, resolutionMatching = true)).status(),
        )
    }

    @Test
    fun `unsupported display and invalid mode topology are typed outcomes`() = runTest {
        val missing = FakeHost(snapshotAvailable = false)
        assertEquals(PlaybackOutputStatus.UNSUPPORTED, controller(missing).apply(request(1)).status())

        val invalid = FakeHost(modes = listOf(AndroidDisplayMode(0, 1920, 1080, 24f)))
        assertEquals(
            PlaybackOutputStatus.NO_COMPATIBLE_MODE,
            controller(invalid).apply(request(1)).status(),
        )
    }

    @Test
    fun `applied requires stable observed mode and a timeout is not claimed as success`() = runTest {
        val switching = FakeHost()
        assertEquals(PlaybackOutputStatus.APPLIED, controller(switching).apply(request(1)).status())
        assertEquals(listOf(2), switching.requests)

        val stuck = FakeHost(applyRequests = false)
        assertEquals(PlaybackOutputStatus.APPLY_NOT_CONFIRMED, controller(stuck).apply(request(1)).status())
        assertEquals(listOf(2), stuck.requests)
    }

    @Test
    fun `equal fact revision deduplicates while a newer revision may retry`() = runTest {
        val host = FakeHost(applyRequests = false)
        val controller = controller(host)
        assertEquals(PlaybackOutputStatus.APPLY_NOT_CONFIRMED, controller.apply(request(1)).status())
        assertEquals(PlaybackOutputStatus.APPLY_NOT_CONFIRMED, controller.apply(request(1)).status())
        assertEquals(listOf(2), host.requests)
        assertEquals(
            PlaybackOutputStatus.APPLY_NOT_CONFIRMED,
            controller.apply(request(1, factsRevision = 1)).status(),
        )
        assertEquals(listOf(2, 2), host.requests)
    }

    @Test
    fun `on start applies once while on rate change may select a new factual cadence`() = runTest {
        val onStartHost = FakeHost()
        val onStart = controller(onStartHost)
        assertEquals(PlaybackOutputStatus.APPLIED, onStart.apply(request(1, frameRate = 24f)).status())
        assertEquals(
            PlaybackOutputStatus.ALREADY_EFFECTIVE,
            onStart.apply(request(1, frameRate = 30f)).status(),
        )
        assertEquals(listOf(2), onStartHost.requests)

        val rateChangeHost = FakeHost()
        val rateChange = controller(rateChangeHost)
        assertEquals(
            PlaybackOutputStatus.APPLIED,
            rateChange.apply(request(1, frameRate = 24f, preference = FrameRatePreference.ON_RATE_CHANGE)).status(),
        )
        assertEquals(
            PlaybackOutputStatus.APPLIED,
            rateChange.apply(request(1, frameRate = 30f, preference = FrameRatePreference.ON_RATE_CHANGE)).status(),
        )
        // 30 fps doubles to the 60 Hz mode (highest exact multiple), not the 30 Hz mode.
        assertEquals(listOf(2, 1), rateChangeHost.requests)
    }

    @Test
    fun `internal release reasons preserve mode and terminal reasons restore original`() = runTest {
        val preserveReasons = listOf(
            ActiveWorkReleaseReason.REBUILD,
            ActiveWorkReleaseReason.RESELECT,
            ActiveWorkReleaseReason.HANDOFF,
            ActiveWorkReleaseReason.SURFACE_LOST,
            // A live zap must not restore and re-switch: two HDMI blackouts per channel change.
            ActiveWorkReleaseReason.REPLACE_REQUEST,
        )
        preserveReasons.forEach { reason ->
            val host = FakeHost()
            val controller = controller(host)
            controller.apply(request(7))
            controller.reset(7, reason)
            assertEquals("$reason must preserve", 2, host.currentModeId)
        }

        val terminalReasons = listOf(
            ActiveWorkReleaseReason.STOP,
            ActiveWorkReleaseReason.COMPLETED,
            ActiveWorkReleaseReason.FAILURE,
            ActiveWorkReleaseReason.LIFECYCLE_INACTIVE,
        )
        terminalReasons.forEach { reason ->
            val host = FakeHost()
            val controller = controller(host)
            controller.apply(request(7))
            controller.reset(7, reason)
            assertEquals("$reason must restore", 1, host.currentModeId)
            controller.reset(7, reason)
            assertEquals(listOf(2, 1), host.requests)
        }
    }

    @Test
    fun `null terminal generation restores while stale generation cannot clobber current owner`() = runTest {
        val host = FakeHost()
        val controller = controller(host)
        controller.apply(request(8))
        controller.reset(7, ActiveWorkReleaseReason.STOP)
        assertEquals(2, host.currentModeId)
        controller.reset(null, ActiveWorkReleaseReason.STOP)
        assertEquals(1, host.currentModeId)
    }

    @Test
    fun `admitted handoff generation inherits output ownership before new facts arrive`() = runTest {
        val host = FakeHost()
        val controller = controller(host)
        controller.apply(request(1))
        controller.reset(1, ActiveWorkReleaseReason.HANDOFF)
        assertEquals(
            PlaybackOutputStatus.WAITING_FOR_FRAME_RATE,
            controller.apply(
                request(
                    generation = 2,
                    frameRate = null,
                    preference = FrameRatePreference.ON_RATE_CHANGE,
                ),
            ).status(),
        )
        controller.reset(1, ActiveWorkReleaseReason.STOP)
        assertEquals(2, host.currentModeId)
        controller.reset(2, ActiveWorkReleaseReason.STOP)
        assertEquals(1, host.currentModeId)
    }

    @Test
    fun `guide or preference off restores original mode`() = runTest {
        val host = FakeHost()
        val controller = controller(host)
        controller.apply(request(1))
        assertEquals(
            PlaybackOutputStatus.DISABLED,
            controller.apply(request(2, enabled = false)).status(),
        )
        assertEquals(listOf(2, 1), host.requests)
    }

    @Test
    fun `live guide keeps the matched mode instead of restoring it`() = runTest {
        val host = FakeHost()
        val controller = controller(host)
        controller.apply(request(1))
        assertEquals(
            PlaybackOutputStatus.DISABLED,
            controller.apply(request(2, enabled = false, retain = true)).status(),
        )
        assertEquals("guide must not trigger an HDMI re-switch", listOf(2), host.requests)
        assertEquals(2, host.currentModeId)

        controller.reset(2, ActiveWorkReleaseReason.STOP)
        assertEquals("leaving Live TV restores the original mode", 1, host.currentModeId)
    }

    @Test
    fun `restore finds the original mode after the display renumbers its mode ids`() = runTest {
        // Android reassigns non-default mode ids after standby/wake (Kodi PR #27892); a cached id
        // is silently ignored and the display would stay at the content rate.
        val host = FakeHost()
        val controller = controller(host)
        controller.apply(request(1))
        assertEquals(2, host.currentModeId)
        host.renumber(mapOf(1 to 11, 2 to 12, 3 to 13))

        controller.reset(1, ActiveWorkReleaseReason.STOP)

        assertEquals(11, host.currentModeId)
    }

    @Test
    fun `actual Window operation failure is a nonfatal typed output status`() = runTest {
        val result = controller(FakeHost(failRequests = true)).apply(request(1))
        assertEquals(PlaybackOutputStatus.APPLY_FAILED, result.status())
        assertEquals(
            PlaybackOutputStatus.APPLY_FAILED,
            controller(FakeHost(failSnapshots = true)).apply(request(1)).status(),
        )
    }

    @Test
    fun `lower fact revision cannot apply after a newer revision`() = runTest {
        val host = FakeHost()
        val controller = controller(host)
        controller.apply(request(1, frameRate = 24f, preference = FrameRatePreference.ON_RATE_CHANGE, factsRevision = 2))
        assertEquals(
            PlaybackOutputStatus.NOT_REQUESTED,
            controller.apply(
                request(1, frameRate = 30f, preference = FrameRatePreference.ON_RATE_CHANGE, factsRevision = 1),
            ).status(),
        )
        assertEquals(listOf(2), host.requests)
    }

    private class RecordingHold(private val events: MutableList<String>, private val host: FakeHost? = null) :
        com.nuvio.tv.playback.core.PlaybackOutputHold {
        override suspend fun begin() { events += "begin(requests=${host?.requests?.size})" }
        override suspend fun end() { events += "end" }
    }

    @Test
    fun `playback is held before the mode request and released only after the display settled`() = runTest {
        val host = FakeHost()
        val events = mutableListOf<String>()
        val controller = controller(host)
        val startedAt = testScheduler.currentTime

        val status = controller.apply(request(1).copy(hold = RecordingHold(events, host))).status()

        assertEquals(PlaybackOutputStatus.APPLIED, status)
        assertEquals("held before the request, released once", listOf("begin(requests=0)", "end"), events)
        assertEquals(
            "the ~2 s settle (frame-rate guide / Plezy DISPLAY_SETTLE_MS) elapsed before release",
            true,
            testScheduler.currentTime - startedAt >= DisplaySwitchHoldPolicy().settleMs,
        )
    }

    @Test
    fun `a switch that never confirms still releases the hold within the ceiling`() = runTest {
        val host = FakeHost(applyRequests = false)
        val events = mutableListOf<String>()
        val controller = controller(host)
        val startedAt = testScheduler.currentTime

        val status = controller.apply(request(1).copy(hold = RecordingHold(events))).status()

        assertEquals(PlaybackOutputStatus.APPLY_NOT_CONFIRMED, status)
        assertEquals(listOf("begin(requests=null)", "end"), events)
        assertEquals(
            "bounded: never longer than the hold ceiling",
            true,
            testScheduler.currentTime - startedAt <= DisplaySwitchHoldPolicy().maxHoldMs,
        )
    }

    @Test
    fun `a failed mode request still releases the hold`() = runTest {
        val events = mutableListOf<String>()
        val status = controller(FakeHost(failRequests = true)).apply(request(1).copy(hold = RecordingHold(events))).status()

        assertEquals(PlaybackOutputStatus.APPLY_FAILED, status)
        assertEquals(listOf("begin(requests=null)", "end"), events)
    }

    @Test
    fun `no switch needed means no hold`() = runTest {
        val events = mutableListOf<String>()
        val host = FakeHost(modes = listOf(AndroidDisplayMode(1, 1920, 1080, 60f)))
        controller(host).apply(request(1, frameRate = 60f).copy(hold = RecordingHold(events)))

        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `settle policy never waits past its ceiling`() {
        val policy = DisplaySwitchHoldPolicy(settleMs = 2_000, maxHoldMs = 6_000)
        assertEquals(2_000L, policy.settleAfterConfirmationMs(1_000))
        assertEquals(1_000L, policy.settleAfterConfirmationMs(5_000))
        assertEquals(0L, policy.settleAfterConfirmationMs(9_000))
    }

    // ---- Fork (B316): live switches obey the box's setting and the Live TV choice ----

    private val liveModes = listOf(
        AndroidDisplayMode(1, 1920, 1080, 60f),
        AndroidDisplayMode(5, 1920, 1080, 50f),
        AndroidDisplayMode(2, 1920, 1080, 24f),
    )

    private fun liveRequest(
        generation: Long,
        setting: com.nuvio.tv.playback.core.LiveFrameRateSetting,
        fps: Float? = 25f,
        hold: com.nuvio.tv.playback.core.PlaybackOutputHold = com.nuvio.tv.playback.core.PlaybackOutputHold.None,
    ) = request(
        generation,
        frameRate = fps,
        enabled = setting != com.nuvio.tv.playback.core.LiveFrameRateSetting.OFF,
        preference = setting.toFrameRatePreference(),
    ).let {
        it.copy(requirements = it.requirements.copy(liveFrameRateSetting = setting), hold = hold)
    }

    @Test
    fun `live device Never blocks the switch even with the app setting On and reports it`() = runTest {
        // The B316 regression: the old code switched 60 -> 50 Hz regardless of the box's own setting.
        val host = FakeHost(modes = liveModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.NEVER)
        val reports = mutableListOf<com.nuvio.tv.playback.core.LiveDisplaySwitchReport>()
        val controller = controller(host, sink = { reports += it })

        val status = controller.apply(
            liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START),
        ).status()

        assertEquals("no switch", emptyList<Int>(), host.requests)
        assertEquals(PlaybackOutputStatus.ALREADY_EFFECTIVE, status)
        assertEquals(1, reports.size)
        assertEquals(
            com.nuvio.tv.playback.core.LiveDisplaySwitchPolicy.Decision.SKIPPED_DEVICE_NEVER,
            reports.single().decision,
        )
        assertEquals("never", reports.single().toProperties()["device_pref"])
    }

    @Test
    fun `live follow with device Always switches pauses and reports a verified switch`() = runTest {
        val host = FakeHost(modes = liveModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.ALWAYS)
        val reports = mutableListOf<com.nuvio.tv.playback.core.LiveDisplaySwitchReport>()
        val events = mutableListOf<String>()
        val controller = controller(host, sink = { reports += it })
        com.nuvio.tv.playback.core.LiveDisplaySwitchLog.resetForTest()

        val status = controller.apply(
            liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.FOLLOW_DEVICE, hold = RecordingHold(events, host)),
        ).status()

        assertEquals(PlaybackOutputStatus.APPLIED, status)
        assertEquals(listOf(5), host.requests)
        assertEquals("held then released", listOf("begin(requests=0)", "end"), events)
        val report = reports.single()
        assertEquals(com.nuvio.tv.playback.core.LiveDisplaySwitchPolicy.Decision.SWITCH, report.decision)
        assertEquals(com.nuvio.tv.playback.core.LiveSwitchOutcome.VERIFIED, report.outcome)
        assertEquals(60f, report.fromHz)
        assertEquals(50f, report.toHz)
        assertEquals(true, report.paused)
        assertEquals(
            "freeze events can name the switch",
            "verified",
            com.nuvio.tv.playback.core.LiveDisplaySwitchLog.correlationProperties()["display_switch_outcome"],
        )
        com.nuvio.tv.playback.core.LiveDisplaySwitchLog.resetForTest()
    }

    @Test
    fun `live follow on Android 11 and older does not take a non-seamless switch`() = runTest {
        // B316: a Shield on Android 11 has no device setting to follow, so the default must not blank the screen.
        val host = FakeHost(modes = liveModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.PRE_31)
        val reports = mutableListOf<com.nuvio.tv.playback.core.LiveDisplaySwitchReport>()
        controller(host, sink = { reports += it })
            .apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.FOLLOW_DEVICE))
        assertEquals(emptyList<Int>(), host.requests)
        assertEquals(
            com.nuvio.tv.playback.core.LiveDisplaySwitchPolicy.Decision.SKIPPED_PRE31_NOT_SEAMLESS,
            reports.single().decision,
        )
    }

    @Test
    fun `live On on Android 11 and older still switches`() = runTest {
        val host = FakeHost(modes = liveModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.PRE_31)
        controller(host).apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START))
        assertEquals(listOf(5), host.requests)
    }

    @Test
    fun `live content that already divides the output rate is not switched`() = runTest {
        val host = FakeHost(modes = liveModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.ALWAYS)
        host.currentModeId = 5 // 50 Hz
        val reports = mutableListOf<com.nuvio.tv.playback.core.LiveDisplaySwitchReport>()
        val status = controller(host, sink = { reports += it })
            .apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START, fps = 25f)).status()

        assertEquals(emptyList<Int>(), host.requests)
        assertEquals(PlaybackOutputStatus.ALREADY_EFFECTIVE, status)
        assertEquals(
            com.nuvio.tv.playback.core.LiveDisplaySwitchPolicy.Decision.SKIPPED_ALREADY_MULTIPLE,
            reports.single().decision,
        )
    }

    @Test
    fun `live seamless-only box does not take a non-seamless switch`() = runTest {
        val host = FakeHost(modes = liveModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.SEAMLESS_ONLY)
        val reports = mutableListOf<com.nuvio.tv.playback.core.LiveDisplaySwitchReport>()
        controller(host, sink = { reports += it })
            .apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START))

        assertEquals(emptyList<Int>(), host.requests)
        assertEquals(
            com.nuvio.tv.playback.core.LiveDisplaySwitchPolicy.Decision.SKIPPED_DEVICE_SEAMLESS_ONLY,
            reports.single().decision,
        )
    }

    @Test
    fun `live seamless-only box takes a switch the display lists as seamless`() = runTest {
        val seamlessModes = listOf(
            AndroidDisplayMode(1, 1920, 1080, 60f, alternativeRefreshRates = listOf(50f)),
            AndroidDisplayMode(5, 1920, 1080, 50f),
        )
        val host = FakeHost(modes = seamlessModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.SEAMLESS_ONLY)
        controller(host).apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START))
        assertEquals(listOf(5), host.requests)
    }

    @Test
    fun `live setting Off never switches and is reported once`() = runTest {
        val host = FakeHost(modes = liveModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.ALWAYS)
        val reports = mutableListOf<com.nuvio.tv.playback.core.LiveDisplaySwitchReport>()
        val controller = controller(host, sink = { reports += it })

        controller.apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.OFF))
        controller.apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.OFF))

        assertEquals(emptyList<Int>(), host.requests)
        assertEquals(1, reports.size)
        assertEquals(
            com.nuvio.tv.playback.core.LiveDisplaySwitchPolicy.Decision.SKIPPED_SETTING_OFF,
            reports.single().decision,
        )
    }

    @Test
    fun `live On when a channel starts keeps the switched mode when leaving Live TV`() = runTest {
        val host = FakeHost(modes = liveModes)
        val controller = controller(host)
        controller.apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START))
        val switched = host.currentModeId
        assertEquals("the live switch happened", listOf(switched), host.requests)

        controller.reset(1, ActiveWorkReleaseReason.STOP)
        assertEquals("leaving keeps the switched mode", switched, host.currentModeId)
        assertEquals("no restore request", listOf(switched), host.requests)
    }

    @Test
    fun `live On at start and back restores the original mode when leaving Live TV`() = runTest {
        val host = FakeHost(modes = liveModes)
        val controller = controller(host)
        controller.apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START_STOP))
        val switched = host.currentModeId
        assertTrue("the live switch happened", switched != 1)

        controller.reset(1, ActiveWorkReleaseReason.STOP)
        assertEquals("leaving restores the pre-live mode", 1, host.currentModeId)
    }

    @Test
    fun `live On when a channel starts still restores when the app is backgrounded`() = runTest {
        val host = FakeHost(modes = liveModes)
        val controller = controller(host)
        controller.apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START))
        controller.reset(1, ActiveWorkReleaseReason.LIFECYCLE_INACTIVE)
        assertEquals(1, host.currentModeId)
    }

    @Test
    fun `a live zap never restores for On at start and back`() = runTest {
        val host = FakeHost(modes = liveModes)
        val controller = controller(host)
        controller.apply(liveRequest(1, com.nuvio.tv.playback.core.LiveFrameRateSetting.ON_START_STOP))
        val switched = host.currentModeId
        controller.reset(1, ActiveWorkReleaseReason.REPLACE_REQUEST)
        assertEquals("a zap must not cost a second HDMI re-sync", switched, host.currentModeId)
    }

    @Test
    fun `VOD requests are untouched by the live gate`() = runTest {
        val host = FakeHost(modes = liveModes, devicePref = com.nuvio.tv.playback.core.DeviceMatchPreference.NEVER)
        val reports = mutableListOf<com.nuvio.tv.playback.core.LiveDisplaySwitchReport>()
        controller(host, sink = { reports += it }).apply(request(1, frameRate = 24f))

        assertEquals(listOf(2), host.requests)
        assertEquals(emptyList<com.nuvio.tv.playback.core.LiveDisplaySwitchReport>(), reports)
    }

    private fun TestScope.controller(
        host: FakeHost,
        sink: com.nuvio.tv.playback.core.LiveDisplaySwitchSink = com.nuvio.tv.playback.core.LiveDisplaySwitchSink.None,
    ) = AndroidPlaybackOutputController(
        host = host,
        liveSwitchSink = sink,
        mainDispatcher = StandardTestDispatcher(testScheduler),
        clockMs = { testScheduler.currentTime },
        verification = DisplayModeVerificationPolicy(
            pollIntervalMs = 1,
            maximumPolls = 2,
            stablePollsRequired = 2,
        ),
    )

    private fun request(
        generation: Long,
        enabled: Boolean = true,
        committed: Boolean = true,
        frameRate: Float? = 24f,
        preference: FrameRatePreference = FrameRatePreference.ON_START,
        resolutionMatching: Boolean = false,
        dimensions: com.nuvio.tv.playback.core.VideoDimensions? = null,
        factsRevision: Long = 0,
        retain: Boolean = false,
    ) = PlaybackOutputRequest(
        generation = generation,
        requirements = requirements(enabled, preference, resolutionMatching, retain),
        facts = VideoOutputFacts(revision = factsRevision, frameRate = frameRate, dimensions = dimensions),
        committed = committed,
    )

    private fun requirements(
        enabled: Boolean,
        preference: FrameRatePreference,
        resolutionMatching: Boolean,
        retain: Boolean = false,
    ) = PlaybackRequirements(
        profile = SessionProfile.FULLSCREEN,
        priority = SessionPriority.QUALITY_AND_STABILITY,
        qualityIntent = VideoQualityIntent.FULL,
        displayModeSwitchAllowed = enabled,
        retainDisplayMode = retain,
        resolutionMatchingEnabled = resolutionMatching,
        frameRatePreference = preference,
        hdrPreference = HdrPreference.AUTO,
        decoderPreference = DecoderPreference.AUTO,
        softwareDecodeFallbackAllowed = false,
        subtitleFidelity = SubtitleFidelity.COMPATIBLE,
        subtitlesEnabled = false,
        audioOutput = AudioOutputPreference.AUTO,
        pcmProcessingAllowed = true,
        buffering = BufferingPreference.RECOMMENDED,
        gpuRenderingAllowed = false,
        eligibleEngines = setOf(EngineType.MEDIA3),
        allowedSurfaceModes = setOf(SurfaceMode.SURFACE_VIEW),
        secureOutputRequired = false,
        resourceBudget = ResourceBudget(),
    )

    private fun PlaybackResult<com.nuvio.tv.playback.core.PlaybackOutputApplication>.status() =
        (this as PlaybackResult.Success).value.status

    private class FakeHost(
        private val snapshotAvailable: Boolean = true,
        private var modes: List<AndroidDisplayMode> = listOf(
            AndroidDisplayMode(1, 1920, 1080, 60f),
            AndroidDisplayMode(2, 1920, 1080, 24f),
            AndroidDisplayMode(3, 1920, 1080, 30f),
        ),
        private val applyRequests: Boolean = true,
        private val failRequests: Boolean = false,
        private val failSnapshots: Boolean = false,
        private val devicePref: com.nuvio.tv.playback.core.DeviceMatchPreference =
            com.nuvio.tv.playback.core.DeviceMatchPreference.UNKNOWN,
    ) : AndroidDisplayModeHost {
        override fun deviceMatchPreference() = devicePref

        var currentModeId: Int = 1
        val requests = mutableListOf<Int>()

        override fun snapshot(): AndroidDisplayModeSnapshot? {
            if (failSnapshots) error("synthetic snapshot failure")
            return if (snapshotAvailable) {
                AndroidDisplayModeSnapshot(currentModeId, modes)
            } else {
                null
            }
        }

        fun renumber(ids: Map<Int, Int>) {
            modes = modes.map { it.copy(modeId = ids.getValue(it.modeId)) }
            currentModeId = ids.getValue(currentModeId)
        }

        override fun requestMode(modeId: Int) {
            if (failRequests) error("synthetic host failure")
            requests += modeId
            // Like Android, an id the display no longer offers is silently ignored.
            if (applyRequests && modes.any { it.modeId == modeId }) currentModeId = modeId
        }
    }
}
