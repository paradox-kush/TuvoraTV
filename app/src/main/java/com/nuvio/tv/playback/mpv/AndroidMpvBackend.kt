package com.nuvio.tv.playback.mpv

import android.content.Context
import android.view.Surface
import com.nuvio.tv.playback.core.DecodeHealthPolicy
import com.nuvio.tv.playback.core.DecodeSignal
import com.nuvio.tv.playback.core.DecodeSignalCoalescer
import com.nuvio.tv.playback.core.FailureCode
import com.nuvio.tv.playback.core.FailureDomain
import com.nuvio.tv.playback.core.FailurePhase
import com.nuvio.tv.playback.core.HttpStatusFailures
import com.nuvio.tv.playback.core.PlaybackEndReason
import com.nuvio.tv.playback.core.PlaybackEngineState
import com.nuvio.tv.playback.core.PlaybackFailure
import com.nuvio.tv.playback.core.PlaybackResult
import com.nuvio.tv.playback.core.PlaybackTimelineFacts
import com.nuvio.tv.playback.core.PlaybackTrackCatalog
import com.nuvio.tv.playback.core.PlaybackTrackDescriptor
import com.nuvio.tv.playback.core.PlaybackTrackId
import com.nuvio.tv.playback.core.PlaybackTrackType
import com.nuvio.tv.playback.core.ExternalSubtitleId
import com.nuvio.tv.playback.core.ExternalSubtitleResolver
import com.nuvio.tv.playback.core.RestorableTrackSelection
import com.nuvio.tv.playback.core.Retryability
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

internal enum class MpvBackendLifecycle {
    CREATED, INITIALIZED, ATTACHED, LOADING, PLAYING, IDLE, RELEASING, DEAD,
}

/**
 * The native shutdown call a release is in. Telemetry carries only these names, so a stuck
 * shutdown shows which call hung without any message, host or URL.
 */
internal enum class MpvReleaseStep { STOP, VO_NULL, DETACH_SURFACE, REMOVE_OBSERVER, DESTROY, FORCE_TERMINATE, DONE }

internal enum class MpvEndReason { EOF, ERROR, STOP, QUIT, REDIRECT, UNKNOWN }

internal sealed interface MpvBackendEvent {
    data object BytesReceived : MpvBackendEvent
    data class TracksAvailable(
        val hasVideo: Boolean,
        val audioTrackCount: Int,
        val subtitleTrackCount: Int,
        val videoDimensions: com.nuvio.tv.playback.core.VideoDimensions? = null,
    ) : MpvBackendEvent
    data class TimelineUpdated(val facts: PlaybackTimelineFacts) : MpvBackendEvent
    data class TrackCatalogUpdated(val catalog: PlaybackTrackCatalog) : MpvBackendEvent
    data class PlaybackRateChanged(val rate: Float) : MpvBackendEvent
    data object FirstAudio : MpvBackendEvent
    data object FirstVideoFrame : MpvBackendEvent
    data object BufferingStarted : MpvBackendEvent
    data object BufferingEnded : MpvBackendEvent
    data class StateObserved(
        val state: PlaybackEngineState,
        val playWhenReady: Boolean,
        val isLoading: Boolean,
    ) : MpvBackendEvent
    data class VideoDecoderInitialized(val decoderName: String) : MpvBackendEvent
    data class VideoInputFormatChanged(val sampleMimeType: String?) : MpvBackendEvent
    data class VideoFrameRateChanged(val frameRate: Float) : MpvBackendEvent
    data class VideoSizeChanged(
        val width: Int,
        val height: Int,
        val pixelWidthHeightRatio: Float = 1f,
    ) : MpvBackendEvent
    /** A decode-health fact for the session's reporting; never drives recovery. */
    data class DecodeHealth(val signal: com.nuvio.tv.playback.core.DecodeSignal) : MpvBackendEvent
    data class Ended(val reason: PlaybackEndReason) : MpvBackendEvent
    data class Failed(val failure: PlaybackFailure) : MpvBackendEvent
}

internal data class MpvMetrics(
    val videoRendered: Long?,
    val videoSkipped: Long?,
    val videoDropped: Long?,
    /** Counts changes of the audio clock; any change (even a backward jump) is audio advancing. Null if unknown. */
    val audioProgress: Long? = null,
)

internal interface MpvBackend {
    val events: Flow<MpvBackendEvent>
    suspend fun attachSurface(lease: MpvSurfaceLease): PlaybackResult<Unit>
    suspend fun start(): PlaybackResult<Unit>
    suspend fun setPaused(paused: Boolean): PlaybackResult<Unit>
    suspend fun setVolume(volume: Float): PlaybackResult<Unit>
    suspend fun setAudioEnabled(enabled: Boolean): PlaybackResult<Unit> = setVolume(if (enabled) 1f else 0f)
    suspend fun seekTo(positionMs: Long): PlaybackResult<Unit> = unsupportedMpvControl()
    suspend fun setPlaybackRate(rate: Float): PlaybackResult<Unit> = unsupportedMpvControl()
    suspend fun setLiveCacheBudget(maxBytes: Long, maxBackBytes: Long, cacheSecs: Long): PlaybackResult<Unit> =
        unsupportedMpvControl()
    suspend fun selectAudioTrack(trackId: PlaybackTrackId): PlaybackResult<Unit> = unsupportedMpvControl()
    suspend fun selectSubtitleTrack(trackId: PlaybackTrackId): PlaybackResult<Unit> = unsupportedMpvControl()
    suspend fun setSubtitlesEnabled(enabled: Boolean): PlaybackResult<Unit> = unsupportedMpvControl()
    suspend fun attachExternalSubtitle(subtitleId: ExternalSubtitleId): PlaybackResult<Unit> =
        unsupportedMpvControl()
    suspend fun apply(plan: MpvAdapterPlan): PlaybackResult<Unit>
    suspend fun detachSurface(): PlaybackResult<Unit>
    suspend fun metrics(): PlaybackResult<MpvMetrics>
    suspend fun stopSource(): PlaybackResult<Unit>
    suspend fun release(): PlaybackResult<Unit>
    suspend fun hardAbort(): PlaybackResult<Unit>

    /** Enum name of the shutdown step in flight, for telemetry; lock-free, null when none. */
    fun releaseStepName(): String? = null
}

private fun unsupportedMpvControl(): PlaybackResult.Failure = PlaybackResult.Failure(
    PlaybackFailure(
        code = FailureCode.NO_ELIGIBLE_GRAPH,
        domain = FailureDomain.DEVICE_RESOURCE,
        phase = FailurePhase.PLAYBACK,
        retryability = Retryability.FATAL,
        deterministic = true,
    ),
)

internal fun interface MpvBackendFactory {
    suspend fun create(plan: MpvAdapterPlan): PlaybackResult<MpvBackend>
}

internal interface MpvNativeCore {
    fun create(context: Context)
    fun setOption(name: String, value: String): Boolean
    fun initialize()
    fun addObserver(observer: MpvNativeObserver)
    fun removeObserver(observer: MpvNativeObserver)
    fun observeLong(name: String)
    fun observeDouble(name: String)
    fun observeBoolean(name: String)
    fun observeString(name: String)
    fun observeNode(name: String)
    fun attachSurface(surface: Surface): Boolean
    fun detachSurfaceWithResult(): Boolean
    fun command(vararg values: String)
    fun setString(name: String, value: String)
    fun setBoolean(name: String, value: Boolean)
    fun long(name: String): Long?
    fun node(name: String): MPVNode
    fun destroyWithResult(): Boolean
    /** Independent final-termination entry used only after graceful teardown failed. */
    fun forceTerminateWithResult(): Boolean
}

internal interface MpvNativeObserver {
    fun property(name: String, value: Long) = Unit
    fun property(name: String, value: Double) = Unit
    fun property(name: String, value: Boolean) = Unit
    fun property(name: String, value: String) = Unit
    fun property(name: String, value: MPVNode) = Unit
    fun event(id: Int, data: MPVNode) = Unit
    fun logMessage(prefix: String, level: Int, text: String) = Unit
}

internal class AndroidMpvBackendFactory(
    context: Context,
    private val externalSubtitleResolver: ExternalSubtitleResolver = ExternalSubtitleResolver { null },
    private val dispatcher: CoroutineDispatcher? = null,
    private val coreFactory: () -> MpvNativeCore = { AndroidMpvNativeCore() },
    private val libmpvLoadable: () -> Boolean = { com.nuvio.tv.core.nativelib.LibmpvNativeProbe.loadable },
) : MpvBackendFactory {
    private val appContext = context.applicationContext

    override suspend fun create(plan: MpvAdapterPlan): PlaybackResult<MpvBackend> =
        // B287: libmpv that will not load is a hand-off to ExoPlayer, never an UnsatisfiedLinkError in mpv's constructor.
        if (!com.nuvio.tv.core.nativelib.LibmpvAvailabilityPolicy.usable(wanted = true, loadable = libmpvLoadable)) {
            PlaybackResult.Failure(
                PlaybackFailure(
                    code = FailureCode.NO_ELIGIBLE_GRAPH,
                    domain = FailureDomain.DEVICE_RESOURCE,
                    phase = FailurePhase.ENGINE_START,
                    retryability = Retryability.HANDOFF_ELIGIBLE,
                    deterministic = true,
                ),
            )
        } else {
            PlaybackResult.Success(
                AndroidMpvBackend(appContext, plan, dispatcher ?: Dispatchers.IO.limitedParallelism(1), coreFactory(), externalSubtitleResolver),
            )
        }
}

