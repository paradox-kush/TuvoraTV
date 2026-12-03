package com.nuvio.tv.playback.host

import com.nuvio.tv.core.picture.AspectMode
import com.nuvio.tv.core.picture.VideoZoom
import com.nuvio.tv.core.sound.LiveAudioOffsetSource
import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Looper
import com.nuvio.tv.playback.core.ContentType
import com.nuvio.tv.playback.core.PlaybackLifecyclePort
import com.nuvio.tv.playback.core.PlaybackOutputController
import com.nuvio.tv.playback.core.PlaybackProfileId
import com.nuvio.tv.playback.core.PlaybackRequest
import com.nuvio.tv.playback.core.PlaybackTrackId
import com.nuvio.tv.playback.core.ExternalSubtitleId
import com.nuvio.tv.playback.core.ExternalSubtitleResolver
import com.nuvio.tv.playback.core.PlaybackSnapshot
import com.nuvio.tv.playback.core.PlaybackState
import com.nuvio.tv.playback.core.ProviderPlaybackSelection
import com.nuvio.tv.playback.core.ProviderUserRetryPort
import com.nuvio.tv.playback.core.ResourceBudget
import com.nuvio.tv.playback.core.SessionProfile
import com.nuvio.tv.playback.core.VideoDimensions
import com.nuvio.tv.playback.mediasession.CleanMediaSessionMetadata
import com.nuvio.tv.playback.mediasession.CleanMediaSessionOwner
import com.nuvio.tv.playback.ui.PlaybackSessionController
import com.nuvio.tv.playback.wiring.ProductionPlaybackHost
import com.nuvio.tv.playback.wiring.ProductionPlaybackSessionFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.nuvio.tv.playback.core.LiveFreezeFramePolicy
import com.nuvio.tv.playback.core.LiveVideoFitPolicy
import com.nuvio.tv.playback.core.PlaybackQualityAccumulator
import com.nuvio.tv.playback.wiring.PlaybackQualityReporter
import com.nuvio.tv.playback.wiring.PostHogPlaybackQualityReporter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun interface CleanMediaSessionOwnerFactory {
    fun create(
        context: Context,
        applicationLooper: Looper,
        parentScope: CoroutineScope,
        controller: PlaybackSessionController,
        metadata: CleanMediaSessionMetadata,
    ): CleanMediaSessionOwner
}

/**
 * Content-neutral TV playback host internals: one child scope, one controller, one surface
 * coordinator, and one release authority. Live and VOD wrappers enforce their own ingress rules.
 */
