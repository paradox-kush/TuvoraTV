package com.nuvio.tv.playback.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStateMachineTest {
    @Test
    fun `valid startup follows the deterministic state sequence`() {
        var state = PlaybackMachineState()
        state = reduce(state, PlaybackCommand.SurfaceAvailable)

        val tune = PlaybackStateMachine.reduce(state, PlaybackCommand.Tune(liveRequest, SessionProfile.FULLSCREEN))
        assertEquals(PlaybackState.RESOLVING, tune.state.snapshot.state)
        assertEquals(1, tune.state.snapshot.generation)
        assertAction<PlaybackAction.ResolveRequest>(tune)

        val resolved = PlaybackStateMachine.reduce(
            tune.state,
            PlaybackEvent.RequestResolved(1, liveRequest.summary(), StreamEvidence()),
        )
        assertEquals(PlaybackState.SELECTING_GRAPH, resolved.state.snapshot.state)
        assertAction<PlaybackAction.SelectPrimaryGraph>(resolved)

        val selected = PlaybackStateMachine.reduce(resolved.state, PlaybackEvent.GraphSelected(1, media3Graph))
        assertEquals(PlaybackState.ATTACHING_SURFACE, selected.state.snapshot.state)
        assertAction<PlaybackAction.AttachSurface>(selected)

        val attached = PlaybackStateMachine.reduce(selected.state, PlaybackEvent.SurfaceAttached(1))
        assertEquals(PlaybackState.STARTING_PRIMARY, attached.state.snapshot.state)
        assertAction<PlaybackAction.StartGraph>(attached)

        val playing = PlaybackStateMachine.reduce(attached.state, PlaybackEvent.FirstVideoFrame(1))
        assertEquals(PlaybackState.PLAYING, playing.state.snapshot.state)
        assertTrue(playing.state.snapshot.isPlaying)
        assertEquals(StreamAvailability.Available, playing.state.snapshot.streamAvailability)
    }

    @Test
    fun `play intent is derived across startup pause buffering reconnect lifecycle and stop`() {
        val tune = PlaybackStateMachine.reduce(
            PlaybackMachineState(),
            PlaybackCommand.Tune(liveRequest, SessionProfile.FULLSCREEN),
        )
        assertTrue(tune.state.snapshot.playWhenReady)

        val playing = playingState(ContentType.LIVE)
        val buffering = PlaybackStateMachine.reduce(
            playing,
            PlaybackEvent.BufferingStarted(playing.snapshot.generation),
        )
        assertTrue(buffering.state.snapshot.playWhenReady)
        assertTrue(buffering.state.snapshot.isBuffering)

        val paused = PlaybackStateMachine.reduce(buffering.state, PlaybackCommand.Pause)
        assertFalse(paused.state.snapshot.playWhenReady)
        val resumed = PlaybackStateMachine.reduce(paused.state, PlaybackCommand.Resume)
        assertTrue(resumed.state.snapshot.playWhenReady)

        val reconnecting = PlaybackStateMachine.reduce(
            playing,
            PlaybackEvent.PlaybackEnded(playing.snapshot.generation, PlaybackEndReason.EOF),
        )
        assertEquals(PlaybackState.LIVE_RECONNECTING, reconnecting.state.snapshot.state)
        assertTrue(reconnecting.state.snapshot.playWhenReady)

        val handoff = PlaybackStateMachine.reduce(
            playing,
            PlaybackEvent.Failed(
                playing.snapshot.generation,
                PlaybackFailure(
                    FailureCode.VIDEO_DECODER_FAILED,
                    FailureDomain.VIDEO_DECODER,
                    FailurePhase.PLAYBACK,
                    Retryability.HANDOFF_ELIGIBLE,
                    deterministic = true,
                ),
            ),
        )
        assertEquals(PlaybackState.HANDING_OFF_ONCE, handoff.state.snapshot.state)
        assertTrue(handoff.state.snapshot.playWhenReady)

        val inactive = PlaybackStateMachine.reduce(
            playing,
            PlaybackReducerInput.LifecycleChanged(active = false),
        )
        assertFalse(inactive.state.snapshot.playWhenReady)
        val release = assertAction<PlaybackAction.ReleaseActiveWork>(inactive)
        val suspended = PlaybackStateMachine.reduce(
            inactive.state,
            PlaybackReducerInput.BarrierCompleted(release.releaseEpoch),
        )
        assertFalse(suspended.state.snapshot.playWhenReady)
        val active = PlaybackStateMachine.reduce(
            suspended.state,
            PlaybackReducerInput.LifecycleChanged(active = true),
        )
        assertTrue(active.state.snapshot.playWhenReady)

        assertFalse(
            PlaybackStateMachine.reduce(playing, PlaybackCommand.Stop)
                .state.snapshot.playWhenReady,
        )
        assertFalse(
            PlaybackStateMachine.reduce(playing, PlaybackCommand.Release)
                .state.snapshot.playWhenReady,
        )
    }

    @Test
    fun `first audio never claims video playback success before a rendered frame`() {
        val starting = startingState(ContentType.LIVE, SessionProfile.FULLSCREEN)
        val withVideo = PlaybackStateMachine.reduce(
            starting,
            PlaybackEvent.TracksAvailable(1, hasVideo = true, audioTrackCount = 1, subtitleTrackCount = 0),
        ).state

        val audio = PlaybackStateMachine.reduce(withVideo, PlaybackEvent.FirstAudio(1))

        assertEquals(PlaybackState.STARTING_PRIMARY, audio.state.snapshot.state)
        assertFalse(audio.state.snapshot.isPlaying)
        assertTrue(audio.state.snapshot.progress.renderedAudio)
        assertFalse(audio.state.snapshot.progress.renderedVideoFrame)
    }

    @Test
    fun `audio-only playback requires affirmative track evidence`() {
        val starting = startingState(ContentType.LIVE, SessionProfile.FULLSCREEN)
        val earlyAudio = PlaybackStateMachine.reduce(starting, PlaybackEvent.FirstAudio(1)).state
        assertEquals(PlaybackState.STARTING_PRIMARY, earlyAudio.snapshot.state)
        assertFalse(earlyAudio.snapshot.isPlaying)

        val confirmedAudioOnly = PlaybackStateMachine.reduce(
            earlyAudio,
            PlaybackEvent.TracksAvailable(1, hasVideo = false, audioTrackCount = 1, subtitleTrackCount = 0),
        )
        assertEquals(PlaybackState.PLAYING, confirmedAudioOnly.state.snapshot.state)
        assertTrue(confirmedAudioOnly.state.snapshot.isPlaying)
    }

    @Test
    fun `invalid transition is a strict no-op`() {
        val initial = PlaybackMachineState()
        val invalid = PlaybackStateMachine.reduce(
            initial,
            PlaybackEvent.RequestResolved(0, liveRequest.summary(), StreamEvidence()),
        )

        assertSame(initial, invalid.state)
        assertTrue(invalid.actions.isEmpty())
    }

    @Test
    fun `adapter readiness facts update evidence without directly driving recovery`() {
        val initial = playingState(ContentType.LIVE)
        val readinessFacts = listOf(
            PlaybackEvent.EngineStateObserved(1, PlaybackEngineState.READY, false, true) to
                initial.snapshot.progress.copy(rendererReady = true),
            PlaybackEvent.VideoDecoderInitialized(1, "c2.vendor.avc.decoder") to
                initial.snapshot.progress.copy(decoderReady = true),
        )
        readinessFacts.forEach { (fact, expected) ->
            val reduced = PlaybackStateMachine.reduce(initial, fact)
            assertEquals(expected, reduced.state.snapshot.progress)
            assertEquals(initial.snapshot.state, reduced.state.snapshot.state)
            assertTrue(reduced.actions.isEmpty())
        }

        val passiveFacts = listOf(PlaybackEvent.VideoInputFormatChanged(1, "video/avc"))
        passiveFacts.forEach { fact ->
            val reduced = PlaybackStateMachine.reduce(initial, fact)
            assertSame(initial, reduced.state)
            assertTrue(reduced.actions.isEmpty())
        }
    }

    @Test
    fun `video output facts wait for the first committed frame before applying`() {
        val starting = startingState(ContentType.LIVE, SessionProfile.FULLSCREEN)
        val withRate = PlaybackStateMachine.reduce(
            starting,
            PlaybackEvent.VideoFrameRateChanged(1, 23.976f),
        )
        assertEquals(23.976f, withRate.state.snapshot.videoOutputFacts.frameRate)
        assertEquals(1, withRate.state.snapshot.videoOutputFacts.revision)
        assertTrue(withRate.actions.isEmpty())

        val withSize = PlaybackStateMachine.reduce(
            withRate.state,
            PlaybackEvent.VideoSizeChanged(1, 1_920, 1_080),
        )
        assertEquals(VideoDimensions(1_920, 1_080), withSize.state.snapshot.videoOutputFacts.dimensions)
        assertEquals(2, withSize.state.snapshot.videoOutputFacts.revision)
        assertTrue(withSize.actions.isEmpty())

        val committed = PlaybackStateMachine.reduce(withSize.state, PlaybackEvent.FirstVideoFrame(1))
        val apply = assertAction<PlaybackAction.ApplyPlaybackOutput>(committed)
        assertEquals(withSize.state.snapshot.videoOutputFacts, apply.facts)
        assertTrue(committed.state.snapshot.progress.renderedVideoFrame)
    }

    @Test
    fun `pixel aspect reaches the output facts and a ratio-only change is a new fact`() {
        val starting = startingState(ContentType.LIVE, SessionProfile.FULLSCREEN)
        val sized = PlaybackStateMachine.reduce(
            starting,
            PlaybackEvent.VideoSizeChanged(1, 720, 576, 64f / 45f),
        )
        assertEquals(64f / 45f, sized.state.snapshot.videoOutputFacts.pixelWidthHeightRatio)

        val reshaped = PlaybackStateMachine.reduce(
            sized.state,
            PlaybackEvent.VideoSizeChanged(1, 720, 576, 16f / 15f),
        )
        assertEquals(16f / 15f, reshaped.state.snapshot.videoOutputFacts.pixelWidthHeightRatio)
        assertEquals(
            sized.state.snapshot.videoOutputFacts.revision + 1,
            reshaped.state.snapshot.videoOutputFacts.revision,
        )
    }

    @Test
    fun `engine restart invalidates old output facts without reusing their revision`() {
        val starting = startingState(ContentType.LIVE, SessionProfile.FULLSCREEN).let { state ->
            state.copy(
                snapshot = state.snapshot.copy(
                    videoOutputFacts = VideoOutputFacts(
                        revision = 7,
                        frameRate = 24f,
                        dimensions = VideoDimensions(1_920, 1_080),
                    ),
                    playbackOutputStatus = PlaybackOutputStatus.APPLIED,
                ),
            )
        }

        val restarted = PlaybackStateMachine.reduce(starting, PlaybackEvent.EngineStarting(1))

        assertEquals(VideoOutputFacts(revision = 8), restarted.state.snapshot.videoOutputFacts)
        assertEquals(PlaybackOutputStatus.NOT_REQUESTED, restarted.state.snapshot.playbackOutputStatus)
    }

    @Test
    fun `committed output facts reapply only for distinct valid current facts`() {
        val playing = playingState(ContentType.LIVE)
        val changed = PlaybackStateMachine.reduce(
            playing,
            PlaybackEvent.VideoFrameRateChanged(1, 50f),
        )
        assertAction<PlaybackAction.ApplyPlaybackOutput>(changed)

        val duplicate = PlaybackStateMachine.reduce(
            changed.state,
            PlaybackEvent.VideoFrameRateChanged(1, 50f),
        )
        assertSame(changed.state, duplicate.state)
        assertTrue(duplicate.actions.isEmpty())

        listOf(Float.NaN, 0f, 9.99f, 120.01f).forEach { invalidRate ->
            val invalid = PlaybackStateMachine.reduce(
                changed.state,
                PlaybackEvent.VideoFrameRateChanged(1, invalidRate),
            )
            assertSame(changed.state, invalid.state)
            assertTrue(invalid.actions.isEmpty())
        }
        val stale = PlaybackStateMachine.reduce(
            changed.state,
            PlaybackEvent.VideoFrameRateChanged(2, 60f),
        )
        assertSame(changed.state, stale.state)
    }

    @Test
    fun `only the output result for current facts and commit state is presented`() {
        val playing = playingState(ContentType.LIVE).copy(
            snapshot = playingState(ContentType.LIVE).snapshot.copy(
                videoOutputFacts = VideoOutputFacts(
                    frameRate = 25f,
                    dimensions = VideoDimensions(1_920, 1_080),
                ),
            ),
        )
        val request = PlaybackOutputRequest(
            generation = 1,
            requirements = requirements(SessionProfile.FULLSCREEN),
            facts = playing.snapshot.videoOutputFacts,
            committed = true,
        )
        val applied = PlaybackStateMachine.reduce(
            playing,
            PlaybackReducerInput.PlaybackOutputApplied(
                request,
                PlaybackOutputApplication(PlaybackOutputStatus.APPLIED),
            ),
        )
        assertEquals(PlaybackOutputStatus.APPLIED, applied.state.snapshot.playbackOutputStatus)

        val stale = PlaybackStateMachine.reduce(
            applied.state,
            PlaybackReducerInput.PlaybackOutputApplied(
                request.copy(facts = VideoOutputFacts(frameRate = 24f)),
                PlaybackOutputApplication(PlaybackOutputStatus.WAITING_FOR_FRAME_RATE),
            ),
        )
        assertSame(applied.state, stale.state)
    }

    @Test
    fun `same URL tune increments generation and stale asynchronous result is ignored`() {
        val first = PlaybackStateMachine.reduce(
            PlaybackMachineState(),
            PlaybackCommand.Tune(liveRequest, SessionProfile.FULLSCREEN),
        ).state
        val second = PlaybackStateMachine.reduce(
            first,
            PlaybackCommand.Zap(liveRequest, SessionProfile.FULLSCREEN),
        )

        assertEquals(2, second.state.snapshot.generation)
        assertAction<PlaybackAction.ReleaseActiveWork>(second)

        val stale = PlaybackStateMachine.reduce(
            second.state,
            PlaybackEvent.RequestResolved(1, liveRequest.summary(), StreamEvidence()),
        )
        assertSame(second.state, stale.state)
        assertTrue(stale.actions.isEmpty())
    }

    @Test
    fun `rapid zap coalesces newest request behind one release epoch`() {
        val playing = playingState(ContentType.LIVE)
        val requestTwo = PlaybackRequest("https://example.invalid/two", contentType = ContentType.LIVE)
        val requestThree = PlaybackRequest("https://example.invalid/three", contentType = ContentType.LIVE)

        val firstZap = PlaybackStateMachine.reduce(
            playing,
            PlaybackCommand.Zap(requestTwo, SessionProfile.FULLSCREEN),
        )
        val barrier = assertAction<PlaybackAction.ReleaseActiveWork>(firstZap)

        val secondZap = PlaybackStateMachine.reduce(
            firstZap.state,
            PlaybackCommand.Zap(requestThree, SessionProfile.FULLSCREEN),
        )
        assertEquals(3, secondZap.state.snapshot.generation)
        assertEquals(barrier.releaseEpoch, secondZap.state.activeReleaseEpoch)
        assertTrue(secondZap.actions.isEmpty())
        assertSame(requestThree, secondZap.state.request)

        val wrongEpoch = PlaybackStateMachine.reduce(
            secondZap.state,
            PlaybackReducerInput.BarrierCompleted(barrier.releaseEpoch + 1),
        )
        assertSame(secondZap.state, wrongEpoch.state)
        assertTrue(wrongEpoch.actions.isEmpty())

        val completed = PlaybackStateMachine.reduce(
            secondZap.state,
            PlaybackReducerInput.BarrierCompleted(barrier.releaseEpoch),
        )
        assertEquals(PlaybackState.RESOLVING, completed.state.snapshot.state)
        val resolve = assertAction<PlaybackAction.ResolveRequest>(completed)
        assertEquals(3, resolve.generation)
        assertSame(requestThree, (resolve.launch as PlaybackLaunch.ConcreteRequest).request)
    }

    @Test
    fun `deferred provider zap stays opaque behind the release barrier`() {
        val selection = providerSelection("next")
        val zap = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackCommand.Zap(selection, SessionProfile.FULLSCREEN),
        )
        val barrier = assertAction<PlaybackAction.ReleaseActiveWork>(zap)

        assertEquals(PlaybackState.RELEASING, zap.state.snapshot.state)
        assertEquals(selection, (zap.state.launch as PlaybackLaunch.DeferredProvider).selection)
        assertEquals(null, zap.state.request)
        assertTrue(zap.actions.none { it is PlaybackAction.ResolveRequest })

        val completed = PlaybackStateMachine.reduce(
            zap.state,
            PlaybackReducerInput.BarrierCompleted(barrier.releaseEpoch),
        )
        val resolve = assertAction<PlaybackAction.ResolveRequest>(completed)
        assertEquals(selection, (resolve.launch as PlaybackLaunch.DeferredProvider).selection)
        assertEquals(null, resolve.launch as? PlaybackLaunch.ConcreteRequest)

        val concrete = PlaybackRequest(
            url = "https://example.invalid/resolved",
            contentType = ContentType.LIVE,
            contentKey = SecretValue(selection.contentKey.value),
            providerConnectionLimit = 1,
        )
        val resolved = PlaybackStateMachine.reduce(
            completed.state,
            PlaybackEvent.RequestResolved(
                generation = completed.state.snapshot.generation,
                summary = concrete.summary(),
                evidence = StreamEvidence(),
                request = concrete,
            ),
        )
        assertSame(concrete, resolved.state.request)
        assertEquals(PlaybackState.SELECTING_GRAPH, resolved.state.snapshot.state)
    }

    @Test
    fun `failed release barrier never advances its queued continuation`() {
        val zap = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackCommand.Zap(
                PlaybackRequest("https://example.invalid/next", contentType = ContentType.LIVE),
                SessionProfile.FULLSCREEN,
            ),
        )
        val barrier = assertAction<PlaybackAction.ReleaseActiveWork>(zap)
        val releaseFailure = PlaybackFailure(
            code = FailureCode.RESOURCE_RELEASE_FAILED,
            domain = FailureDomain.DEVICE_RESOURCE,
            phase = FailurePhase.RELEASE,
            retryability = Retryability.FATAL,
            deterministic = true,
        )

        val failed = PlaybackStateMachine.reduce(
            zap.state,
            PlaybackReducerInput.BarrierFailed(barrier.releaseEpoch, releaseFailure),
        )

        assertEquals(PlaybackState.FAILED, failed.state.snapshot.state)
        assertEquals(releaseFailure, failed.state.snapshot.failure)
        assertTrue(failed.actions.isEmpty())
        assertEquals(AfterRelease.NONE, failed.state.afterRelease)
    }

    @Test
    fun `new request waits for old graph release before resolution`() {
        val playing = playingState(ContentType.LIVE)
        val zap = PlaybackStateMachine.reduce(
            playing,
            PlaybackCommand.Zap(
                PlaybackRequest("https://example.invalid/other", contentType = ContentType.LIVE),
                SessionProfile.FULLSCREEN,
            ),
        )

        assertEquals(2, zap.state.snapshot.generation)
        assertEquals(PlaybackState.RELEASING, zap.state.snapshot.state)
        assertEquals(1, zap.actions.size)
        assertTrue(zap.actions.single() is PlaybackAction.ReleaseActiveWork)
        assertFalse(zap.actions.any { it is PlaybackAction.ResolveRequest })

        val engineOnly = PlaybackStateMachine.reduce(zap.state, PlaybackEvent.EngineReleased(1))
        assertSame(zap.state, engineOnly.state)
        assertTrue(engineOnly.actions.isEmpty())

        val released = completeBarrier(zap.state)
        assertEquals(PlaybackState.RESOLVING, released.state.snapshot.state)
        assertAction<PlaybackAction.ResolveRequest>(released)
    }

    @Test
    fun `only one recovery action is emitted for duplicate failure callbacks`() {
        val playing = playingState(ContentType.VOD)
        val failure = failure(Retryability.RETRYABLE_IN_PLACE)

        val first = PlaybackStateMachine.reduce(playing, PlaybackEvent.Failed(1, failure))
        assertEquals(PlaybackState.RECOVERING_IN_PLACE, first.state.snapshot.state)
        assertAction<PlaybackAction.RecoverInPlace>(first)

        val duplicate = PlaybackStateMachine.reduce(first.state, PlaybackEvent.Failed(1, failure))
        assertSame(first.state, duplicate.state)
        assertTrue(duplicate.actions.isEmpty())
        assertTrue(first.state.incident?.recoveryIssued == true)
    }

    @Test
    fun `failed VOD recovery releases active work before terminal failure`() {
        val recovering = PlaybackStateMachine.reduce(
            playingState(ContentType.VOD),
            PlaybackEvent.Failed(1, failure(Retryability.RETRYABLE_IN_PLACE)),
        ).state

        val failed = PlaybackStateMachine.reduce(
            recovering,
            PlaybackReducerInput.RecoveryAttemptFailed(1, failure(Retryability.FATAL)),
        )

        assertEquals(PlaybackState.RELEASING, failed.state.snapshot.state)
        assertEquals(AfterRelease.FAIL, failed.state.afterRelease)
        assertAction<PlaybackAction.ReleaseActiveWork>(failed)
        assertEquals(PlaybackState.FAILED, completeBarrier(failed.state).state.snapshot.state)
    }

    @Test
    fun `one handoff is allowed per incident and alternate failure cannot ping pong`() {
        val playing = playingState(ContentType.VOD)
        val handoffFailure = failure(Retryability.HANDOFF_ELIGIBLE)

        val begin = PlaybackStateMachine.reduce(playing, PlaybackEvent.Failed(1, handoffFailure))
        assertEquals(PlaybackState.HANDING_OFF_ONCE, begin.state.snapshot.state)
        val release = assertAction<PlaybackAction.ReleaseActiveWork>(begin)
        assertEquals(ActiveWorkReleaseReason.HANDOFF, release.reason)

        val duplicate = PlaybackStateMachine.reduce(begin.state, PlaybackEvent.Failed(1, handoffFailure))
        assertTrue(duplicate.actions.isEmpty())

        val released = completeBarrier(begin.state)
        assertAction<PlaybackAction.SelectHandoffGraph>(released)
        val selected = PlaybackStateMachine.reduce(released.state, PlaybackEvent.GraphSelected(1, mpvGraph))
        val attached = PlaybackStateMachine.reduce(
            PlaybackStateMachine.reduce(selected.state, PlaybackCommand.SurfaceAvailable).state,
            PlaybackEvent.SurfaceAttached(1),
        )
        val alternateFailure = PlaybackStateMachine.reduce(
            attached.state,
            PlaybackEvent.Failed(1, handoffFailure),
        )

        assertEquals(PlaybackState.RELEASING, alternateFailure.state.snapshot.state)
        assertAction<PlaybackAction.ReleaseActiveWork>(alternateFailure)
        assertTrue(alternateFailure.state.incident?.handoffIssued == true)
        assertEquals(PlaybackState.FAILED, completeBarrier(alternateFailure.state).state.snapshot.state)
    }

    @Test
    fun `live EOF reconnects while active and duplicate EOF does not schedule twice`() {
        val playing = playingState(ContentType.LIVE)
        val ended = PlaybackStateMachine.reduce(
            playing,
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        )

        assertEquals(PlaybackState.LIVE_RECONNECTING, ended.state.snapshot.state)
        assertTrue(ended.state.snapshot.isReconnecting)
        assertAction<PlaybackAction.StartLiveReconnectLoop>(ended)

        val duplicate = PlaybackStateMachine.reduce(
            ended.state,
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        )
        assertTrue(duplicate.actions.isEmpty())
    }

    @Test
    fun `a catch-up tuned during a live reconnect supersedes the reconnect work`() {
        // F-3 (sim pass 2026-12-03): on the phone a replay started while the dead live channel was reconnecting was
        // torn down by the live channel's backoff ~14 s later. TV fences the loop by generation; pin that here.
        val playing = playingState(ContentType.LIVE)
        val liveGeneration = playing.snapshot.generation
        val reconnecting = PlaybackStateMachine.reduce(
            playing,
            PlaybackEvent.PlaybackEnded(liveGeneration, PlaybackEndReason.EOF),
        ).state
        assertEquals(PlaybackState.LIVE_RECONNECTING, reconnecting.snapshot.state)

        val catchUp = PlaybackRequest("https://example.invalid/timeshift/9.ts", contentType = ContentType.CATCH_UP)
        val tuned = PlaybackStateMachine.reduce(
            reconnecting,
            PlaybackCommand.Tune(catchUp, SessionProfile.FULLSCREEN),
        ).state
        assertTrue("the catch-up must own a new generation", tuned.snapshot.generation > liveGeneration)

        // The live channel's reconnect loop and its late engine events belong to the old generation: inert.
        val lateAttempt = PlaybackStateMachine.reduce(
            tuned,
            PlaybackReducerInput.LiveReconnectAttemptStarted(liveGeneration, attempt = 3, maxAttempts = 5, cause = null),
        )
        assertEquals("a stale reconnect attempt must not touch the catch-up", tuned, lateAttempt.state)
        assertTrue(lateAttempt.actions.isEmpty())
        val lateEnd = PlaybackStateMachine.reduce(tuned, PlaybackEvent.PlaybackEnded(liveGeneration, PlaybackEndReason.EOF))
        assertEquals("a stale live EOF must not touch the catch-up", tuned, lateEnd.state)
        assertTrue(lateEnd.actions.isEmpty())
    }

    @Test
    fun `empty teardown track list cannot reuse old audio to cancel live reconnect`() {
        var playing = playingState(ContentType.LIVE)
        playing = PlaybackStateMachine.reduce(playing,
            PlaybackEvent.TracksAvailable(1, hasVideo = true, audioTrackCount = 1, subtitleTrackCount = 0)).state
        playing = PlaybackStateMachine.reduce(playing, PlaybackEvent.FirstAudio(1)).state
        assertTrue(playing.snapshot.progress.renderedAudio)
        val ended = PlaybackStateMachine.reduce(playing, PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF)).state

        // mpv clears track-list after EOF while the release/reconnect coroutine is running.
        val cleared = PlaybackStateMachine.reduce(ended,
            PlaybackEvent.TracksAvailable(1, hasVideo = false, audioTrackCount = 0, subtitleTrackCount = 0))

        assertEquals(PlaybackState.LIVE_RECONNECTING, cleared.state.snapshot.state)
        assertTrue(cleared.state.snapshot.isReconnecting)
        assertFalse(cleared.state.snapshot.isPlaying)
        assertTrue(cleared.actions.isEmpty())
    }

    @Test
    fun `first audio with empty track discovery cannot claim audio only playback`() {
        val starting = startingState(ContentType.LIVE, SessionProfile.FULLSCREEN)
        val empty = PlaybackStateMachine.reduce(starting,
            PlaybackEvent.TracksAvailable(1, hasVideo = false, audioTrackCount = 0, subtitleTrackCount = 0)).state
        val audio = PlaybackStateMachine.reduce(empty, PlaybackEvent.FirstAudio(1)).state
        assertEquals(PlaybackState.STARTING_PRIMARY, audio.snapshot.state)
        assertFalse(audio.snapshot.isPlaying)
    }

    @Test
    fun `live EOF still reconnects when a prior in-place recovery already consumed recoveryIssued`() {
        // Field bug (Amlogic onn box, reported black-out during live TV): an ongoing decoder
        // silent-discard opens an incident and consumes its one-shot recoveryIssued while playback
        // limps on in PLAYING (never rendering a clean frame to clear the incident). When mpv then
        // hits end-file, the EOF+live branch used to see recoveryIssued==true and swallow the event
        // (return unchanged) — leaving the machine in PLAYING, mpv idle, the surface black, and the
        // media session leaking PLAYING/speed=0 with NO reconnect until a manual channel switch.
        // A live end-file means the stream is gone; it must ALWAYS (re)establish the reconnect loop.
        val limpingPlaying = playingState(ContentType.LIVE).let { playing ->
            playing.copy(incident = PlaybackIncident(sequence = 1, recoveryIssued = true))
        }

        val ended = PlaybackStateMachine.reduce(
            limpingPlaying,
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        )

        assertEquals(
            "a live end-file must not be swallowed by a stale recoveryIssued",
            PlaybackState.LIVE_RECONNECTING,
            ended.state.snapshot.state,
        )
        assertTrue(ended.state.snapshot.isReconnecting)
        assertAction<PlaybackAction.StartLiveReconnectLoop>(ended)
    }

    @Test
    fun `failed live reconnect attempts stay inside one indefinite session loop`() {
        val reconnecting = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        ).state

        val attemptFailure = PlaybackStateMachine.reduce(
            reconnecting,
            PlaybackEvent.Failed(1, failure(Retryability.RETRYABLE_WITH_FRESH_REQUEST)),
        )

        assertSame(reconnecting, attemptFailure.state)
        assertEquals(PlaybackState.LIVE_RECONNECTING, attemptFailure.state.snapshot.state)
        assertTrue(attemptFailure.actions.isEmpty())
    }

    @Test
    fun `deterministic live reconnect failure can escalate into the one handoff`() {
        val reconnecting = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        ).state
        val handoffFailure = failure(Retryability.HANDOFF_ELIGIBLE).copy(deterministic = true)

        val escalated = PlaybackStateMachine.reduce(
            reconnecting,
            PlaybackReducerInput.LiveReconnectEscalated(1, handoffFailure),
        )

        assertEquals(PlaybackState.HANDING_OFF_ONCE, escalated.state.snapshot.state)
        assertEquals(AfterRelease.HANDOFF, escalated.state.afterRelease)
        assertAction<PlaybackAction.ReleaseActiveWork>(escalated)
    }

    @Test
    fun `media3 live reconnects exhausted on a network failure hand off once, then stop`() {
        val reconnecting = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        ).state
        val networkRejected = PlaybackFailure(
            FailureCode.NETWORK_UNREACHABLE, FailureDomain.NETWORK, FailurePhase.PLAYBACK,
            Retryability.RETRYABLE_WITH_FRESH_REQUEST,
        )
        val exhausted = PlaybackPolicy().liveReconnectExhaustedFailure(networkRejected, failedEngine = EngineType.MEDIA3)

        val escalated = PlaybackStateMachine.reduce(
            reconnecting,
            PlaybackReducerInput.LiveReconnectEscalated(1, exhausted),
        )

        assertEquals(
            "the exhausted media3 network failure hands off instead of failing",
            PlaybackState.HANDING_OFF_ONCE,
            escalated.state.snapshot.state,
        )
        assertEquals(AfterRelease.HANDOFF, escalated.state.afterRelease)
        assertTrue("the one handoff is spent", escalated.state.incident!!.handoffIssued)

        // The same incident cannot hand off a second time (no engine ping-pong).
        val again = PlaybackStateMachine.reduce(
            escalated.state.copy(
                snapshot = escalated.state.snapshot.copy(state = PlaybackState.LIVE_RECONNECTING),
            ),
            PlaybackReducerInput.LiveReconnectEscalated(1, exhausted),
        )
        assertTrue(
            "a second exhaustion is terminal, not another handoff",
            again.state.snapshot.state == PlaybackState.FAILED || again.state.afterRelease == AfterRelease.FAIL,
        )
    }

    @Test
    fun `a live reconnect attempt is published on the snapshot and cleared when the picture returns`() {
        val reconnecting = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        ).state
        val cause = failure(Retryability.RETRYABLE_WITH_FRESH_REQUEST).copy(httpStatus = 503)

        val attempt = PlaybackStateMachine.reduce(
            reconnecting,
            PlaybackReducerInput.LiveReconnectAttemptStarted(1, attempt = 2, maxAttempts = 3, cause = cause),
        )

        assertEquals(LiveReconnectProgress(attempt = 2, maxAttempts = 3, cause = cause), attempt.state.snapshot.liveReconnect)
        assertTrue("publishing progress issues no work", attempt.actions.isEmpty())

        val playing = PlaybackStateMachine.reduce(attempt.state, PlaybackEvent.FirstVideoFrame(1))
        assertEquals("the attempt line is gone once the picture is back", null, playing.state.snapshot.liveReconnect)
    }

    @Test
    fun `a reconnect attempt for another generation or outside a reconnect is ignored`() {
        val playing = playingState(ContentType.LIVE)
        val outside = PlaybackStateMachine.reduce(
            playing,
            PlaybackReducerInput.LiveReconnectAttemptStarted(1, attempt = 1, maxAttempts = 3, cause = null),
        )
        assertSame(playing, outside.state)

        val reconnecting = PlaybackStateMachine.reduce(playing, PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF)).state
        val stale = PlaybackStateMachine.reduce(
            reconnecting,
            PlaybackReducerInput.LiveReconnectAttemptStarted(7, attempt = 1, maxAttempts = 3, cause = null),
        )
        assertSame(reconnecting, stale.state)
    }

    @Test
    fun `an exhausted reconnect drops the attempt line`() {
        val reconnecting = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        ).state
        val attempt = PlaybackStateMachine.reduce(
            reconnecting,
            PlaybackReducerInput.LiveReconnectAttemptStarted(1, attempt = 3, maxAttempts = 3, cause = null),
        ).state
        val escalated = PlaybackStateMachine.reduce(
            attempt,
            PlaybackReducerInput.LiveReconnectEscalated(1, PlaybackPolicy().liveReconnectExhaustedFailure()),
        )
        assertEquals(null, escalated.state.snapshot.liveReconnect)
    }

    private fun reconnectedState(): PlaybackMachineState {
        val reconnecting = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        ).state
        return PlaybackStateMachine.reduce(reconnecting, PlaybackEvent.FirstVideoFrame(1)).state
    }

    @Test
    fun `a reconnect first frame keeps the incident open as probation`() {
        val state = reconnectedState()

        assertEquals(PlaybackState.PLAYING, state.snapshot.state)
        assertFalse(state.snapshot.isReconnecting)
        assertTrue("the incident survives the first frame", state.incident?.probation == true)
        assertFalse("a new recovery may be issued", state.incident!!.recoveryIssued)
    }

    @Test
    fun `a first frame that was not a reconnect closes nothing because nothing was open`() {
        assertEquals(null, playingState(ContentType.LIVE).incident)
        assertEquals(null, playingState(ContentType.VOD).incident)
    }

    @Test
    fun `probation passing clears the incident`() {
        val cleared = PlaybackStateMachine.reduce(
            reconnectedState(),
            PlaybackReducerInput.LiveProbationPassed(1),
        ).state

        assertEquals(null, cleared.incident)
        assertEquals(PlaybackState.PLAYING, cleared.snapshot.state)
    }

    /** Lane A: the stall probe's flag is presentation only and belongs to its generation. */
    @Test
    fun `a stalled picture is flagged for its own generation only`() {
        val playing = playingState(ContentType.LIVE)
        val stalled = PlaybackStateMachine.reduce(playing, PlaybackReducerInput.LivePictureStallChanged(1, true)).state
        assertTrue("flagged", stalled.snapshot.livePictureStalled)
        assertEquals("still playing: the flag decides nothing", PlaybackState.PLAYING, stalled.snapshot.state)
        val stale = PlaybackStateMachine.reduce(playing, PlaybackReducerInput.LivePictureStallChanged(99, true)).state
        assertFalse("another generation's sample is ignored", stale.snapshot.livePictureStalled)
        val cleared = PlaybackStateMachine.reduce(stalled, PlaybackReducerInput.LivePictureStallChanged(1, false)).state
        assertFalse("moving again", cleared.snapshot.livePictureStalled)
    }

    /** Lane A (B272 / B309): the stall deadline's FATAL failure ends a running reconnect loop in FAILED. */
    @Test
    fun `a fatal escalation during a live reconnect fails with Retry`() {
        val reconnecting = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        ).state
        assertEquals("precondition", PlaybackState.LIVE_RECONNECTING, reconnecting.snapshot.state)
        val failed = PlaybackStateMachine.reduce(
            reconnecting,
            PlaybackReducerInput.LiveReconnectEscalated(1, failure(Retryability.FATAL)),
        ).state
        assertTrue(
            "terminal (directly, or after the release barrier): ${failed.snapshot.state}",
            failed.snapshot.state == PlaybackState.FAILED || failed.afterRelease == AfterRelease.FAIL,
        )
        assertFalse("the reconnect line is gone", failed.snapshot.isReconnecting)
    }

    @Test
    fun `a handoff eligible freeze during probation hands off`() {
        val handoff = PlaybackStateMachine.reduce(
            reconnectedState(),
            PlaybackEvent.Failed(1, failure(Retryability.HANDOFF_ELIGIBLE)),
        )

        assertEquals(PlaybackState.HANDING_OFF_ONCE, handoff.state.snapshot.state)
        assertEquals(AfterRelease.HANDOFF, handoff.state.afterRelease)
        assertTrue(handoff.state.incident!!.handoffIssued)
    }

    @Test
    fun `a retryable freeze during probation reconnects again instead of going terminal`() {
        val again = PlaybackStateMachine.reduce(
            reconnectedState(),
            PlaybackEvent.Failed(1, failure(Retryability.RETRYABLE_WITH_FRESH_REQUEST)),
        )

        assertEquals(PlaybackState.LIVE_RECONNECTING, again.state.snapshot.state)
        assertAction<PlaybackAction.StartLiveReconnectLoop>(again)
    }

    @Test
    fun `a rebuffer during probation does not end the incident`() {
        val state = reconnectedState()
        val buffering = PlaybackStateMachine.reduce(state, PlaybackEvent.BufferingStarted(1)).state
        val ready = PlaybackStateMachine.reduce(buffering, PlaybackEvent.BufferingEnded(1)).state

        assertTrue(ready.incident?.probation == true)
    }

    @Test
    fun `stopped and shutdown never reopen while error must use typed Failed event`() {
        listOf(PlaybackEndReason.STOPPED, PlaybackEndReason.SHUTDOWN).forEach { reason ->
            val ended = PlaybackStateMachine.reduce(
                playingState(ContentType.LIVE),
                PlaybackEvent.PlaybackEnded(1, reason),
            )
            assertEquals(PlaybackState.RELEASING, ended.state.snapshot.state)
            val release = assertAction<PlaybackAction.ReleaseActiveWork>(ended)
            assertEquals(ActiveWorkReleaseReason.STOP, release.reason)
            assertTrue(ended.actions.none { it is PlaybackAction.StartLiveReconnectLoop })
        }

        val playing = playingState(ContentType.LIVE)
        val error = PlaybackStateMachine.reduce(
            playing,
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.ERROR),
        )
        assertSame(playing, error.state)
        assertTrue(error.actions.isEmpty())
    }

    @Test
    fun `surface loss cancels reconnect work before waiting for a new surface`() {
        val reconnecting = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        ).state

        val lost = PlaybackStateMachine.reduce(reconnecting, PlaybackCommand.SurfaceUnavailable)
        assertEquals(PlaybackState.RELEASING, lost.state.snapshot.state)
        val release = assertAction<PlaybackAction.ReleaseActiveWork>(lost)
        assertEquals(ActiveWorkReleaseReason.SURFACE_LOST, release.reason)

        val completed = completeBarrier(lost.state)
        assertEquals(PlaybackState.ATTACHING_SURFACE, completed.state.snapshot.state)
        assertFalse(completed.state.surfaceAvailable)
        assertTrue(completed.actions.isEmpty())
    }

    @Test
    fun `paused live EOF waits until resume before reconnecting`() {
        val playing = playingState(ContentType.LIVE)
        val paused = PlaybackStateMachine.reduce(playing, PlaybackCommand.Pause).state
        val ended = PlaybackStateMachine.reduce(
            paused,
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        )
        assertEquals(PlaybackState.DEGRADED, ended.state.snapshot.state)
        assertTrue(ended.actions.isEmpty())

        val resumed = PlaybackStateMachine.reduce(ended.state, PlaybackCommand.Resume)
        assertEquals(PlaybackState.LIVE_RECONNECTING, resumed.state.snapshot.state)
        assertAction<PlaybackAction.StartLiveReconnectLoop>(resumed)
    }

    @Test
    fun `VOD EOF is completion and never recovery`() {
        val playing = playingState(ContentType.VOD)
        val ended = PlaybackStateMachine.reduce(
            playing,
            PlaybackEvent.PlaybackEnded(1, PlaybackEndReason.EOF),
        )

        assertEquals(PlaybackState.RELEASING, ended.state.snapshot.state)
        val release = assertAction<PlaybackAction.ReleaseActiveWork>(ended)
        assertEquals(ActiveWorkReleaseReason.COMPLETED, release.reason)
        assertTrue(ended.actions.none { it is PlaybackAction.RecoverInPlace || it is PlaybackAction.StartLiveReconnectLoop })

        val released = completeBarrier(ended.state)
        assertEquals(PlaybackState.STOPPED, released.state.snapshot.state)
    }

    @Test
    fun `preview failure does not establish terminal stream unavailability`() {
        val startingGuide = startingState(ContentType.LIVE, SessionProfile.GUIDE)
        val rendererFailure = PlaybackFailure(
            code = FailureCode.VIDEO_RENDERER_FAILED,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.ENGINE_START,
            retryability = Retryability.FATAL,
        )

        val failed = PlaybackStateMachine.reduce(
            startingGuide,
            PlaybackEvent.Failed(1, rendererFailure),
        )
        assertEquals(
            PreviewAvailability.Unavailable(PreviewUnavailableReason.GUIDE_RENDER_PATH_UNAVAILABLE),
            failed.state.snapshot.previewAvailability,
        )
        assertEquals(StreamAvailability.Unknown, failed.state.snapshot.streamAvailability)

        val explicitTerminal = PlaybackStateMachine.reduce(
            failed.state,
            PlaybackReducerInput.StreamAvailabilityChanged(
                generation = 1,
                availability = StreamAvailability.TerminallyUnavailable(
                    StreamUnavailableReason.NO_ELIGIBLE_GRAPH,
                    TerminalAvailabilityEvidence.ALL_ELIGIBLE_GRAPHS_EXHAUSTED,
                ),
                authority = TerminalAvailabilityAuthority.SESSION_POLICY,
            ),
        )
        assertTrue(explicitTerminal.state.snapshot.streamAvailability is StreamAvailability.TerminallyUnavailable)
    }

    // B50: a surface Android never created is the view tree's fault. The hand-off must keep the same
    // engine eligible (it gets a fresh surface), and nothing may learn "this engine is broken".
    @Test
    fun `surface host failure hands off without excluding the engine or teaching compatibility`() {
        val attaching = attachingState(SessionProfile.GUIDE)
        val hostFailure = PlaybackFailure(
            code = FailureCode.SURFACE_HOST_UNAVAILABLE,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.SURFACE_ATTACHMENT,
            retryability = Retryability.HANDOFF_ELIGIBLE,
        )

        val failed = PlaybackStateMachine.reduce(attaching, PlaybackEvent.Failed(1, hostFailure))
        assertEquals(PlaybackState.HANDING_OFF_ONCE, failed.state.snapshot.state)
        val handoff = assertAction<PlaybackAction.SelectHandoffGraph>(completeBarrier(failed.state))

        assertEquals(media3Graph, handoff.failedGraph)
        assertFalse(
            "a surface-host failure keeps Media3 a hand-off candidate: ${handoff.excludedEngines}",
            EngineType.MEDIA3 in handoff.excludedEngines,
        )
        assertFalse(
            "never a DETERMINISTIC_FATAL compatibility record",
            isLearnableCompatibilityFailure(hostFailure.domain, hostFailure.code),
        )
        assertFalse(
            "never a runtime-instability strike",
            isRuntimeInstabilityFailure(hostFailure.domain, hostFailure.code),
        )

        // An engine-owned surface loss still excludes the engine that lost it.
        val engineFailure = hostFailure.copy(code = FailureCode.SURFACE_LOST)
        val engineHandoff = assertAction<PlaybackAction.SelectHandoffGraph>(
            completeBarrier(PlaybackStateMachine.reduce(attaching, PlaybackEvent.Failed(1, engineFailure)).state),
        )
        assertEquals(setOf(EngineType.MEDIA3), engineHandoff.excludedEngines)
    }

    // B50: the guide showed "render path unavailable" for an incident whose last failure was something
    // else entirely. The label must describe the FINAL failure of the incident.
    @Test
    fun `guide preview label follows the final failure of the incident`() {
        val rendererFailure = PlaybackFailure(
            code = FailureCode.VIDEO_RENDERER_FAILED,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.ENGINE_START,
            retryability = Retryability.HANDOFF_ELIGIBLE,
        )
        val first = PlaybackStateMachine.reduce(
            startingState(ContentType.LIVE, SessionProfile.GUIDE),
            PlaybackEvent.Failed(1, rendererFailure),
        )
        assertEquals(
            PreviewAvailability.Unavailable(PreviewUnavailableReason.GUIDE_RENDER_PATH_UNAVAILABLE),
            first.state.snapshot.previewAvailability,
        )
        val handoff = completeBarrier(first.state)
        assertAction<PlaybackAction.SelectHandoffGraph>(handoff)
        val selecting = handoff.state

        val selected = PlaybackStateMachine.reduce(selecting, PlaybackEvent.GraphSelected(1, mpvGraph)).state
        val starting = PlaybackStateMachine.reduce(selected, PlaybackEvent.SurfaceAttached(1)).state
        val networkTimeout = PlaybackPolicy().watchdogFailure(
            PlaybackPolicy.WatchdogPhase.FIRST_MEDIA_BYTE,
            StreamEvidence(),
            live = true,
        )
        val last = PlaybackStateMachine.reduce(starting, PlaybackEvent.Failed(1, networkTimeout))
        assertEquals(networkTimeout, last.state.snapshot.failure)
        assertFalse(
            "a network timeout is not a render-path problem: ${last.state.snapshot.previewAvailability}",
            last.state.snapshot.previewAvailability ==
                PreviewAvailability.Unavailable(PreviewUnavailableReason.GUIDE_RENDER_PATH_UNAVAILABLE),
        )

        // The emulator path: nothing eligible after the hand-off ends the incident.
        val noGraph = PlaybackFailure(
            code = FailureCode.NO_ELIGIBLE_GRAPH,
            domain = FailureDomain.UNKNOWN,
            phase = FailurePhase.GRAPH_SELECTION,
            retryability = Retryability.FATAL,
            deterministic = true,
        )
        val exhausted = PlaybackStateMachine.reduce(selecting, PlaybackEvent.Failed(1, noGraph))
        assertFalse(
            "no eligible graph is not a render-path problem: ${exhausted.state.snapshot.previewAvailability}",
            exhausted.state.snapshot.previewAvailability ==
                PreviewAvailability.Unavailable(PreviewUnavailableReason.GUIDE_RENDER_PATH_UNAVAILABLE),
        )
    }

    @Test
    fun `guide preview that failed to release maps to the restart reason not the resource limit`() {
        val startingGuide = startingState(ContentType.LIVE, SessionProfile.GUIDE)
        val releaseFailure = PlaybackFailure(
            code = FailureCode.RESOURCE_RELEASE_FAILED,
            domain = FailureDomain.DEVICE_RESOURCE,
            phase = FailurePhase.SURFACE_ATTACHMENT,
            retryability = Retryability.FATAL,
        )
        val failed = PlaybackStateMachine.reduce(startingGuide, PlaybackEvent.Failed(1, releaseFailure))
        assertEquals(
            PreviewAvailability.Unavailable(PreviewUnavailableReason.PLAYER_RELEASE_FAILED),
            failed.state.snapshot.previewAvailability,
        )

        val budgetFailure = releaseFailure.copy(code = FailureCode.RESOURCE_BUDGET_EXCEEDED)
        val budget = PlaybackStateMachine.reduce(startingGuide, PlaybackEvent.Failed(1, budgetFailure))
        assertEquals(
            "a genuine resource limit keeps the old reason",
            PreviewAvailability.Unavailable(PreviewUnavailableReason.GUIDE_RESOURCE_RESTRICTION),
            budget.state.snapshot.previewAvailability,
        )
    }

    @Test
    fun `all eligible graphs terminal evidence requires session policy authority`() {
        val playing = playingState(ContentType.LIVE)
        val unavailable = StreamAvailability.TerminallyUnavailable(
            StreamUnavailableReason.NO_ELIGIBLE_GRAPH,
            TerminalAvailabilityEvidence.ALL_ELIGIBLE_GRAPHS_EXHAUSTED,
        )

        val untrusted = PlaybackStateMachine.reduce(
            playing,
            PlaybackReducerInput.StreamAvailabilityChanged(
                generation = 1,
                availability = unavailable,
                authority = TerminalAvailabilityAuthority.SOURCE,
            ),
        )
        assertSame(playing, untrusted.state)
        assertTrue(untrusted.actions.isEmpty())

        val trusted = PlaybackStateMachine.reduce(
            playing,
            PlaybackReducerInput.StreamAvailabilityChanged(
                generation = 1,
                availability = unavailable,
                authority = TerminalAvailabilityAuthority.SESSION_POLICY,
            ),
        )
        assertEquals(PlaybackState.RELEASING, trusted.state.snapshot.state)
        assertEquals(AfterRelease.FAIL, trusted.state.afterRelease)
        assertAction<PlaybackAction.ReleaseActiveWork>(trusted)
        assertEquals(PlaybackState.FAILED, completeBarrier(trusted.state).state.snapshot.state)
    }

    @Test
    fun `fatal startup failure completes active work barrier before failed`() {
        val starting = startingState(ContentType.VOD, SessionProfile.FULLSCREEN)
        val fatal = PlaybackStateMachine.reduce(
            starting,
            PlaybackEvent.Failed(1, failure(Retryability.FATAL)),
        )

        assertEquals(PlaybackState.RELEASING, fatal.state.snapshot.state)
        assertEquals(AfterRelease.FAIL, fatal.state.afterRelease)
        assertAction<PlaybackAction.ReleaseActiveWork>(fatal)
        assertEquals(PlaybackState.FAILED, completeBarrier(fatal.state).state.snapshot.state)
    }

    @Test
    fun `release is accepted from every startup phase and ignores later startup callback`() {
        val states = startupStates()
        states.forEach { startup ->
            val release = PlaybackStateMachine.reduce(startup, PlaybackCommand.Release)
            assertEquals("from ${startup.snapshot.state}", PlaybackState.RELEASING, release.state.snapshot.state)
            assertAction<PlaybackAction.ReleaseActiveWork>(release)

            val late = PlaybackStateMachine.reduce(
                release.state,
                PlaybackEvent.RequestResolved(1, liveRequest.summary(), StreamEvidence()),
            )
            assertSame(release.state, late.state)

            val stopped = completeBarrier(release.state)
            assertEquals(PlaybackState.STOPPED, stopped.state.snapshot.state)
        }
    }

    @Test
    fun `lifecycle inactive releases playing work and active resumes exactly once`() {
        val playing = playingState(ContentType.LIVE)
        val inactive = PlaybackStateMachine.reduce(
            playing,
            PlaybackReducerInput.LifecycleChanged(active = false),
        )
        assertFalse(inactive.state.lifecycleActive)
        assertEquals(AfterRelease.SUSPEND, inactive.state.afterRelease)
        assertEquals(LifecycleResume.RESOLVE_REQUEST, inactive.state.lifecycleResume)
        val release = assertAction<PlaybackAction.ReleaseActiveWork>(inactive)
        assertEquals(ActiveWorkReleaseReason.LIFECYCLE_INACTIVE, release.reason)

        val suspended = completeBarrier(inactive.state)
        assertEquals(PlaybackState.STOPPED, suspended.state.snapshot.state)
        assertTrue(suspended.actions.isEmpty())

        val active = PlaybackStateMachine.reduce(
            suspended.state,
            PlaybackReducerInput.LifecycleChanged(active = true),
        )
        assertEquals(PlaybackState.RESOLVING, active.state.snapshot.state)
        assertAction<PlaybackAction.ResolveRequest>(active)
        assertEquals(LifecycleResume.NONE, active.state.lifecycleResume)

        val duplicate = PlaybackStateMachine.reduce(
            active.state,
            PlaybackReducerInput.LifecycleChanged(active = true),
        )
        assertSame(active.state, duplicate.state)
        assertTrue(duplicate.actions.isEmpty())
    }

    @Test
    fun `lifecycle active before barrier completion resumes only after cancellation is complete`() {
        val inactive = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackReducerInput.LifecycleChanged(active = false),
        ).state
        val earlyActive = PlaybackStateMachine.reduce(
            inactive,
            PlaybackReducerInput.LifecycleChanged(active = true),
        )
        assertTrue(earlyActive.actions.isEmpty())
        assertTrue(earlyActive.state.activeReleaseEpoch != null)

        val completed = completeBarrier(earlyActive.state)
        assertEquals(PlaybackState.RESOLVING, completed.state.snapshot.state)
        assertAction<PlaybackAction.ResolveRequest>(completed)
        assertEquals(LifecycleResume.NONE, completed.state.lifecycleResume)
    }

    @Test
    fun `live HOME during startup reconnect degraded and handoff always resumes with fresh resolve`() {
        listOf(
            PlaybackState.STARTING_PRIMARY,
            PlaybackState.LIVE_RECONNECTING,
            PlaybackState.DEGRADED,
            PlaybackState.HANDING_OFF_ONCE,
        ).forEach { phase ->
            val base = playingState(ContentType.LIVE).let { playing ->
                val phased = playing.copy(
                    snapshot = playing.snapshot.copy(state = phase),
                    incident = PlaybackIncident(sequence = 4, recoveryIssued = true, handoffIssued = true),
                )
                if (phase == PlaybackState.HANDING_OFF_ONCE) {
                    phased.copy(
                        afterRelease = AfterRelease.HANDOFF,
                        graphBeforeRelease = phased.snapshot.graph,
                        activeReleaseEpoch = 9,
                    )
                } else {
                    phased
                }
            }

            val inactive = PlaybackStateMachine.reduce(
                base,
                PlaybackReducerInput.LifecycleChanged(active = false),
            )
            assertEquals("$phase resume", LifecycleResume.RESOLVE_REQUEST, inactive.state.lifecycleResume)
            assertEquals("$phase incident", null, inactive.state.incident)

            val suspended = completeBarrier(inactive.state).state
            val active = PlaybackStateMachine.reduce(
                suspended,
                PlaybackReducerInput.LifecycleChanged(active = true),
            )
            assertEquals("$phase state", PlaybackState.RESOLVING, active.state.snapshot.state)
            assertAction<PlaybackAction.ResolveRequest>(active)
        }
    }

    @Test
    fun `lifecycle inactive during resolution cancels then reruns resolution once`() {
        val resolving = startupStates()[0]
        val inactive = PlaybackStateMachine.reduce(
            resolving,
            PlaybackReducerInput.LifecycleChanged(active = false),
        )
        assertEquals(LifecycleResume.RESOLVE_REQUEST, inactive.state.lifecycleResume)
        assertAction<PlaybackAction.ReleaseActiveWork>(inactive)

        val suspended = completeBarrier(inactive.state)
        val active = PlaybackStateMachine.reduce(
            suspended.state,
            PlaybackReducerInput.LifecycleChanged(active = true),
        )
        assertEquals(PlaybackState.RESOLVING, active.state.snapshot.state)
        assertAction<PlaybackAction.ResolveRequest>(active)
    }

    @Test
    fun `explicit stop while lifecycle suspended prevents later resume`() {
        val inactive = PlaybackStateMachine.reduce(
            playingState(ContentType.LIVE),
            PlaybackReducerInput.LifecycleChanged(active = false),
        ).state
        val suspended = completeBarrier(inactive).state

        val stopped = PlaybackStateMachine.reduce(suspended, PlaybackCommand.Stop)
        assertEquals(LifecycleResume.NONE, stopped.state.lifecycleResume)
        assertFalse(stopped.state.sessionActive)

        val active = PlaybackStateMachine.reduce(
            stopped.state,
            PlaybackReducerInput.LifecycleChanged(active = true),
        )
        assertTrue(active.actions.isEmpty())
        assertEquals(PlaybackState.STOPPED, active.state.snapshot.state)
    }

    @Test
    fun `retryable pre-graph failures rerun their startup phase`() {
        val (resolving, selecting, attaching) = startupStates()

        val resolveRetry = PlaybackStateMachine.reduce(
            resolving,
            PlaybackEvent.Failed(1, failure(Retryability.RETRYABLE_IN_PLACE)),
        )
        assertEquals(PlaybackState.RESOLVING, resolveRetry.state.snapshot.state)
        assertAction<PlaybackAction.ResolveRequest>(resolveRetry)
        assertTrue(resolveRetry.actions.none {
            it is PlaybackAction.RecoverInPlace || it is PlaybackAction.StartLiveReconnectLoop
        })

        val selectRetry = PlaybackStateMachine.reduce(
            selecting,
            PlaybackEvent.Failed(1, failure(Retryability.RETRYABLE_IN_PLACE)),
        )
        assertEquals(PlaybackState.SELECTING_GRAPH, selectRetry.state.snapshot.state)
        assertAction<PlaybackAction.SelectPrimaryGraph>(selectRetry)

        val attachRetry = PlaybackStateMachine.reduce(
            PlaybackStateMachine.reduce(attaching, PlaybackCommand.SurfaceAvailable).state,
            PlaybackEvent.Failed(1, failure(Retryability.RETRYABLE_IN_PLACE)),
        )
        assertEquals(PlaybackState.ATTACHING_SURFACE, attachRetry.state.snapshot.state)
        assertAction<PlaybackAction.AttachSurface>(attachRetry)
    }

    @Test
    fun `fresh request startup failure returns to resolution`() {
        val selecting = startupStates()[1]
        val retry = PlaybackStateMachine.reduce(
            selecting,
            PlaybackEvent.Failed(1, failure(Retryability.RETRYABLE_WITH_FRESH_REQUEST)),
        )

        assertEquals(PlaybackState.RESOLVING, retry.state.snapshot.state)
        assertAction<PlaybackAction.ResolveRequest>(retry)
        assertTrue(retry.actions.none { it is PlaybackAction.RecoverInPlace })
    }

    @Test
    fun `failed guide preview can reselect for fullscreen`() {
        val guide = startingState(ContentType.LIVE, SessionProfile.GUIDE)
        val failure = PlaybackFailure(
            code = FailureCode.VIDEO_RENDERER_FAILED,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.ENGINE_START,
            retryability = Retryability.FATAL,
        )
        val failing = PlaybackStateMachine.reduce(guide, PlaybackEvent.Failed(1, failure))
        val failed = completeBarrier(failing.state).state
        assertEquals(PlaybackState.FAILED, failed.snapshot.state)
        assertEquals(StreamAvailability.Unknown, failed.snapshot.streamAvailability)

        val requested = PlaybackStateMachine.reduce(
            failed,
            PlaybackCommand.SessionProfileChanged(SessionProfile.FULLSCREEN),
        )
        val resolve = assertAction<PlaybackAction.ResolveProfileChange>(requested)
        val fullscreen = PlaybackStateMachine.reduce(
            requested.state,
            PlaybackReducerInput.RequirementsChangeResolved(
                changeId = 1,
                generation = 1,
                previousProfile = resolve.previousProfile,
                targetProfile = SessionProfile.FULLSCREEN,
                requirements = requirements(SessionProfile.FULLSCREEN),
                impact = ChangeImpact.RESELECT_GRAPH,
            ),
        )
        assertEquals(PlaybackState.SELECTING_GRAPH, fullscreen.state.snapshot.state)
        val select = assertAction<PlaybackAction.SelectPrimaryGraph>(fullscreen)
        assertEquals(SessionProfile.FULLSCREEN, select.profile)
    }

    @Test
    fun `profile change applies in place without graph restart`() {
        val playing = playingState(ContentType.LIVE)
        val requested = PlaybackStateMachine.reduce(
            playing,
            PlaybackCommand.SessionProfileChanged(SessionProfile.GUIDE),
        )
        val resolve = assertAction<PlaybackAction.ResolveProfileChange>(requested)
        val changed = PlaybackStateMachine.reduce(
            requested.state,
            PlaybackReducerInput.RequirementsChangeResolved(
                changeId = 1,
                generation = 1,
                previousProfile = resolve.previousProfile,
                targetProfile = SessionProfile.GUIDE,
                requirements = requirements(SessionProfile.GUIDE),
                impact = ChangeImpact.APPLY_IN_PLACE,
            ),
        )

        assertEquals(PlaybackState.PLAYING, changed.state.snapshot.state)
        assertEquals(SessionProfile.GUIDE, changed.state.snapshot.profile)
        assertAction<PlaybackAction.ApplyRequirementsInPlace>(changed)
    }

    @Test
    fun `rejected profile requirements restore prior profile without stopping playback`() {
        val playing = playingState(ContentType.LIVE)
        val requested = PlaybackStateMachine.reduce(
            playing,
            PlaybackCommand.SessionProfileChanged(SessionProfile.GUIDE),
        )

        val rejected = PlaybackStateMachine.reduce(
            requested.state,
            PlaybackReducerInput.RequirementsChangeRejected(
                generation = 1,
                previousProfile = SessionProfile.FULLSCREEN,
            ),
        )

        assertEquals(PlaybackState.PLAYING, rejected.state.snapshot.state)
        assertEquals(SessionProfile.FULLSCREEN, rejected.state.snapshot.profile)
        assertTrue(rejected.actions.isEmpty())
    }

    @Test
    fun `profile rebuild waits for release then rebuilds the same graph`() {
        val playing = playingState(ContentType.LIVE)
        val requested = PlaybackStateMachine.reduce(
            playing,
            PlaybackCommand.SessionProfileChanged(SessionProfile.GUIDE),
        )
        val resolve = assertAction<PlaybackAction.ResolveProfileChange>(requested)
        val changed = PlaybackStateMachine.reduce(
            requested.state,
            PlaybackReducerInput.RequirementsChangeResolved(
                changeId = 1,
                generation = 1,
                previousProfile = resolve.previousProfile,
                targetProfile = SessionProfile.GUIDE,
                requirements = requirements(SessionProfile.GUIDE),
                impact = ChangeImpact.REBUILD_CURRENT_GRAPH,
            ),
        )
        assertEquals(PlaybackState.RELEASING, changed.state.snapshot.state)
        assertAction<PlaybackAction.ReleaseActiveWork>(changed)

        val released = completeBarrier(changed.state)
        assertEquals(PlaybackState.ATTACHING_SURFACE, released.state.snapshot.state)
        assertEquals(media3Graph, released.state.snapshot.graph)
        assertAction<PlaybackAction.AttachSurface>(released)
    }

    @Test
    fun `profile reselect waits for release then runs policy selection`() {
        val playing = playingState(ContentType.LIVE)
        val requested = PlaybackStateMachine.reduce(
            playing,
            PlaybackCommand.SessionProfileChanged(SessionProfile.GUIDE),
        )
        val resolve = assertAction<PlaybackAction.ResolveProfileChange>(requested)
        val changed = PlaybackStateMachine.reduce(
            requested.state,
            PlaybackReducerInput.RequirementsChangeResolved(
                changeId = 1,
                generation = 1,
                previousProfile = resolve.previousProfile,
                targetProfile = SessionProfile.GUIDE,
                requirements = requirements(SessionProfile.GUIDE),
                impact = ChangeImpact.RESELECT_GRAPH,
            ),
        )
        assertEquals(PlaybackState.RELEASING, changed.state.snapshot.state)

        val released = completeBarrier(changed.state)
        assertEquals(PlaybackState.SELECTING_GRAPH, released.state.snapshot.state)
        val select = assertAction<PlaybackAction.SelectPrimaryGraph>(released)
        assertEquals(SessionProfile.GUIDE, select.profile)
    }

    @Test
    fun `pause during startup is carried into StartGraph`() {
        var state = PlaybackStateMachine.reduce(
            PlaybackMachineState(),
            PlaybackCommand.SurfaceAvailable,
        ).state
        state = PlaybackStateMachine.reduce(
            state,
            PlaybackCommand.Tune(liveRequest, SessionProfile.FULLSCREEN),
        ).state
        state = PlaybackStateMachine.reduce(state, PlaybackCommand.Pause).state
        state = PlaybackStateMachine.reduce(
            state,
            PlaybackEvent.RequestResolved(1, liveRequest.summary(), StreamEvidence()),
        ).state
        state = PlaybackStateMachine.reduce(state, PlaybackEvent.GraphSelected(1, media3Graph)).state

        val attached = PlaybackStateMachine.reduce(state, PlaybackEvent.SurfaceAttached(1))
        val start = assertAction<PlaybackAction.StartGraph>(attached)
        assertTrue(start.startPaused)
        assertTrue(attached.state.paused)
    }

    private fun playingState(contentType: ContentType): PlaybackMachineState {
        var state = startingState(contentType, SessionProfile.FULLSCREEN)
        state = PlaybackStateMachine.reduce(
            state,
            PlaybackEvent.TracksAvailable(1, hasVideo = true, audioTrackCount = 1, subtitleTrackCount = 0),
        ).state
        return PlaybackStateMachine.reduce(state, PlaybackEvent.FirstVideoFrame(1)).state
    }

    private fun startingState(
        contentType: ContentType,
        profile: SessionProfile,
    ): PlaybackMachineState {
        val request = PlaybackRequest("https://example.invalid/stream", contentType = contentType)
        var state = PlaybackStateMachine.reduce(
            PlaybackMachineState(),
            PlaybackCommand.SurfaceAvailable,
        ).state
        state = PlaybackStateMachine.reduce(state, PlaybackCommand.Tune(request, profile)).state
        state = PlaybackStateMachine.reduce(
            state,
            PlaybackEvent.RequestResolved(1, request.summary(), StreamEvidence()),
        ).state
        state = PlaybackStateMachine.reduce(state, PlaybackEvent.GraphSelected(1, media3Graph)).state
        return PlaybackStateMachine.reduce(state, PlaybackEvent.SurfaceAttached(1)).state
    }

    private fun attachingState(profile: SessionProfile): PlaybackMachineState {
        var state = PlaybackStateMachine.reduce(PlaybackMachineState(), PlaybackCommand.SurfaceAvailable).state
        state = PlaybackStateMachine.reduce(state, PlaybackCommand.Tune(liveRequest, profile)).state
        state = PlaybackStateMachine.reduce(
            state,
            PlaybackEvent.RequestResolved(1, liveRequest.summary(), StreamEvidence()),
        ).state
        val selected = PlaybackStateMachine.reduce(state, PlaybackEvent.GraphSelected(1, media3Graph))
        assertEquals(PlaybackState.ATTACHING_SURFACE, selected.state.snapshot.state)
        assertAction<PlaybackAction.AttachSurface>(selected)
        return selected.state
    }

    private fun startupStates(): List<PlaybackMachineState> {
        val request = liveRequest
        val resolving = PlaybackStateMachine.reduce(
            PlaybackMachineState(),
            PlaybackCommand.Tune(request, SessionProfile.FULLSCREEN),
        ).state
        val selecting = PlaybackStateMachine.reduce(
            resolving,
            PlaybackEvent.RequestResolved(1, request.summary(), StreamEvidence()),
        ).state
        val attaching = PlaybackStateMachine.reduce(
            selecting,
            PlaybackEvent.GraphSelected(1, media3Graph),
        ).state
        val starting = PlaybackStateMachine.reduce(
            PlaybackStateMachine.reduce(attaching, PlaybackCommand.SurfaceAvailable).state,
            PlaybackEvent.SurfaceAttached(1),
        ).state
        return listOf(resolving, selecting, attaching, starting)
    }

    private fun reduce(state: PlaybackMachineState, command: PlaybackCommand): PlaybackMachineState =
        PlaybackStateMachine.reduce(state, command).state

    private fun completeBarrier(state: PlaybackMachineState): PlaybackTransition =
        PlaybackStateMachine.reduce(
            state,
            PlaybackReducerInput.BarrierCompleted(requireNotNull(state.activeReleaseEpoch)),
        )

    private fun failure(retryability: Retryability) = PlaybackFailure(
        code = FailureCode.NO_PROGRESS,
        domain = FailureDomain.VIDEO_RENDERER_SURFACE,
        phase = FailurePhase.PLAYBACK,
        retryability = retryability,
    )

    private fun providerSelection(suffix: String) = ProviderPlaybackSelection(
        sourceType = ProviderSourceType.STALKER,
        accountId = ProviderSelectionId("account-$suffix"),
        itemId = ProviderSelectionId("item-$suffix"),
        contentKey = ProviderSelectionId("content-$suffix"),
        contentType = ContentType.LIVE,
    )

    private inline fun <reified T : PlaybackAction> assertAction(transition: PlaybackTransition): T {
        val matches = transition.actions.filterIsInstance<T>()
        assertEquals("Expected one ${T::class.simpleName}: ${transition.actions}", 1, matches.size)
        return matches.single()
    }

    private companion object {
        val liveRequest = PlaybackRequest("https://example.invalid/live", contentType = ContentType.LIVE)

        val media3Graph = PlaybackGraph(
            id = "media3-primary",
            engine = EngineType.MEDIA3,
            outputProfile = GraphOutputProfile.MEDIA3_STANDARD,
            decoderMode = DecoderMode.HARDWARE,
            audioMode = AudioMode.DECODE,
            surfaceMode = SurfaceMode.SURFACE_VIEW,
        )

        val mpvGraph = PlaybackGraph(
            id = "mpv-handoff",
            engine = EngineType.LIBMPV,
            outputProfile = GraphOutputProfile.MPV_RENDER,
            decoderMode = DecoderMode.HARDWARE,
            audioMode = AudioMode.DECODE,
            surfaceMode = SurfaceMode.GPU_RENDER,
        )

        fun requirements(profile: SessionProfile) = PlaybackRequirements(
            profile = profile,
            priority = if (profile == SessionProfile.GUIDE) {
                SessionPriority.STARTUP_SPEED
            } else {
                SessionPriority.QUALITY_AND_STABILITY
            },
            qualityIntent = if (profile == SessionProfile.GUIDE) {
                VideoQualityIntent.PREVIEW
            } else {
                VideoQualityIntent.FULL
            },
            displayModeSwitchAllowed = profile == SessionProfile.FULLSCREEN,
            frameRatePreference = FrameRatePreference.OFF,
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
            secureOutputRequired = false,
            resourceBudget = ResourceBudget(),
        )
    }
}