internal class AndroidMpvBackend(
    private val context: Context,
    private var plan: MpvAdapterPlan,
    private val dispatcher: CoroutineDispatcher,
    private val core: MpvNativeCore,
    private val externalSubtitleResolver: ExternalSubtitleResolver = ExternalSubtitleResolver { null },
) : MpvBackend, MpvNativeObserver {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Independent lane for forced termination; see [initiateForcedTermination]. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val terminationScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val _events = MutableSharedFlow<MpvBackendEvent>(extraBufferCapacity = 64)
    override val events: Flow<MpvBackendEvent> = _events.asSharedFlow()

    @Volatile internal var lifecycle: MpvBackendLifecycle = MpvBackendLifecycle.CREATED
        private set

    /** Set before each native shutdown call; null until a release starts. Read lock-free by telemetry. */
    @Volatile internal var releaseStep: MpvReleaseStep? = null
        private set

    override fun releaseStepName(): String? = releaseStep?.name
    private var lease: MpvSurfaceLease? = null
    private var lastStreamPosition = -1L
    private var firstVideoFrameSent = false
    private var voConfigured = false
    private var playbackRestarted = false
    private var firstAudioSent = false

    @Volatile private var audioProgress: Long? = null
    @Volatile private var lastAudioPts: Double? = null

    /** Set when the source is reset, until the next file starts: callbacks in between belong to the old file. */
    @Volatile private var awaitingNewFile = false
    @Volatile private var terminalEventsSuppressed = false
    // A repeating decoder warning must not flood the events flow (a full flow drops the first-frame event).
    private val audioLogCoalescer = DecodeSignalCoalescer()
    private val videoLogCoalescer = DecodeSignalCoalescer()
    private val avSyncCoalescer = DecodeSignalCoalescer()
    private var videoWidth = 0
    private var videoHeight = 0
    private var videoPixelAspect = 1f
    private var lastVideoFrameRate: Float? = null
    private var paused = plan.startPaused
    private var positionMs = plan.startPositionMs
    private var durationMs: Long? = null
    private var bufferedDurationMs = 0L
    private var seekable = false
    private var cacheRanges: List<MpvCacheRange> = emptyList()

    /** Open coalescing window for steady timeline ticks; see [timelineTicked]. Native lane only. */
    private var timelineWindow: Job? = null
    private var timelineDirty = false
    private var trackRevision = 0L
    private var trackReferences: Map<PlaybackTrackId, MpvTrackReference> = emptyMap()
    private var restorationApplied = false
    private var releaseTask: kotlinx.coroutines.Deferred<PlaybackResult<Unit>>? = null
    private var forceTerminationTask: kotlinx.coroutines.Deferred<PlaybackResult<Unit>>? = null
    private var stopAcknowledgement: CompletableDeferred<Boolean>? = null
    private var manualSubtitleSelection = false
    private var appliedSubtitlesEnabled = plan.preInitOptions["sid"] != "no"

    @Volatile private var nativeLaneFailed = false

    /** What FFmpeg logged during the current load (B189); written on mpv's event thread. */
    @Volatile private var loadEvidence = MpvLoadEvidence.NONE

    /** B299: refusals of this load's single-use link so far, and whether the dead-link failure was already sent. Event thread only. */
    private var refusedRequests = 0
    @Volatile private var deadLinkReported = false

    /**
     * B299: FFmpeg's HLS demuxer keeps requesting a dead token's playlist and segments (52-156 requests on
     * real boxes). A single-use link that the provider refuses [SingleUseDeadLinkPolicy.MAX_REFUSED_REQUESTS]
     * times is dead: report the load's failure now (classified like its end-file would be) so the session
     * releases the graph and mints a fresh link, instead of waiting for mpv to give up. Reads a log line
     * only; no mpv call is made from mpv's event thread.
     */
    private fun observeSingleUseRefusal(prefix: String, level: Int, text: String) {
        if (!plan.singleUseLink || deadLinkReported || terminalEventsSuppressed) return
        val status = MpvFailureCause.httpStatusOf(prefix, level, text) ?: return
        val decision = SingleUseDeadLinkPolicy.onHttpStatus(refusedRequests, status)
        refusedRequests = decision.refusedRequests
        if (!decision.linkDead) return
        deadLinkReported = true
        _events.tryEmit(MpvBackendEvent.Failed(normalizeMpvError("loading failed", loadEvidence)))
    }

    private suspend fun <T> onNativeLane(phase: FailurePhase, action: suspend () -> PlaybackResult<T>): PlaybackResult<T> {
        fun failure() = PlaybackResult.Failure(PlaybackFailure(
            code = FailureCode.NO_PROGRESS, domain = FailureDomain.DEVICE_RESOURCE,
            phase = phase, retryability = Retryability.HANDOFF_ELIGIBLE,
        ))
        if (nativeLaneFailed) return failure()
        val task = scope.async { if (nativeLaneFailed) failure() else action() }
        return withTimeoutOrNull(NATIVE_CALL_ABANDON_TIMEOUT_MS) { task.await() } ?: run {
            nativeLaneFailed = true
            terminalEventsSuppressed = true
            // Cancels queued work. A JNI call already running is contained until hardAbort proves death.
            task.cancel()
            failure()
        }
    }

    override suspend fun attachSurface(lease: MpvSurfaceLease): PlaybackResult<Unit> =
        onNativeLane(FailurePhase.SURFACE_ATTACHMENT) {
            if (this@AndroidMpvBackend.lease != null) {
                return@onNativeLane stateFailure(FailurePhase.SURFACE_ATTACHMENT)
            }
            try {
                if (lifecycle == MpvBackendLifecycle.CREATED) {
                    core.create(context)
                    core.addObserver(this@AndroidMpvBackend)
                    if (plan.url.startsWith("https://", ignoreCase = true)) {
                        if (!core.setOption("tls-ca-file", ensureTlsCaFile().absolutePath)) {
                            throw IllegalStateException("Rejected mpv TLS trust option")
                        }
                    }
                    plan.preInitOptions.forEach { (name, value) ->
                        if (!core.setOption(name, value)) throw IllegalStateException("Rejected mpv option: $name")
                    }
                    // T6: without a font libass draws no subtitle at all (see MpvSubtitleFonts).
                    // Best effort: a missing font never fails playback.
                    ensureSubtitleFontsDir()?.let { dir ->
                        MpvSubtitleFonts.options(dir.absolutePath).forEach { (name, value) -> core.setOption(name, value) }
                    }
                    core.initialize()
                    // Legacy-proven re-assert (NuvioMpvSurfaceView:135): wrapper/init layers have
                    // historically overwritten idle post-init; idle is runtime-settable and a
                    // non-idle=yes core self-terminates after `stop`. Assert it after init so the
                    // reuse lane can never inherit a dying core.
                    runCatching { core.setString("idle", "yes") }
                    observeFacts()
                    lifecycle = MpvBackendLifecycle.INITIALIZED
                } else if (lifecycle !in activeStates) {
                    return@onNativeLane stateFailure(FailurePhase.SURFACE_ATTACHMENT)
                }
                if (!core.attachSurface(lease.surface)) throw IllegalStateException("mpv surface rejected")
                lease.markAttached()
                this@AndroidMpvBackend.lease = lease
                if (lifecycle == MpvBackendLifecycle.INITIALIZED) lifecycle = MpvBackendLifecycle.ATTACHED
                PlaybackResult.Success(Unit)
            } catch (_: Throwable) {
                stateFailure(FailurePhase.SURFACE_ATTACHMENT)
            }
        }

    override suspend fun start(): PlaybackResult<Unit> = onNativeLane(FailurePhase.ENGINE_START) {
        if (lifecycle != MpvBackendLifecycle.ATTACHED) return@onNativeLane stateFailure(FailurePhase.ENGINE_START)
        try {
            applyRuntime(plan)
            core.setBoolean("pause", plan.startPaused)
            core.setString("speed", plan.playbackRate.toString())
            paused = plan.startPaused
            lifecycle = MpvBackendLifecycle.LOADING
            val fileOptions = plan.fileOptions +
                listOfNotNull("start=${plan.startPositionMs / 1_000.0}".takeIf { plan.startPositionMs > 0 })
            if (fileOptions.isNotEmpty()) {
                core.command("loadfile", plan.url, "replace", fileOptions.joinToString(","))
            } else {
                core.command("loadfile", plan.url, "replace")
            }
            _events.tryEmit(MpvBackendEvent.PlaybackRateChanged(plan.playbackRate))
            PlaybackResult.Success(Unit)
        } catch (_: Throwable) {
            stateFailure(FailurePhase.ENGINE_START)
        }
    }

    override suspend fun setPaused(paused: Boolean): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        if (lifecycle !in activeStates) return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        try {
            core.setBoolean("pause", paused)
            this@AndroidMpvBackend.paused = paused
            PlaybackResult.Success(Unit)
        } catch (_: Throwable) {
            stateFailure(FailurePhase.PLAYBACK)
        }
    }

    override suspend fun seekTo(positionMs: Long): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        if (lifecycle !in activeStates || positionMs < 0) return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        runCatching {
            core.command("seek", (positionMs / 1_000.0).toString(), "absolute+exact")
            this@AndroidMpvBackend.positionMs = positionMs
            emitTimelineFacts()
        }.fold(
            onSuccess = { PlaybackResult.Success(Unit) },
            onFailure = { stateFailure(FailurePhase.PLAYBACK) },
        )
    }

    // Live pause / rewind (mpv v0.41 demux.c thread_work -> update_opts: a runtime change of these options
    // applies to the CURRENT file and prunes the cache if it shrank). Written on the native lane, never Main.
    override suspend fun setLiveCacheBudget(
        maxBytes: Long,
        maxBackBytes: Long,
        cacheSecs: Long,
    ): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        if (lifecycle !in activeStates) return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        runCatching {
            core.setString("demuxer-max-bytes", maxBytes.toString())
            core.setString("demuxer-max-back-bytes", maxBackBytes.toString())
            // 0 = back to the plan's own read-ahead (the live plan after a pause).
            val secs = if (cacheSecs > 0) cacheSecs.toString()
            else plan.preInitOptions["cache-secs"] ?: plan.preInitOptions["demuxer-readahead-secs"]
            secs?.let { core.setString("cache-secs", it) }
        }.fold(
            onSuccess = { PlaybackResult.Success(Unit) },
            onFailure = { stateFailure(FailurePhase.PLAYBACK) },
        )
    }

    /** aid=no drops the audio track (no audio decoding); aid=auto restores the default selection. */
    override suspend fun setAudioEnabled(enabled: Boolean): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        runCatching { core.setString("aid", if (enabled) "auto" else "no") }.fold(
            onSuccess = { PlaybackResult.Success(Unit) },
            onFailure = { stateFailure(FailurePhase.PLAYBACK) },
        )
    }

    override suspend fun setPlaybackRate(rate: Float): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        if (lifecycle !in activeStates || !rate.isFinite() || rate !in 0.25f..4f) {
            return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        }
        runCatching {
            core.setString("speed", rate.toString())
            _events.tryEmit(MpvBackendEvent.PlaybackRateChanged(rate))
        }.fold(
            onSuccess = { PlaybackResult.Success(Unit) },
            onFailure = { stateFailure(FailurePhase.PLAYBACK) },
        )
    }

    override suspend fun selectAudioTrack(trackId: PlaybackTrackId): PlaybackResult<Unit> =
        selectTrack(trackId, PlaybackTrackType.AUDIO, "aid")

    override suspend fun selectSubtitleTrack(trackId: PlaybackTrackId): PlaybackResult<Unit> =
        selectTrack(trackId, PlaybackTrackType.SUBTITLE, "sid")

    private suspend fun selectTrack(
        trackId: PlaybackTrackId,
        type: PlaybackTrackType,
        property: String,
    ): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        val reference = trackReferences[trackId]
            ?.takeIf { it.type == type }
            ?: return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        runCatching { core.setString(property, reference.nativeId) }.fold(
            onSuccess = {
                if (type == PlaybackTrackType.SUBTITLE) manualSubtitleSelection = true
                PlaybackResult.Success(Unit)
            },
            onFailure = { stateFailure(FailurePhase.PLAYBACK) },
        )
    }

    override suspend fun setSubtitlesEnabled(enabled: Boolean): PlaybackResult<Unit> =
        onNativeLane(FailurePhase.PLAYBACK) {
            runCatching { core.setString("sid", if (enabled) "auto" else "no") }.fold(
                onSuccess = {
                    manualSubtitleSelection = true
                    appliedSubtitlesEnabled = enabled
                    PlaybackResult.Success(Unit)
                },
                onFailure = { stateFailure(FailurePhase.PLAYBACK) },
            )
        }

    override suspend fun setVolume(volume: Float): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        runCatching { core.setString("volume", (volume.coerceIn(0f, 1f) * 100f).toString()) }.fold(
            onSuccess = { PlaybackResult.Success(Unit) },
            onFailure = { stateFailure(FailurePhase.PLAYBACK) },
        )
    }

    override suspend fun attachExternalSubtitle(
        subtitleId: ExternalSubtitleId,
    ): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        if (lifecycle !in activeStates) return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        val registration = externalSubtitleResolver.resolve(subtitleId)
            ?: return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        runCatching {
            val command = mutableListOf("sub-add", registration.uri, "select")
            registration.label?.let(command::add)
            if (registration.label != null) registration.language?.let(command::add)
            // B200: http-header-fields is ONE global mpv option sent on every HTTP request; clear the
            // stream's Cookie/Authorization/tokens for this synchronous sub-add so the add-on subtitle
            // host never sees them, then restore (reconnects and seeks still need them).
            val streamHeaders = plan.preInitOptions[HTTP_HEADER_FIELDS_OPTION].orEmpty()
            core.setString(HTTP_HEADER_FIELDS_OPTION, "")
            try {
                core.command(*command.toTypedArray())
            } finally {
                core.setString(HTTP_HEADER_FIELDS_OPTION, streamHeaders)
            }
            manualSubtitleSelection = true
        }.fold(
            onSuccess = { PlaybackResult.Success(Unit) },
            onFailure = { stateFailure(FailurePhase.PLAYBACK) },
        )
    }

    override suspend fun apply(plan: MpvAdapterPlan): PlaybackResult<Unit> = onNativeLane(FailurePhase.PLAYBACK) {
        if (lifecycle !in activeStates) return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        try {
            this@AndroidMpvBackend.plan = plan
            applyRuntime(plan)
            PlaybackResult.Success(Unit)
        } catch (_: Throwable) {
            stateFailure(FailurePhase.PLAYBACK)
        }
    }

    // Non-child + bounded for the same reason as stopSource: native detach must be abandonable.
    override suspend fun detachSurface(): PlaybackResult<Unit> {
        val task = scope.async {
            detachSurfaceOnLane()
        }
        return withTimeoutOrNull(NATIVE_CALL_ABANDON_TIMEOUT_MS) { task.await() }
            ?: releaseFailure(FailureCode.SURFACE_LOST)
    }

    private fun detachSurfaceOnLane(): PlaybackResult<Unit> {
        if (lifecycle == MpvBackendLifecycle.DEAD) return PlaybackResult.Success(Unit)
        val currentLease = lease ?: return PlaybackResult.Success(Unit)
        // Stop the VO before the surface leaves (upstream order; see initiateRelease).
        runCatching { core.setString("vo", "null") }
        if (!core.detachSurfaceWithResult()) return releaseFailure(FailureCode.SURFACE_LOST)
        currentLease.confirmDetached()
        lease = null
        return PlaybackResult.Success(Unit)
    }

    override suspend fun metrics(): PlaybackResult<MpvMetrics> = onNativeLane(FailurePhase.PLAYBACK) {
        if (lifecycle !in activeStates) return@onNativeLane stateFailure(FailurePhase.PLAYBACK)
        PlaybackResult.Success(
            MpvMetrics(
                // No presented-frame counter on the stock lib: null makes the frame-stall freeze verdict abstain
                // (LiveFreezePolicy / PlaybackPolicy return no verdict) instead of guessing.
                videoRendered = null,
                videoSkipped = core.long("decoder-frame-drop-count"),
                videoDropped = core.long("frame-drop-count"),
                audioProgress = audioProgress,
            ),
        )
    }

    // NOT withContext: mpv_command is a synchronous native call that blocks until the core's
    // playloop services it (libmpv contract). A wedged playloop (device-observed: emulator
    // ANGLE/goldfish, thread dump anchored at MPV.command) blocks that thread forever, and a
    // structured withContext child can never be abandoned by a caller timeout — the session's
    // withTimeoutOrNull would wait on it indefinitely, hanging the release barrier. The body
    // therefore runs as a NON-CHILD task on the backend scope, and the caller-facing await is
    // bounded here: on expiry the task (and, on a true wedge, its lane thread) is abandoned and
    // the caller gets a typed failure so the barrier can escalate to hard abort.
    override suspend fun stopSource(): PlaybackResult<Unit> {
        val task = scope.async {
            if (lifecycle == MpvBackendLifecycle.DEAD) return@async PlaybackResult.Success(Unit)
            if (lifecycle == MpvBackendLifecycle.ATTACHED || lifecycle == MpvBackendLifecycle.IDLE) {
                return@async PlaybackResult.Success(Unit)
            }
            if (lifecycle !in activeStates) return@async stateFailure(FailurePhase.RELEASE)
            val acknowledgement = CompletableDeferred<Boolean>()
            stopAcknowledgement = acknowledgement
            runCatching { core.command("stop") }
                .getOrElse {
                    stopAcknowledgement = null
                    return@async releaseFailure(FailureCode.RESOURCE_RELEASE_FAILED)
                }
            val stopped = withTimeoutOrNull(SOURCE_STOP_TIMEOUT_MS) { acknowledgement.await() } == true
            if (stopAcknowledgement === acknowledgement) stopAcknowledgement = null
            if (!stopped) return@async releaseFailure(FailureCode.RESOURCE_RELEASE_FAILED)
            resetSourceFacts()
            lifecycle = MpvBackendLifecycle.ATTACHED
            PlaybackResult.Success(Unit)
        }
        return withTimeoutOrNull(NATIVE_CALL_ABANDON_TIMEOUT_MS) { task.await() }
            ?: releaseFailure(FailureCode.RESOURCE_RELEASE_FAILED)
    }

    override suspend fun release(): PlaybackResult<Unit> = initiateRelease().await()

    override suspend fun hardAbort(): PlaybackResult<Unit> {
        val graceful = releaseTask
        if (graceful == null) return initiateForcedTermination().await()
        // A wedged native teardown never completes the graceful task. Hard abort must not wait
        // on it indefinitely — after a bounded grace it escalates to forced termination, which
        // runs on an independent lane precisely so a stuck serialized call cannot starve it.
        val gracefulResult = kotlinx.coroutines.withTimeoutOrNull(GRACEFUL_RESULT_WAIT_MS) {
            graceful.await()
        }
        if (gracefulResult is PlaybackResult.Success) return PlaybackResult.Success(Unit)
        return initiateForcedTermination().await()
    }

    @Synchronized private fun initiateRelease(): kotlinx.coroutines.Deferred<PlaybackResult<Unit>> {
        releaseTask?.let { return it }
        terminalEventsSuppressed = true
        com.nuvio.tv.core.diagnostics.NativePlayerBlackBox.clearFacts()
        return scope.async {
            lifecycle = MpvBackendLifecycle.RELEASING
            releaseStep = MpvReleaseStep.STOP
            runCatching { core.command("stop") }
            // Upstream teardown order (mpv-android BaseMPVView): stop the video output BEFORE
            // detaching the surface. Detaching while the VO still owns the surface is the
            // documented native deadlock race; `vo=null` deinitializes the VO first.
            releaseStep = MpvReleaseStep.VO_NULL
            runCatching { core.setString("vo", "null") }
            releaseStep = MpvReleaseStep.DETACH_SURFACE
            runCatching {
                if (lease != null && core.detachSurfaceWithResult()) lease?.confirmDetached()
            }
            releaseStep = MpvReleaseStep.REMOVE_OBSERVER
            runCatching { core.removeObserver(this@AndroidMpvBackend) }
            releaseStep = MpvReleaseStep.DESTROY
            val destroyed = runCatching { core.destroyWithResult() }.getOrDefault(false)
            if (!destroyed) return@async releaseFailure(FailureCode.RESOURCE_RELEASE_FAILED)
            lease?.confirmCoreDestroyed()
            lifecycle = MpvBackendLifecycle.DEAD
            releaseStep = MpvReleaseStep.DONE
            PlaybackResult.Success(Unit)
        }.also { releaseTask = it }
    }

    @Synchronized private fun initiateForcedTermination(): kotlinx.coroutines.Deferred<PlaybackResult<Unit>> {
        forceTerminationTask?.let { return it }
        terminalEventsSuppressed = true
        // Deliberately NOT the serialized backend dispatcher: a native call wedged on that lane
        // (device-observed: emulator ANGLE/goldfish teardown blocking inside `stop`) would queue
        // forced termination behind itself forever. Since sync 16 the stock lib has no
        // concurrent-safe terminate entry (the fork's is gone), so forceTerminateWithResult goes
        // through MpvNativeCloseGate (B269): it destroys only once no call is inside the core, and
        // reports failure (leaking the wedged core) rather than freeing mutexes under a live call. The wedged thread itself stays leaked until process death — bounded,
        // fail-closed session release is the containment, not thread recovery.
        return terminationScope.async {
            lifecycle = MpvBackendLifecycle.RELEASING
            // Deliberately overwrites the graceful step: if forced termination also hangs, the
            // last step in flight is FORCE_TERMINATE; the graceful one was reported by the first
            // failure record.
            releaseStep = MpvReleaseStep.FORCE_TERMINATE
            val terminated = runCatching { core.forceTerminateWithResult() }.getOrDefault(false)
            if (!terminated) return@async releaseFailure(FailureCode.RESOURCE_RELEASE_FAILED)
            lease?.confirmCoreDestroyed()
            lifecycle = MpvBackendLifecycle.DEAD
            releaseStep = MpvReleaseStep.DONE
            PlaybackResult.Success(Unit)
        }.also { forceTerminationTask = it }
    }

    override fun property(name: String, value: Long) {
        if (name == "video-params/h" && value > 0) {
            val bucket = com.nuvio.tv.core.diagnostics.NativePlayerFacts.heightBucketOf(value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            com.nuvio.tv.core.diagnostics.NativePlayerBlackBox.updateFacts { it.copy(heightBucket = bucket) }
        }
        scope.launch {
            if (lifecycle == MpvBackendLifecycle.DEAD || lifecycle == MpvBackendLifecycle.RELEASING) return@launch
            when (name) {
                "stream-pos" -> if (value > 0 && value > lastStreamPosition) {
                    if (lastStreamPosition < 0 || value - lastStreamPosition >= BYTE_PROGRESS_STEP) {
                        _events.tryEmit(MpvBackendEvent.BytesReceived)
                        lastStreamPosition = value
                    }
                }
                "video-params/w" -> {
                    videoWidth = value.toInt()
                    emitVideoSizeIfKnown()
                }
                "video-params/h" -> {
                    videoHeight = value.toInt()
                    emitVideoSizeIfKnown()
                }
                "audio-params/samplerate" -> if (value > 0) {
                    _events.tryEmit(MpvBackendEvent.DecodeHealth(DecodeSignal.FormatFacts(audioSampleRate = value.toInt())))
                }
                "audio-params/channel-count" -> if (value > 0) {
                    _events.tryEmit(MpvBackendEvent.DecodeHealth(DecodeSignal.FormatFacts(audioChannels = value.toInt())))
                }
            }
        }
    }

    override fun property(name: String, value: Boolean) {
        scope.launch {
            if (terminalEventsSuppressed) return@launch
            if (name == VIDEO_OUTPUT_CONFIGURED) {
                voConfigured = value
                maybeEmitFirstVideoFrame()
            }
            if (name == "paused-for-cache") {
                _events.tryEmit(if (value) MpvBackendEvent.BufferingStarted else MpvBackendEvent.BufferingEnded)
            }
            if (name == "seekable") {
                seekable = value
                emitTimelineFacts()
            }
        }
    }

    override fun property(name: String, value: Double) {
        if (name == "avsync") {
            // Fires at video-frame rate: a threshold test and a coalescer, no coroutine launch.
            if (!awaitingNewFile && !terminalEventsSuppressed && value.isFinite() &&
                kotlin.math.abs(value) > DecodeHealthPolicy.AV_OFFSET_FAULT_S &&
                avSyncCoalescer.offer(android.os.SystemClock.elapsedRealtime()) != null
            ) {
                _events.tryEmit(MpvBackendEvent.DecodeHealth(DecodeSignal.AvSyncOffset(value)))
            }
            return
        }
        val staleAudio = name == "audio-pts" && awaitingNewFile
        if (name == "audio-pts" && value.isFinite() && !staleAudio && lastAudioPts != value) {
            lastAudioPts = value
            audioProgress = (audioProgress ?: 0L) + 1L
        }
        scope.launch {
            if (terminalEventsSuppressed) return@launch
            if (name == "audio-pts" && value.isFinite() && !staleAudio && !firstAudioSent) {
                firstAudioSent = true
                _events.tryEmit(MpvBackendEvent.FirstAudio)
            }
            when (name) {
                "time-pos" -> {
                    positionMs = (value * 1_000).toLong().coerceAtLeast(0)
                    timelineTicked()
                }
                "duration" -> {
                    durationMs = (value * 1_000).toLong().takeIf { it >= 0 }
                    timelineTicked()
                }
                "demuxer-cache-duration" -> {
                    bufferedDurationMs = (value * 1_000).toLong().coerceAtLeast(0)
                    timelineTicked()
                }
                "video-params/par" -> if (value.isFinite() && value > 0.0) {
                    videoPixelAspect = value.toFloat()
                    emitVideoSizeIfKnown()
                }
                "speed" -> if (value.isFinite() && value.toFloat() in 0.25f..4f) {
                    _events.tryEmit(MpvBackendEvent.PlaybackRateChanged(value.toFloat()))
                }
            }
        }
    }

    override fun property(name: String, value: String) {
        when (name) {
            "video-codec" -> if (value.isNotBlank()) {
                val codec = com.nuvio.tv.core.diagnostics.NativePlayerFacts.videoCodecOf(value)
                com.nuvio.tv.core.diagnostics.NativePlayerBlackBox.updateFacts { it.copy(videoCodec = codec) }
            }
            "hwdec-current" -> if (value.isNotBlank()) {
                val hwdec = com.nuvio.tv.core.diagnostics.NativePlayerFacts.hwdecOf(value)
                com.nuvio.tv.core.diagnostics.NativePlayerBlackBox.updateFacts { it.copy(hwdec = hwdec) }
            }
        }
        scope.launch {
            if (terminalEventsSuppressed) return@launch
            if (name == "hwdec-current" && value.isNotBlank()) {
                _events.tryEmit(MpvBackendEvent.VideoDecoderInitialized(value))
            }
            if (name == "audio-codec-name" && value.isNotBlank()) {
                _events.tryEmit(MpvBackendEvent.DecodeHealth(DecodeSignal.FormatFacts(audioCodec = value)))
            }
            if (name == "video-params/gamma") {
                MpvDecodeHealth.hdr(value)?.let {
                    _events.tryEmit(MpvBackendEvent.DecodeHealth(DecodeSignal.FormatFacts(hdr = it)))
                }
            }
            if (name == "video-codec" && value.isNotBlank()) {
                _events.tryEmit(MpvBackendEvent.VideoInputFormatChanged(value.toVideoMimeType()))
            }
        }
    }

    override fun property(name: String, value: MPVNode) {
        if (name == "demuxer-cache-state") {
            // Shadow state for the live window: read off mpv's own event thread, published with the timeline.
            val ranges = parseMpvSeekableRanges(value)
            scope.launch {
                if (terminalEventsSuppressed) return@launch
                cacheRanges = ranges
                timelineTicked()
            }
            return
        }
        if (name != "track-list") return
        scope.launch {
            if (terminalEventsSuppressed) return@launch
            emitTrackFacts(parseMpvTracks(value))
        }
    }

    override fun logMessage(prefix: String, level: Int, text: String) {
        // TUVORA-ANDROID-TV-R: synchronous on mpv's event thread, so a line logged just before a native abort is on disk.
        com.nuvio.tv.core.diagnostics.NativePlayerBlackBox.record(prefix, level, text)
        loadEvidence = MpvFailureCause.observe(loadEvidence, prefix, level, text)
        observeSingleUseRefusal(prefix, level, text)
        // Decode health: only the module and level are read; the text is never kept.
        if (terminalEventsSuppressed || !MpvDecodeHealth.isDecodeModule(prefix)) return
        if (MpvDecodeHealth.logSignal(prefix, level, 1) == null) return
        val coalescer = if (prefix == "vd") videoLogCoalescer else audioLogCoalescer
        val count = coalescer.offer(android.os.SystemClock.elapsedRealtime()) ?: return
        MpvDecodeHealth.logSignal(prefix, level, count)?.let { _events.tryEmit(MpvBackendEvent.DecodeHealth(it)) }
    }


    override fun event(id: Int, data: MPVNode) {
        // Synchronous, on mpv's event thread: lines of the new load may arrive before the
        // launched handler runs, and a previous load's cause must never classify this one.
        if (id == MPV_EVENT_START_FILE) {
            loadEvidence = MpvLoadEvidence.NONE
            refusedRequests = 0
            deadLinkReported = false
            awaitingNewFile = false
            noteNativePlayerFacts()
        }
        val evidence = if (id == MPV_EVENT_END_FILE) loadEvidence else MpvLoadEvidence.NONE
        scope.launch {
            if (terminalEventsSuppressed) return@launch
            when (id) {
                MPV_EVENT_START_FILE -> {
                    lifecycle = MpvBackendLifecycle.LOADING
                    _events.tryEmit(MpvBackendEvent.StateObserved(PlaybackEngineState.BUFFERING, !paused, true))
                }
                MPV_EVENT_FILE_LOADED -> {
                    val tracks = runCatching { parseMpvTracks(core.node("track-list")) }.getOrNull()
                    if (tracks != null) {
                        // Availability keeps the existing file-loaded fallback. Stable frame-rate
                        // evidence is emitted only by the already-observed track-list callback.
                        emitTrackFacts(tracks, includeFrameRate = false)
                    }
                    lifecycle = MpvBackendLifecycle.PLAYING
                    _events.tryEmit(MpvBackendEvent.StateObserved(PlaybackEngineState.READY, !paused, false))
                }
                MPV_EVENT_PLAYBACK_RESTART_ID -> {
                    playbackRestarted = true
                    maybeEmitFirstVideoFrame()
                }
                MPV_EVENT_END_FILE -> handleEndFile(parseEndFile(data), evidence)
                MPV_EVENT_SHUTDOWN -> _events.tryEmit(MpvBackendEvent.Ended(PlaybackEndReason.SHUTDOWN))
            }
        }
    }

    /**
     * GAP (sync 16): the stock mpv-android-lib 0.2.1 core has no presented-frame counter, so "a frame is on screen" is
     * inferred from two stock facts that must BOTH hold: the video output is configured (`vo-configured`) and mpv
     * reported PLAYBACK_RESTART (first video frame ready after a load). Neither proves a pixel was presented; a stuck
     * black screen after both is only caught by the freeze/startup watchdogs, not by a frame counter.
     */
    private fun maybeEmitFirstVideoFrame() {
        if (firstVideoFrameSent || !voConfigured || !playbackRestarted) return
        if (lifecycle == MpvBackendLifecycle.DEAD || lifecycle == MpvBackendLifecycle.RELEASING) return
        firstVideoFrameSent = true
        lifecycle = MpvBackendLifecycle.PLAYING
        android.util.Log.i("MpvBackend", "first-video-frame inferred from vo-configured + playback-restart (no presented-frame counter on stock libmpv)")
        _events.tryEmit(MpvBackendEvent.FirstVideoFrame)
    }

    private fun handleEndFile(end: ParsedMpvEndFile, evidence: MpvLoadEvidence) {
        lifecycle = MpvBackendLifecycle.IDLE
        if (end.reason == MpvEndReason.STOP) stopAcknowledgement?.complete(true)
        when (end.reason) {
            MpvEndReason.EOF -> _events.tryEmit(MpvBackendEvent.Ended(PlaybackEndReason.EOF))
            // B299: the dead-link failure was already reported; a second one would double-count the incident.
            MpvEndReason.ERROR -> if (!deadLinkReported) {
                _events.tryEmit(MpvBackendEvent.Failed(normalizeMpvError(end.fileError, evidence)))
            }
            MpvEndReason.STOP -> _events.tryEmit(MpvBackendEvent.Ended(PlaybackEndReason.STOPPED))
            MpvEndReason.QUIT -> _events.tryEmit(MpvBackendEvent.Ended(PlaybackEndReason.SHUTDOWN))
            MpvEndReason.REDIRECT -> Unit // Internal redirect transition, not a terminal playback fact.
            MpvEndReason.UNKNOWN -> _events.tryEmit(MpvBackendEvent.Failed(normalizeMpvError(null, evidence)))
        }
    }

    /**
     * TUVORA-ANDROID-TV-R: the `native_player` crash context for the file mpv is starting — closed codes from the
     * plan; codec, height and the decoder in use follow from their observed properties. The source type is the
     * screen's (kept).
     */
    private fun noteNativePlayerFacts() {
        val current = plan
        com.nuvio.tv.core.diagnostics.NativePlayerBlackBox.updateFacts { previous ->
            com.nuvio.tv.core.diagnostics.NativePlayerFacts(
                surface = com.nuvio.tv.core.diagnostics.NativePlayerFacts.surfaceOf(current.diagnosticLive),
                hwdec = com.nuvio.tv.core.diagnostics.NativePlayerFacts.hwdecOf(current.preInitOptions["hwdec"]),
                container = com.nuvio.tv.core.diagnostics.NativePlayerFacts.containerOf(current.diagnosticContainer),
                sourceType = previous.sourceType,
            )
        }
    }

    private fun resetSourceFacts() {
        lastStreamPosition = -1L
        firstVideoFrameSent = false
        // voConfigured is observed state, not per-file: a reused VO stays configured across loads and mpv does
        // not notify again, so resetting it would make every later channel wait forever.
        playbackRestarted = false
        firstAudioSent = false
        audioProgress = null
        lastAudioPts = null
        awaitingNewFile = true
        videoWidth = 0
        videoHeight = 0
        videoPixelAspect = 1f
        lastVideoFrameRate = null
        timelineWindow?.cancel()
        timelineWindow = null
        timelineDirty = false
        positionMs = 0
        durationMs = null
        bufferedDurationMs = 0
        seekable = false
        trackReferences = emptyMap()
        trackRevision = 0
        restorationApplied = false
        manualSubtitleSelection = false
        appliedSubtitlesEnabled = plan.preInitOptions["sid"] != "no"
    }

    private fun observeFacts() {
        core.observeLong("stream-pos")
        core.observeBoolean(VIDEO_OUTPUT_CONFIGURED)
        core.observeLong("decoder-frame-drop-count")
        core.observeLong("frame-drop-count")
        core.observeLong("video-params/w")
        core.observeLong("video-params/h")
        // Pixel aspect (SAR) as mpv resolved it from container/codec; mediacodec_embed and
        // MediaCodec ignore it when drawing, so the host shapes the surface from this.
        core.observeDouble("video-params/par")
        core.observeDouble("audio-pts")
        core.observeDouble("time-pos")
        core.observeDouble("duration")
        core.observeDouble("demuxer-cache-duration")
        core.observeDouble("speed")
        core.observeBoolean("paused-for-cache")
        core.observeBoolean("seekable")
        core.observeString("hwdec-current")
        core.observeString("video-codec")
        // Decode health: format facts and the A/V difference, as observed properties only (never a read).
        core.observeDouble("avsync")
        core.observeString("audio-codec-name")
        core.observeLong("audio-params/samplerate")
        core.observeLong("audio-params/channel-count")
        core.observeString("video-params/gamma")
        core.observeNode("track-list")
        core.observeNode("demuxer-cache-state")
    }

    private fun emitVideoSizeIfKnown() {
        if (videoWidth > 0 && videoHeight > 0) {
            _events.tryEmit(MpvBackendEvent.VideoSizeChanged(videoWidth, videoHeight, videoPixelAspect))
        }
    }

    private fun emitTrackFacts(
        tracks: ParsedMpvTracks,
        includeFrameRate: Boolean = true,
    ) {
        _events.tryEmit(
            MpvBackendEvent.TracksAvailable(tracks.hasVideo, tracks.audio, tracks.subtitles, tracks.videoDimensions),
        )
        trackReferences = tracks.references.associateBy { it.id }
        trackRevision = if (trackRevision == Long.MAX_VALUE) Long.MAX_VALUE else trackRevision + 1
        _events.tryEmit(
            MpvBackendEvent.TrackCatalogUpdated(
                PlaybackTrackCatalog(
                    revision = trackRevision,
                    audio = tracks.audioTracks,
                    subtitles = tracks.subtitleTracks,
                    selectedAudioTrackId = tracks.selectedAudioTrackId,
                    selectedSubtitleTrackId = tracks.selectedSubtitleTrackId,
                    subtitlesEnabled = tracks.selectedSubtitleTrackId != null,
                ),
            ),
        )
        restoreTrackSelectionIfReady()
        if (!includeFrameRate) return
        tracks.selectedVideoFrameRate
            ?.takeIf { it != lastVideoFrameRate }
            ?.let { frameRate ->
                lastVideoFrameRate = frameRate
                _events.tryEmit(MpvBackendEvent.VideoFrameRateChanged(frameRate))
            }
    }

    /**
     * Steady timeline movement: mpv reports `time-pos` on every video frame and moves the cache
     * window and (on live) the duration with it. Published per frame, that stream kept the main
     * thread ~46% busy on a 2 GB box, so it is coalesced to the pace Media3 already reports at:
     * the first tick publishes at once, later ticks inside the window publish once when it closes
     * (so the newest facts are never lost), and an idle timeline publishes nothing. Discrete changes
     * (a seek, `seekable`) call [emitTimelineFacts] directly and are never delayed.
     */
    private fun timelineTicked() {
        if (timelineWindow?.isActive == true) {
            timelineDirty = true
            return
        }
        emitTimelineFacts()
        timelineWindow = scope.launch {
            do {
                delay(TIMELINE_FACT_INTERVAL_MS)
                val flush = timelineDirty && !terminalEventsSuppressed
                timelineDirty = false
                if (flush) emitTimelineFacts()
            } while (flush)
        }
    }

    private fun emitTimelineFacts() {
        val window = MpvSeekWindow.fromCacheState(cacheRanges, positionMs / 1_000.0)
        _events.tryEmit(
            MpvBackendEvent.TimelineUpdated(
                PlaybackTimelineFacts(
                    positionMs = positionMs,
                    durationMs = durationMs,
                    bufferedPositionMs = (positionMs + bufferedDurationMs).coerceAtLeast(positionMs),
                    seekable = seekable,
                    seekableStartMs = window?.startMs,
                    seekableEndMs = window?.endMs,
                ),
            ),
        )
    }

    private fun restoreTrackSelectionIfReady() {
        val checkpoint = plan.restorationCheckpoint ?: return
        if (restorationApplied || trackReferences.isEmpty()) return
        restorationApplied = true
        findTrackReference(checkpoint.selectedAudio)?.let { core.setString("aid", it.nativeId) }
        if (!checkpoint.subtitlesEnabled) {
            core.setString("sid", "no")
        } else {
            findTrackReference(checkpoint.selectedSubtitle)?.let { core.setString("sid", it.nativeId) }
        }
    }

    private fun findTrackReference(selection: RestorableTrackSelection?): MpvTrackReference? {
        selection ?: return null
        trackReferences[selection.originalId]?.let { exact ->
            if (exact.type == selection.type) return exact
        }
        return com.nuvio.tv.playback.core.TrackRestorationPolicy.bestMatch(
            trackReferences.values.filter { it.type == selection.type },
            selection,
        ) { it.descriptor }
    }

    private fun String.toVideoMimeType(): String? = when (lowercase()) {
        "h264", "avc", "avc1" -> "video/avc"
        "hevc", "h265", "hev1", "hvc1" -> "video/hevc"
        "av1", "av01" -> "video/av01"
        "vp9", "vp09" -> "video/x-vnd.on2.vp9"
        "mpeg2video", "mpeg2" -> "video/mpeg2"
        "mpeg4", "mpeg4video" -> "video/mp4v-es"
        "dolbyvision", "dovi" -> "video/dolby-vision"
        else -> null
    }

    /** The directory holding the bundled subtitle font, materialized once from the AAR's assets. */
    private fun ensureSubtitleFontsDir(): File? = runCatching {
        val directory = File(context.filesDir, MpvSubtitleFonts.DIRECTORY_NAME)
        val font = File(directory, MpvSubtitleFonts.ASSET_NAME)
        if (font.isFile && font.length() > 0L) return@runCatching directory
        directory.mkdirs()
        val temporary = File(directory, "${MpvSubtitleFonts.ASSET_NAME}.tmp")
        context.assets.open(MpvSubtitleFonts.ASSET_NAME).use { input ->
            temporary.outputStream().use(input::copyTo)
        }
        check(temporary.renameTo(font) || font.isFile) { "Unable to materialize the subtitle font" }
        if (temporary.exists()) temporary.delete()
        directory
    }.getOrNull()

    private fun ensureTlsCaFile(): File {
        val destination = File(context.filesDir, "cacert.pem")
        if (destination.isFile && destination.length() > 0L) return destination
        val temporary = File(context.filesDir, "cacert.pem.clean-player.tmp")
        context.assets.open("cacert.pem").use { input ->
            temporary.outputStream().use(input::copyTo)
        }
        check(temporary.renameTo(destination) || destination.isFile) {
            "Unable to materialize libmpv TLS trust bundle"
        }
        if (temporary.exists()) temporary.delete()
        return destination
    }

    private fun applyRuntime(plan: MpvAdapterPlan) {
        plan.runtimeProperties.forEach(core::setString)
        val nextSubtitlesEnabled = plan.preInitOptions["sid"] != "no"
        val subtitlePreferenceChanged = nextSubtitlesEnabled != appliedSubtitlesEnabled
        if (!manualSubtitleSelection || subtitlePreferenceChanged) {
            plan.preInitOptions["sid"]?.let { core.setString("sid", it) }
            plan.preInitOptions["slang"]?.let { core.setString("slang", it) }
            manualSubtitleSelection = false
        }
        appliedSubtitlesEnabled = nextSubtitlesEnabled
        plan.preInitOptions["alang"]?.let { core.setString("alang", it) }
    }

    private fun stateFailure(phase: FailurePhase) = PlaybackResult.Failure(
        PlaybackFailure(
            code = FailureCode.UNKNOWN,
            domain = FailureDomain.DEVICE_RESOURCE,
            phase = phase,
            retryability = Retryability.HANDOFF_ELIGIBLE,
        ),
    )

    private fun releaseFailure(code: FailureCode) = PlaybackResult.Failure(
        PlaybackFailure(
            code = code,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.RELEASE,
            retryability = Retryability.FATAL,
        ),
    )

    private companion object {
        /**
         * Stock mpv has no presented-frame counter (the fork's patched libmpv did; sync 16 dropped it for
         * mpv-android-lib 0.2.1). `vo-configured` turns true when the video output has been configured for
         * the first decoded frame, which is the closest stock signal to "a video frame is on screen".
         */
        const val VIDEO_OUTPUT_CONFIGURED = "vo-configured"
        const val BYTE_PROGRESS_STEP = 256L * 1_024L

        /** Same pace as the Media3 backend's timeline facts, which every snapshot consumer is built for. */
        const val TIMELINE_FACT_INTERVAL_MS = 500L
        const val SOURCE_STOP_TIMEOUT_MS = 3_000L

        /** How long hard abort waits on an in-flight graceful teardown before forcing death. */
        const val GRACEFUL_RESULT_WAIT_MS = 1_000L

        /**
         * Upper bound on any caller-facing wait for a blocking native call. On expiry the task
         * is abandoned (a truly wedged call leaks its lane thread until process death) and the
         * caller receives a typed failure instead of hanging the release barrier.
         */
        const val NATIVE_CALL_ABANDON_TIMEOUT_MS = 4_000L
        const val HTTP_HEADER_FIELDS_OPTION = "http-header-fields"
        const val MPV_EVENT_SHUTDOWN = 1
        const val MPV_EVENT_START_FILE = 6
        const val MPV_EVENT_END_FILE = 7
        const val MPV_EVENT_FILE_LOADED = 8
        const val MPV_EVENT_PLAYBACK_RESTART_ID = 21
        val activeStates = setOf(
            MpvBackendLifecycle.ATTACHED,
            MpvBackendLifecycle.LOADING,
            MpvBackendLifecycle.PLAYING,
            MpvBackendLifecycle.IDLE,
        )
    }
}

