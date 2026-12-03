package com.nuvio.tv.playback.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRequirementsResolverTest {
    private val resolver = DefaultPlaybackRequirementsResolver()

    @Test
    fun `AUTO product policy prefers libmpv for Live and Media3 for VOD`() = runTest {
        val live = resolve(input(summary = requestSummary(contentType = ContentType.LIVE)))
        val vod = resolve(input(summary = requestSummary(contentType = ContentType.VOD)))

        assertEquals(listOf(EngineType.LIBMPV, EngineType.MEDIA3), live.preferredEngineOrder)
        assertEquals(listOf(EngineType.MEDIA3, EngineType.LIBMPV), vod.preferredEngineOrder)
    }

    @Test
    fun `explicit override and compatibility history outrank Live product default`() = runTest {
        val history = resolve(
            input(
                summary = requestSummary(ContentType.LIVE),
                preferredEngineOrder = listOf(EngineType.MEDIA3),
            ),
        )
        val explicit = resolve(
            input(
                summary = requestSummary(ContentType.LIVE),
                preferences = PlaybackPreferences.recommended().copy(engine = EnginePreference.MEDIA3),
                preferredEngineOrder = listOf(EngineType.LIBMPV),
            ),
        )

        assertEquals(listOf(EngineType.MEDIA3, EngineType.LIBMPV), history.preferredEngineOrder)
        assertEquals(listOf(EngineType.MEDIA3, EngineType.LIBMPV), explicit.preferredEngineOrder)
    }

    @Test
    fun `guide uses viewport headroom without forcing HDR display switching or GPU`() = runTest {
        val resolved = resolve(
            input(
                profile = SessionProfile.GUIDE,
                evidence = adaptiveHls,
                preferences = PlaybackPreferences(
                    subtitles = SubtitlePreference(enabled = true, fidelity = SubtitleFidelity.FULL),
                    display = DisplayPreference(
                        frameRate = FrameRatePreference.ON_RATE_CHANGE,
                        resolutionMatching = true,
                    ),
                    video = VideoPreference(hdr = HdrPreference.DOLBY_VISION),
                ),
                previewViewport = VideoDimensions(640, 360),
            ),
        )

        assertEquals(SessionPriority.STARTUP_SPEED, resolved.priority)
        assertEquals(VideoQualityIntent.PREVIEW, resolved.qualityIntent)
        assertEquals(VideoDimensions(640, 360), resolved.preferredAdaptiveDimensions)
        assertEquals(VideoDimensions(960, 540), resolved.adaptiveDimensionCeiling)
        assertNull(resolved.bitrateCeiling)
        assertFalse(resolved.displayModeSwitchAllowed)
        assertFalse(resolved.resolutionMatchingEnabled)
        assertEquals(FrameRatePreference.OFF, resolved.frameRatePreference)
        assertEquals(HdrPreference.AUTO, resolved.hdrPreference)
        assertTrue(resolved.subtitlesEnabled)
        assertEquals(SubtitleFidelity.FULL, resolved.subtitleFidelity)
        assertEquals(BufferingPreference.LOW_LATENCY_LIVE, resolved.buffering)
        assertFalse(resolved.gpuRenderingAllowed)
    }

    @Test
    fun `guide headroom is capped by the current display`() = runTest {
        val resolved = resolve(
            input(
                profile = SessionProfile.GUIDE,
                evidence = adaptiveHls,
                capabilities = capabilities(displayDimensions = VideoDimensions(1280, 720)),
                previewViewport = VideoDimensions(1000, 600),
            ),
        )

        assertEquals(VideoDimensions(1280, 720), resolved.adaptiveDimensionCeiling)
    }

    @Test
    fun `raw transport stream retains original rendition without fake preview ceiling`() = runTest {
        val resolved = resolve(
            input(
                profile = SessionProfile.GUIDE,
                evidence = StreamEvidence(
                    delivery = EvidenceFact(
                        DeliveryType.RAW_TRANSPORT_STREAM,
                        EvidenceProvenance.PROVIDER_DECLARED,
                    ),
                    container = EvidenceFact(ContainerType.MPEG_TS, EvidenceProvenance.EXTRACTOR_CONFIRMED),
                    dimensions = EvidenceFact(VideoDimensions(1920, 1080), EvidenceProvenance.EXTRACTOR_CONFIRMED),
                    adaptive = EvidenceFact(false, EvidenceProvenance.EXTRACTOR_CONFIRMED),
                ),
                previewViewport = VideoDimensions(640, 360),
                budget = ResourceBudget(networkBitrateCeiling = 3_000_000),
            ),
        )

        assertNull(resolved.preferredAdaptiveDimensions)
        assertNull(resolved.adaptiveDimensionCeiling)
        assertNull(resolved.bitrateCeiling)
    }

    @Test
    fun `fullscreen admits supported output preferences and rejects unproven forced HDR`() = runTest {
        val preferences = PlaybackPreferences(
            audio = AudioPreference(output = AudioOutputPreference.PASSTHROUGH),
            display = DisplayPreference(
                frameRate = FrameRatePreference.ON_RATE_CHANGE,
                resolutionMatching = true,
            ),
            video = VideoPreference(hdr = HdrPreference.DOLBY_VISION),
        )
        val resolved = resolve(
            input(
                profile = SessionProfile.FULLSCREEN,
                evidence = adaptiveHls,
                preferences = preferences,
                capabilities = capabilities(
                    hdrTypes = setOf(HdrType.HDR10),
                    encodedAudioFormats = setOf(AudioCodec.AC3),
                ),
            ),
        )

        assertEquals(SessionPriority.QUALITY_AND_STABILITY, resolved.priority)
        assertEquals(VideoDimensions(3840, 2160), resolved.adaptiveDimensionCeiling)
        assertTrue(resolved.displayModeSwitchAllowed)
        assertTrue(resolved.resolutionMatchingEnabled)
        assertEquals(FrameRatePreference.ON_RATE_CHANGE, resolved.frameRatePreference)
        assertEquals(HdrPreference.AUTO, resolved.hdrPreference)
        assertEquals(AudioOutputPreference.PASSTHROUGH, resolved.audioOutput)
        assertFalse(resolved.pcmProcessingAllowed)
    }

    @Test
    fun `fullscreen AFR does not depend on resolution matching`() = runTest {
        val resolved = resolve(
            input(
                profile = SessionProfile.FULLSCREEN,
                evidence = adaptiveHls,
                preferences = PlaybackPreferences(
                    display = DisplayPreference(
                        frameRate = FrameRatePreference.ON_START,
                        resolutionMatching = false,
                    ),
                ),
            ),
        )

        assertTrue(resolved.displayModeSwitchAllowed)
        assertFalse(resolved.resolutionMatchingEnabled)
        assertEquals(FrameRatePreference.ON_START, resolved.frameRatePreference)
    }

    @Test
    fun `passthrough requires affirmative stream codec and active route format evidence`() = runTest {
        val preferences = PlaybackPreferences(
            audio = AudioPreference(output = AudioOutputPreference.PASSTHROUGH),
        )

        val missingRouteEvidence = resolve(
            input(evidence = adaptiveHls, preferences = preferences),
        )
        val missingStreamEvidence = resolve(
            input(
                evidence = adaptiveHls.copy(audioCodec = null),
                preferences = preferences,
                capabilities = capabilities(encodedAudioFormats = setOf(AudioCodec.AC3)),
            ),
        )

        assertEquals(AudioOutputPreference.AUTO, missingRouteEvidence.audioOutput)
        assertTrue(missingRouteEvidence.pcmProcessingAllowed)
        assertEquals(AudioOutputPreference.AUTO, missingStreamEvidence.audioOutput)
        assertTrue(missingStreamEvidence.pcmProcessingAllowed)
    }

    @Test
    fun `explicit secure output and DRM conservatively admit only secure Media3`() = runTest {
        val secureSummary = requestSummary(hasDrm = true)
        val resolved = resolve(
            input(
                summary = secureSummary,
                evidence = adaptiveHls,
                capabilities = capabilities(
                    surfaces = SurfaceCapabilities(
                        surfaceViewSupported = true,
                        textureViewSupported = true,
                        nativeEmbedSupported = true,
                        secureSurfaceSupported = true,
                        secureNativeEmbedSupported = false,
                        gpuRenderingSupported = true,
                        secureGpuRenderingSupported = false,
                    ),
                ),
                secureOutputRequired = true,
            ),
        )

        assertTrue(resolved.secureOutputRequired)
        assertEquals(setOf(EngineType.MEDIA3), resolved.eligibleEngines)
        assertEquals(setOf(SurfaceMode.SURFACE_VIEW), resolved.allowedSurfaceModes)
    }

    @Test
    fun `DRM restricts engine without inventing secure surface requirement`() = runTest {
        val resolved = resolve(
            input(
                summary = requestSummary(hasDrm = true),
                evidence = adaptiveHls,
            ),
        )

        assertFalse(resolved.secureOutputRequired)
        assertEquals(setOf(EngineType.MEDIA3), resolved.eligibleEngines)
        assertTrue(SurfaceMode.TEXTURE_VIEW in resolved.allowedSurfaceModes)
    }

    @Test
    fun `network ceiling remains absent unless supplied by budget evidence`() = runTest {
        val withoutEvidence = resolve(input(evidence = adaptiveHls))
        val withEvidence = resolve(
            input(
                evidence = adaptiveHls,
                budget = ResourceBudget(networkBitrateCeiling = 3_000_000),
            ),
        )

        assertNull(withoutEvidence.bitrateCeiling)
        assertEquals(3_000_000L, withEvidence.bitrateCeiling)
    }

    @Test
    fun `effective buffer audio and subtitle settings reach the adapter contract`() = runTest {
        val customBuffer = CustomBufferPreference(1_000, 20_000, 500, 1_000)
        val preferences = PlaybackPreferences(
            buffering = BufferingPreference.CUSTOM,
            customBuffer = customBuffer,
            audio = AudioPreference(
                output = AudioOutputPreference.PCM,
                downmixToStereo = true,
                normalization = true,
                skipSilence = true,
                preferredLanguage = "eng",
                delayMs = 125,
            ),
            subtitles = SubtitlePreference(
                enabled = true,
                preferredLanguage = "spa",
                delayMs = -250,
            ),
        )

        // The buffer preference is a VOD contract: live always runs the low-latency live buffer.
        val resolved = resolve(input(summary = requestSummary(contentType = ContentType.VOD), preferences = preferences))

        assertEquals(customBuffer, resolved.customBuffer)
        assertTrue(resolved.audioDownmixToStereo)
        assertTrue(resolved.audioNormalization)
        assertTrue(resolved.audioSkipSilence)
        assertEquals("eng", resolved.preferredAudioLanguage)
        assertEquals(125L, resolved.audioDelayMs)
        assertEquals("spa", resolved.preferredSubtitleLanguage)
        assertEquals(-250L, resolved.subtitleDelayMs)
    }

    @Test
    fun `surface constraints can make every graph ineligible`() = runTest {
        val result = resolver.resolve(
            input(
                evidence = adaptiveHls,
                allowedSurfaceModes = setOf(SurfaceMode.GPU_RENDER),
                capabilities = capabilities(
                    surfaces = SurfaceCapabilities(
                        surfaceViewSupported = true,
                        textureViewSupported = false,
                        nativeEmbedSupported = false,
                        gpuRenderingSupported = false,
                    ),
                ),
            ),
        )

        val failure = result as PlaybackResult.Failure
        assertEquals(FailureCode.NO_ELIGIBLE_GRAPH, failure.failure.code)
        assertEquals(FailureDomain.DEVICE_RESOURCE, failure.failure.domain)
    }

    @Test
    fun `disallowed surface budget rejects the environment`() = runTest {
        val result = resolver.resolve(
            input(
                budget = ResourceBudget(surfaceCost = ResourceAllowance.DISALLOWED),
            ),
        )

        assertTrue(result is PlaybackResult.Failure)
    }

    @Test
    fun `requirements rejection reports which constraint left no engine or surface`() = runTest {
        suspend fun rejectedBy(input: PlaybackRequirementsInput): GraphRejection {
            val failure = (resolver.resolve(input) as PlaybackResult.Failure).failure
            assertEquals(FailureCode.NO_ELIGIBLE_GRAPH, failure.code)
            return requireNotNull(failure.graphRejection) { "NO_ELIGIBLE_GRAPH must say why" }
        }

        val noSurface = rejectedBy(input(budget = ResourceBudget(surfaceCost = ResourceAllowance.DISALLOWED)))
        assertEquals(GraphRejectionReason.ENGINE_OR_SURFACE, noSurface.rejectedBy)
        // Graphs were never built on this path, so there is no candidate count to report.
        assertNull(noSurface.candidateGraphs)

        val engineSurfaceMismatch = rejectedBy(
            input(eligibleEngines = setOf(EngineType.LIBMPV), allowedSurfaceModes = setOf(SurfaceMode.SURFACE_VIEW)),
        )
        assertEquals(GraphRejectionReason.ENGINE_OR_SURFACE, engineSurfaceMismatch.rejectedBy)

        val drmOnMpvOnly = rejectedBy(
            input(summary = requestSummary(hasDrm = true), eligibleEngines = setOf(EngineType.LIBMPV)),
        )
        assertEquals(GraphRejectionReason.DRM_OR_SCHEME, drmOnMpvOnly.rejectedBy)

        val rtmpOnMedia3Only = rejectedBy(
            input(summary = requestSummary().copy(scheme = "rtmp"), eligibleEngines = setOf(EngineType.MEDIA3)),
        )
        assertEquals(GraphRejectionReason.DRM_OR_SCHEME, rtmpOnMedia3Only.rejectedBy)

        val pinnedWithoutFallback = rejectedBy(
            input(
                preferences = PlaybackPreferences.recommended()
                    .copy(engine = EnginePreference.LIBMPV, automaticFallback = false),
                eligibleEngines = setOf(EngineType.MEDIA3),
            ),
        )
        assertEquals(GraphRejectionReason.ENGINE_PREFERENCE, pinnedWithoutFallback.rejectedBy)
    }

    @Test
    fun `requirements rejection carries the stream fact codes`() = runTest {
        val failure = resolver.resolve(
            input(
                evidence = adaptiveHls.copy(
                    videoCodec = EvidenceFact(VideoCodec.AVC, EvidenceProvenance.MANIFEST_CONFIRMED),
                    dimensions = EvidenceFact(VideoDimensions(1280, 720), EvidenceProvenance.MANIFEST_CONFIRMED),
                ),
                budget = ResourceBudget(surfaceCost = ResourceAllowance.DISALLOWED),
            ),
        ) as PlaybackResult.Failure
        assertEquals(
            StreamFactCodes(StreamCodecCode.H264, StreamContainerCode.HLS, StreamHeightCode.HD, null),
            failure.failure.graphRejection?.stream,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `network budget ceiling must be positive when present`() {
        ResourceBudget(networkBitrateCeiling = 0)
    }

    @Test
    fun `quality-only change applies in place`() {
        val previous = requirements(adaptiveCeiling = VideoDimensions(960, 540))
        val next = previous.copy(adaptiveDimensionCeiling = null)

        val diff = PlaybackRequirementsDiffClassifier.classify(previous, next)

        assertEquals(ChangeImpact.APPLY_IN_PLACE, diff.impact)
        assertEquals(setOf(RequirementsField.ADAPTIVE_QUALITY), diff.changedFields)
    }

    @Test
    fun `buffering change rebuilds current graph`() {
        val previous = requirements()
        val next = previous.copy(buffering = BufferingPreference.BALANCED)

        val diff = PlaybackRequirementsDiffClassifier.classify(previous, next)

        assertEquals(ChangeImpact.REBUILD_CURRENT_GRAPH, diff.impact)
        assertEquals(setOf(RequirementsField.BUFFERING), diff.changedFields)
    }

    @Test
    fun `resolution matching change is a display output change applied in place`() {
        // The output controller owns display modes and is re-run by the in-place apply path;
        // no engine reads these fields, so rebuilding the player for them only cost a black gap.
        val previous = requirements().copy(resolutionMatchingEnabled = false)
        val next = previous.copy(resolutionMatchingEnabled = true)

        val diff = PlaybackRequirementsDiffClassifier.classify(previous, next)

        assertEquals(ChangeImpact.APPLY_IN_PLACE, diff.impact)
        assertEquals(setOf(RequirementsField.DISPLAY_OUTPUT), diff.changedFields)
    }

    @Test
    fun `engine or surface eligibility change reselects graph`() {
        val previous = requirements()
        val next = previous.copy(
            eligibleEngines = setOf(EngineType.LIBMPV),
            preferredEngineOrder = listOf(EngineType.LIBMPV),
            allowedSurfaceModes = setOf(SurfaceMode.NATIVE_EMBED),
        )

        val diff = PlaybackRequirementsDiffClassifier.classify(previous, next)

        assertEquals(ChangeImpact.RESELECT_GRAPH, diff.impact)
        assertTrue(RequirementsField.ENGINE_ELIGIBILITY in diff.changedFields)
        assertTrue(RequirementsField.SURFACE_ELIGIBILITY in diff.changedFields)
    }

    @Test
    fun `subtitle fidelity or audio output change reselects graph`() {
        val previous = requirements()
        val subtitleChange = previous.copy(
            subtitlesEnabled = true,
            subtitleFidelity = SubtitleFidelity.FULL,
        )
        val audioChange = previous.copy(audioOutput = AudioOutputPreference.PASSTHROUGH)

        assertEquals(
            ChangeImpact.RESELECT_GRAPH,
            PlaybackRequirementsDiffClassifier.classify(previous, subtitleChange).impact,
        )
        assertEquals(
            ChangeImpact.RESELECT_GRAPH,
            PlaybackRequirementsDiffClassifier.classify(previous, audioChange).impact,
        )
    }

    @Test
    fun `track selection and skip silence apply in place while audio pipeline and buffer rebuild`() {
        val previous = requirements()
        val trackSelection = previous.copy(
            subtitlesEnabled = true,
            preferredSubtitleLanguage = "eng",
            subtitleDelayMs = 200,
            preferredAudioLanguage = "spa",
            audioDelayMs = -100,
        )
        val runtimeProcessing = previous.copy(audioSkipSilence = true)
        val audioPipeline = previous.copy(audioNormalization = true)
        val buffer = previous.copy(
            buffering = BufferingPreference.CUSTOM,
            customBuffer = CustomBufferPreference(1_000, 20_000, 500, 1_000),
        )

        assertEquals(
            ChangeImpact.APPLY_IN_PLACE,
            PlaybackRequirementsDiffClassifier.classify(previous, trackSelection).impact,
        )
        assertEquals(
            ChangeImpact.APPLY_IN_PLACE,
            PlaybackRequirementsDiffClassifier.classify(previous, runtimeProcessing).impact,
        )
        assertEquals(
            ChangeImpact.REBUILD_CURRENT_GRAPH,
            PlaybackRequirementsDiffClassifier.classify(previous, audioPipeline).impact,
        )
        assertEquals(
            ChangeImpact.REBUILD_CURRENT_GRAPH,
            PlaybackRequirementsDiffClassifier.classify(previous, buffer).impact,
        )
    }

    private suspend fun resolve(input: PlaybackRequirementsInput): PlaybackRequirements {
        val result = resolver.resolve(input)
        return (result as PlaybackResult.Success).value
    }

    @Test
    fun `live uses the low-latency buffer in every profile so a guide promote applies in place`() = runTest {
        // The guide forces LOW_LATENCY_LIVE for zap speed. If fullscreen used the buffer
        // preference instead, every preview->fullscreen promote would rebuild the player just to
        // resize a buffer. The buffer preference is a VOD setting — and the legacy importer marks
        // most upgraded devices CUSTOM without the user ever choosing one (field: Onn rebuilt with
        // changed_fields=BUFFERING,GPU_RENDERING,PROFILE) — so live ignores it in both profiles.
        val fullscreenLive = resolve(input(profile = SessionProfile.FULLSCREEN))
        assertEquals(BufferingPreference.LOW_LATENCY_LIVE, fullscreenLive.buffering)

        val legacyCustom = PlaybackPreferences(
            buffering = BufferingPreference.CUSTOM,
            customBuffer = CustomBufferPreference(15_000, 45_000, 5_000, 3_000),
        )
        val guide = resolve(input(profile = SessionProfile.GUIDE, preferences = legacyCustom))
        val fullscreen = resolve(input(profile = SessionProfile.FULLSCREEN, preferences = legacyCustom))
        assertEquals(BufferingPreference.LOW_LATENCY_LIVE, fullscreen.buffering)
        assertNull(fullscreen.customBuffer)
        val diff = PlaybackRequirementsDiffClassifier.classify(guide, fullscreen)
        assertEquals(diff.changedFields.toString(), ChangeImpact.APPLY_IN_PLACE, diff.impact)

        val vod = resolve(input(summary = requestSummary(contentType = ContentType.VOD), preferences = legacyCustom))
        assertEquals(BufferingPreference.CUSTOM, vod.buffering)
    }

    @Test
    fun `a chosen live buffer length is one custom buffer for guide and fullscreen alike`() = runTest {
        // F13: both profiles get the same buffer, so the guide->fullscreen promote still applies in
        // place; VOD keeps its own buffering preference.
        val liveResolver = DefaultPlaybackRequirementsResolver(liveBufferSeconds = 20)
        suspend fun resolveWith(input: PlaybackRequirementsInput) =
            (liveResolver.resolve(input) as PlaybackResult.Success).value
        val guide = resolveWith(input(profile = SessionProfile.GUIDE))
        val fullscreen = resolveWith(input(profile = SessionProfile.FULLSCREEN))
        val expected = CustomBufferPreference(20_000, 40_000, 1_500, 10_000)
        assertEquals(BufferingPreference.CUSTOM, guide.buffering)
        assertEquals(expected, guide.customBuffer)
        assertEquals(expected, fullscreen.customBuffer)
        val diff = PlaybackRequirementsDiffClassifier.classify(guide, fullscreen)
        assertEquals(diff.changedFields.toString(), ChangeImpact.APPLY_IN_PLACE, diff.impact)

        val vod = resolveWith(input(summary = requestSummary(contentType = ContentType.VOD)))
        assertEquals(PlaybackPreferences.recommended().buffering, vod.buffering)
        assertNull(vod.customBuffer)
    }

    @Test
    fun `auto live buffer keeps the low-latency default`() = runTest {
        val auto = (DefaultPlaybackRequirementsResolver(liveBufferSeconds = LiveBufferPolicy.AUTO)
            .resolve(input()) as PlaybackResult.Success).value
        assertEquals(BufferingPreference.LOW_LATENCY_LIVE, auto.buffering)
        assertNull(auto.customBuffer)
    }

    @Test
    fun `live buffer choices snap and map to engine numbers`() {
        assertEquals(10, LiveBufferPolicy.normalize(12))
        assertEquals(60, LiveBufferPolicy.normalize(600))
        assertEquals(LiveBufferPolicy.AUTO, LiveBufferPolicy.normalize(-1))
        assertNull(LiveBufferPolicy.customBuffer(0))
        assertEquals(CustomBufferPreference(5_000, 10_000, 1_500, 5_000), LiveBufferPolicy.customBuffer(5))
    }

    @Test
    fun `RTMP and raw RTP links never go to Media3`() = runTest {
        // The build has no Media3 RTMP data source and Media3 only speaks RTP inside RTSP: such a
        // link could only fail on Media3, then hand off. Route it to libmpv up front.
        listOf("rtmp", "rtmps", "rtp").forEach { scheme ->
            val resolved = resolve(input(summary = requestSummary().copy(scheme = scheme)))
            assertFalse("$scheme must not be eligible for Media3", EngineType.MEDIA3 in resolved.eligibleEngines)
            assertTrue(EngineType.LIBMPV in resolved.eligibleEngines)
        }
        val http = resolve(input(summary = requestSummary().copy(scheme = "http")))
        assertTrue(EngineType.MEDIA3 in http.eligibleEngines)
    }

    @Test
    fun `Media3 ranks after libmpv when audio processing it cannot apply is requested`() = runTest {
        // Field (2026-10-02, onn + SWTV): every Media3 attempt failed AUDIO_OUTPUT_FAILED at
        // ENGINE_START because the user had an audio delay / downmix / normalization set, which
        // the Media3 adapter refuses. The policy picked a graph certain to be refused.
        val delayed = PlaybackPreferences(audio = AudioPreference(delayMs = 120))
        val vod = resolve(input(summary = requestSummary(contentType = ContentType.VOD), preferences = delayed))
        assertEquals(EngineType.LIBMPV, vod.preferredEngineOrder.first())
        assertEquals(120L, vod.audioDelayMs)

        val plain = resolve(input(summary = requestSummary(contentType = ContentType.VOD)))
        assertEquals(EngineType.MEDIA3, plain.preferredEngineOrder.first())
    }

    @Test
    fun `a Media3-only fallback drops cosmetic processing so video still starts`() = runTest {
        // Owner decision 2026-10-02: video is priority. When libmpv has failed (or is otherwise
        // ineligible), Media3 starts without the processing it cannot apply instead of failing.
        val processing = PlaybackPreferences(
            audio = AudioPreference(downmixToStereo = true, normalization = true, delayMs = 120),
            subtitles = SubtitlePreference(delayMs = 500),
        )
        val resolved = resolve(input(preferences = processing, eligibleEngines = setOf(EngineType.MEDIA3)))

        assertEquals(setOf(EngineType.MEDIA3), resolved.eligibleEngines)
        assertFalse(resolved.audioDownmixToStereo)
        assertFalse(resolved.audioNormalization)
        assertEquals(0L, resolved.audioDelayMs)
        assertEquals(0L, resolved.subtitleDelayMs)
    }

    @Test
    fun `live fullscreen follows the device by default and still allows a mode switch`() = runTest {
        // B316: the default asks for ON_START; the device gate (box "Match content frame rate") runs in
        // the output controller. A stored legacy OFF no longer forces anything for live.
        val storedOff = PlaybackPreferences(display = DisplayPreference(frameRate = FrameRatePreference.OFF))
        val resolved = resolve(input(profile = SessionProfile.FULLSCREEN, preferences = storedOff))

        assertTrue(resolved.displayModeSwitchAllowed)
        assertEquals(FrameRatePreference.ON_START, resolved.frameRatePreference)
        assertEquals(LiveFrameRateSetting.FOLLOW_DEVICE, resolved.liveFrameRateSetting)
        assertFalse(resolved.retainDisplayMode)
    }

    @Test
    fun `live Off setting does not allow a display mode switch even though old code forced ON_START`() = runTest {
        // B316 regression: the old resolver turned a stored/requested OFF into ON_START for live.
        val storedOff = PlaybackPreferences(display = DisplayPreference(frameRate = FrameRatePreference.OFF))
        val off = (DefaultPlaybackRequirementsResolver(liveFrameRate = LiveFrameRateSetting.OFF)
            .resolve(input(profile = SessionProfile.FULLSCREEN, preferences = storedOff)) as PlaybackResult.Success).value

        assertFalse("Off must not switch the display", off.displayModeSwitchAllowed)
        assertEquals(FrameRatePreference.OFF, off.frameRatePreference)
        assertEquals(LiveFrameRateSetting.OFF, off.liveFrameRateSetting)
    }

    @Test
    fun `live On choices request the frame rate whatever the stored VOD value is`() = runTest {
        val storedOff = PlaybackPreferences(display = DisplayPreference(frameRate = FrameRatePreference.OFF))
        for (setting in listOf(LiveFrameRateSetting.ON_START, LiveFrameRateSetting.ON_START_STOP)) {
            val resolved = (DefaultPlaybackRequirementsResolver(liveFrameRate = setting)
                .resolve(input(profile = SessionProfile.FULLSCREEN, preferences = storedOff)) as PlaybackResult.Success).value
            assertTrue(setting.name, resolved.displayModeSwitchAllowed)
            assertEquals(setting.name, FrameRatePreference.ON_START, resolved.frameRatePreference)
        }
    }

    @Test
    fun `live guide never switches whatever the Live TV setting is`() = runTest {
        val resolved = (DefaultPlaybackRequirementsResolver(liveFrameRate = LiveFrameRateSetting.ON_START)
            .resolve(input(profile = SessionProfile.GUIDE, previewViewport = VideoDimensions(640, 360))) as PlaybackResult.Success).value
        assertFalse(resolved.displayModeSwitchAllowed)
        assertEquals(FrameRatePreference.OFF, resolved.frameRatePreference)
    }

    @Test
    fun `live guide keeps the matched display mode without starting a switch`() = runTest {
        val resolved = resolve(input(profile = SessionProfile.GUIDE, previewViewport = VideoDimensions(640, 360)))

        assertFalse(resolved.displayModeSwitchAllowed)
        assertEquals(FrameRatePreference.OFF, resolved.frameRatePreference)
        assertTrue("returning to the guide must not cost an HDMI re-switch", resolved.retainDisplayMode)
    }

    @Test
    fun `VOD keeps the stored frame-rate preference`() = runTest {
        val storedOff = PlaybackPreferences(display = DisplayPreference(frameRate = FrameRatePreference.OFF))
        val resolved = resolve(
            input(summary = requestSummary(contentType = ContentType.VOD), preferences = storedOff),
        )

        assertFalse(resolved.displayModeSwitchAllowed)
        assertEquals(FrameRatePreference.OFF, resolved.frameRatePreference)
        assertNull("VOD carries no live setting", resolved.liveFrameRateSetting)
        assertFalse(resolved.retainDisplayMode)
    }

    @Test
    fun `live guide to fullscreen promote with default settings applies in place`() = runTest {
        // Field regression (1.5.9): every preview->fullscreen promote tore the player down and
        // rebuilt it (~3.5s black). With default settings the resolved GUIDE and FULLSCREEN
        // requirements for a live stream must differ only in fields the engine applies in place.
        val guide = resolve(input(profile = SessionProfile.GUIDE, previewViewport = VideoDimensions(640, 360)))
        val fullscreen = resolve(input(profile = SessionProfile.FULLSCREEN))

        val diff = PlaybackRequirementsDiffClassifier.classify(guide, fullscreen)

        assertEquals(diff.changedFields.toString(), ChangeImpact.APPLY_IN_PLACE, diff.impact)
    }

    private fun input(
        summary: RequestSummary = requestSummary(),
        evidence: StreamEvidence = StreamEvidence(),
        profile: SessionProfile = SessionProfile.FULLSCREEN,
        preferences: PlaybackPreferences = PlaybackPreferences.recommended(),
        capabilities: RuntimeCapabilities = capabilities(),
        budget: ResourceBudget = ResourceBudget(),
        previewViewport: VideoDimensions? = null,
        eligibleEngines: Set<EngineType> = EngineType.entries.toSet(),
        preferredEngineOrder: List<EngineType> = emptyList(),
        allowedSurfaceModes: Set<SurfaceMode> = SurfaceMode.entries.toSet(),
        secureOutputRequired: Boolean = false,
    ) = PlaybackRequirementsInput(
        requestSummary = summary,
        evidence = evidence,
        profile = profile,
        effectivePreferences = preferences,
        environment = PlaybackEnvironmentSnapshot(
            runtimeCapabilities = capabilities,
            resourceBudget = budget,
            previewViewport = previewViewport,
            eligibleEngines = eligibleEngines,
            preferredEngineOrder = preferredEngineOrder,
            allowedSurfaceModes = allowedSurfaceModes,
            secureOutputRequired = secureOutputRequired,
        ),
    )

    private fun requestSummary(
        contentType: ContentType = ContentType.LIVE,
        hasDrm: Boolean = false,
    ) = RequestSummary(
        scheme = "https",
        contentType = contentType,
        hasAuthorization = false,
        hasCustomHeaders = false,
        hasCookies = false,
        hasUserAgent = false,
        hasReferer = false,
        hasOrigin = false,
        hasDrm = hasDrm,
        redirectPolicy = RedirectPolicy.FOLLOW,
        crossHostAuthorization = CrossHostAuthorization.STRIP,
        tlsPolicy = TlsPolicy.PLATFORM_DEFAULT,
        dnsPolicy = DnsPolicy.SYSTEM,
        providerConnectionConstrained = true,
    )

    private fun capabilities(
        displayDimensions: VideoDimensions = VideoDimensions(3840, 2160),
        hdrTypes: Set<HdrType> = setOf(HdrType.HDR10),
        encodedAudioFormats: Set<AudioCodec> = emptySet(),
        surfaces: SurfaceCapabilities = SurfaceCapabilities(
            surfaceViewSupported = true,
            textureViewSupported = true,
            nativeEmbedSupported = true,
            secureSurfaceSupported = true,
            gpuRenderingSupported = true,
        ),
    ) = RuntimeCapabilities(
        snapshotVersion = 1,
        capturedAtEpochMs = 1,
        apiLevel = 36,
        display = DisplayCapabilities(
            currentDimensions = displayDimensions,
            hdrTypes = hdrTypes,
            modeSwitchSupported = true,
        ),
        audioRoute = AudioRouteCapabilities(
            route = AudioRoute.HDMI,
            encodedFormats = encodedAudioFormats,
        ),
        resources = ResourceCapabilities(
            availableMemoryBytes = 1_000_000_000,
            lowMemory = false,
        ),
        surfaces = surfaces,
    )

    private fun requirements(
        adaptiveCeiling: VideoDimensions? = null,
    ) = PlaybackRequirements(
        profile = SessionProfile.GUIDE,
        priority = SessionPriority.STARTUP_SPEED,
        qualityIntent = VideoQualityIntent.PREVIEW,
        adaptiveDimensionCeiling = adaptiveCeiling,
        displayModeSwitchAllowed = false,
        frameRatePreference = FrameRatePreference.OFF,
        hdrPreference = HdrPreference.AUTO,
        decoderPreference = DecoderPreference.AUTO,
        softwareDecodeFallbackAllowed = false,
        subtitleFidelity = SubtitleFidelity.COMPATIBLE,
        subtitlesEnabled = false,
        audioOutput = AudioOutputPreference.AUTO,
        pcmProcessingAllowed = true,
        buffering = BufferingPreference.LOW_LATENCY_LIVE,
        gpuRenderingAllowed = false,
        eligibleEngines = EngineType.entries.toSet(),
        preferredEngineOrder = listOf(EngineType.MEDIA3, EngineType.LIBMPV),
        secureOutputRequired = false,
        resourceBudget = ResourceBudget(),
    )

    private companion object {
        val adaptiveHls = StreamEvidence(
            delivery = EvidenceFact(DeliveryType.HLS, EvidenceProvenance.MANIFEST_CONFIRMED),
            audioCodec = EvidenceFact(AudioCodec.AC3, EvidenceProvenance.MANIFEST_CONFIRMED),
            adaptive = EvidenceFact(true, EvidenceProvenance.MANIFEST_CONFIRMED),
        )
    }
}
