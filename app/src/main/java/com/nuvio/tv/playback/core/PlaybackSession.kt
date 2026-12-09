package com.nuvio.tv.playback.core

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The sole orchestration owner. Commands, normalized engine events, and async completions converge
 * on [lane]; adapters only execute operations and report facts.
 */
class PlaybackSession(
    parentScope: CoroutineScope,
    private val requestResolver: PlaybackRequestResolver,
    private val environmentProvider: PlaybackEnvironmentProvider,
    private val requirementsResolver: PlaybackRequirementsResolver,
    private val graphProvider: PlaybackGraphProvider,
    private val engineRegistry: PlaybackEngineRegistry,
    private val outputController: PlaybackOutputController,
    private val clock: PlaybackClock,
    diagnostics: PlaybackDiagnostics,
    private val lifecycle: PlaybackLifecyclePort? = null,
    private val audioFocus: AudioFocusPort = NoopAudioFocusPort,
    private val providerPlaybackResolver: ProviderPlaybackResolver? = null,
    private val compatibilityRecording: CompatibilityRecordingEnvironment? = null,
    private val policy: PlaybackPolicy = PlaybackPolicy(),
    private val releaseTimeoutMs: Long = DEFAULT_RELEASE_TIMEOUT_MS,
    /** Process-wide allowance to drop a player that cannot shut down; see [AbandonedPlayerBudget]. */
    private val abandonedPlayerBudget: AbandonedPlayerBudget = AbandonedPlayerBudget(),
    /** How this session takes part in decode-health reporting (a multiview tile shares its screen's cap). */
    private val decodeHealth: DecodeHealthContext = DecodeHealthContext(),
) {
    /**
     * B265: live failure diagnostics carry the stream's shape (bucketed codes, never a URL or host) and
     * the engine the tune started on, added here once instead of at each of the call sites.
     */
    private val diagnostics: PlaybackDiagnostics = shapeEnriching(diagnostics)

    init {
        require(releaseTimeoutMs > 0) { "Release timeout must be positive" }
    }

    private val sessionJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + sessionJob)
    private val lane = Channel<LaneMessage>(Channel.UNLIMITED)
    private val engineEvents = MutableSharedFlow<PlaybackEvent>(extraBufferCapacity = 64)
    private val _snapshot = MutableStateFlow(PlaybackSnapshot())
    private val _surfaceAvailable = MutableStateFlow(false)
    private val intentionalReleases = ConcurrentHashMap<EngineType, Set<Long>>()

    val snapshot: StateFlow<PlaybackSnapshot> = _snapshot.asStateFlow()
    val events: Flow<PlaybackEvent> = engineEvents.asSharedFlow()

    @Volatile
    private var machine = PlaybackMachineState()

    /** The preferences the viewer / profile asked for, as last dispatched. */
    @Volatile
    private var basePreferences = PlaybackPreferences.recommended()

    /**
     * B268: extra audio delay for the channel on screen (the viewer's per-channel sound timing), added to the
     * device-wide setting. Never part of the stored profile: it follows the channel, not the profile.
     */
    @Volatile
    private var audioDelayOffsetMs: Long = 0L

    /** What the engines are resolved against: [basePreferences] with the channel's audio delay added. */
    private val preferences: PlaybackPreferences
        get() = withAudioOffset(basePreferences)

    private fun withAudioOffset(base: PlaybackPreferences): PlaybackPreferences {
        val offset = audioDelayOffsetMs
        if (offset == 0L) return base
        val total = (base.audio.delayMs + offset).coerceIn(-AUDIO_DELAY_LIMIT_MS, AUDIO_DELAY_LIMIT_MS)
        return base.copy(audio = base.audio.copy(delayMs = total))
    }

    private var generation: Long = 0
    private var generationJob: Job? = null
    private var reconnectJob: Job? = null
    private var activeGraph: PlaybackGraph? = null
    private var activeGraphGeneration: Long? = null
    /** The engine a zap left warm (player + surface held for the next channel), if any. */
    @Volatile private var warmEngine: EngineType? = null
    @Volatile private var warmEngineGeneration: Long? = null
    private var resolved: GenerationValue<ResolvedPlaybackRequest>? = null
    private var requirements: GenerationValue<PlaybackRequirements>? = null
    /** B307: the failure that started each hand-off of this generation, oldest first ([HandoffDeadEndPolicy]). */
    private var handoffCauses: GenerationValue<List<PlaybackFailure>>? = null
    private var latestRequirementsChangeId: Long = 0
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
    private var requirementsApplyJob: Job? = null
    private val outputMutex = Mutex()
    private var watchdogJob: Job? = null
    private var watchdogArm: WatchdogArm? = null
    private var nextWatchdogToken: Long = 1
    private var stageJob: Job? = null
    private var stageArm: StageArm? = null
    private var nextStageToken: Long = 1
    private var engineAttempt: Long = 0
    private var engineAttemptGeneration: Long? = null
    private var engineAttemptStartedAtEpochMs: Long = 0

    /** The engine attempt whose live startup budget already expired: it is judged once, never re-armed every second. */
    private var startupBudgetExpiredAttempt: Long? = null
    private var runtimeMetricsUnavailableAttempt: Long? = null
    private val decoderStableIds = mutableMapOf<Pair<Long, EngineType>, String>()

    // Decode health (reporting only). The policy is touched from the lane and, for totals, from the host.
    private val decodePolicy = DecodeHealthPolicy(decodeHealth.budget, dedupePerSession = decodeHealth.tile)
    @Volatile private var audioAudible: Boolean = decodeHealth.startsAudible
    @Volatile private var decodeFormatFacts = DecodeFormatFacts()
    @Volatile private var decodeVideoMime: String? = null
    @Volatile private var engineAtStart: EngineType? = null
    private var engineAtStartGeneration: Long = -1L
    private val recordedCompatibilityOutcomes = mutableSetOf<CompatibilityRecordingKey>()
    private val liveReconnectAttempts = ArrayDeque<Long>()
    /** When live playback last became real (playing, not buffering, not paused); null while it is not. */
    private var reconnectPlaybackStableSinceEpochMs: Long? = null

    /**
     * Reconnects that reached a first frame (or, audio-only, first audio) but have not yet proved
     * themselves by playing. The next stall continues this count instead of starting at 0, so a
     * channel that shows one frame and then buffers forever spends the per-incident budget and ends
     * in Failed (or a hand-off) instead of "tuning" forever (2026-11-19 Onn, 4K HEVC + E-AC-3).
     */
    private var unprovenReconnectAttempts = 0
    /** B259: whether the link most recently handed to an engine was single-use (SingleUseRemintSpacingPolicy). */
    @Volatile private var lastLinkSingleUse: Boolean = false
    /** B259: when an engine connection was last proven closed (release or hard abort succeeded). */
    @Volatile private var connectionEndedAtEpochMs: Long? = null

    /** Opaque id of this session, so two NO_PROGRESS reports can be told apart (guide preview vs fullscreen). */
    private val instanceId = Integer.toHexString(System.identityHashCode(this))

    /**
     * B262: live format-ladder steps already taken per channel identity (bounded). Keyed by the
     * channel's content key, never the URL: the sibling-.ts step changes the URL mid-ladder.
     */
    private var formatLadderTried: Set<LiveFormatStep> = emptySet()
    private var formatLadderTriedGeneration: Long = -1L

    /** The step that last produced a first frame per channel identity (bounded, in memory, per session). */
    private val formatLadderWinners = LinkedHashMap<String, LiveFormatStep>()

    /** The generation whose same-engine format re-open is releasing/committing; the old engine's trailing errors are noise. */
    private var formatLadderReopeningGeneration: Long? = null
    private var formatLadderInFlight: FormatLadderInFlight? = null

    private data class FormatLadderInFlight(
        val generation: Long,
        val step: LiveFormatStep,
        val key: String?,
        /** The request as resolved, before this step changed it (restored if a remembered step fails). */
        val original: ResolvedPlaybackRequest,
        /** True when the step was applied up front from memory instead of after a failure. */
        val remembered: Boolean,
    )

    /** Freezes answered in the open incident; reset when the incident ends. */
    private var incidentFreezes = 0

    /** Freeze times per channel identity, for the per-channel freeze budget (bounded). */
    private val channelFreezes = LinkedHashMap<String, ArrayDeque<Long>>()

    /** Kind of the latest runtime freeze; a SOURCE freeze is a provider stall, not a graph strike. */
    private var lastFreezeKind: LiveFreezePolicy.FreezeKind? = null

    /** Consecutive healthy runtime windows since the reconnect's first frame. */
    private var probationPassingWindows = 0

    // Fork (B316): the output controller pauses playback while the display re-syncs. The freeze and rebuffer
    // watchdogs must not read that window (or the settle after it) as a stall.
    @Volatile private var displaySwitchHoldActive = false
    @Volatile private var displaySwitchHoldEndedAtMs: Long? = null

    private fun displaySwitchWindowIgnored(windowMs: Long): Boolean =
        DisplaySwitchWatchdogPolicy.shouldIgnoreWindow(
            holdActive = displaySwitchHoldActive,
            holdEndedAtMs = displaySwitchHoldEndedAtMs,
            nowMs = clock.nowEpochMs(),
            windowMs = windowMs,
        )

    /** Counts runtime freezes so each one is its own compatibility strike. */
    private var freezeOrdinal = 0

    /**
     * Lane A: the two live stall deadlines (picture stalled -> spinner at 2 s; an incident no reconnect cures ->
     * Failed + Retry at 60 s), sampled every [STALL_SAMPLE_MS] from the engine's own counters. One per generation:
     * a zap or the viewer's Retry starts it over, the session's own reconnects and handoff never do.
     */
    private val stallWatch = LiveStallCounters()
    private var stallProbeJob: Job? = null
    private var stallProbeGeneration: Long? = null
    private var stallFailureReportedGeneration: Long? = null

    /** Engine attempt whose stuck picture was already reported (libmpv keeps playing the audio). */
    private var pictureStuckReportedAttempt: Long? = null
    private var audioFocusOwned = false
    private var pausedByAudioFocus = false

    private val actorJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        for (message in lane) process(message)
    }

    init {
        EngineType.entries.forEach { type ->
            engineRegistry.engine(type)?.let { engine ->
                scope.launch {
                    engine.events.collect { event ->
                        if (!isIntentionalTerminal(engine.type, event)) {
                            val normalized = if (event is PlaybackEvent.Failed) {
                                event.copy(
                                    failure = policy.normalizeAuthorizationRecovery(
                                        event.failure,
                                        machine.launch is PlaybackLaunch.DeferredProvider,
                                    ),
                                )
                            } else {
                                event
                            }
                            if (normalized is PlaybackEvent.Failed) {
                                // Engine-raised errors were never recorded: most failure and
                                // handoff causes reached telemetry without a code.
                                // `this@PlaybackSession`: inside init the constructor parameter would
                                // shadow the shape-enriching wrapper.
                                this@PlaybackSession.diagnostics.record(
                                    PlaybackDiagnosticEvent(
                                        generation = normalized.generation,
                                        code = PlaybackDiagnosticCode.ENGINE_REPORTED_FAILURE,
                                        engine = engine.type,
                                        failure = normalized.failure,
                                    ),
                                )
                            }
                            if (normalized is PlaybackEvent.DecodeSignalObserved) {
                                // Reporting only: never the reducer, never the public events flow.
                                lane.send(LaneMessage.DecodeSignalReceived(normalized.generation, normalized.signal))
                            } else {
                                engineEvents.emit(normalized)
                                lane.send(LaneMessage.Reducer(PlaybackReducerInput.Event(normalized)))
                            }
                        }
                    }
                }
            }
        }
        lifecycle?.let { port ->
            scope.launch {
                port.events().collect { event ->
                    val input = when (event) {
                        PlaybackLifecycleEvent.ACTIVE -> PlaybackReducerInput.LifecycleChanged(active = true)
                        PlaybackLifecycleEvent.INACTIVE -> PlaybackReducerInput.LifecycleChanged(active = false)
                        PlaybackLifecycleEvent.DESTROYED ->
                            PlaybackReducerInput.Command(PlaybackCommand.Release)
                    }
                    lane.send(LaneMessage.Reducer(input))
                }
            }
        }
        scope.launch {
            audioFocus.events().collect { lane.send(LaneMessage.AudioFocusChanged(it)) }
        }
    }

    /**
     * B268: sets the channel's extra audio delay. [applyLive] = true re-resolves the running session now (the
     * viewer moved the slider: an in-place `audio-delay` on mpv); false only records it for the NEXT tune / zap,
     * so a zap's target channel never shifts the channel still playing.
     */
    suspend fun setAudioDelayOffset(offsetMs: Long, applyLive: Boolean) {
        val changed = audioDelayOffsetMs != offsetMs
        audioDelayOffsetMs = offsetMs
        if (changed && applyLive) dispatch(PlaybackCommand.PreferencesChanged(basePreferences))
    }

    suspend fun dispatch(command: PlaybackCommand) {
        // A dispatch racing terminal release (e.g. a late surfaceDestroyed callback landing
        // after the lane closed) is meaningless, not exceptional — the session is gone.
        try {
            lane.send(LaneMessage.Reducer(PlaybackReducerInput.Command(command)))
        } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
            // Terminal; nothing to do.
        }
    }

    fun tryDispatch(command: PlaybackCommand): Boolean =
        lane.trySend(LaneMessage.Reducer(PlaybackReducerInput.Command(command))).isSuccess

    suspend fun setPreviewAvailability(
        generation: Long,
        availability: PreviewAvailability,
    ) {
        lane.send(
            LaneMessage.Reducer(
                PlaybackReducerInput.PreviewAvailabilityChanged(generation, availability),
            ),
        )
    }

    suspend fun reportSourceAvailability(
        generation: Long,
        availability: StreamAvailability,
    ) {
        require(
            availability !is StreamAvailability.TerminallyUnavailable ||
                availability.evidence != TerminalAvailabilityEvidence.ALL_ELIGIBLE_GRAPHS_EXHAUSTED,
        ) { "Only session policy may report all eligible graphs exhausted" }
        lane.send(
            LaneMessage.Reducer(
                PlaybackReducerInput.StreamAvailabilityChanged(
                    generation = generation,
                    availability = availability,
                    authority = TerminalAvailabilityAuthority.SOURCE,
                ),
            ),
        )
    }

    suspend fun release() = coroutineScope {
        // Idempotent: a second call after the lane closed must not throw
        // ClosedSendChannelException into a caller's release-retry loop.
        if (released.getAndSet(true)) {
            sessionJob.cancelAndJoin()
            return@coroutineScope
        }
        val alreadyStopped = snapshot.value.state == PlaybackState.STOPPED
        val releaseCompletion = if (alreadyStopped) {
            null
        } else {
            // Subscribe before dispatch and ignore the current snapshot. A pre-existing FAILED
            // snapshot is not proof that this Release command completed its adapter barrier.
            async(start = CoroutineStart.UNDISPATCHED) {
                snapshot.drop(1).first {
                    it.state == PlaybackState.STOPPED || it.state == PlaybackState.FAILED
                }
            }
        }
        dispatch(PlaybackCommand.Release)
        releaseCompletion?.await()
        sessionJob.cancelAndJoin()
        lane.close()
    }

    private suspend fun process(message: LaneMessage) {
        when (message) {
            is LaneMessage.Reducer -> applyReducer(normalizeAudioRecovery(message.input))
            is LaneMessage.ResolutionFinished -> resolutionFinished(message)
            is LaneMessage.HandoffResolutionFinished -> handoffResolutionFinished(message)
            is LaneMessage.FreshResolutionReady -> freshResolutionReady(message)
            is LaneMessage.FormatLadderReady -> formatLadderReady(message)
            is LaneMessage.SelectionFinished -> selectionFinished(message)
            is LaneMessage.RequirementsChangeFinished -> requirementsChangeFinished(message)
            is LaneMessage.RequirementsApplied -> requirementsApplied(message)
            is LaneMessage.BarrierFinished -> barrierFinished(message)
            is LaneMessage.WatchdogExpired -> watchdogExpired(message)
            is LaneMessage.StageDeadlineExpired -> stageDeadlineExpired(message)
            is LaneMessage.RuntimeWindowFinished -> runtimeWindowFinished(message)
            is LaneMessage.StallSampled -> stallSampled(message)
            is LaneMessage.ReconnectFailureObserved -> {
                applyReducer(PlaybackReducerInput.Event(message.event))
                message.accepted.complete(Unit)
            }
            is LaneMessage.AudioFocusChanged -> audioFocusChanged(message.event)
            is LaneMessage.DecodeSignalReceived -> decodeSignalReceived(message)
        }
    }

    private fun normalizeAudioRecovery(input: PlaybackReducerInput): PlaybackReducerInput {
        val event = (input as? PlaybackReducerInput.Event)?.value as? PlaybackEvent.Failed ?: return input
        val current = requirements?.takeIf { it.generation == event.generation }?.value ?: return input
        val graph = activeGraph ?: return input
        val next = AudioOutputPolicy.nextRequirements(current, event.failure, graph.engine) ?: return input
        requirements = GenerationValue(event.generation, next)
        val preferred = next.preferredEngineOrder.firstOrNull()
        val handoff = preferred != null && preferred != graph.engine
        return PlaybackReducerInput.Event(
            event.copy(
                failure = event.failure.copy(
                    retryability = if (handoff) Retryability.HANDOFF_ELIGIBLE else Retryability.RETRYABLE_IN_PLACE,
                ),
            ),
        )
    }

    private suspend fun applyReducer(input: PlaybackReducerInput) {
        val incoming = (input as? PlaybackReducerInput.Event)?.value
        // B262: a live Media3 start that failed on its format gets one same-engine re-open per step
        // before the hand-off decision below ever sees the failure.
        if (incoming is PlaybackEvent.Failed && interceptWithFormatLadder(incoming)) return
        if (incoming is PlaybackEvent.FirstVideoFrame) noteFormatLadderPlayed(incoming.generation)
        if (input is PlaybackReducerInput.Command && input.value is PlaybackCommand.PreferencesChanged) {
            basePreferences = input.value.preferences
        }
        val engineStarting = (input as? PlaybackReducerInput.Event)?.value as? PlaybackEvent.EngineStarting
        val engineStartAccepted = engineStarting?.generation == machine.snapshot.generation &&
            machine.snapshot.state in setOf(
                PlaybackState.STARTING_PRIMARY,
                PlaybackState.RECOVERING_IN_PLACE,
                PlaybackState.LIVE_RECONNECTING,
            )
        val before = machine
        val event = (input as? PlaybackReducerInput.Event)?.value
        if (event is PlaybackEvent.FirstVideoFrame &&
            event.generation == before.snapshot.generation &&
            before.snapshot.isReconnecting
        ) {
            probationPassingWindows = 0
        }
        if (event is PlaybackEvent.FirstVideoFrame) lastFreezeKind = null
        if (event != null &&
            (event is PlaybackEvent.FirstVideoFrame || event is PlaybackEvent.FirstAudio) &&
            event.generation == before.snapshot.generation
        ) {
            // The request identity this attempt presented got past the provider's check.
            (before.launch as? PlaybackLaunch.DeferredProvider)?.let { deferred ->
                try {
                    providerPlaybackResolver?.onPlaybackStarted(deferred.selection)
                } catch (_: Exception) {
                    // Learning is best-effort; playback never depends on it.
                }
            }
        }
        observeCompatibilityFact(before, input)
        val resetsReconnectPressure = input is PlaybackReducerInput.Command &&
            LiveReconnectPressureResetPolicy.resetsOn(input.value, before.launch)
        val transition = PlaybackStateMachine.reduce(before, input)
        if (resetsReconnectPressure &&
            before.snapshot.generation != transition.state.snapshot.generation
        ) {
            // A viewer Retry or a new channel was accepted (it started a new generation): the
            // previous stream's reconnect pressure must not decide this one's first blip.
            liveReconnectAttempts.clear()
            reconnectPlaybackStableSinceEpochMs = null
            unprovenReconnectAttempts = 0
            // A viewer Retry starts the channel over; a zap only moves to another channel's own budget.
            if ((input as PlaybackReducerInput.Command).value == PlaybackCommand.Retry) {
                channelFreezes.clear()
            }
        }
        if (engineStartAccepted) {
            check(engineAttempt < Long.MAX_VALUE) { "Playback engine attempt exhausted" }
            engineAttempt++
            engineAttemptStartedAtEpochMs = clock.nowEpochMs()
            engineAttemptGeneration = engineStarting.generation
            runtimeMetricsUnavailableAttempt = null
            decodePolicy.startAttempt()
        }
        machine = transition.state
        trackReconnectProof(before)
        if (transition.state.incident == null) {
            incidentFreezes = 0
            probationPassingWindows = 0
        }
        if (before.snapshot.generation != transition.state.snapshot.generation) {
            val activeGeneration = transition.state.snapshot.generation
            decoderStableIds.keys.removeAll { (generation, _) -> generation != activeGeneration }
            decodePolicy.startTune()
            decodeFormatFacts = DecodeFormatFacts()
            decodeVideoMime = null
            stallWatch.reset()
            recordedCompatibilityOutcomes.removeAll { it.generation != activeGeneration }
        }
        _snapshot.value = transition.state.snapshot
        _surfaceAvailable.value = transition.state.surfaceAvailable
        reconcileWatchdog()
        reconcileStallProbe()
        reconcileStageDeadline()
        recordCompatibilityOutcome(before, transition.state, input)
        transition.actions.forEach { execute(it) }
    }

    private fun observeCompatibilityFact(
        before: PlaybackMachineState,
        input: PlaybackReducerInput,
    ) {
        val event = (input as? PlaybackReducerInput.Event)?.value ?: return
        if (event.generation != before.snapshot.generation) return
        val graph = before.snapshot.graph ?: return
        val key = event.generation to graph.engine
        when (event) {
            is PlaybackEvent.EngineStarting -> decoderStableIds.remove(key)
            is PlaybackEvent.VideoDecoderInitialized -> decoderStableIds[key] = event.decoderName
            is PlaybackEvent.VideoInputFormatChanged -> decodeVideoMime = event.sampleMimeType
            else -> Unit
        }
    }

    private suspend fun recordCompatibilityOutcome(
        before: PlaybackMachineState,
        after: PlaybackMachineState,
        input: PlaybackReducerInput,
    ) {
        val environment = compatibilityRecording ?: return
        val event = (input as? PlaybackReducerInput.Event)?.value ?: return
        val generation = event.generation
        if (generation != before.snapshot.generation || generation != after.snapshot.generation) return
        val resolvedRequest = resolved.takeIf { it?.generation == generation }?.value ?: return
        val scopeKey = resolvedRequest.compatibilityScopeKey ?: return
        val graph = before.snapshot.graph ?: return
        val outcome = compatibilityOutcome(before, after, event) ?: return
        val failure = (event as? PlaybackEvent.Failed)?.failure
        val graphFingerprint = CompatibilityGraphFingerprint(
            engine = graph.engine,
            outputProfile = graph.outputProfile,
            decoderMode = graph.decoderMode,
            audioMode = graph.audioMode,
            surfaceMode = graph.surfaceMode,
            secureOutput = graph.secureOutput,
            decoderStableId = decoderStableIds[generation to graph.engine],
        )
        val engineVersion = environment.engineVersions[graph.engine] ?: return
        // Each runtime freeze is its own strike; everything else records once per generation.
        val freeze = if (outcome == CompatibilityOutcome.RUNTIME_UNSTABLE) freezeOrdinal else 0
        val key = CompatibilityRecordingKey(generation, graphFingerprint, outcome, freeze)
        if (!recordedCompatibilityOutcomes.add(key)) return
        val now = clock.nowEpochMs()
        if (now < 0 || now == Long.MAX_VALUE) return
        val ttl = when (outcome) {
            CompatibilityOutcome.SUCCESS -> environment.successTtlMs
            CompatibilityOutcome.DETERMINISTIC_FATAL,
            CompatibilityOutcome.RUNTIME_UNSTABLE,
            -> environment.fatalTtlMs
        }
        val expiresAt = if (ttl > Long.MAX_VALUE - now) Long.MAX_VALUE else now + ttl
        if (expiresAt <= now) return
        try {
            environment.history.record(
                CompatibilityRecord(
                    scopeKey = scopeKey,
                    graph = graphFingerprint,
                    runtime = environment.runtime,
                    outcome = outcome,
                    failureDomain = failure?.domain,
                    failureCode = failure?.code,
                    appVersion = environment.appVersion,
                    engineVersion = engineVersion,
                    recordedAtEpochMs = now,
                    expiresAtEpochMs = expiresAt,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            diagnostics.record(
                PlaybackDiagnosticEvent(
                    generation,
                    PlaybackDiagnosticCode.COMPATIBILITY_HISTORY_RECORD_FAILED,
                    engine = graph.engine,
                ),
            )
        }
    }

    private fun compatibilityOutcome(
        before: PlaybackMachineState,
        after: PlaybackMachineState,
        event: PlaybackEvent,
    ): CompatibilityOutcome? {
        val provenVideo = event is PlaybackEvent.FirstVideoFrame &&
            !before.snapshot.progress.renderedVideoFrame &&
            after.snapshot.progress.renderedVideoFrame
        val provenAudioOnly = event is PlaybackEvent.FirstAudio || event is PlaybackEvent.TracksAvailable
        val acceptedAudioOnly = provenAudioOnly &&
            before.snapshot.state != PlaybackState.PLAYING &&
            after.snapshot.state == PlaybackState.PLAYING &&
            after.snapshot.progress.discoveredTracks &&
            after.snapshot.progress.renderedAudio &&
            !after.snapshot.tracks.hasVideoTrack &&
            after.snapshot.tracks.audioTrackCount > 0
        if (provenVideo || acceptedAudioOnly) return CompatibilityOutcome.SUCCESS

        val failure = (event as? PlaybackEvent.Failed)?.failure ?: return null
        val acceptedFailure = before.snapshot.state in setOf(
            PlaybackState.ATTACHING_SURFACE,
            PlaybackState.STARTING_PRIMARY,
            PlaybackState.PLAYING,
            PlaybackState.DEGRADED,
        ) && after.snapshot.failure == failure
        if (acceptedFailure && failure.deterministic &&
            isLearnableCompatibilityFailure(failure.domain, failure.code)
        ) {
            return CompatibilityOutcome.DETERMINISTIC_FATAL
        }
        // A live freeze is a strike, not an exclusion: the resolver pre-routes a channel only after
        // repeated freezes and a proven libmpv success since.
        return CompatibilityOutcome.RUNTIME_UNSTABLE.takeIf {
            acceptedFailure && !failure.deterministic &&
                // A SOURCE freeze (video and audio both flat) is a provider stall, not the graph's fault.
                lastFreezeKind != LiveFreezePolicy.FreezeKind.SOURCE &&
                before.request?.contentType == ContentType.LIVE &&
                isRuntimeInstabilityFailure(failure.domain, failure.code)
        }
    }

    private suspend fun execute(action: PlaybackAction) {
        when (action) {
            is PlaybackAction.ResolveRequest -> resolve(action)
            is PlaybackAction.ResolveHandoffRequest -> resolveHandoff(action)
            is PlaybackAction.SelectPrimaryGraph -> select(action, failedGraph = null, excludedEngines = emptySet())
            is PlaybackAction.SelectHandoffGraph -> select(
                action.also { recordHandoffCause(it.generation, it.failure) },
                failedGraph = action.failedGraph,
                excludedEngines = action.excludedEngines,
            )
            is PlaybackAction.AttachSurface -> attachSurface(action)
            is PlaybackAction.StartGraph -> startGraph(action)
            is PlaybackAction.SetPaused -> setPaused(action)
            is PlaybackAction.SeekTo -> seekTo(action)
            is PlaybackAction.SetPlaybackRate -> setPlaybackRate(action)
            is PlaybackAction.SetAudioEnabled -> engineControl(action.generation) { engine ->
                val result = engine.setAudioEnabled(action.generation, action.enabled)
                // Decode health: a muted tile's silence is by design, never AUDIO_NOT_PLAYING.
                if (result is PlaybackResult.Success) audioAudible = action.enabled
                result
            }
            is PlaybackAction.SetLiveCacheBudget -> engineControl(action.generation) { engine ->
                engine.setLiveCacheBudget(action.generation, action.maxBytes, action.maxBackBytes, action.cacheSecs)
            }
            is PlaybackAction.SelectAudioTrack -> selectAudioTrack(action)
            is PlaybackAction.SelectSubtitleTrack -> selectSubtitleTrack(action)
            is PlaybackAction.SetSubtitlesEnabled -> setSubtitlesEnabled(action)
            is PlaybackAction.AttachExternalSubtitle -> attachExternalSubtitle(action)
            is PlaybackAction.ResolvePreferencesChange -> resolveRequirementsChange(
                generation = action.generation,
                targetProfile = null,
                preferenceSnapshot = withAudioOffset(action.preferences),
            )
            is PlaybackAction.ResolveProfileChange -> resolveRequirementsChange(
                generation = action.generation,
                previousProfile = action.previousProfile,
                targetProfile = action.profile,
                preferenceSnapshot = preferences,
            )
            is PlaybackAction.ApplyRequirementsInPlace -> applyRequirements(action)
            is PlaybackAction.ApplyPlaybackOutput -> applyPlaybackOutput(action)
            is PlaybackAction.ReleaseActiveWork -> releaseActiveWork(action)
            is PlaybackAction.RecoverInPlace -> recoverOnce(action)
            is PlaybackAction.StartLiveReconnectLoop -> startLiveReconnectLoop(action)
        }
    }

    private fun resolve(action: PlaybackAction.ResolveRequest) {
        generationScope(action.generation).launch {
            diagnostics.record(
                PlaybackDiagnosticEvent(action.generation, PlaybackDiagnosticCode.REQUEST_RESOLUTION_STARTED),
            )
            val result = resolveLaunch(
                action.launch,
                FailurePhase.REQUEST_RESOLUTION,
                ProviderResolutionContext(ProviderResolutionTrigger.INITIAL),
            )
            lane.send(LaneMessage.ResolutionFinished(action.generation, result))
        }
    }

    /**
     * B262: returns true when the failure was answered by a same-engine format re-open (the event is
     * then NOT forwarded to the reducer: the incident has not happened yet). Startup of a live Media3
     * attempt only; everything else, and every exhausted case, falls through unchanged.
     */
    private fun interceptWithFormatLadder(event: PlaybackEvent.Failed): Boolean {
        if (formatLadderReopeningGeneration == event.generation) return true
        val previous = formatLadderInFlight?.takeIf { it.generation == event.generation }
        formatLadderInFlight = null
        if (previous != null) {
            diagnostics.record(
                PlaybackDiagnosticEvent(
                    generation = event.generation,
                    code = PlaybackDiagnosticCode.LIVE_FORMAT_LADDER_RESULT,
                    engine = activeGraph?.engine,
                    failure = event.failure,
                    formatStep = previous.step.name,
                    formatPlayed = false,
                ),
            )
        }
        val graph = activeGraph ?: return false
        val current = resolved?.takeIf { it.generation == event.generation }?.value ?: return false
        val engine = engineRegistry.engine(graph.engine) ?: return false
        val effective = requirements?.takeIf { it.generation == event.generation }?.value ?: return false
        if (previous?.remembered == true && formatLadderStartupEligible(event.generation)) {
            // The remembered step no longer works: forget it, and give this tune one normal ladder pass
            // from the original request (a plain first open; its failure then runs the ladder once).
            previous.key?.let(formatLadderWinners::remove)
            formatLadderTried = emptySet()
            formatLadderReopeningGeneration = event.generation
            reopenForFormatLadder(event.generation, graph, engine, previous.original, step = null, effective, event.failure)
            return true
        }
        val step = nextFormatLadderStep(event) ?: return false
        formatLadderTried = triedSteps(event.generation) + LiveFormatLadderPolicy.spentBy(step)
        formatLadderReopeningGeneration = event.generation
        formatLadderInFlight = FormatLadderInFlight(
            event.generation, step, rememberKey(current.request), current, remembered = false,
        )
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = event.generation,
                code = PlaybackDiagnosticCode.LIVE_FORMAT_LADDER_STEP,
                engine = graph.engine,
                failure = event.failure,
                formatStep = step.name,
            ),
        )
        reopenForFormatLadder(event.generation, graph, engine, current, step, effective, event.failure)
        return true
    }

    /** The steps spent in THIS tune (a generation, which includes its own reconnects); a new tune starts empty. */
    private fun triedSteps(forGeneration: Long): Set<LiveFormatStep> {
        if (formatLadderTriedGeneration != forGeneration) {
            formatLadderTriedGeneration = forGeneration
            formatLadderTried = emptySet()
        }
        return formatLadderTried
    }

    private fun formatLadderStartupEligible(gen: Long): Boolean {
        val snapshot = machine.snapshot
        return gen == snapshot.generation &&
            snapshot.state == PlaybackState.STARTING_PRIMARY &&
            !snapshot.isReconnecting &&
            machine.sessionActive &&
            machine.lifecycleActive
    }

    private fun ladderResolved(step: LiveFormatStep, current: ResolvedPlaybackRequest): ResolvedPlaybackRequest {
        val request = if (step == LiveFormatStep.SIBLING_TS_URL) {
            LiveFormatLadderPolicy.siblingTsUrl(current.request.url, current.request.isSingleUseLink())
                ?.let(current.request::withUrl) ?: current.request
        } else {
            current.request
        }
        return current.copy(
            request = request,
            summary = request.summary(),
            evidence = LiveFormatLadderPolicy.evidenceFor(step, current.evidence),
        )
    }

    private fun rememberKey(request: PlaybackRequest): String? = request.contentKey?.value

    private fun PlaybackRequest.isSingleUseLink(): Boolean =
        network.transientLoadRetryPolicy == TransientLoadRetryPolicy.SESSION_ONLY

    /**
     * A channel whose format step produced a first frame earlier in this session starts with that step
     * applied, skipping the failing open. Live, either engine (a single-use tune applies it to its own
     * fresh link), and only while the step still
     * fits the request (the sibling step needs the Xtream .m3u8 shape).
     */
    private fun applyRememberedFormatStep(
        gen: Long,
        graph: PlaybackGraph,
        current: ResolvedPlaybackRequest,
    ): ResolvedPlaybackRequest {
        val request = current.request
        if (request.contentType != ContentType.LIVE) return current
        // A single-use link qualifies too: this is the tune's own freshly minted, unspent link.
        val key = rememberKey(request) ?: return current
        val step = formatLadderWinners[key] ?: return current
        if (step == LiveFormatStep.SIBLING_TS_URL &&
            LiveFormatLadderPolicy.siblingTsUrl(request.url, request.isSingleUseLink()) == null
        ) return current
        val next = ladderResolved(step, current)
        formatLadderTried = LiveFormatLadderPolicy.spentBy(step)
        formatLadderTriedGeneration = gen
        formatLadderInFlight = FormatLadderInFlight(gen, step, key, current, remembered = true)
        resolved = GenerationValue(gen, next)
        machine = machine.copy(
            request = next.request,
            evidence = next.evidence,
            snapshot = machine.snapshot.copy(requestSummary = next.summary),
        )
        _snapshot.value = machine.snapshot
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = gen,
                code = PlaybackDiagnosticCode.LIVE_FORMAT_LADDER_STEP,
                engine = graph.engine,
                formatStep = step.name,
            ),
        )
        return next
    }

    private fun nextFormatLadderStep(event: PlaybackEvent.Failed): LiveFormatStep? {
        val gen = event.generation
        val snapshot = machine.snapshot
        if (gen != snapshot.generation ||
            snapshot.state != PlaybackState.STARTING_PRIMARY ||
            snapshot.isReconnecting ||
            !machine.sessionActive ||
            !machine.lifecycleActive
        ) return null
        val graph = activeGraph?.takeIf { activeGraphGeneration == gen } ?: return null
        val current = resolved?.takeIf { it.generation == gen }?.value ?: return null
        val request = current.request
        return LiveFormatLadderPolicy.next(
            LiveFormatLadderPolicy.Input(
                contentType = request.contentType,
                engine = graph.engine,
                failure = event.failure,
                delivery = current.evidence.delivery,
                url = request.url,
                // Stalker's SESSION_ONLY link is spent by its first open: its steps run on a fresh link.
                singleUse = request.isSingleUseLink(),
                tried = triedSteps(gen),
            ),
        )
    }

    private fun noteFormatLadderPlayed(forGeneration: Long) {
        val inFlight = formatLadderInFlight?.takeIf { it.generation == forGeneration } ?: return
        formatLadderInFlight = null
        inFlight.key?.let { key ->
            formatLadderWinners.remove(key)
            formatLadderWinners[key] = inFlight.step
            while (formatLadderWinners.size > FORMAT_LADDER_MEMORY) {
                formatLadderWinners.remove(formatLadderWinners.keys.first())
            }
        }
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = forGeneration,
                code = PlaybackDiagnosticCode.LIVE_FORMAT_LADDER_RESULT,
                engine = activeGraph?.engine,
                formatStep = inFlight.step.name,
                formatPlayed = true,
            ),
        )
    }

    /** Release, swap the URL/evidence, and start the same engine again - the shape of [recoverOnce] without a re-mint. */
    /**
     * Re-opens [base] on the same engine with [step] applied (null: as it is). A single-use link was
     * spent by the open that just failed, so it is never re-requested: after the release proof the
     * provider mints a fresh one (RECOVERY, so the one-connection spacing still applies) and the step
     * is applied to that (lab S7a-c, B297, B298).
     */
    private fun reopenForFormatLadder(
        gen: Long,
        graph: PlaybackGraph,
        engine: PlaybackEngine,
        base: ResolvedPlaybackRequest,
        step: LiveFormatStep?,
        effective: PlaybackRequirements,
        failure: PlaybackFailure,
    ) {
        val startPaused = machine.paused
        val freshLaunch = (machine.launch as? PlaybackLaunch.DeferredProvider)
            ?.takeIf { base.request.isSingleUseLink() }
        generationScope(gen).launch {
            fun endReopen() {
                if (formatLadderReopeningGeneration == gen) formatLadderReopeningGeneration = null
            }
            val release = releaseAdapterUntilComplete(gen, engine)
            if (release is PlaybackResult.Failure) {
                endReopen()
                fail(gen, release.failure)
                return@launch
            }
            val source = if (freshLaunch != null) {
                when (
                    val minted = resolveLaunch(
                        freshLaunch,
                        FailurePhase.RECOVERY,
                        ProviderResolutionContext(
                            ProviderResolutionTrigger.RECOVERY,
                            failure.toProviderResolutionFeedback(),
                        ),
                    )
                ) {
                    is PlaybackResult.Failure -> {
                        endReopen()
                        fail(gen, minted.failure)
                        return@launch
                    }
                    is PlaybackResult.Success -> minted.value
                }
            } else {
                base
            }
            val next = if (step != null) ladderResolved(step, source) else source
            val accepted = CompletableDeferred<Boolean>()
            lane.send(LaneMessage.FormatLadderReady(gen, next, accepted))
            if (!accepted.await()) {
                endReopen()
                return@launch
            }
            val attached = safeResult(FailurePhase.SURFACE_ATTACHMENT) { engine.attachSurface(gen, graph) }
            // The old engine is quiet from here; the new attempt's events are real ones.
            endReopen()
            if (attached is PlaybackResult.Failure) {
                fail(gen, attached.failure)
                return@launch
            }
            lane.send(
                LaneMessage.Reducer(PlaybackReducerInput.Event(PlaybackEvent.EngineStarting(gen))),
            )
            intentionalReleases -= engine.type
            val started = safeResult(FailurePhase.ENGINE_START) {
                val focus = ensureAudioFocus()
                if (focus is PlaybackResult.Failure) return@safeResult focus
                engine.start(
                    PlaybackEngineStart(
                        generation = gen,
                        request = next.request,
                        evidence = next.evidence,
                        graph = graph,
                        requirements = effective,
                        startPaused = startPaused,
                        startPositionMs = restorationStartPositionMs(next.request.contentType),
                        playbackRate = machine.snapshot.playbackRate,
                        restorationCheckpoint = null,
                    ),
                )
            }
            if (started is PlaybackResult.Failure) fail(gen, started.failure)
        }
    }

    private fun formatLadderReady(message: LaneMessage.FormatLadderReady) {
        if (!isCurrentGeneration(message.generation) ||
            machine.snapshot.state != PlaybackState.STARTING_PRIMARY
        ) {
            message.accepted.complete(false)
            return
        }
        resolved = GenerationValue(message.generation, message.resolved)
        machine = machine.copy(
            request = message.resolved.request,
            evidence = message.resolved.evidence,
            snapshot = machine.snapshot.copy(requestSummary = message.resolved.summary),
        )
        _snapshot.value = machine.snapshot
        message.accepted.complete(true)
    }

    private fun resolveHandoff(action: PlaybackAction.ResolveHandoffRequest) {
        generationScope(action.generation).launch {
            val result = resolveLaunch(
                action.launch,
                FailurePhase.RECOVERY,
                ProviderResolutionContext(
                    ProviderResolutionTrigger.HANDOFF,
                    action.failure.toProviderResolutionFeedback(),
                ),
            )
            lane.send(
                LaneMessage.HandoffResolutionFinished(
                    action.generation,
                    action.failedGraph,
                    action.failure,
                    result,
                ),
            )
        }
    }

    private suspend fun resolutionFinished(message: LaneMessage.ResolutionFinished) {
        if (!isCurrentGeneration(message.generation)) return
        when (val result = message.result) {
            is PlaybackResult.Success -> {
                resolved = GenerationValue(message.generation, result.value)
                diagnostics.record(
                    PlaybackDiagnosticEvent(message.generation, PlaybackDiagnosticCode.REQUEST_RESOLVED),
                )
                applyReducer(
                    PlaybackReducerInput.Event(
                        PlaybackEvent.RequestResolved(
                            message.generation,
                            result.value.summary,
                            result.value.evidence,
                            result.value.request,
                        ),
                    ),
                )
            }
            is PlaybackResult.Failure -> fail(message.generation, result.failure)
        }
    }

    private suspend fun handoffResolutionFinished(message: LaneMessage.HandoffResolutionFinished) {
        if (!isCurrentGeneration(message.generation) ||
            machine.snapshot.state != PlaybackState.SELECTING_GRAPH
        ) return
        when (val result = message.result) {
            is PlaybackResult.Success -> {
                resolved = GenerationValue(message.generation, result.value)
                applyReducer(
                    PlaybackReducerInput.Event(
                        PlaybackEvent.HandoffRequestResolved(
                            message.generation,
                            result.value.summary,
                            result.value.evidence,
                            result.value.request,
                            message.failedGraph,
                            message.failure,
                        ),
                    ),
                )
            }
            is PlaybackResult.Failure -> fail(message.generation, result.failure)
        }
    }

    private suspend fun freshResolutionReady(message: LaneMessage.FreshResolutionReady) {
        if (!isCurrentGeneration(message.generation) ||
            machine.snapshot.state !in setOf(
                PlaybackState.RECOVERING_IN_PLACE,
                PlaybackState.LIVE_RECONNECTING,
            )
        ) {
            message.accepted.complete(false)
            return
        }
        resolved = GenerationValue(message.generation, message.resolved)
        requirements = GenerationValue(message.generation, message.requirements)
        applyReducer(
            PlaybackReducerInput.Event(
                PlaybackEvent.RequestRefreshed(
                    message.generation,
                    message.resolved.summary,
                    message.resolved.evidence,
                    message.resolved.request,
                ),
            ),
        )
        message.accepted.complete(true)
    }

    private fun select(
        action: PlaybackAction,
        failedGraph: PlaybackGraph?,
        excludedEngines: Set<EngineType>,
    ) {
        val generation = action.generation
        val evidence = when (action) {
            is PlaybackAction.SelectPrimaryGraph -> action.evidence
            is PlaybackAction.SelectHandoffGraph -> machine.evidence
            else -> null
        } ?: run {
            tryFail(generation, internalFailure(FailurePhase.GRAPH_SELECTION))
            return
        }
        val profile = when (action) {
            is PlaybackAction.SelectPrimaryGraph -> action.profile
            else -> machine.snapshot.profile
        }
        val resolvedRequest = resolved.takeIf { it?.generation == generation }?.value
        if (resolvedRequest == null) {
            tryFail(generation, internalFailure(FailurePhase.GRAPH_SELECTION))
            return
        }
        val preferenceSnapshot = preferences
        val changeIdAtStart = latestRequirementsChangeId
        generationScope(generation).launch {
            val requirementResult = resolveRequirements(
                summary = resolvedRequest.summary,
                evidence = evidence,
                profile = profile,
                preferenceSnapshot = preferenceSnapshot,
                compatibilityScopeKey = resolvedRequest.compatibilityScopeKey,
                phase = FailurePhase.GRAPH_SELECTION,
            )
            val selectionResult = when (requirementResult) {
                is PlaybackResult.Success -> {
                    val candidates = safeResult(FailurePhase.GRAPH_SELECTION) {
                        graphProvider.candidates(PlaybackGraphInput(requirementResult.value, evidence))
                    }
                    SelectionResult(requirementResult.value, candidates, evidence)
                }
                is PlaybackResult.Failure -> SelectionResult(
                    requirements = null,
                    candidates = PlaybackResult.Failure(requirementResult.failure),
                    evidence = evidence,
                )
            }
            lane.send(
                LaneMessage.SelectionFinished(
                    generation,
                    failedGraph,
                    excludedEngines,
                    profile,
                    selectionResult,
                    changeIdAtStart,
                ),
            )
        }
    }

    private suspend fun resolveRequirements(
        summary: RequestSummary,
        evidence: StreamEvidence,
        profile: SessionProfile,
        preferenceSnapshot: PlaybackPreferences,
        compatibilityScopeKey: CompatibilityScopeKey?,
        phase: FailurePhase,
    ): PlaybackResult<PlaybackRequirements> {
        val environment = safeResult(phase) {
            environmentProvider.snapshot(
                PlaybackEnvironmentInput(
                    requestSummary = summary,
                    evidence = evidence,
                    profile = profile,
                    effectivePreferences = preferenceSnapshot,
                    compatibilityScopeKey = compatibilityScopeKey,
                ),
            )
        }
        if (environment is PlaybackResult.Failure) return environment
        environment as PlaybackResult.Success
        return safeResult(phase) {
            requirementsResolver.resolve(
                PlaybackRequirementsInput(
                    requestSummary = summary,
                    evidence = evidence,
                    profile = profile,
                    effectivePreferences = environment.value.effectivePreferences,
                    environment = environment.value.snapshot,
                ),
            )
        }
    }

    private suspend fun selectionFinished(message: LaneMessage.SelectionFinished) {
        if (!isCurrentGeneration(message.generation)) return
        val effective = message.result.requirements
        val candidates = message.result.candidates
        if (effective == null || candidates is PlaybackResult.Failure) {
            val failure = (candidates as PlaybackResult.Failure).failure
            fail(message.generation, failure)
            return
        }
        candidates as PlaybackResult.Success
        val selection = if (message.failedGraph == null) {
            policy.selectPrimary(
                PlaybackPolicy.SelectionInput(effective, candidates.value, evidence = message.result.evidence),
            )
        } else {
            policy.selectHandoff(
                effective,
                candidates.value,
                message.failedGraph,
                message.result.evidence,
                excludedEngines = message.excludedEngines,
            )
        }
        when (selection) {
            is PlaybackPolicy.Selection.Selected -> {
                requirements = GenerationValue(message.generation, effective)
                diagnostics.record(
                    PlaybackDiagnosticEvent(
                        generation = message.generation,
                        code = PlaybackDiagnosticCode.GRAPH_SELECTED,
                        engine = selection.graph.engine,
                        outputProfile = selection.graph.outputProfile,
                    ),
                )
                applyReducer(
                    PlaybackReducerInput.Event(
                        PlaybackEvent.GraphSelected(message.generation, selection.graph),
                    ),
                )
                if (message.changeIdAtStart != latestRequirementsChangeId) {
                    // A preferences change finished while this selection was in flight; its
                    // reducer outcome was a no-op because no graph existed yet. Re-resolve it
                    // against the just-selected graph so the change is never silently lost.
                    resolveRequirementsChange(
                        generation = message.generation,
                        targetProfile = null,
                        preferenceSnapshot = preferences,
                    )
                }
            }
            is PlaybackPolicy.Selection.Rejected -> {
                // B307: a hand-off that dead-ends after a connection failure reports that failure
                // (Retry offered), not "no compatible playback path".
                val connectionCause = if (message.failedGraph == null) null else HandoffDeadEndPolicy.connectionCause(
                    deadEnd = selection.failure,
                    handoffCauses = handoffCauses?.takeIf { it.generation == message.generation }?.value.orEmpty(),
                    lastAttemptReceivedBytes = machine.snapshot.progress.receivedBytes,
                )
                if (connectionCause != null) {
                    fail(message.generation, connectionCause)
                    return
                }
                fail(message.generation, selection.failure)
                if (message.profile == SessionProfile.FULLSCREEN) {
                    applyReducer(
                        PlaybackReducerInput.StreamAvailabilityChanged(
                            generation = message.generation,
                            availability = StreamAvailability.TerminallyUnavailable(
                                StreamUnavailableReason.NO_ELIGIBLE_GRAPH,
                                TerminalAvailabilityEvidence.ALL_ELIGIBLE_GRAPHS_EXHAUSTED,
                            ),
                            authority = TerminalAvailabilityAuthority.SESSION_POLICY,
                        ),
                    )
                }
            }
        }
    }

    private fun attachSurface(action: PlaybackAction.AttachSurface) {
        val engine = engineRegistry.engine(action.graph.engine)
        if (engine == null) {
            tryFail(action.generation, internalFailure(FailurePhase.SURFACE_ATTACHMENT))
            return
        }
        generationScope(action.generation).launch {
            // A zap keeps the previous engine warm and holding the one surface. If this channel
            // selected the other engine, that warm engine must let go first — otherwise the attach
            // "fails" in <100 ms and hands back to the warm engine on every later zap (fleet: ~40%
            // of live zaps ended on a handoff engine nobody chose).
            val warm = warmEngine
            if (warm != null) {
                if (warm != engine.type) {
                    val released = releaseAdapterUntilComplete(
                        generation = action.generation,
                        engine = engineRegistry.engine(warm),
                        engineGeneration = warmEngineGeneration,
                    )
                    if (released is PlaybackResult.Failure) {
                        lane.send(
                            LaneMessage.Reducer(
                                PlaybackReducerInput.Event(PlaybackEvent.Failed(action.generation, released.failure)),
                            ),
                        )
                        return@launch
                    }
                }
                clearWarmEngine()
            }
            when (val result = safeResult(FailurePhase.SURFACE_ATTACHMENT) {
                engine.attachSurface(action.generation, action.graph)
            }) {
                is PlaybackResult.Success -> lane.send(
                    LaneMessage.Reducer(
                        PlaybackReducerInput.Event(PlaybackEvent.SurfaceAttached(action.generation)),
                    ),
                )
                is PlaybackResult.Failure -> lane.send(
                    LaneMessage.Reducer(
                        PlaybackReducerInput.Event(PlaybackEvent.Failed(action.generation, result.failure)),
                    ),
                )
            }
        }
    }

    private fun startGraph(action: PlaybackAction.StartGraph) {
        val resolvedBefore = resolved.takeIf { it?.generation == action.generation }?.value
        val effective = requirements.takeIf { it?.generation == action.generation }?.value
        val engine = engineRegistry.engine(action.graph.engine)
        if (resolvedBefore == null || effective == null || engine == null) {
            tryFail(action.generation, internalFailure(FailurePhase.ENGINE_START))
            return
        }
        val resolvedRequest = applyRememberedFormatStep(action.generation, action.graph, resolvedBefore)
        activeGraph = action.graph
        activeGraphGeneration = action.generation
        if (engineAtStartGeneration != action.generation) {
            engineAtStartGeneration = action.generation
            engineAtStart = action.graph.engine
        }
        generationScope(action.generation).launch {
            intentionalReleases -= engine.type
            val output = requestPlaybackOutput(
                generation = action.generation,
                effective = effective,
                facts = VideoOutputFacts(),
                committed = false,
                phase = FailurePhase.ENGINE_START,
            )
            if (output is PlaybackResult.Failure) {
                fail(action.generation, output.failure)
                return@launch
            }
            lane.send(
                LaneMessage.Reducer(
                    PlaybackReducerInput.Event(PlaybackEvent.EngineStarting(action.generation)),
                ),
            )
            val result = safeResult(FailurePhase.ENGINE_START) {
                val focus = ensureAudioFocus()
                if (focus is PlaybackResult.Failure) return@safeResult focus
                engine.start(
                    PlaybackEngineStart(
                        generation = action.generation,
                        request = resolvedRequest.request,
                        evidence = resolvedRequest.evidence,
                        graph = action.graph,
                        requirements = effective,
                        startPaused = action.startPaused,
                        startPositionMs = restorationStartPositionMs(resolvedRequest.request.contentType),
                        playbackRate = machine.snapshot.playbackRate,
                        restorationCheckpoint = if (resolvedRequest.request.contentType == ContentType.VOD) {
                            machine.snapshot.vodCheckpoint(effective.subtitleDelayMs)
                        } else {
                            null
                        },
                    ),
                )
            }
            if (result is PlaybackResult.Failure) fail(action.generation, result.failure)
        }
    }

    private fun setPaused(action: PlaybackAction.SetPaused) {
        val engine = activeGraph?.let { engineRegistry.engine(it.engine) } ?: return
        generationScope(action.generation).launch {
            val result = safeResult(FailurePhase.PLAYBACK) {
                engine.setPaused(action.generation, action.paused)
            }
            if (result is PlaybackResult.Failure) fail(action.generation, result.failure)
        }
    }

    private fun seekTo(action: PlaybackAction.SeekTo) = engineControl(action.generation) { engine ->
        engine.seekTo(action.generation, action.positionMs)
    }

    private fun setPlaybackRate(action: PlaybackAction.SetPlaybackRate) =
        engineControl(action.generation) { engine ->
            engine.setPlaybackRate(action.generation, action.rate)
        }

    private fun selectAudioTrack(action: PlaybackAction.SelectAudioTrack) =
        engineControl(action.generation) { engine ->
            engine.selectAudioTrack(action.generation, action.trackId)
        }

    private fun selectSubtitleTrack(action: PlaybackAction.SelectSubtitleTrack) =
        engineControl(action.generation) { engine ->
            engine.selectSubtitleTrack(action.generation, action.trackId)
        }

    private fun setSubtitlesEnabled(action: PlaybackAction.SetSubtitlesEnabled) =
        engineControl(action.generation) { engine ->
            engine.setSubtitlesEnabled(action.generation, action.enabled)
        }

    private fun attachExternalSubtitle(action: PlaybackAction.AttachExternalSubtitle) =
        engineControl(action.generation) { engine ->
            engine.attachExternalSubtitle(action.generation, action.subtitleId)
        }

    private fun engineControl(
        generation: Long,
        operation: suspend (PlaybackEngine) -> PlaybackResult<Unit>,
    ) {
        val engine = activeGraph?.let { engineRegistry.engine(it.engine) } ?: return
        generationScope(generation).launch {
            val result = safeResult(FailurePhase.PLAYBACK) { operation(engine) }
            val input = when (result) {
                is PlaybackResult.Success -> PlaybackReducerInput.ControlApplied(generation)
                is PlaybackResult.Failure -> {
                    diagnostics.record(
                        PlaybackDiagnosticEvent(
                            generation = generation,
                            code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                            engine = engine.type,
                            failure = result.failure,
                        ),
                    )
                    PlaybackReducerInput.ControlRejected(generation, result.failure)
                }
            }
            lane.send(LaneMessage.Reducer(input))
        }
    }

    private fun resolveRequirementsChange(
        generation: Long,
        previousProfile: SessionProfile? = null,
        targetProfile: SessionProfile?,
        preferenceSnapshot: PlaybackPreferences,
    ) {
        val resolvedRequest = resolved.takeIf { it?.generation == generation }?.value ?: return
        val evidence = machine.evidence ?: return
        val previous = requirements.takeIf { it?.generation == generation }?.value
        val profile = targetProfile ?: machine.snapshot.profile
        val changeId = ++latestRequirementsChangeId
        generationScope(generation).launch {
            val result = resolveRequirements(
                summary = resolvedRequest.summary,
                evidence = evidence,
                profile = profile,
                preferenceSnapshot = preferenceSnapshot,
                compatibilityScopeKey = resolvedRequest.compatibilityScopeKey,
                phase = FailurePhase.PLAYBACK,
            )
            lane.send(
                LaneMessage.RequirementsChangeFinished(
                    changeId = changeId,
                    generation = generation,
                    previousProfile = previousProfile,
                    targetProfile = targetProfile,
                    previous = previous,
                    result = result,
                ),
            )
        }
    }

    private suspend fun requirementsChangeFinished(message: LaneMessage.RequirementsChangeFinished) {
        if (message.changeId != latestRequirementsChangeId || !isCurrentGeneration(message.generation)) return
        when (val result = message.result) {
            is PlaybackResult.Failure -> {
                diagnostics.record(
                    PlaybackDiagnosticEvent(
                        generation = message.generation,
                        code = PlaybackDiagnosticCode.REQUIREMENTS_CHANGE_REJECTED,
                        failure = result.failure,
                    ),
                )
                applyReducer(
                    PlaybackReducerInput.RequirementsChangeRejected(
                        generation = message.generation,
                        previousProfile = message.previous?.profile ?: message.previousProfile,
                    ),
                )
            }
            is PlaybackResult.Success -> {
                if (message.previous == result.value) {
                    requirements = GenerationValue(message.generation, result.value)
                    return
                }
                val diff = message.previous?.let {
                    PlaybackRequirementsDiffClassifier.classify(it, result.value)
                }
                val impact = diff?.impact ?: ChangeImpact.RESELECT_GRAPH
                // Field debugging of "why did the promote rebuild?" needs the classification, not
                // just the barrier it caused; enums only, so it crosses the diagnostics boundary.
                diagnostics.record(
                    PlaybackDiagnosticEvent(
                        generation = message.generation,
                        code = PlaybackDiagnosticCode.REQUIREMENTS_CHANGE_RESOLVED,
                        changeImpact = impact,
                        changedFields = diff?.changedFields,
                    ),
                )
                // Rebuild uses this exact coherent snapshot after its release barrier. Reselection
                // will refresh it as part of selecting the new graph.
                requirements = GenerationValue(message.generation, result.value)
                applyReducer(
                    PlaybackReducerInput.RequirementsChangeResolved(
                        changeId = message.changeId,
                        generation = message.generation,
                        previousProfile = message.previousProfile,
                        targetProfile = message.targetProfile,
                        requirements = result.value,
                        impact = impact,
                    ),
                )
            }
        }
    }

    private fun applyRequirements(action: PlaybackAction.ApplyRequirementsInPlace) {
        val graph = activeGraph ?: return
        val engine = engineRegistry.engine(graph.engine) ?: return
        val previousApply = requirementsApplyJob
        requirementsApplyJob = generationScope(action.generation).launch {
            previousApply?.cancelAndJoin()
            if (action.changeId != latestRequirementsChangeId) return@launch
            val output = requestPlaybackOutput(
                generation = action.generation,
                effective = action.requirements,
                facts = machine.snapshot.videoOutputFacts,
                committed = machine.snapshot.progress.renderedVideoFrame,
                phase = FailurePhase.PLAYBACK,
            )
            if (output is PlaybackResult.Failure) {
                fail(action.generation, output.failure)
                return@launch
            }
            if (action.changeId != latestRequirementsChangeId) return@launch
            val engineResult = safeResult(FailurePhase.PLAYBACK) {
                engine.applyRequirements(action.generation, action.requirements)
            }
            lane.send(
                LaneMessage.RequirementsApplied(
                    action.generation,
                    action.changeId,
                    action.requirements,
                    engineResult,
                ),
            )
        }
    }

    private suspend fun requirementsApplied(message: LaneMessage.RequirementsApplied) {
        if (!isCurrentGeneration(message.generation) || message.changeId != latestRequirementsChangeId) return
        when (val result = message.result) {
            is PlaybackResult.Success -> requirements = GenerationValue(message.generation, message.requirements)
            is PlaybackResult.Failure -> fail(message.generation, result.failure)
        }
    }

    private fun applyPlaybackOutput(action: PlaybackAction.ApplyPlaybackOutput) {
        val effective = requirements.takeIf { it?.generation == action.generation }?.value ?: return
        generationScope(action.generation).launch {
            val output = requestPlaybackOutput(
                generation = action.generation,
                effective = effective,
                facts = action.facts,
                committed = true,
                phase = FailurePhase.PLAYBACK,
            )
            if (output is PlaybackResult.Failure) fail(action.generation, output.failure)
        }
    }

    private suspend fun requestPlaybackOutput(
        generation: Long,
        effective: PlaybackRequirements,
        facts: VideoOutputFacts,
        committed: Boolean,
        phase: FailurePhase,
    ): PlaybackResult<PlaybackOutputApplication> {
        val request = PlaybackOutputRequest(generation, effective, facts, committed, hold = outputHold(generation))
        val result = outputMutex.withLock {
            safeResult(phase) { outputController.apply(request) }
        }
        if (result is PlaybackResult.Success) {
            if (result.value.status in NONFATAL_OUTPUT_STATUSES) {
                diagnostics.record(
                    PlaybackDiagnosticEvent(
                        generation = generation,
                        code = PlaybackDiagnosticCode.PLAYBACK_OUTPUT_NONFATAL,
                        outputStatus = result.value.status,
                    ),
                )
            }
            lane.send(
                LaneMessage.Reducer(
                    PlaybackReducerInput.PlaybackOutputApplied(request, result.value),
                ),
            )
        }
        return result
    }

    /** Keeps the engine still while the display switches; the viewer's own pause is respected on release. */
    private fun outputHold(generation: Long) = object : PlaybackOutputHold {
        private fun engineOrNull() =
            if (activeGraphGeneration == generation) activeGraph?.let { engineRegistry.engine(it.engine) } else null

        override suspend fun begin() {
            displaySwitchHoldActive = true
            val engine = engineOrNull() ?: return
            safeResult(FailurePhase.PLAYBACK) { engine.setPaused(generation, true) }
        }

        override suspend fun end() {
            displaySwitchHoldActive = false
            displaySwitchHoldEndedAtMs = clock.nowEpochMs()
            val engine = engineOrNull() ?: return
            if (machine.paused || pausedByAudioFocus) return
            safeResult(FailurePhase.PLAYBACK) { engine.setPaused(generation, false) }
        }
    }

    private fun releaseActiveWork(action: PlaybackAction.ReleaseActiveWork) {
        cancelWatchdog()
        cancelStageDeadline()
        val workToCancel = generationJob
        workToCancel?.cancel()
        generationJob = null
        reconnectJob = null
        requirementsApplyJob = null
        diagnostics.record(
            PlaybackDiagnosticEvent(
                action.generation,
                PlaybackDiagnosticCode.RELEASE_BARRIER_STARTED,
                releaseReason = action.reason,
            ),
        )
        val graph = activeGraph ?: machine.graphBeforeRelease
        val releasedGraphGeneration = activeGraphGeneration
        val engine = graph?.let { engineRegistry.engine(it.engine) }
        scope.launch {
            workToCancel?.cancelAndJoin()
            val releaseResult = if (action.reason == ActiveWorkReleaseReason.REPLACE_REQUEST) {
                var abandoned = false
                releaseSourceUntilComplete(
                    generation = action.generation,
                    engine = engine,
                    engineGeneration = releasedGraphGeneration,
                    onAbandoned = { abandoned = true },
                ).also { result ->
                    // The player and its surface stay warm for the next channel — unless the player
                    // was abandoned, in which case the engine is idle and nothing is warm.
                    if (result is PlaybackResult.Success && engine != null && !abandoned) {
                        warmEngine = engine.type
                        warmEngineGeneration = releasedGraphGeneration
                    }
                }
            } else {
                releaseAdapterUntilComplete(
                    generation = action.generation,
                    engine = engine,
                    engineGeneration = releasedGraphGeneration,
                ).also { if (engine?.type == warmEngine) clearWarmEngine() }
            }
            if (releaseResult is PlaybackResult.Failure) {
                lane.send(
                    LaneMessage.BarrierFinished(
                        action.releaseEpoch,
                        action.reason,
                        releaseResult.failure,
                    ),
                )
                return@launch
            }
            val outputResult = outputMutex.withLock {
                safeResult(FailurePhase.RELEASE) {
                    outputController.reset(releasedGraphGeneration, action.reason)
                }
            }
            if (outputResult is PlaybackResult.Failure) {
                diagnostics.record(
                    PlaybackDiagnosticEvent(
                        generation = action.generation,
                        code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                        failure = outputResult.failure,
                    ),
                )
            }
            lane.send(
                LaneMessage.BarrierFinished(
                    action.releaseEpoch,
                    action.reason,
                    failure = null,
                ),
            )
        }
    }

    private suspend fun barrierFinished(message: LaneMessage.BarrierFinished) {
        if (machine.activeReleaseEpoch != message.releaseEpoch) return
        if (message.failure != null) {
            diagnostics.record(
                PlaybackDiagnosticEvent(
                    generation = machine.snapshot.generation,
                    code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                    failure = message.failure,
                ),
            )
            applyReducer(
                PlaybackReducerInput.BarrierFailed(message.releaseEpoch, message.failure),
            )
            return
        }
        activeGraph = null
        activeGraphGeneration = null
            if (message.reason in setOf(
                ActiveWorkReleaseReason.STOP,
                ActiveWorkReleaseReason.REPLACE_REQUEST,
                ActiveWorkReleaseReason.COMPLETED,
                ActiveWorkReleaseReason.FAILURE,
            )
        ) {
            resolved = null
            requirements = null
        }
        if (message.reason != ActiveWorkReleaseReason.REPLACE_REQUEST && audioFocusOwned) {
            safeResult(FailurePhase.RELEASE) { audioFocus.abandon() }
            audioFocusOwned = false
            pausedByAudioFocus = false
        }
        diagnostics.record(
            PlaybackDiagnosticEvent(
                machine.snapshot.generation,
                PlaybackDiagnosticCode.RELEASE_BARRIER_COMPLETED,
            ),
        )
        applyReducer(PlaybackReducerInput.BarrierCompleted(message.releaseEpoch))
    }

    private fun recoverOnce(action: PlaybackAction.RecoverInPlace) {
        val graph = activeGraph ?: return
        val engine = engineRegistry.engine(graph.engine) ?: return
        val original = machine.launch ?: return
        val cachedResolved = resolved.takeIf { it?.generation == action.generation }?.value
        val cachedEffective = requirements.takeIf { it?.generation == action.generation }?.value ?: return
        val profileSnapshot = machine.snapshot.profile
        val preferenceSnapshot = preferences
        val startPaused = machine.paused
        generationScope(action.generation).launch {
            val release = releaseAdapterUntilComplete(action.generation, engine)
            if (release is PlaybackResult.Failure) {
                recoveryFailed(action.generation, release.failure)
                return@launch
            }
            // Deferred links are resolved after every release even when the triggering failure did
            // not explicitly demand freshness: Stalker/create-link and catch-up URLs may be
            // single-use, so reopening the cached concrete URL would violate the provider contract.
            val needsFreshResolution =
                action.freshRequestRequired || original is PlaybackLaunch.DeferredProvider
            val resolvedRequest = if (needsFreshResolution) {
                when (val result = resolveLaunch(
                    original,
                    FailurePhase.RECOVERY,
                    ProviderResolutionContext(
                        ProviderResolutionTrigger.RECOVERY,
                        action.failure.toProviderResolutionFeedback(),
                    ),
                )) {
                    is PlaybackResult.Success -> result.value
                    is PlaybackResult.Failure -> {
                        recoveryFailed(action.generation, result.failure)
                        return@launch
                    }
                }
            } else {
                cachedResolved ?: return@launch
            }
            val effective = if (needsFreshResolution) {
                when (val result = resolveRequirements(
                    resolvedRequest.summary,
                    resolvedRequest.evidence,
                    profileSnapshot,
                    preferenceSnapshot,
                    resolvedRequest.compatibilityScopeKey,
                    FailurePhase.RECOVERY,
                )) {
                    is PlaybackResult.Success -> result.value
                    is PlaybackResult.Failure -> {
                        recoveryFailed(action.generation, result.failure)
                        return@launch
                    }
                }
            } else {
                cachedEffective
            }
            if (needsFreshResolution &&
                !commitFreshResolution(action.generation, resolvedRequest, effective)
            ) return@launch
            val outcome = async(start = CoroutineStart.UNDISPATCHED) {
                awaitReconnectOutcome(action.generation)
            }
            val attached = safeResult(FailurePhase.RECOVERY) {
                engine.attachSurface(action.generation, graph)
            }
            if (attached is PlaybackResult.Failure) {
                outcome.cancel()
                recoveryFailed(action.generation, attached.failure)
                return@launch
            }
            lane.send(
                LaneMessage.Reducer(
                    PlaybackReducerInput.Event(PlaybackEvent.EngineStarting(action.generation)),
                ),
            )
            intentionalReleases -= engine.type
            val started = safeResult(FailurePhase.RECOVERY) {
                val focus = ensureAudioFocus()
                if (focus is PlaybackResult.Failure) return@safeResult focus
                engine.start(
                    PlaybackEngineStart(
                        generation = action.generation,
                        request = resolvedRequest.request,
                        evidence = resolvedRequest.evidence,
                        graph = graph,
                        requirements = effective,
                        startPaused = startPaused,
                        startPositionMs = restorationStartPositionMs(resolvedRequest.request.contentType),
                        playbackRate = machine.snapshot.playbackRate,
                        restorationCheckpoint = if (resolvedRequest.request.contentType == ContentType.VOD) {
                            machine.snapshot.vodCheckpoint(effective.subtitleDelayMs)
                        } else {
                            null
                        },
                    ),
                )
            }
            if (started is PlaybackResult.Failure) {
                outcome.cancel()
                recoveryFailed(action.generation, started.failure)
                return@launch
            }
            when (val event = outcome.await()) {
                is PlaybackEvent.Failed -> recoveryFailed(action.generation, event.failure)
                is PlaybackEvent.PlaybackEnded -> recoveryFailed(
                    action.generation,
                    internalFailure(FailurePhase.RECOVERY),
                )
                else -> Unit
            }
        }
    }

    private fun startLiveReconnectLoop(action: PlaybackAction.StartLiveReconnectLoop) {
        if (reconnectJob?.isActive == true) return
        val graph = activeGraph ?: return
        val engine = engineRegistry.engine(graph.engine) ?: return
        val original = machine.launch ?: return
        val profileSnapshot = machine.snapshot.profile
        val preferenceSnapshot = preferences
        val openingFailure = machine.snapshot.failure
        var reconnectFeedback = openingFailure?.toProviderResolutionFeedback()
        reconnectJob = generationScope(action.generation).launch {
            // A reconnect that "succeeded" but never played is still the same incident.
            var attempt = unprovenReconnectAttempts
            // What refused the latest attempt: the next re-mint is told (a 401 at open switches the
            // Stalker stream identity), and an exhausted budget reports a provider refusal as such.
            var lastAttemptFailure: PlaybackFailure? = openingFailure
            while (
                currentCoroutineContext().isActive &&
                isCurrentReconnect(action.generation)
            ) {
                clock.delayMs(policy.liveReconnectDelayMs(attempt))
                if (!isCurrentReconnect(action.generation)) return@launch
                if (!_surfaceAvailable.value) {
                    clock.delayMs(SURFACE_RECHECK_MS)
                    continue
                }
                val now = clock.nowEpochMs()
                // Pressure is handed back only by real playback (trackReconnectProof) or a passed
                // probation, never by wall time since a first frame.
                val windowStart = policy.liveReconnectWindowStart(now)
                while (liveReconnectAttempts.firstOrNull()?.let { it < windowStart } == true) {
                    liveReconnectAttempts.removeFirst()
                }
                if (!policy.liveReconnectAllowed(attempt, liveReconnectAttempts, now, lastAttemptFailure)) {
                    liveReconnectEscalated(
                        action.generation,
                        policy.liveReconnectExhaustedFailure(lastAttemptFailure, failedEngine = graph.engine),
                    )
                    return@launch
                }
                liveReconnectAttempts.addLast(now)
                lane.send(
                    LaneMessage.Reducer(
                        PlaybackReducerInput.LiveReconnectAttemptStarted(
                            generation = action.generation,
                            attempt = attempt + 1,
                            maxAttempts = policy.liveReconnectBudget(lastAttemptFailure),
                            cause = lastAttemptFailure,
                        ),
                    ),
                )
                diagnostics.record(
                    PlaybackDiagnosticEvent(
                        generation = action.generation,
                        code = PlaybackDiagnosticCode.LIVE_RECONNECT_ATTEMPT,
                        engine = graph.engine,
                        attempt = attempt,
                    ),
                )
                val release = releaseAdapterUntilComplete(action.generation, engine)
                if (release is PlaybackResult.Failure) {
                    liveReconnectEscalated(action.generation, release.failure)
                    return@launch
                }
                if (!isCurrentReconnect(action.generation)) return@launch

                // Always ask the resolver again. Static URLs may be returned unchanged; provider
                // adapters can mint a fresh single-use link only after the prior connection closes.
                val resolvedRequest = when (val result = resolveLaunch(
                    original,
                    FailurePhase.RECOVERY,
                    ProviderResolutionContext(
                        ProviderResolutionTrigger.RECOVERY,
                        reconnectFeedback,
                    ),
                )) {
                    is PlaybackResult.Success -> result.value
                    is PlaybackResult.Failure -> {
                        if (result.failure.shouldEscalateLiveReconnect()) {
                            liveReconnectEscalated(action.generation, result.failure)
                            return@launch
                        }
                        attempt++
                        continue
                    }
                }
                val effective = when (val result = resolveRequirements(
                    summary = resolvedRequest.summary,
                    evidence = resolvedRequest.evidence,
                    profile = profileSnapshot,
                    preferenceSnapshot = preferenceSnapshot,
                    compatibilityScopeKey = resolvedRequest.compatibilityScopeKey,
                    phase = FailurePhase.RECOVERY,
                )) {
                    is PlaybackResult.Success -> result.value
                    is PlaybackResult.Failure -> {
                        if (result.failure.shouldEscalateLiveReconnect()) {
                            liveReconnectEscalated(action.generation, result.failure)
                            return@launch
                        }
                        attempt++
                        continue
                    }
                }
                if (!commitFreshResolution(action.generation, resolvedRequest, effective)) {
                    return@launch
                }
                val outcome = async(start = CoroutineStart.UNDISPATCHED) {
                    awaitReconnectOutcome(action.generation)
                }
                intentionalReleases -= engine.type
                val attached = safeResult(FailurePhase.RECOVERY) {
                    engine.attachSurface(action.generation, graph)
                }
                if (attached is PlaybackResult.Failure) {
                    outcome.cancel()
                    if (attached.failure.shouldEscalateLiveReconnect()) {
                        liveReconnectEscalated(action.generation, attached.failure)
                        return@launch
                    }
                    attempt++
                    continue
                }
                val output = requestPlaybackOutput(
                    generation = action.generation,
                    effective = effective,
                    facts = VideoOutputFacts(),
                    committed = false,
                    phase = FailurePhase.RECOVERY,
                )
                if (output is PlaybackResult.Failure) {
                    outcome.cancel()
                    if (output.failure.shouldEscalateLiveReconnect()) {
                        liveReconnectEscalated(action.generation, output.failure)
                        return@launch
                    }
                    attempt++
                    continue
                }
                // Reconnect is another engine startup attempt. Publish the same phase boundary as
                // primary startup so byte/track/decoder/first-frame watchdogs are armed.
                lane.send(
                    LaneMessage.Reducer(
                        PlaybackReducerInput.Event(PlaybackEvent.EngineStarting(action.generation)),
                    ),
                )
                val started = safeResult(FailurePhase.RECOVERY) {
                    val focus = ensureAudioFocus()
                    if (focus is PlaybackResult.Failure) return@safeResult focus
                    engine.start(
                        PlaybackEngineStart(
                            generation = action.generation,
                            request = resolvedRequest.request,
                            evidence = resolvedRequest.evidence,
                            graph = graph,
                            requirements = effective,
                            // A pause issued while reconnecting must survive the reconnect —
                            // recoverOnce honors machine.paused the same way.
                            startPaused = machine.paused,
                        ),
                    )
                }
                if (started is PlaybackResult.Failure) {
                    outcome.cancel()
                    if (started.failure.shouldEscalateLiveReconnect()) {
                        liveReconnectEscalated(action.generation, started.failure)
                        return@launch
                    }
                    attempt++
                    continue
                }
                when (val event = outcome.await()) {
                    is PlaybackEvent.FirstAudio,
                    is PlaybackEvent.FirstVideoFrame,
                    -> {
                        diagnostics.record(
                            PlaybackDiagnosticEvent(
                                generation = action.generation,
                                code = PlaybackDiagnosticCode.LIVE_RECONNECT_SUCCEEDED,
                                engine = graph.engine,
                                attempt = attempt,
                            ),
                        )
                        // Not proven yet: it counts until the stream actually plays.
                        unprovenReconnectAttempts = attempt + 1
                        return@launch
                    }
                    is PlaybackEvent.Failed -> {
                        if (event.failure.shouldEscalateLiveReconnect()) {
                            liveReconnectEscalated(action.generation, event.failure)
                            return@launch
                        }
                        lastAttemptFailure = event.failure
                        reconnectFeedback = event.failure.toProviderResolutionFeedback()
                        attempt++
                        // The shared event reaches this waiter before the general engine collector
                        // necessarily queues the same fact. Cross an acknowledged actor boundary
                        // before deciding whether another attempt is still authorized.
                        val accepted = CompletableDeferred<Unit>()
                        lane.send(LaneMessage.ReconnectFailureObserved(event, accepted))
                        accepted.await()
                    }
                    else -> attempt++
                }
            }
        }
    }

    private fun clearWarmEngine() {
        warmEngine = null
        warmEngineGeneration = null
    }

    private suspend fun releaseAdapterUntilComplete(
        generation: Long,
        engine: PlaybackEngine?,
        engineGeneration: Long? = activeGraphGeneration,
    ): PlaybackResult<Unit> {
        if (engine == null) return PlaybackResult.Success(Unit)
        // A replacement action already owns the next session generation, while the adapter still
        // owns the graph generation being torn down. Adapter generation checks must receive that
        // old owner; using the replacement generation makes both graceful release and hard abort
        // reject as stale and leaves the decoder/surface wedged.
        val adapterGeneration = engineGeneration ?: generation
        intentionalReleases[engine.type] = setOfNotNull(generation, engineGeneration)
        val graceful = withTimeoutOrNull(releaseTimeoutMs) {
            safeResult(FailurePhase.RELEASE) { engine.release(adapterGeneration) }
        }
        if (graceful is PlaybackResult.Success) {
            connectionEndedAtEpochMs = clock.nowEpochMs()
            return graceful
        }
        // Read before anything else touches the engine: a stuck release is still in its step.
        val stuckStep = engine.releaseStepName()
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = generation,
                code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                engine = engine.type,
                failure = graceful?.failureOrNull() ?: releaseFailure(),
                releaseStep = stuckStep,
            ),
        )

        val abort = withTimeoutOrNull(releaseTimeoutMs) {
            safeResult(FailurePhase.RELEASE) { engine.hardAbort(adapterGeneration) }
        }
        if (abort is PlaybackResult.Success) {
            connectionEndedAtEpochMs = clock.nowEpochMs()
            return abort
        }
        val abortStep = engine.releaseStepName() ?: stuckStep
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = generation,
                code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                engine = engine.type,
                failure = abort?.failureOrNull() ?: releaseFailure(),
                releaseStep = abortStep,
            ),
        )
        // The adapter-specific cause is diagnostic evidence. At the session boundary, the only
        // safe semantic is that resource ownership could not be proven ended. It is fatal and can
        // never authorize a handoff, reconnect, or second provider request.
        //
        // One deliberate, owner-approved exception per process (AbandonedPlayerBudget): drop the
        // stuck player and let a fresh one start. The fail-closed rule is relaxed here; the
        // trade-off is that the provider may briefly see a second connection while the abandoned
        // player's socket winds down. A second stuck shutdown stays fatal.
        return abandonOrFail(generation, engine, adapterGeneration, abortStep).also {
            // The abandoned player's socket may still be winding down: space the next mint from now.
            if (it is PlaybackResult.Success) connectionEndedAtEpochMs = clock.nowEpochMs()
        }
    }

    /** Applies the once-per-process abandon after both shutdown attempts failed. */
    private suspend fun abandonOrFail(
        generation: Long,
        engine: PlaybackEngine,
        adapterGeneration: Long,
        step: String?,
        onAbandoned: () -> Unit = {},
    ): PlaybackResult<Unit> {
        if (!abandonedPlayerBudget.tryConsume()) return PlaybackResult.Failure(releaseFailure())
        val abandoned = withTimeoutOrNull(ABANDON_TIMEOUT_MS) {
            safeResult(FailurePhase.RELEASE) { engine.abandon(adapterGeneration) }
        }
        if (abandoned !is PlaybackResult.Success) {
            diagnostics.record(
                PlaybackDiagnosticEvent(
                    generation = generation,
                    code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                    engine = engine.type,
                    failure = abandoned?.failureOrNull() ?: releaseFailure(),
                    releaseStep = step,
                ),
            )
            return PlaybackResult.Failure(releaseFailure())
        }
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = generation,
                code = PlaybackDiagnosticCode.ADAPTER_ABANDONED_AFTER_RELEASE_FAILURE,
                engine = engine.type,
                releaseStep = step,
            ),
        )
        // The engine holds nothing now, exactly as after a successful full release.
        if (warmEngine == engine.type) clearWarmEngine()
        onAbandoned()
        return PlaybackResult.Success(Unit)
    }

    private suspend fun releaseSourceUntilComplete(
        generation: Long,
        engine: PlaybackEngine?,
        engineGeneration: Long?,
        onAbandoned: () -> Unit = {},
    ): PlaybackResult<Unit> {
        if (engine == null) return PlaybackResult.Success(Unit)
        val adapterGeneration = engineGeneration ?: generation
        intentionalReleases[engine.type] = setOfNotNull(generation, engineGeneration)
        val stopped = withTimeoutOrNull(releaseTimeoutMs) {
            safeResult(FailurePhase.RELEASE) { engine.releaseSource(adapterGeneration) }
        }
        if (stopped is PlaybackResult.Success) return stopped

        val stuckStep = engine.releaseStepName()
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = generation,
                code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                engine = engine.type,
                failure = stopped?.failureOrNull() ?: releaseFailure(),
                releaseStep = stuckStep,
            ),
        )
        // A source-stop failure cannot authorize another provider connection. Destroy the retained
        // core independently and proceed only if that stronger barrier proves ownership ended.
        val abort = withTimeoutOrNull(releaseTimeoutMs) {
            safeResult(FailurePhase.RELEASE) { engine.hardAbort(adapterGeneration) }
        }
        if (abort is PlaybackResult.Success) return abort
        val abortStep = engine.releaseStepName() ?: stuckStep
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = generation,
                code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                engine = engine.type,
                failure = abort?.failureOrNull() ?: releaseFailure(),
                releaseStep = abortStep,
            ),
        )
        // Same once-per-process relaxation of the fail-closed rule as the full release (see
        // releaseAdapterUntilComplete); an abandoned engine is idle, so it is not left warm.
        return abandonOrFail(generation, engine, adapterGeneration, abortStep, onAbandoned)
    }

    /**
     * Reconciles one generation/attempt-bound watchdog from immutable facts after every reducer
     * input. Timer and metric completions return through [lane] before they can cause an action.
     */
    private fun reconcileWatchdog() {
        if (!policy.watchdogEnabled()) {
            cancelWatchdog()
            return
        }
        val desired = desiredWatchdogPhase() ?: run {
            cancelWatchdog()
            return
        }
        if (policy.isLiveStartupPhase(desired) &&
            machine.request?.contentType == ContentType.LIVE &&
            startupBudgetExpiredAttempt == engineAttempt
        ) {
            // The one startup budget of this attempt is spent and was reported; a reconnect starts a
            // new attempt (new budget). Re-arming a minimal phase here made NO_PROGRESS fire every second.
            cancelWatchdog()
            return
        }
        val current = watchdogArm
        if (
            current?.generation == machine.snapshot.generation &&
            current.attempt == engineAttempt &&
            current.phase == desired
        ) {
            return
        }
        cancelWatchdog()
        check(nextWatchdogToken < Long.MAX_VALUE) { "Playback watchdog token exhausted" }
        val arm = WatchdogArm(
            token = nextWatchdogToken++,
            generation = machine.snapshot.generation,
            attempt = engineAttempt,
            phase = desired,
        )
        watchdogArm = arm
        watchdogJob = if (desired == PlaybackPolicy.WatchdogPhase.RUNTIME_VIDEO_PROGRESS) {
            startRuntimeWindow(arm)
        } else {
            generationScope(arm.generation).launch {
                val request = resolved.takeIf { it?.generation == arm.generation }?.value?.request
                    ?: return@launch
                clock.delayMs(
                    policy.watchdogDelayMs(
                        desired,
                        request.contentType,
                        request.network,
                        machine.snapshot.tracks.videoDimensions,
                        requirements.takeIf { it?.generation == arm.generation }?.value?.customBuffer,
                        (clock.nowEpochMs() - engineAttemptStartedAtEpochMs).coerceAtLeast(0L),
                    ),
                )
                lane.send(
                    LaneMessage.WatchdogExpired(
                        token = arm.token,
                        generation = arm.generation,
                        attempt = arm.attempt,
                        phase = arm.phase,
                    ),
                )
            }
        }
    }

    private fun desiredWatchdogPhase(): PlaybackPolicy.WatchdogPhase? {
        val snapshot = machine.snapshot
        if (
            snapshot.state == PlaybackState.ATTACHING_SURFACE &&
            machine.sessionActive &&
            machine.lifecycleActive
        ) {
            return PlaybackPolicy.WatchdogPhase.WAITING_FOR_SURFACE
        }
        if (
            engineAttemptGeneration != snapshot.generation ||
            !machine.sessionActive ||
            !machine.lifecycleActive ||
            activeGraphGeneration != snapshot.generation
        ) {
            return null
        }
        return when (snapshot.state) {
            PlaybackState.STARTING_PRIMARY,
            PlaybackState.LIVE_RECONNECTING,
            -> when {
                !snapshot.progress.receivedBytes -> PlaybackPolicy.WatchdogPhase.FIRST_MEDIA_BYTE
                !snapshot.progress.discoveredTracks -> PlaybackPolicy.WatchdogPhase.BYTES_TO_TRACKS
                snapshot.tracks.hasVideoTrack &&
                    !(snapshot.progress.decoderReady || snapshot.progress.rendererReady) -> {
                    PlaybackPolicy.WatchdogPhase.VIDEO_TRACKS_TO_READY
                }
                snapshot.tracks.hasVideoTrack &&
                    !machine.paused &&
                    !snapshot.progress.renderedVideoFrame &&
                    (snapshot.progress.decoderReady || snapshot.progress.rendererReady) -> {
                    PlaybackPolicy.WatchdogPhase.READY_TO_FIRST_VIDEO_FRAME
                }
                else -> null
            }
            PlaybackState.DEGRADED -> if (
                machine.request?.contentType == ContentType.LIVE &&
                snapshot.isBuffering && snapshot.playWhenReady && !machine.paused
            ) {
                PlaybackPolicy.WatchdogPhase.LIVE_REBUFFER
            } else {
                null
            }
            PlaybackState.PLAYING -> if (
                !machine.paused &&
                !snapshot.isBuffering &&
                snapshot.progress.discoveredTracks &&
                snapshot.tracks.hasVideoTrack &&
                snapshot.progress.renderedVideoFrame &&
                runtimeMetricsUnavailableAttempt != engineAttempt
            ) {
                PlaybackPolicy.WatchdogPhase.RUNTIME_VIDEO_PROGRESS
            } else {
                null
            }
            else -> null
        }
    }

    private fun startRuntimeWindow(arm: WatchdogArm): Job {
        val engine = activeGraph?.let { engineRegistry.engine(it.engine) }
        return generationScope(arm.generation).launch {
            val before = engine?.let { metricsSnapshot(it, arm.generation) }
            val request = resolved.takeIf { it?.generation == arm.generation }?.value?.request
                ?: return@launch
            clock.delayMs(
                policy.watchdogDelayMs(
                    PlaybackPolicy.WatchdogPhase.RUNTIME_VIDEO_PROGRESS,
                    request.contentType,
                    request.network,
                ),
            )
            val after = engine?.let { metricsSnapshot(it, arm.generation) }
            lane.send(
                LaneMessage.RuntimeWindowFinished(
                    token = arm.token,
                    generation = arm.generation,
                    attempt = arm.attempt,
                    before = before,
                    after = after,
                ),
            )
        }
    }

    private suspend fun metricsSnapshot(
        engine: PlaybackEngine,
        generation: Long,
    ): PlaybackEngineMetricsSnapshot? = try {
        when (val result = engine.snapshotMetrics(generation)) {
            is PlaybackResult.Success -> result.value.takeIf { it.generation == generation }
            is PlaybackResult.Failure -> null
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun watchdogExpired(message: LaneMessage.WatchdogExpired) {
        val arm = watchdogArm
        if (
            arm?.token != message.token ||
            arm.generation != message.generation ||
            arm.attempt != message.attempt ||
            arm.phase != message.phase ||
            desiredWatchdogPhase() != message.phase
        ) {
            return
        }
        watchdogArm = null
        watchdogJob = null
        if (message.phase == PlaybackPolicy.WatchdogPhase.LIVE_REBUFFER && displaySwitchWindowIgnored(0L)) {
            // Fork (B316): a rebuffer inside a display re-sync is not the provider's fault; look again.
            reconcileWatchdog()
            return
        }
        if (policy.isLiveStartupPhase(message.phase)) startupBudgetExpiredAttempt = message.attempt
        emitWatchdogFailure(message.generation, message.phase)
    }

    private suspend fun runtimeWindowFinished(message: LaneMessage.RuntimeWindowFinished) {
        val arm = watchdogArm
        if (
            arm?.token != message.token ||
            arm.generation != message.generation ||
            arm.attempt != message.attempt ||
            arm.phase != PlaybackPolicy.WatchdogPhase.RUNTIME_VIDEO_PROGRESS ||
            desiredWatchdogPhase() != PlaybackPolicy.WatchdogPhase.RUNTIME_VIDEO_PROGRESS
        ) {
            return
        }
        watchdogArm = null
        watchdogJob = null
        val live = machine.request?.contentType == ContentType.LIVE
        if (live) {
            val windowMs = machine.request?.let {
                policy.watchdogDelayMs(PlaybackPolicy.WatchdogPhase.RUNTIME_VIDEO_PROGRESS, it.contentType, it.network)
            } ?: 0L
            if (displaySwitchWindowIgnored(windowMs)) {
                // Fork (B316): frames stood still because the display was re-syncing; not a freeze.
                reconcileWatchdog()
                return
            }
        }
        if (live) decodeWindowFinished(message)
        val advanced = if (message.before == null || message.after == null) {
            null
        } else {
            policy.renderedVideoAdvanced(
                message.before,
                message.after,
                live,
                machine.snapshot.videoOutputFacts.frameRate,
            )
        }
        when {
            advanced == null -> {
                runtimeMetricsUnavailableAttempt = message.attempt
                reconcileWatchdog()
            }
            advanced == true -> {
                runtimeWindowPassed(message.generation, live)
                reconcileWatchdog()
            }
            !live -> emitWatchdogFailure(
                message.generation,
                PlaybackPolicy.WatchdogPhase.RUNTIME_VIDEO_PROGRESS,
            )
            else -> liveRuntimeFreeze(message)
        }
    }

    /**
     * Live reconnect pressure is handed back only for playback that really ran: the session sat in
     * PLAYING, not buffering and not paused, for the policy's stable period. A first frame or first
     * audio followed by endless buffering never qualifies, for video and audio-only streams alike.
     * Inside an open freeze probation only a passed probation hands it back (runtimeWindowPassed).
     */
    private fun trackReconnectProof(before: PlaybackMachineState) {
        val snapshot = machine.snapshot
        val playing = machine.request?.contentType == ContentType.LIVE &&
            snapshot.state == PlaybackState.PLAYING &&
            !snapshot.isBuffering &&
            !machine.paused
        val now = clock.nowEpochMs()
        if (playing) {
            if (reconnectPlaybackStableSinceEpochMs == null) reconnectPlaybackStableSinceEpochMs = now
            return
        }
        val since = reconnectPlaybackStableSinceEpochMs ?: return
        reconnectPlaybackStableSinceEpochMs = null
        // Inside a freeze probation the rendered-frame windows are the proof. They only run for a known
        // video track with frame metrics; without either, playing time is the only proof left.
        val probationCanProve = before.snapshot.progress.discoveredTracks &&
            before.snapshot.tracks.hasVideoTrack &&
            runtimeMetricsUnavailableAttempt != engineAttempt
        val inProbation = before.incident?.probation == true || machine.incident?.probation == true
        if ((!inProbation || !probationCanProve) && policy.stablePlaybackResetsReconnectPressure((now - since).coerceAtLeast(0L))) {
            liveReconnectAttempts.clear()
            unprovenReconnectAttempts = 0
        }
    }

    /** A healthy window: after enough of them in a row the reconnect's probation is over. */
    private suspend fun runtimeWindowPassed(generation: Long, live: Boolean) {
        pictureStuckReportedAttempt = null
        if (!live || machine.incident?.probation != true) return
        probationPassingWindows++
        if (probationPassingWindows < policy.probationWindows()) return
        probationPassingWindows = 0
        // The stream held for the whole probation: hand the reconnect budget back with the incident.
        liveReconnectAttempts.clear()
        reconnectPlaybackStableSinceEpochMs = null
        unprovenReconnectAttempts = 0
        applyReducer(PlaybackReducerInput.LiveProbationPassed(generation))
    }

    private suspend fun liveRuntimeFreeze(message: LaneMessage.RuntimeWindowFinished) {
        val generation = message.generation
        val before = message.before ?: return
        val after = message.after ?: return
        val frameRate = machine.snapshot.videoOutputFacts.frameRate
        val kind = LiveFreezePolicy.classify(before, after, policy.runtimeVideoWindowMs(), frameRate)
            ?: LiveFreezePolicy.FreezeKind.SOURCE
        val engine = activeGraph?.engine ?: EngineType.MEDIA3
        val handoffAvailable = engine == EngineType.MEDIA3 &&
            requirements?.takeIf { it.generation == generation }?.value
                ?.eligibleEngines?.contains(EngineType.LIBMPV) == true
        val action = LiveFreezePolicy.decide(
            kind = kind,
            engine = engine,
            handoffAvailable = handoffAvailable,
            priorFreezes = incidentFreezes,
            inProbation = machine.incident?.probation == true,
        )
        probationPassingWindows = 0
        if (action == LiveFreezePolicy.Action.KEEP_PLAYING) {
            // libmpv's picture is stuck but its audio plays (still-image radio): failing or
            // reconnecting would cut the part that works. Say so once and keep watching.
            if (pictureStuckReportedAttempt != message.attempt) {
                pictureStuckReportedAttempt = message.attempt
                diagnostics.record(
                    PlaybackDiagnosticEvent(
                        generation = generation,
                        code = PlaybackDiagnosticCode.LIVE_PICTURE_STUCK,
                        engine = engine,
                        freeze = freezeTelemetry(generation, kind, action),
                    ),
                )
            }
            reconcileWatchdog()
            return
        }
        freezeOrdinal++
        incidentFreezes++
        lastFreezeKind = kind
        emitWatchdogFailure(
            generation,
            PlaybackPolicy.WatchdogPhase.RUNTIME_VIDEO_PROGRESS,
            FreezeDecision(kind, action),
            terminal = channelFreezeBudgetExhausted(),
        )
    }

    // ---- Decode health (reporting only; never changes playback) ----

    private suspend fun decodeSignalReceived(message: LaneMessage.DecodeSignalReceived) {
        if (message.generation != machine.snapshot.generation) return
        if (machine.request?.contentType != ContentType.LIVE) return
        val signal = message.signal
        if (signal is DecodeSignal.FormatFacts) {
            decodeFormatFacts = decodeFormatFacts.merge(signal)
            decodePolicy.observeFrameType(machine.snapshot.tracks.hasVideoTrack, decodeFormatFacts.reorderDepth)
            return
        }
        decodePolicy.onSignal(signal, clock.nowEpochMs(), currentShape())?.let(::emitDecodeHealth)
    }

    private fun decodeWindowFinished(message: LaneMessage.RuntimeWindowFinished) {
        val before = message.before
        val after = message.after
        if (before == null || after == null) return
        val snapshot = machine.snapshot
        decodePolicy.observeFrameType(snapshot.tracks.hasVideoTrack, decodeFormatFacts.reorderDepth)
        val lost = sumDeltas(
            delta(before.videoFramesDropped, after.videoFramesDropped),
            delta(before.videoFramesSkipped, after.videoFramesSkipped),
        )
        // Media3 reports its drops as they happen (DroppedFrames); only libmpv's counters feed the totals here.
        if (activeGraph?.engine == EngineType.LIBMPV && lost != null) decodePolicy.addDroppedFrames(lost)
        val window = DecodeWindow(
            windowMs = policy.runtimeVideoWindowMs(),
            playing = snapshot.state == PlaybackState.PLAYING && !machine.paused,
            hasAudioTrack = snapshot.tracks.audioTrackCount > 0,
            audible = audioAudible,
            videoRenderedDelta = delta(before.videoFramesRendered, after.videoFramesRendered),
            videoLostDelta = lost,
            audioProgressDelta = delta(before.audioBuffersRendered, after.audioBuffersRendered),
        )
        decodePolicy.onWindow(window, currentShape()).forEach(::emitDecodeHealth)
    }

    private fun delta(before: Long?, after: Long?): Long? =
        if (before == null || after == null) null else (after - before).coerceAtLeast(0L)

    private fun sumDeltas(a: Long?, b: Long?): Long? = if (a == null && b == null) null else (a ?: 0L) + (b ?: 0L)

    private fun emitDecodeHealth(report: DecodeHealthReport) {
        val snapshot = machine.snapshot
        val surface = when {
            decodeHealth.tile -> DecodeSurface.MULTIVIEW_TILE
            snapshot.profile == SessionProfile.GUIDE -> DecodeSurface.GUIDE_PREVIEW
            else -> DecodeSurface.FULLSCREEN
        }
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = snapshot.generation,
                code = PlaybackDiagnosticCode.DECODE_HEALTH_ISSUE,
                engine = activeGraph?.engine,
                outputProfile = activeGraph?.outputProfile,
                decodeHealth = report.copy(
                    surface = surface,
                    tileCount = if (decodeHealth.tile) decodeHealth.tileCount().takeIf { it > 0 } else null,
                ),
            ),
        )
    }

    /** Per-session decode-health totals for the `clean_playback_session` summary. Safe from any thread. */
    fun decodeHealthTotals(): DecodeHealthTotals = decodePolicy.totals()

    /** The stream's shape from evidence plus what the engine reported; bucketed codes only. */
    private fun currentShape(): DecodeStreamShape {
        val snapshot = machine.snapshot
        val codes = StreamFactCodes.from(machine.evidence)
        val facts = decodeFormatFacts
        val catalog = snapshot.trackCatalog
        val audioTrack = catalog.audio.firstOrNull { it.id == catalog.selectedAudioTrackId } ?: catalog.audio.firstOrNull()
        val height = snapshot.tracks.videoDimensions?.height ?: snapshot.videoOutputFacts.dimensions?.height
        val graph = activeGraph
        return DecodeStreamShape(
            container = codes.container,
            videoCodec = DecodeStreamShape.videoCodecCode(decodeVideoMime) ?: codes.codec,
            videoHeight = height?.let(StreamFactCodes::heightCode) ?: codes.height,
            videoFps = snapshot.videoOutputFacts.frameRate,
            hdr = facts.hdr ?: codes.hdr,
            audioCodec = DecodeStreamShape.audioCodecWire(
                facts.audioCodec ?: audioTrack?.codec ?: audioTrack?.mimeType ?: machine.evidence?.audioCodec?.value
                    ?.takeIf { it != AudioCodec.UNKNOWN }?.name,
            ),
            audioChannels = facts.audioChannels ?: audioTrack?.channelCount,
            audioSampleRate = facts.audioSampleRate ?: audioTrack?.sampleRate,
            decoder = graph?.let { decoderStableIds[snapshot.generation to it.engine] },
            decoderMode = graph?.decoderMode,
            hasVideo = snapshot.tracks.hasVideoTrack,
            reorderDepth = facts.reorderDepth,
        )
    }

    private fun shapeEnriching(delegate: PlaybackDiagnostics) = PlaybackDiagnostics { event ->
        delegate.record(withStreamShape(event))
    }

    private fun withStreamShape(event: PlaybackDiagnosticEvent): PlaybackDiagnosticEvent {
        if (event.code !in STREAM_SHAPE_CODES || event.stream != null) return event
        if (event.generation != machine.snapshot.generation) return event
        if (machine.request?.contentType != ContentType.LIVE) return event
        // Telemetry enrichment must never break a failure report (this can run off the lane).
        return runCatching {
            event.copy(
                stream = currentShape().takeUnless { it.isEmpty },
                engineAtStart = engineAtStart.takeIf { engineAtStartGeneration == event.generation },
            )
        }.getOrDefault(event)
    }

    /** Merged engine format facts for one tune; a null field keeps the earlier value. */
    private data class DecodeFormatFacts(
        val audioCodec: String? = null,
        val audioChannels: Int? = null,
        val audioSampleRate: Int? = null,
        val hdr: StreamHdrCode? = null,
        val reorderDepth: Int? = null,
    ) {
        fun merge(update: DecodeSignal.FormatFacts) = DecodeFormatFacts(
            audioCodec = update.audioCodec ?: audioCodec,
            audioChannels = update.audioChannels ?: audioChannels,
            audioSampleRate = update.audioSampleRate ?: audioSampleRate,
            hdr = update.hdr ?: hdr,
            reorderDepth = update.reorderDepth ?: reorderDepth,
        )
    }

    /** Records this freeze against its channel and reports whether the channel used its budget up. */
    private fun channelFreezeBudgetExhausted(): Boolean {
        val identity = machine.launch?.let(LiveReconnectPressureResetPolicy::streamIdentity) ?: return false
        val now = clock.nowEpochMs()
        val freezes = channelFreezes.remove(identity) ?: ArrayDeque()
        LiveFreezeBudgetPolicy.prune(freezes, now)
        freezes.addLast(now)
        channelFreezes[identity] = freezes // most recently frozen last
        while (channelFreezes.size > MAX_TRACKED_CHANNELS) channelFreezes.remove(channelFreezes.keys.first())
        return LiveFreezeBudgetPolicy.exhausted(freezes, now)
    }

    private fun freezeTelemetry(
        generation: Long,
        kind: LiveFreezePolicy.FreezeKind,
        action: LiveFreezePolicy.Action,
    ) = LiveFreezeTelemetry(
        kind = kind,
        rung = action,
        decoder = activeGraph?.engine?.let { decoderStableIds[generation to it] },
        sessionInstance = instanceId,
    )

    // ---- Lane A: live stall deadlines ----

    /**
     * Runs the stall probe while a live channel that has played is meant to be on screen, through its reconnects and
     * handoff (the incident clock must keep running exactly then). Only with the watchdog enabled, like every other
     * playback deadline. Each sample is a metrics read plus one lane message; it never touches the network.
     */
    private fun reconcileStallProbe() {
        val snapshot = machine.snapshot
        val wanted = policy.watchdogEnabled() &&
            machine.request?.contentType == ContentType.LIVE &&
            machine.sessionActive &&
            machine.lifecycleActive &&
            snapshot.state in STALL_PROBE_STATES &&
            // Starts once a picture has rendered on this tune (audio-only streams never arm it, like the runtime
            // window); once armed it keeps running through reconnects, whose rebuilt engine has no tracks yet.
            (stallWatch.isArmed || (snapshot.tracks.hasVideoTrack && snapshot.progress.renderedVideoFrame))
        if (!wanted) {
            stallProbeJob?.cancel()
            stallProbeJob = null
            stallProbeGeneration = null
            return
        }
        if (stallProbeJob?.isActive == true && stallProbeGeneration == snapshot.generation) return
        stallProbeJob?.cancel()
        val generation = snapshot.generation
        stallProbeGeneration = generation
        stallProbeJob = generationScope(generation).launch {
            while (currentCoroutineContext().isActive) {
                clock.delayMs(STALL_SAMPLE_MS)
                val engine = activeGraph?.let { engineRegistry.engine(it.engine) }
                val metrics = engine?.let { metricsSnapshot(it, generation) }
                lane.send(LaneMessage.StallSampled(generation, metrics))
            }
        }
    }

    private suspend fun stallSampled(message: LaneMessage.StallSampled) {
        val snapshot = machine.snapshot
        if (message.generation != snapshot.generation || machine.request?.contentType != ContentType.LIVE) return
        val metrics = message.metrics?.takeIf { it.generation == message.generation }
        // A display-mode re-sync idles the video on purpose (B316): it reads like a pause, never a stall.
        val wantsToPlay = snapshot.playWhenReady && !machine.paused && !displaySwitchWindowIgnored(0L)
        val video = metrics?.videoFramesRendered
        // The playhead stand-in: the audio output counter when the engine has one, else the position.
        val playhead = metrics?.audioBuffersRendered ?: snapshot.positionMs
        val verdict = stallWatch.sample(
            nowMs = clock.nowEpochMs(),
            wantsToPlay = wantsToPlay,
            hasVideoTrack = snapshot.tracks.hasVideoTrack && video != null,
            videoTicks = video ?: -1L,
            positionMs = playhead,
        )
        if (verdict == LiveStallWatch.Verdict.Failed) {
            stallDeadlineFailed(message.generation)
            return
        }
        val stalled = verdict is LiveStallWatch.Verdict.Stalled
        if (snapshot.livePictureStalled != stalled) {
            applyReducer(PlaybackReducerInput.LivePictureStallChanged(message.generation, stalled))
        }
    }

    /**
     * The incident outlived [LiveStallWatch.FAIL_AFTER_MS] with nothing moving (B309 / B272 / UX353): end it with the
     * reconnect-exhausted failure (error + Retry), whatever the reconnect loop or the runtime windows are doing. Asked
     * again on every sample until the machine is in a state that takes it (a handoff in flight ignores failures).
     */
    private suspend fun stallDeadlineFailed(generation: Long) {
        val snapshot = machine.snapshot
        if (snapshot.state == PlaybackState.FAILED) {
            stallProbeJob?.cancel()
            return
        }
        val failure = policy.liveReconnectExhaustedFailure().copy(retryability = Retryability.FATAL)
        // Re-asked every sample while a handoff ignores failures: report it once per tune.
        if (stallFailureReportedGeneration != generation) diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = generation,
                code = PlaybackDiagnosticCode.WATCHDOG_EXPIRED,
                engine = activeGraph?.engine,
                failure = failure,
            ),
        )
        stallFailureReportedGeneration = generation
        if (snapshot.state == PlaybackState.LIVE_RECONNECTING) {
            reconnectJob?.cancel()
            applyReducer(PlaybackReducerInput.LiveReconnectEscalated(generation, failure))
        } else {
            val event = PlaybackEvent.Failed(generation, failure)
            engineEvents.emit(event)
            applyReducer(PlaybackReducerInput.Event(event))
        }
    }

    private suspend fun emitWatchdogFailure(
        generation: Long,
        phase: PlaybackPolicy.WatchdogPhase,
        freeze: FreezeDecision? = null,
        terminal: Boolean = false,
    ) {
        val evidence = machine.evidence ?: return
        val classified = policy.watchdogFailure(
            phase,
            evidence,
            live = machine.request?.contentType == ContentType.LIVE,
            reconnecting = machine.snapshot.isReconnecting,
        )
        val failure = if (machine.snapshot.isReconnecting) {
            classified.copy(
                code = FailureCode.NO_PROGRESS,
                phase = FailurePhase.RECOVERY,
            )
        } else if (terminal) {
            // The channel keeps freezing however the reconnects were timed: stop with Retry.
            policy.liveReconnectExhaustedFailure()
        } else if (freeze != null) {
            // The ladder decided: a second video-only freeze (or one inside probation) is
            // handoff-eligible and reaches libmpv through the reducer's handoff path.
            classified.copy(
                retryability = if (freeze.action == LiveFreezePolicy.Action.HANDOFF) {
                    Retryability.HANDOFF_ELIGIBLE
                } else {
                    Retryability.RETRYABLE_WITH_FRESH_REQUEST
                },
            )
        } else {
            classified
        }
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = generation,
                code = PlaybackDiagnosticCode.WATCHDOG_EXPIRED,
                engine = activeGraph?.engine,
                failure = failure,
                highResolution = machine.snapshot.tracks.videoDimensions?.isHighResolution ?: false,
                freeze = freeze?.let { freezeTelemetry(generation, it.kind, it.action) },
            ),
        )
        val event = PlaybackEvent.Failed(generation, failure)
        engineEvents.emit(event)
        applyReducer(PlaybackReducerInput.Event(event))
    }

    /** B178: pre-engine stages (resolve, graph selection) end in Failed instead of spinning forever. */
    private fun reconcileStageDeadline() {
        val snapshot = machine.snapshot
        val deadline = if (policy.watchdogEnabled() && machine.sessionActive && machine.lifecycleActive) {
            PlaybackStageDeadlinePolicy.deadlineMs(
                snapshot.state,
                engineAttemptStarted = engineAttemptGeneration == snapshot.generation,
            )
        } else {
            null
        }
        val current = stageArm
        if (deadline == null) {
            cancelStageDeadline()
            return
        }
        if (current?.generation == snapshot.generation && current.state == snapshot.state) return
        cancelStageDeadline()
        check(nextStageToken < Long.MAX_VALUE) { "Playback stage token exhausted" }
        val arm = StageArm(nextStageToken++, snapshot.generation, snapshot.state)
        stageArm = arm
        stageJob = scope.launch {
            clock.delayMs(deadline)
            lane.send(LaneMessage.StageDeadlineExpired(arm.token, arm.generation, arm.state))
        }
    }

    private suspend fun stageDeadlineExpired(message: LaneMessage.StageDeadlineExpired) {
        val arm = stageArm
        if (
            arm?.token != message.token ||
            machine.snapshot.generation != message.generation ||
            machine.snapshot.state != message.state
        ) {
            return
        }
        stageArm = null
        stageJob = null
        val failure = PlaybackStageDeadlinePolicy.failure(message.state)
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation = message.generation,
                code = PlaybackDiagnosticCode.WATCHDOG_EXPIRED,
                engine = activeGraph?.engine,
                failure = failure,
            ),
        )
        val event = PlaybackEvent.Failed(message.generation, failure)
        engineEvents.emit(event)
        applyReducer(PlaybackReducerInput.Event(event))
    }

    private fun cancelStageDeadline() {
        stageJob?.cancel()
        stageJob = null
        stageArm = null
    }

    private fun cancelWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
        watchdogArm = null
    }

    private fun generationScope(forGeneration: Long): CoroutineScope {
        if (generation != forGeneration || generationJob == null) {
            generationJob?.cancel()
            generation = forGeneration
            generationJob = SupervisorJob(sessionJob)
        }
        return CoroutineScope(scope.coroutineContext + requireNotNull(generationJob))
    }

    private fun recordHandoffCause(generation: Long, failure: PlaybackFailure) {
        val prior = handoffCauses?.takeIf { it.generation == generation }?.value.orEmpty()
        handoffCauses = GenerationValue(generation, prior + failure)
    }

    private suspend fun fail(generation: Long, failure: PlaybackFailure) {
        diagnostics.record(
            PlaybackDiagnosticEvent(
                generation,
                PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
                failure = failure,
            ),
        )
        lane.send(
            LaneMessage.Reducer(
                PlaybackReducerInput.Event(PlaybackEvent.Failed(generation, failure)),
            ),
        )
    }

    private suspend fun recoveryFailed(generation: Long, failure: PlaybackFailure) {
        lane.send(
            LaneMessage.Reducer(
                PlaybackReducerInput.RecoveryAttemptFailed(generation, failure),
            ),
        )
    }

    private suspend fun liveReconnectEscalated(generation: Long, failure: PlaybackFailure) {
        lane.send(
            LaneMessage.Reducer(
                PlaybackReducerInput.LiveReconnectEscalated(generation, failure),
            ),
        )
    }

    private fun tryFail(generation: Long, failure: PlaybackFailure) {
        lane.trySend(
            LaneMessage.Reducer(
                PlaybackReducerInput.Event(PlaybackEvent.Failed(generation, failure)),
            ),
        )
    }

    private suspend fun <T> safeResult(
        phase: FailurePhase,
        block: suspend () -> PlaybackResult<T>,
    ): PlaybackResult<T> = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        PlaybackResult.Failure(internalFailure(phase))
    }

    /** The only provider-resolution entrance; callers invoke it after the relevant release proof. */
    private suspend fun resolveLaunch(
        launch: PlaybackLaunch,
        phase: FailurePhase,
        context: ProviderResolutionContext,
    ): PlaybackResult<ResolvedPlaybackRequest> {
        // B259: an automatic re-mint of a single-use link waits out the provider's one-connection
        // window; a tune, zap or the viewer's Retry (INITIAL) never waits.
        // A re-mint that switches the stream identity after a 401/403 at open does not wait: that
        // attempt was refused before any connection was held.
        val identitySwitch = context.trigger != ProviderResolutionTrigger.INITIAL &&
            launch is PlaybackLaunch.DeferredProvider &&
            try {
                providerPlaybackResolver?.remintSkipsSpacing(launch.selection, context) == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        val spacing = SingleUseRemintSpacingPolicy.delayBeforeResolveMs(
            trigger = context.trigger,
            previousLinkSingleUse = lastLinkSingleUse,
            connectionEndedAtMs = connectionEndedAtEpochMs,
            nowMs = clock.nowEpochMs(),
            identitySwitchAfterAuthRejection = identitySwitch,
        )
        if (spacing > 0L) clock.delayMs(spacing)
        val raw = safeResult(phase) {
            when (launch) {
                is PlaybackLaunch.ConcreteRequest -> requestResolver.resolve(launch.request)
                is PlaybackLaunch.DeferredProvider -> {
                    val resolver = providerPlaybackResolver ?: return@safeResult PlaybackResult.Failure(
                        internalFailure(phase).copy(deterministic = true),
                    )
                    resolver.resolve(launch.selection, context)
                }
            }
        }
        if (raw is PlaybackResult.Failure) {
            return PlaybackResult.Failure(raw.failure.copy(phase = phase))
        }
        val resolvedRequest = (raw as PlaybackResult.Success).value
        val request = resolvedRequest.request
        lastLinkSingleUse = request.network.transientLoadRetryPolicy == TransientLoadRetryPolicy.SESSION_ONLY
        val valid = when (launch) {
            is PlaybackLaunch.ConcreteRequest ->
                request.contentType == launch.request.contentType &&
                    request.contentKey == launch.request.contentKey &&
                    request.providerConnectionLimit == launch.request.providerConnectionLimit
            is PlaybackLaunch.DeferredProvider -> {
                val selection = launch.selection
                request.contentType == selection.contentType &&
                    request.contentKey?.value == selection.contentKey.value &&
                    request.providerConnectionLimit == selection.providerConnectionLimit
            }
        }
        if (!valid) {
            return PlaybackResult.Failure(internalFailure(phase).copy(deterministic = true))
        }
        val evidence = when (launch) {
            is PlaybackLaunch.ConcreteRequest -> resolvedRequest.evidence
            is PlaybackLaunch.DeferredProvider ->
                mergeEvidence(launch.selection.declaredEvidence, resolvedRequest.evidence)
        }
        return PlaybackResult.Success(
            ResolvedPlaybackRequest(
                request = request,
                summary = request.summary(),
                evidence = evidence,
                compatibilityScopeKey = resolvedRequest.compatibilityScopeKey,
            ),
        )
    }

    private suspend fun commitFreshResolution(
        generation: Long,
        resolvedRequest: ResolvedPlaybackRequest,
        effective: PlaybackRequirements,
    ): Boolean {
        val accepted = CompletableDeferred<Boolean>()
        lane.send(
            LaneMessage.FreshResolutionReady(
                generation,
                resolvedRequest,
                effective,
                accepted,
            ),
        )
        return accepted.await()
    }

    private fun PlaybackFailure.toProviderResolutionFeedback(): ProviderResolutionFeedback {
        val transportFailure = domain in setOf(
            FailureDomain.NETWORK,
            FailureDomain.TLS,
            FailureDomain.MANIFEST,
            FailureDomain.DEMUX,
        )
        return ProviderResolutionFeedback(
            code = code,
            domain = domain,
            phase = phase,
            dialectAdvanceEligibility = if (transportFailure) {
                ProviderDialectAdvanceEligibility.TRANSPORT_OR_DEMUX_FAILURE
            } else {
                ProviderDialectAdvanceEligibility.INELIGIBLE_PLAYBACK_FAILURE
            },
        )
    }

    private fun mergeEvidence(declared: StreamEvidence, resolved: StreamEvidence): StreamEvidence =
        StreamEvidence(
            delivery = strongest(declared.delivery, resolved.delivery),
            container = strongest(declared.container, resolved.container),
            videoCodec = strongest(declared.videoCodec, resolved.videoCodec),
            audioCodec = strongest(declared.audioCodec, resolved.audioCodec),
            subtitleFormat = strongest(declared.subtitleFormat, resolved.subtitleFormat),
            drmScheme = strongest(declared.drmScheme, resolved.drmScheme),
            dimensions = strongest(declared.dimensions, resolved.dimensions),
            frameRate = strongest(declared.frameRate, resolved.frameRate),
            adaptive = strongest(declared.adaptive, resolved.adaptive),
        )

    private fun <T> strongest(
        declared: EvidenceFact<T>?,
        resolved: EvidenceFact<T>?,
    ): EvidenceFact<T>? = when {
        declared == null -> resolved
        resolved == null -> declared
        resolved.provenance.strength >= declared.provenance.strength -> resolved
        else -> declared
    }

    private val EvidenceProvenance.strength: Int
        get() = when (this) {
            EvidenceProvenance.EXTRACTOR_CONFIRMED -> 80
            EvidenceProvenance.MANIFEST_CONFIRMED -> 70
            EvidenceProvenance.HLS_CODECS_ATTRIBUTE -> 65
            EvidenceProvenance.SEGMENT_HINT -> 60
            EvidenceProvenance.PROVIDER_DECLARED -> 50
            EvidenceProvenance.LADDER_FORCED -> 55
            EvidenceProvenance.HTTP_MIME_HINT -> 40
            EvidenceProvenance.URL_INFERRED -> 20
            EvidenceProvenance.UNKNOWN -> 0
        }

    private fun internalFailure(phase: FailurePhase) = PlaybackFailure(
        code = FailureCode.UNKNOWN,
        domain = FailureDomain.UNKNOWN,
        phase = phase,
        retryability = Retryability.FATAL,
    )

    private fun releaseFailure() = PlaybackFailure(
        code = FailureCode.RESOURCE_RELEASE_FAILED,
        domain = FailureDomain.DEVICE_RESOURCE,
        phase = FailurePhase.RELEASE,
        retryability = Retryability.FATAL,
        deterministic = true,
    )

    private fun isCurrentReconnect(forGeneration: Long): Boolean =
        snapshot.value.generation == forGeneration &&
            (
                snapshot.value.state == PlaybackState.LIVE_RECONNECTING ||
                    snapshot.value.state == PlaybackState.STARTING_PRIMARY &&
                    snapshot.value.isReconnecting
            )

    private suspend fun ensureAudioFocus(): PlaybackResult<Unit> {
        if (audioFocusOwned) return PlaybackResult.Success(Unit)
        return audioFocus.acquire().also { if (it is PlaybackResult.Success) audioFocusOwned = true }
    }

    private suspend fun audioFocusChanged(event: AudioFocusEvent) {
        val graph = activeGraph ?: return
        val generation = activeGraphGeneration ?: return
        val engine = engineRegistry.engine(graph.engine) ?: return
        when (event) {
            AudioFocusEvent.GAIN -> {
                safeResult(FailurePhase.PLAYBACK) { engine.setVolume(generation, 1f) }
                if (pausedByAudioFocus) {
                    safeResult(FailurePhase.PLAYBACK) { engine.setPaused(generation, false) }
                    pausedByAudioFocus = false
                }
            }
            AudioFocusEvent.LOSS_TRANSIENT -> {
                safeResult(FailurePhase.PLAYBACK) { engine.setPaused(generation, true) }
                pausedByAudioFocus = true
            }
            AudioFocusEvent.LOSS_DUCK ->
                safeResult(FailurePhase.PLAYBACK) { engine.setVolume(generation, 0.2f) }
            AudioFocusEvent.LOSS_PERMANENT -> {
                safeResult(FailurePhase.PLAYBACK) { engine.setPaused(generation, true) }
                pausedByAudioFocus = false
                safeResult(FailurePhase.RELEASE) { audioFocus.abandon() }
                audioFocusOwned = false
            }
        }
    }

    private fun restorationStartPositionMs(contentType: ContentType): Long =
        if (contentType == ContentType.VOD) machine.snapshot.positionMs else 0L

    private fun isCurrentGeneration(forGeneration: Long): Boolean =
        machine.snapshot.generation == forGeneration

    private fun isIntentionalTerminal(engine: EngineType, event: PlaybackEvent): Boolean =
        intentionalReleases[engine]?.contains(event.generation) == true &&
            event is PlaybackEvent.PlaybackEnded &&
            event.reason in setOf(PlaybackEndReason.STOPPED, PlaybackEndReason.SHUTDOWN)

    private suspend fun awaitReconnectOutcome(generation: Long): PlaybackEvent {
        var videoExpected: Boolean? = machine.snapshot.tracks
            .takeIf { machine.snapshot.progress.discoveredTracks }
            ?.hasVideoTrack
        return engineEvents.first { event ->
            if (event.generation != generation) return@first false
            when (event) {
                is PlaybackEvent.TracksAvailable -> {
                    videoExpected = event.hasVideo
                    false
                }
                is PlaybackEvent.FirstAudio -> videoExpected == false
                is PlaybackEvent.FirstVideoFrame,
                is PlaybackEvent.Failed,
                is PlaybackEvent.PlaybackEnded,
                -> true
                else -> false
            }
        }
    }

    private fun PlaybackFailure.shouldEscalateLiveReconnect(): Boolean =
        retryability == Retryability.FATAL ||
            (retryability == Retryability.HANDOFF_ELIGIBLE && deterministic)

    private fun PlaybackResult<Unit>.failureOrNull(): PlaybackFailure? =
        (this as? PlaybackResult.Failure)?.failure

    private data class GenerationValue<T>(val generation: Long, val value: T)

    private data class SelectionResult(
        val requirements: PlaybackRequirements?,
        val candidates: PlaybackResult<List<PlaybackGraph>>,
        /** Recorded on a rejection as allow-listed stream codes only; never alters selection. */
        val evidence: StreamEvidence? = null,
    )

    private data class StageArm(
        val token: Long,
        val generation: Long,
        val state: PlaybackState,
    )

    private data class WatchdogArm(
        val token: Long,
        val generation: Long,
        val attempt: Long,
        val phase: PlaybackPolicy.WatchdogPhase,
    )

    private data class CompatibilityRecordingKey(
        val generation: Long,
        val graph: CompatibilityGraphFingerprint,
        val outcome: CompatibilityOutcome,
        val freeze: Int = 0,
    )

    private data class FreezeDecision(
        val kind: LiveFreezePolicy.FreezeKind,
        val action: LiveFreezePolicy.Action,
    )

    private sealed interface LaneMessage {
        data class Reducer(val input: PlaybackReducerInput) : LaneMessage
        data class ResolutionFinished(
            val generation: Long,
            val result: PlaybackResult<ResolvedPlaybackRequest>,
        ) : LaneMessage
        data class HandoffResolutionFinished(
            val generation: Long,
            val failedGraph: PlaybackGraph,
            val failure: PlaybackFailure,
            val result: PlaybackResult<ResolvedPlaybackRequest>,
        ) : LaneMessage
        data class FreshResolutionReady(
            val generation: Long,
            val resolved: ResolvedPlaybackRequest,
            val requirements: PlaybackRequirements,
            val accepted: CompletableDeferred<Boolean>,
        ) : LaneMessage
        data class FormatLadderReady(
            val generation: Long,
            val resolved: ResolvedPlaybackRequest,
            val accepted: CompletableDeferred<Boolean>,
        ) : LaneMessage
        data class SelectionFinished(
            val generation: Long,
            val failedGraph: PlaybackGraph?,
            /** Engines the hand-off skips; empty for a primary selection. */
            val excludedEngines: Set<EngineType>,
            val profile: SessionProfile,
            val result: SelectionResult,
            /** [latestRequirementsChangeId] when this selection launched; a moved id means a
             * preferences change resolved mid-selection and must be re-applied after the graph
             * exists, or it is silently lost. */
            val changeIdAtStart: Long,
        ) : LaneMessage
        data class RequirementsChangeFinished(
            val changeId: Long,
            val generation: Long,
            val previousProfile: SessionProfile?,
            val targetProfile: SessionProfile?,
            val previous: PlaybackRequirements?,
            val result: PlaybackResult<PlaybackRequirements>,
        ) : LaneMessage
        data class RequirementsApplied(
            val generation: Long,
            val changeId: Long,
            val requirements: PlaybackRequirements,
            val result: PlaybackResult<Unit>,
        ) : LaneMessage
        data class BarrierFinished(
            val releaseEpoch: Long,
            val reason: ActiveWorkReleaseReason,
            val failure: PlaybackFailure?,
        ) : LaneMessage
        data class StageDeadlineExpired(
            val token: Long,
            val generation: Long,
            val state: PlaybackState,
        ) : LaneMessage
        data class WatchdogExpired(
            val token: Long,
            val generation: Long,
            val attempt: Long,
            val phase: PlaybackPolicy.WatchdogPhase,
        ) : LaneMessage
        data class StallSampled(
            val generation: Long,
            val metrics: PlaybackEngineMetricsSnapshot?,
        ) : LaneMessage
        data class RuntimeWindowFinished(
            val token: Long,
            val generation: Long,
            val attempt: Long,
            val before: PlaybackEngineMetricsSnapshot?,
            val after: PlaybackEngineMetricsSnapshot?,
        ) : LaneMessage
        data class ReconnectFailureObserved(
            val event: PlaybackEvent.Failed,
            val accepted: CompletableDeferred<Unit>,
        ) : LaneMessage
        data class AudioFocusChanged(val event: AudioFocusEvent) : LaneMessage
        data class DecodeSignalReceived(val generation: Long, val signal: DecodeSignal) : LaneMessage
    }

    private companion object {
        const val DEFAULT_RELEASE_TIMEOUT_MS = 5_000L
        const val FORMAT_LADDER_MEMORY = 32
        const val ABANDON_TIMEOUT_MS = 1_000L
        const val SURFACE_RECHECK_MS = 500L

        /** Lane A stall probe cadence: 4 samples inside the 2 s indicator deadline. */
        const val STALL_SAMPLE_MS = 500L

        /** Where a live channel that has played can stall: on screen, buffering, or being reconnected / handed off. */
        val STALL_PROBE_STATES = setOf(
            PlaybackState.PLAYING,
            PlaybackState.DEGRADED,
            PlaybackState.LIVE_RECONNECTING,
            PlaybackState.RECOVERING_IN_PLACE,
            PlaybackState.HANDING_OFF_ONCE,
            PlaybackState.STARTING_PRIMARY,
        )
        const val MAX_TRACKED_CHANNELS = 16
        /** B265: the live failure diagnostics that carry the stream shape. */
        val STREAM_SHAPE_CODES = setOf(
            PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
            PlaybackDiagnosticCode.ENGINE_REPORTED_FAILURE,
            PlaybackDiagnosticCode.WATCHDOG_EXPIRED,
            PlaybackDiagnosticCode.LIVE_PICTURE_STUCK,
            PlaybackDiagnosticCode.LIVE_RECONNECT_ATTEMPT,
            PlaybackDiagnosticCode.LIVE_FORMAT_LADDER_STEP,
            PlaybackDiagnosticCode.LIVE_FORMAT_LADDER_RESULT,
        )

        /** B268: the engines' audio delay range (ExoPlayer's limit, the narrower of the two). */
        const val AUDIO_DELAY_LIMIT_MS = 10_000L
        val NONFATAL_OUTPUT_STATUSES = setOf(
            PlaybackOutputStatus.UNSUPPORTED,
            PlaybackOutputStatus.NO_COMPATIBLE_MODE,
            PlaybackOutputStatus.APPLY_NOT_CONFIRMED,
            PlaybackOutputStatus.APPLY_FAILED,
        )
    }
}