/**
 * The stock `mpv-android-lib` 0.2.1 core (sync 16; the fork's patched libmpv is gone).
 *
 * 0.2.1 creates AND initialises the native core inside the [MPV] constructor, so [create] is where
 * the instance is built (always on the backend's native lane, never Main) and [initialize] is a
 * no-op; every option the plan names is therefore set after init, exactly as upstream's own
 * `NuvioBaseMpvView.initOptions` does. The stock lib's surface/teardown calls return nothing: a
 * native failure surfaces as an exception, which maps to `false` here. Nothing in the stock lib is
 * safe to call twice, so [destroyWithResult] / [forceTerminateWithResult] close at most once.
 */
private class AndroidMpvNativeCore : MpvNativeCore {
    @Volatile private var mpv: MPV? = null
    /** B269: no native call may be inside the core while it is destroyed; see [MpvNativeCloseGate]. */
    private val gate = MpvNativeCloseGate()
    private var observerBridge: MPV.EventObserver? = null
    private var logObserverBridge: MPV.LogObserver? = null

    private fun instance(): MPV = checkNotNull(mpv) { "mpv core not created" }

    /** Every call into the native core goes through here. */
    private inline fun <T> native(crossinline block: (MPV) -> T): T = gate.call { block(instance()) }

    override fun create(context: Context) {
        mpv = MPV(
            context,
            File(context.filesDir, MPV_CONFIG_DIR).apply { mkdirs() }.absolutePath,
            context.cacheDir.absolutePath,
        )
    }
    override fun setOption(name: String, value: String): Boolean = native { it.setOptionString(name, value) } >= 0
    /** 0.2.1 initialises in the constructor. */
    override fun initialize() = Unit
    override fun addObserver(observer: MpvNativeObserver) {
        val bridge = object : MPV.EventObserver {
            override fun eventProperty(property: String) = Unit
            override fun eventProperty(property: String, value: Long) = observer.property(property, value)
            override fun eventProperty(property: String, value: Boolean) = observer.property(property, value)
            override fun eventProperty(property: String, value: String) = observer.property(property, value)
            override fun eventProperty(property: String, value: Double) = observer.property(property, value)
            override fun eventProperty(property: String, value: MPVNode) = observer.property(property, value)
            override fun event(eventId: Int, data: MPVNode) = observer.event(eventId, data)
        }
        val logBridge = object : MPV.LogObserver {
            override fun logMessage(prefix: String, level: Int, text: String) = observer.logMessage(prefix, level, text)
        }
        observerBridge = bridge
        logObserverBridge = logBridge
        native { it.addObserver(bridge); it.addLogObserver(logBridge) }
    }
    override fun removeObserver(observer: MpvNativeObserver) {
        if (mpv != null && !gate.isClosing) {
            runCatching {
                native { core ->
                    observerBridge?.let(core::removeObserver)
                    logObserverBridge?.let(core::removeLogObserver)
                }
            }
        }
        observerBridge = null
        logObserverBridge = null
    }
    override fun observeLong(name: String) { native { it.observeProperty(name, MPV.mpvFormat.MPV_FORMAT_INT64) } }
    override fun observeDouble(name: String) { native { it.observeProperty(name, MPV.mpvFormat.MPV_FORMAT_DOUBLE) } }
    override fun observeBoolean(name: String) { native { it.observeProperty(name, MPV.mpvFormat.MPV_FORMAT_FLAG) } }
    override fun observeString(name: String) { native { it.observeProperty(name, MPV.mpvFormat.MPV_FORMAT_STRING) } }
    override fun observeNode(name: String) { native { it.observeProperty(name, MPV.mpvFormat.MPV_FORMAT_NODE) } }
    override fun attachSurface(surface: Surface): Boolean = runCatching { native { it.attachSurface(surface) } }.isSuccess
    override fun detachSurfaceWithResult(): Boolean = runCatching { native { it.detachSurface() } }.isSuccess
    override fun command(vararg values: String) { native { it.command(*values) } }
    override fun setString(name: String, value: String) { native { it.setPropertyString(name, value) } }
    override fun setBoolean(name: String, value: Boolean) { native { it.setPropertyBoolean(name, value) } }
    override fun long(name: String): Long? = native { it.getPropertyLong(name) }
    override fun node(name: String): MPVNode = native { it.getPropertyNode(name) } ?: MPVNode.None
    override fun destroyWithResult(): Boolean = closeOnce()
    override fun forceTerminateWithResult(): Boolean = closeOnce()