internal class CleanLivePlaybackHost private constructor(
    private val hostJob: Job,
    private val controller: PlaybackSessionController,
    private val surfaces: CleanLiveSurfaceCoordinator,
    private val releaseAuthority: ReleaseAuthority,
    private val quality: PlaybackQualityAccumulator,
    private val qualityReporter: PlaybackQualityReporter,
    private val preferenceProfileId: PlaybackProfileId,
    private val userRetry: ProviderUserRetryPort,
    private val signals: com.nuvio.tv.playback.core.PlaybackSignalSink,
    private val clockMs: () -> Long,
    private val diagnosticContext: com.nuvio.tv.playback.core.PlaybackDiagnosticContext,
    /** B268: the per-channel sound timing every live tune / zap of this host starts with. Null on a tile. */
    private val audioOffsets: LiveAudioOffsetSource? = null,
) {
    private val commandMutex = Mutex()

    /** UX345: the provider selection the session is on, for the viewer's Retry. Null on VOD / local buffer. */
    @Volatile
    private var providerSelection: ProviderPlaybackSelection? = null
        set(value) {
            field = value
            // The session's diagnostics read the provider kind from here (`source_type` on failures).
            diagnosticContext.sourceType = value?.sourceType
        }

    @Volatile
    private var released = false

    @Volatile
    private var releaseStarted = false

    // Presentation is derived by the consuming ViewModels via LivePlaybackUiPresenter; a
    // host-owned eager StateFlow re-presenting every snapshot had no production reader and kept
    // a collector alive for the life of every host.
    val snapshot: StateFlow<PlaybackSnapshot> = controller.snapshot

    suspend fun tune(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long = acceptLiveCommand(selection, metadata) {
        applyChannelAudioOffset(selection)
        controller.tune(selection, profile)
    }

    suspend fun zap(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long = acceptLiveCommand(selection, metadata) {
        applyChannelAudioOffset(selection)
        controller.zap(selection, profile)
    }

    /**
     * B268: the channel's saved sound timing (plus the debug fake) is part of the tune from its first frame of
     * sound, not applied afterwards. Recorded only: the playing channel is not shifted by its successor's value.
     * Best effort and bounded: a slow store never holds a tune.
     */
    private suspend fun applyChannelAudioOffset(selection: ProviderPlaybackSelection) {
        val source = audioOffsets ?: return
        val offset = try {
            kotlinx.coroutines.withTimeoutOrNull(AUDIO_OFFSET_LOOKUP_MS) { source.offsetMs(selection.contentKey.value) } ?: 0
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            0
        }
        controller.setAudioDelayOffset(offset.toLong(), applyLive = false)
    }

    /** B268: the viewer moved the slider: the running session takes the channel's new delay in place. */
    suspend fun setAudioDelayOffsetMs(offsetMs: Int) = withActiveHost {
        controller.setAudioDelayOffset(offsetMs.toLong(), applyLive = true)
    }

    suspend fun tuneVod(
        request: PlaybackRequest,
        profile: SessionProfile,
        startPositionMs: Long,
        metadata: CleanMediaSessionMetadata,
    ): Long = acceptCommand(metadata) {
        require(request.contentType == ContentType.VOD) {
            "Clean VOD playback host accepts VOD requests only"
        }
        providerSelection = null
        controller.tune(request, profile, startPositionMs)
    }

    /**
     * Live pause / rewind: plays the local buffer (a `file://` HLS playlist the app wrote) as a
     * seekable, finite-looking source on this same host, so the surface, MediaSession and release
     * barrier stay the host's. Never a provider selection.
     */
    suspend fun tuneLocalBuffer(playlistUri: String, metadata: CleanMediaSessionMetadata): Long =
        acceptCommand(metadata) {
            require(playlistUri.startsWith("file:")) { "Local buffer must be a file URI" }
            providerSelection = null
            controller.tune(
                PlaybackRequest(url = playlistUri, contentType = ContentType.VOD),
                SessionProfile.FULLSCREEN,
                0L,
            )
        }

    /** Provider archive at the pause instant, through the same deferred-provider path a catch-up uses. */
    suspend fun tuneCatchUp(
        selection: ProviderPlaybackSelection,
        profile: SessionProfile,
        metadata: CleanMediaSessionMetadata,
    ): Long = acceptCommand(metadata) {
        require(selection.contentType == ContentType.CATCH_UP) { "Catch-up host command needs a catch-up selection" }
        providerSelection = selection
        controller.tune(selection, profile)
    }

    suspend fun setLiveCacheBudget(maxBytes: Long, maxBackBytes: Long, cacheSecs: Long) =
        withActiveHost { controller.setLiveCacheBudget(maxBytes, maxBackBytes, cacheSecs) }

    suspend fun pause() = withActiveHost(controller::pause)
    suspend fun resume() = withActiveHost(controller::resume)
    suspend fun retry() {
        withActiveHost {
            val prior = snapshot.value
            val restarts = prior.state == PlaybackState.FAILED || prior.state == PlaybackState.STOPPED
            withContext(NonCancellable) {
                // UX345: the viewer's Retry must reach the provider: let it drop the panel breaker that
                // opened while the provider was down. Only when the reducer will really restart, and
                // never allowed to stop the Retry itself.
                val selection = providerSelection
                if (restarts && selection != null) {
                    try {
                        // Bounded: an account lookup that never returns must not hold the Retry.
                        kotlinx.coroutines.withTimeoutOrNull(USER_RETRY_PREPARE_MS) {
                            userRetry.beforeUserRetry(preferenceProfileId, selection)
                        }
                    } catch (_: Exception) {
                    }
                }
                controller.retry()
                if (restarts) {
                    // Retry restarts the request and bumps the generation. Awaiting that bump
                    // under the same command mutex means acceptCommand's `first { generation >
                    // prior }` can only ever observe its own command's bump — a queued retry can
                    // no longer donate its generation to the tune/zap dispatched after it. The
                    // reducer restarts only from FAILED/STOPPED, so this wait matches its gate.
                    snapshot.first { it.generation > prior.generation }
                }
            }
        }
    }
    suspend fun seekTo(positionMs: Long) = withActiveHost { controller.seekTo(positionMs) }
    suspend fun setPlaybackRate(rate: Float) = withActiveHost { controller.setPlaybackRate(rate) }
    suspend fun setAudioEnabled(enabled: Boolean) = withActiveHost { controller.setAudioEnabled(enabled) }
    suspend fun selectAudioTrack(trackId: PlaybackTrackId) = withActiveHost {
        controller.selectAudioTrack(trackId)
    }
    suspend fun selectSubtitleTrack(trackId: PlaybackTrackId) = withActiveHost {
        controller.selectSubtitleTrack(trackId)
    }
    suspend fun disableSubtitles() = withActiveHost(controller::disableSubtitles)

    /** F28: the viewer's aspect mode + manual zoom — a surface transform, not a session command. */
    suspend fun applyPicture(mode: AspectMode, zoom: VideoZoom) = surfaces.applyPicture(mode, zoom)
    suspend fun attachExternalSubtitle(subtitleId: ExternalSubtitleId) = withActiveHost {
        controller.attachExternalSubtitle(subtitleId)
    }
    suspend fun changeProfile(profile: SessionProfile) = withActiveHost {
        controller.changeProfile(profile)
    }
    suspend fun stop() = withActiveHost(controller::stop)

    /**
     * The selected authority first waits for the affirmative session/provider barrier. Only then
     * may the coordinator remove its child and the per-host scope be cancelled.
     */
    suspend fun release() = withContext(NonCancellable) {
        commandMutex.withLock {
            if (released) return@withLock
            releaseStarted = true
            // Playback telemetry: how long the release took and whether it held (a slow or failed release
            // is the signal; a clean one is only counted). Reported after the barrier, never inside it.
            val releasingEngine = controller.snapshot.value.graph?.engine
            val releaseStartedAtMs = clockMs()
            var releaseHeld = false
            try {
                releaseAuthority.release()
                check(surfaces.disposeAfterSessionRelease()) {
                    "Clean playback surfaces still have an attached lease after session release"
                }
                releaseHeld = true
            } finally {
                if (releasingEngine != null) {
                    runCatching { signals.teardown(releasingEngine, clockMs() - releaseStartedAtMs, failed = !releaseHeld) }
                }
            }
            released = true
            hostJob.cancel()
            val summary = synchronized(quality) {
                quality.observe(controller.snapshot.value)
                runCatching { quality.observeDecodeHealth(controller.decodeHealthTotals()) }
                quality.finish()
            }
            // Telemetry must never break release.
            if (summary.views > 0) runCatching { qualityReporter.report(summary) }
        }
    }

    private suspend fun <T> withActiveHost(block: suspend () -> T): T = commandMutex.withLock {
        check(!releaseStarted) { "Clean live playback host is releasing or released" }
        block()
    }

    /**
     * Returns the generation assigned by the session, rather than guessing that a queued command
     * has already become current. Dispatch and MediaSession metadata form one accepted-command
     * section. Once dispatch is accepted, cancellation cannot split metadata/cursor correlation or
     * abandon the short generation acknowledgement wait.
     */
    private suspend fun acceptLiveCommand(
        selection: ProviderPlaybackSelection,
        metadata: CleanMediaSessionMetadata,
        dispatch: suspend () -> Unit,
    ): Long {
        requireLive(selection)
        return acceptCommand(metadata) {
            providerSelection = selection
            dispatch()
        }
    }

    private suspend fun acceptCommand(
        metadata: CleanMediaSessionMetadata,
        dispatch: suspend () -> Unit,
    ): Long = withActiveHost {
        val priorGeneration = snapshot.value.generation
        withContext(NonCancellable) {
            dispatch()
            releaseAuthority.updateMetadata(metadata)
            snapshot.first { it.generation > priorGeneration }.generation
        }
    }

    private fun requireLive(selection: ProviderPlaybackSelection) {
        require(selection.contentType == ContentType.LIVE) {
            "Clean live playback host accepts live selections only"
        }
    }

    private sealed interface ReleaseAuthority {
        fun updateMetadata(metadata: CleanMediaSessionMetadata)
        suspend fun release()

        class MediaSession(
            private val owner: CleanMediaSessionOwner,
        ) : ReleaseAuthority {
            override fun updateMetadata(metadata: CleanMediaSessionMetadata) {
                // System metadata is optional; a platform facade failure must not stop Live TV.
                runCatching { owner.updateMetadata(metadata) }
            }

            override suspend fun release() = owner.release()
        }

        class ControllerFallback(
            private val controller: PlaybackSessionController,
        ) : ReleaseAuthority {
            override fun updateMetadata(metadata: CleanMediaSessionMetadata) = Unit
            override suspend fun release() = controller.release()
        }
    }

    companion object {
        private val neutralMetadata = CleanMediaSessionMetadata.fromIngress(
            redactedContentFingerprint = "",
            title = "Tuvora",
        )

        private val productionMediaSessionFactory = CleanMediaSessionOwnerFactory {
                context,
                applicationLooper,
                parentScope,
                controller,
                metadata,
            ->
            CleanMediaSessionOwner.create(
                context = context,
                applicationLooper = applicationLooper,
                parentScope = parentScope,
                controller = controller,
                metadata = metadata,
            )
        }

        suspend fun create(
            context: Context,
            preferenceProfileId: PlaybackProfileId,
            parentScope: CoroutineScope,
            sessionFactory: ProductionPlaybackSessionFactory,
            surfaces: CleanLiveSurfaceCoordinator,
            outputController: PlaybackOutputController,
            lifecycle: PlaybackLifecyclePort,
            previewViewport: VideoDimensions? = null,
            resourceBudget: ResourceBudget = ResourceBudget(),
            routedAudioDevice: () -> AudioDeviceInfo? = { null },
            externalSubtitleResolver: ExternalSubtitleResolver = ExternalSubtitleResolver { null },
            applicationLooper: Looper = Looper.getMainLooper(),
            applicationDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
            mediaSessionFactory: CleanMediaSessionOwnerFactory = productionMediaSessionFactory,
            qualityReporter: PlaybackQualityReporter = PostHogPlaybackQualityReporter,
            clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
            userRetry: ProviderUserRetryPort = ProviderUserRetryPort.NONE,
            tile: com.nuvio.tv.playback.core.TileHostConfig? = null,
            signals: com.nuvio.tv.playback.core.PlaybackSignalSink =
                com.nuvio.tv.playback.wiring.PlaybackTelemetrySignals,
            audioOffsets: LiveAudioOffsetSource? = null,
        ): CleanLivePlaybackHost {
            val parentJob = parentScope.coroutineContext[Job]
            val hostJob = SupervisorJob(parentJob)
            val hostScope = CoroutineScope(parentScope.coroutineContext + hostJob)
            val diagnosticContext = com.nuvio.tv.playback.core.PlaybackDiagnosticContext()
            val productionHost = ProductionPlaybackHost(
                diagnosticContext = diagnosticContext,
                parentScope = hostScope,
                media3SurfaceHost = surfaces.media3SurfaceHost,
                mpvSurfaceHost = surfaces.mpvSurfaceHost,
                surfaceCapabilities = surfaces.capabilities,
                outputController = outputController,
                lifecycle = lifecycle,
                previewViewport = previewViewport,
                resourceBudget = resourceBudget,
                routedAudioDevice = routedAudioDevice,
                externalSubtitleResolver = externalSubtitleResolver,
                tile = tile,
            )
            val controller = try {
                sessionFactory.create(preferenceProfileId, productionHost)
            } catch (cancelled: CancellationException) {
                hostScope.cancel()
                throw cancelled
            } catch (error: Exception) {
                hostScope.cancel()
                throw error
            }
            if (!surfaces.bindController(controller)) {
                cleanupFailedCreation(controller, surfaces, hostScope, disposeSurfaces = false)
                error("Clean playback surface coordinator rejected its controller")
            }
            val hostingStarted = try {
                surfaces.startHosting()
            } catch (cancelled: CancellationException) {
                cleanupFailedCreation(controller, surfaces, hostScope)
                throw cancelled
            } catch (error: Exception) {
                cleanupFailedCreation(controller, surfaces, hostScope)
                throw error
            }
            if (!hostingStarted) {
                cleanupFailedCreation(controller, surfaces, hostScope)
                error("Clean playback surface coordinator could not start")
            }

            // A tile owns no system media session: the multiview coordinator owns the one session.
            val mediaSessionOwner = if (!com.nuvio.tv.playback.wiring.TileHostComposition.plan(tile).createsMediaSession) {
                null
            } else try {
                withContext(applicationDispatcher) {
                    mediaSessionFactory.create(
                        context = context.applicationContext,
                        applicationLooper = applicationLooper,
                        parentScope = hostScope,
                        controller = controller,
                        metadata = neutralMetadata,
                    )
                }
            } catch (cancelled: CancellationException) {
                cleanupFailedCreation(controller, surfaces, hostScope)
                throw cancelled
            } catch (_: Exception) {
                null
            }
            val authority = mediaSessionOwner
                ?.let { ReleaseAuthority.MediaSession(it) }
                ?: ReleaseAuthority.ControllerFallback(controller)
            // MediaCodec and mpv's mediacodec_embed ignore pixel aspect when drawing, so the
            // surface is shaped here from the engine's facts (4:3 was stretched to 16:9).
            // The surface lease captures at interruption boundaries. Periodic PixelCopy during
            // playback stalls Amlogic's video buffer queue and starves audio on the shared thread.
            hostScope.launch {
                controller.snapshot.collect { snapshot ->
                    surfaces.presentFreezeFrame(LiveFreezeFramePolicy.overlay(snapshot))
                }
            }
            val quality = PlaybackQualityAccumulator(now = clockMs, signals = signals, isTile = tile != null)
            hostScope.launch {
                controller.snapshot.collect { snapshot -> synchronized(quality) { quality.observe(snapshot) } }
            }
            hostScope.launch {
                controller.snapshot
                    .map { snapshot ->
                        val facts = snapshot.videoOutputFacts
                        facts.dimensions?.let { size ->
                            LiveVideoFitPolicy.displayAspect(size.width, size.height, facts.pixelWidthHeightRatio)
                        }
                    }
                    .distinctUntilChanged()
                    .collect { aspect -> surfaces.applyVideoAspect(aspect) }
            }
            return CleanLivePlaybackHost(
                hostJob = hostJob,
                controller = controller,
                surfaces = surfaces,
                releaseAuthority = authority,
                quality = quality,
                qualityReporter = qualityReporter,
                preferenceProfileId = preferenceProfileId,
                userRetry = userRetry,
                signals = signals,
                clockMs = clockMs,
                diagnosticContext = diagnosticContext,
                // A multiview tile is Media3-only: it cannot carry an audio delay, so it never asks for one.
                audioOffsets = audioOffsets.takeIf { tile == null },
            )
        }

        private suspend fun cleanupFailedCreation(
            controller: PlaybackSessionController,
            surfaces: CleanLiveSurfaceCoordinator,
            hostScope: CoroutineScope,
            disposeSurfaces: Boolean = true,
        ) = withContext(NonCancellable) {
            // Fail closed: never detach surfaces or cancel ownership before the barrier is proven.
            controller.release()
            if (disposeSurfaces) {
                check(surfaces.disposeAfterSessionRelease()) {
                    "Clean playback surfaces still have an attached lease after session release"
                }
            }
            hostScope.cancel()
        }
    }
}

/** UX345: how long the viewer's Retry waits for the provider side to drop its breaker. */
private const val USER_RETRY_PREPARE_MS = 2_000L
private const val AUDIO_OFFSET_LOOKUP_MS = 500L

/** Freeze-frame refresh while real video plays: a held frame is at most this old. */