    /**
     * Destroys at most once, and never while a call is inside the core (B269). False when a call is still
     * wedged inside it: the core is leaked rather than freed under that call.
     */
    private fun closeOnce(): Boolean {
        val core = mpv ?: return true // never created: nothing to destroy
        return gate.close { core.close() }
    }

    private companion object {
        const val MPV_CONFIG_DIR = "mpv"
    }
}

/** `demuxer-cache-state/seekable-ranges` as [MpvCacheRange]s (mpv input.rst); empty when absent. */
internal fun parseMpvSeekableRanges(node: MPVNode): List<MpvCacheRange> =
    node.asMap()?.get("seekable-ranges")?.asArray().orEmpty().mapNotNull { range ->
        val fields = range.asMap() ?: return@mapNotNull null
        val start = fields["start"]?.asDouble() ?: return@mapNotNull null
        val end = fields["end"]?.asDouble() ?: return@mapNotNull null
        MpvCacheRange(start, end)
    }

internal data class ParsedMpvEndFile(val reason: MpvEndReason, val fileError: String?)

internal fun parseEndFile(data: MPVNode): ParsedMpvEndFile {
    val values = data.asMap().orEmpty()
    val reason = when (values["reason"]?.asString()?.lowercase()) {
        "eof" -> MpvEndReason.EOF
        "error" -> MpvEndReason.ERROR
        "stop" -> MpvEndReason.STOP
        "quit" -> MpvEndReason.QUIT
        "redirect" -> MpvEndReason.REDIRECT
        else -> MpvEndReason.UNKNOWN
    }
    return ParsedMpvEndFile(reason, values["file_error"]?.asString())
}

internal data class ParsedMpvTracks(
    val hasVideo: Boolean,
    val audio: Int,
    val subtitles: Int,
    val selectedVideoFrameRate: Float?,
    /** Selected video track's container header size (demux-w/h); known before the decoder opens. */
    val videoDimensions: com.nuvio.tv.playback.core.VideoDimensions? = null,
    val audioTracks: List<PlaybackTrackDescriptor>,
    val subtitleTracks: List<PlaybackTrackDescriptor>,
    val selectedAudioTrackId: PlaybackTrackId?,
    val selectedSubtitleTrackId: PlaybackTrackId?,
    val references: List<MpvTrackReference>,
)

internal data class MpvTrackReference(
    val id: PlaybackTrackId,
    val nativeId: String,
    val type: PlaybackTrackType,
    val descriptor: PlaybackTrackDescriptor,
)

/** Uses the selected track's demux header; estimated-vf-fps is runtime cadence, not content rate. */
internal fun parseMpvTracks(node: MPVNode): ParsedMpvTracks {
    val tracks = node.asArray().orEmpty().mapNotNull { it.asMap() }
    val types = tracks.mapNotNull { it["type"]?.asString() }
    val selectedVideo = tracks.firstOrNull { track ->
        track["type"]?.asString() == "video" && track["selected"]?.asBoolean() == true
    }
    val selectedVideoFrameRate = selectedVideo?.get("demux-fps")?.asDouble()?.toFloat()?.takeIf { frameRate ->
        com.nuvio.tv.playback.core.ContentFrameRatePolicy.validOrNull(frameRate) != null
    }
    val width = selectedVideo?.get("demux-w")?.asInt() ?: 0L
    val height = selectedVideo?.get("demux-h")?.asInt() ?: 0L
    val videoDimensions = if (width > 0 && height > 0 && width <= Int.MAX_VALUE && height <= Int.MAX_VALUE) {
        com.nuvio.tv.playback.core.VideoDimensions(width.toInt(), height.toInt())
    } else {
        null
    }
    val references = mutableListOf<MpvTrackReference>()
    val audioTracks = mutableListOf<PlaybackTrackDescriptor>()
    val subtitleTracks = mutableListOf<PlaybackTrackDescriptor>()
    var selectedAudio: PlaybackTrackId? = null
    var selectedSubtitle: PlaybackTrackId? = null
    tracks.forEachIndexed { index, track ->
        val type = when (track["type"]?.asString()) {
            "audio" -> PlaybackTrackType.AUDIO
            "sub" -> PlaybackTrackType.SUBTITLE
            else -> return@forEachIndexed
        }
        val nativeId = track["id"]?.asInt()?.toString() ?: index.toString()
        val id = PlaybackTrackId("mpv:${type.name.lowercase()}:$nativeId")
        val descriptor = PlaybackTrackDescriptor(
            id = id,
            type = type,
            label = track["title"]?.asString(),
            language = track["lang"]?.asString(),
            codec = track["codec"]?.asString(),
            forced = track["forced"]?.asBoolean() == true,
            default = track["default"]?.asBoolean() == true,
        )
        references += MpvTrackReference(id, nativeId, type, descriptor)
        if (type == PlaybackTrackType.AUDIO) audioTracks += descriptor else subtitleTracks += descriptor
        if (track["selected"]?.asBoolean() == true) {
            if (type == PlaybackTrackType.AUDIO) selectedAudio = id else selectedSubtitle = id
        }
    }
    return ParsedMpvTracks(
        hasVideo = types.any { it == "video" },
        audio = types.count { it == "audio" },
        subtitles = types.count { it == "sub" },
        selectedVideoFrameRate = selectedVideoFrameRate,
        videoDimensions = videoDimensions,
        audioTracks = audioTracks,
        subtitleTracks = subtitleTracks,
        selectedAudioTrackId = selectedAudio,
        selectedSubtitleTrackId = selectedSubtitle,
        references = references,
    )
}


internal fun normalizeMpvError(raw: String?, evidence: MpvLoadEvidence = MpvLoadEvidence.NONE): PlaybackFailure {
    // B189: `raw` is mpv_error_string() ("loading failed"); the cause FFmpeg logged comes first.
    evidence.httpStatus?.let { return HttpStatusFailures.forStatus(it, FailurePhase.PLAYBACK) }
    when (evidence.transport) {
        MpvTransportFault.TIMEOUT -> return PlaybackFailure(
            FailureCode.NETWORK_TIMEOUT, FailureDomain.NETWORK, FailurePhase.PLAYBACK,
            Retryability.RETRYABLE_WITH_FRESH_REQUEST,
        )
        MpvTransportFault.TLS -> return PlaybackFailure(
            FailureCode.TLS_HANDSHAKE_FAILED, FailureDomain.TLS, FailurePhase.PLAYBACK,
            Retryability.HANDOFF_ELIGIBLE,
        )
        MpvTransportFault.UNREACHABLE -> return PlaybackFailure(
            FailureCode.NETWORK_UNREACHABLE, FailureDomain.NETWORK, FailurePhase.PLAYBACK,
            Retryability.RETRYABLE_WITH_FRESH_REQUEST,
        )
        MpvTransportFault.REFUSED -> return PlaybackFailure(
            FailureCode.NETWORK_UNREACHABLE, FailureDomain.NETWORK, FailurePhase.PLAYBACK,
            Retryability.RETRYABLE_WITH_FRESH_REQUEST, connectionRefused = true,
        )
        null -> Unit
    }
    // Item 8: libmpv names the output that would not open; say it was the device's audio or video output,
    // not "an unreadable stream format" (mpv_error_string values, player/client.c).
    when (raw?.trim()?.lowercase()) {
        "audio output initialization failed" -> return PlaybackFailure(
            FailureCode.AUDIO_OUTPUT_FAILED, FailureDomain.AUDIO, FailurePhase.PLAYBACK,
            Retryability.HANDOFF_ELIGIBLE,
        )
        "video output initialization failed" -> return PlaybackFailure(
            FailureCode.VIDEO_RENDERER_FAILED, FailureDomain.VIDEO_RENDERER_SURFACE, FailurePhase.PLAYBACK,
            Retryability.HANDOFF_ELIGIBLE,
        )
    }
    val value = raw.orEmpty().lowercase()
    val inferredStatus = inferHttpAuthorizationStatus(value)
    val (code, domain, retryability) = when {
        "timeout" in value -> Triple(FailureCode.NETWORK_TIMEOUT, FailureDomain.NETWORK, Retryability.RETRYABLE_WITH_FRESH_REQUEST)
        inferredStatus != null ->
            Triple(FailureCode.AUTHORIZATION_REJECTED, FailureDomain.AUTHORIZATION_PROVIDER_LIMIT, Retryability.FATAL)
        // T10: "HTTP error 404 Not Found" is a missing stream, not an unreachable network.
        MPV_HTTP_NOT_FOUND.containsMatchIn(value) ->
            Triple(FailureCode.SOURCE_NOT_FOUND, FailureDomain.NETWORK, Retryability.FATAL)
        "tls" in value || "certificate" in value ->
            Triple(FailureCode.TLS_HANDSHAKE_FAILED, FailureDomain.TLS, Retryability.HANDOFF_ELIGIBLE)
        "network" in value || "resolve" in value || "connect" in value ->
            Triple(FailureCode.NETWORK_UNREACHABLE, FailureDomain.NETWORK, Retryability.RETRYABLE_WITH_FRESH_REQUEST)
        raw != null -> Triple(FailureCode.DEMUX_FAILED, FailureDomain.DEMUX, Retryability.HANDOFF_ELIGIBLE)
        else -> Triple(FailureCode.UNKNOWN, FailureDomain.UNKNOWN, Retryability.HANDOFF_ELIGIBLE)
    }
    return PlaybackFailure(
        code,
        domain,
        FailurePhase.PLAYBACK,
        retryability,
        httpStatus = inferredStatus,
        statusProvenance = inferredStatus?.let {
            com.nuvio.tv.playback.core.HttpStatusProvenance.INFERRED_FROM_NETWORK_ERROR
        },
    )
}

private val MPV_HTTP_NOT_FOUND = Regex(
    "(?:http(?:\\s+(?:error|status))?|server\\s+returned|status\\s+code)\\s*[:=]?\\s*404\\b|\\b404\\s+not\\s+found\\b",
    RegexOption.IGNORE_CASE,
)

private val MPV_HTTP_AUTHORIZATION = Regex(
    "(?:http(?:\\s+(?:error|status))?|server\\s+returned|status\\s+code)\\s*[:=]?\\s*(401|403)\\b|\\b(401\\s+unauthorized|403\\s+forbidden)\\b",
    RegexOption.IGNORE_CASE,
)

internal fun inferHttpAuthorizationStatus(raw: String): Int? {
    val match = MPV_HTTP_AUTHORIZATION.find(raw) ?: return null
    return match.groupValues.asSequence()
        .drop(1)
        .mapNotNull { group -> Regex("\\d{3}").find(group)?.value?.toIntOrNull() }
        .firstOrNull { it == 401 || it == 403 }
}
