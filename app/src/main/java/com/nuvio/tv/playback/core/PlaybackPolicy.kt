package com.nuvio.tv.playback.core

/**
 * B50: one budget for "waiting for Android to give the host a surface". The surface coordinator
 * waits [WAIT_MS] per view and builds at most [ATTEMPTS] views; the state machine's
 * WAITING_FOR_SURFACE watchdog is derived from both, so it can never fire while the coordinator
 * is still legitimately waiting (both were 3 s and raced, blaming the engine for the host's fault).
 */
object SurfaceAttachmentBudget {
    const val WAIT_MS: Long = 3_000L
    const val ATTEMPTS: Int = 2

    /** Engine attach after the surface arrives (and a warm-engine release before it). */
    const val ATTACH_MARGIN_MS: Long = 1_000L
    const val WATCHDOG_MS: Long = WAIT_MS * ATTEMPTS + ATTACH_MARGIN_MS
}

/**
 * B50: the engines a hand-off must skip. A surface-host failure is the view tree's fault, so the
 * same engine stays a candidate (with a fresh surface); every other hand-off skips the failed one.
 */
fun handoffExcludedEngines(failedGraph: PlaybackGraph, failure: PlaybackFailure): Set<EngineType> =
    if (failure.isSurfaceHostFailure()) emptySet() else setOf(failedGraph.engine)

/** F-3: live reconnects for a refused connection (see [PlaybackPolicy.liveReconnectBudget]). */
internal const val REFUSED_RECONNECT_ATTEMPTS = 1

/** The single deterministic policy consumes already-resolved requirements, never raw platform state. */
class PlaybackPolicy(
    private val watchdogConfiguration: WatchdogConfiguration = WatchdogConfiguration(),
    private val liveReconnectConfiguration: LiveReconnectConfiguration = LiveReconnectConfiguration(),
) {
    /** Fleet-derived anti-hammer guardrails; successes must remain stable before pressure resets. */
    data class LiveReconnectConfiguration(
        val maxAttemptsPerIncident: Int = 3,
        val minimumStablePlaybackBeforeResetMs: Long = 30_000L,
        val rollingWindowMs: Long = 120_000L,
        val maxAttemptsPerRollingWindow: Int = 6,
    ) {
        init {
            require(maxAttemptsPerIncident > 0)
            require(minimumStablePlaybackBeforeResetMs > 0)
            require(rollingWindowMs > 0)
            require(maxAttemptsPerRollingWindow >= maxAttemptsPerIncident)
        }
    }
    /** Bootstrap values from the approved adaptive architecture; telemetry may tune them later. */
    data class WatchdogConfiguration(
        val enabled: Boolean = true,
        val liveBytesToTracksMs: Long = 1_500L,
        val vodBytesToTracksMs: Long = 3_000L,
        // Give non-4K hardware decoders time to initialize without a premature handoff.
        // This is only the tracks->decoder phase; first-frame and transport budgets stay separate.
        val liveTracksToReadyMs: Long = 2_500L,
        val vodTracksToReadyMs: Long = 2_000L,
        val liveReadyToFirstFrameMs: Long = 1_000L,
        val vodReadyToFirstFrameMs: Long = 2_000L,
        val runtimeVideoProgressWindowMs: Long = 5_000L,
        val surfaceAttachmentProgressMs: Long = SurfaceAttachmentBudget.WATCHDOG_MS,
        /** Absolute live buffering bound, including slow trickle/refill without an engine error. */
        val liveRebufferMs: Long = 30_000L,
        /**
         * Live, EITHER engine: ONE startup budget from the engine start to the first rendered frame,
         * instead of the 1.5 s / 2.5 s / 1 s phase micro-deadlines. Evidence (2026-11-19): a healthy raw
         * .ts over chunked HTTP had its Media3 renderer watchdog expire at ~5.4 s (stock ExoPlayer showed
         * it in ~0.5 s), and on the Onn libmpv's picture landed ~0.1 s after the 1 s ready->first-frame
         * verdict, which also re-armed every second during a reconnect. 15 s still ends in a typed
         * failure (bounded-load rule); the first-byte read-timeout and surface guards are unchanged.
         */
        val liveStartupMs: Long = 15_000L,
        /**
         * Floor for the two decoder phases when the track header says >1080p. Measured first
         * frame on 4K HEVC: MediaTek (Fire TV 4K Max) 3.8s, Amlogic (Onn) 4.18s — a 3.5s floor
         * lost the Onn by 2ms and forced the handoff it was meant to prevent. 6s is still a bounded
         * safety net for a genuinely wedged decoder; the shorter budgets stay for <=1080p.
         */
        val highResolutionDecoderMs: Long = 6_000L,
    ) {
        init {
            if (enabled) {
                require(highResolutionDecoderMs > 0)
                require(liveBytesToTracksMs > 0)
                require(vodBytesToTracksMs > 0)
                require(liveTracksToReadyMs > 0)
                require(vodTracksToReadyMs > 0)
                require(liveReadyToFirstFrameMs > 0)
                require(vodReadyToFirstFrameMs > 0)
                require(runtimeVideoProgressWindowMs > 0)
                require(surfaceAttachmentProgressMs > 0)
                require(liveRebufferMs > 0)
                require(liveStartupMs > 0)
            }
        }
    }

    enum class WatchdogPhase {
        WAITING_FOR_SURFACE,
        FIRST_MEDIA_BYTE,
        BYTES_TO_TRACKS,
        VIDEO_TRACKS_TO_READY,
        READY_TO_FIRST_VIDEO_FRAME,
        RUNTIME_VIDEO_PROGRESS,
        LIVE_REBUFFER,
    }

    fun watchdogEnabled(): Boolean = watchdogConfiguration.enabled

    /** The phases that share the one live startup budget (first byte -> tracks -> decoder -> first frame). */
    fun isLiveStartupPhase(phase: WatchdogPhase): Boolean = phase in LIVE_STARTUP_PHASES

    fun runtimeVideoWindowMs(): Long = watchdogConfiguration.runtimeVideoProgressWindowMs

    /** Passing runtime windows that end a live reconnect's probation (~30 s). */
    fun probationWindows(): Int = LiveFreezePolicy.probationWindows(
        liveReconnectConfiguration.minimumStablePlaybackBeforeResetMs,
        watchdogConfiguration.runtimeVideoProgressWindowMs,
    )

    fun watchdogDelayMs(
        phase: WatchdogPhase,
        contentType: ContentType,
        network: PlaybackNetworkRequest,
        videoDimensions: VideoDimensions? = null,
        customBuffer: CustomBufferPreference? = null,
        /** Time since this engine attempt started, so the three startup phases share one budget. */
        startupElapsedMs: Long = 0L,
    ): Long = if (contentType == ContentType.LIVE && phase in LIVE_STARTUP_PHASES) {
        val remaining = maxOf(
            MIN_STARTUP_REMAINING_MS,
            watchdogConfiguration.liveStartupMs - startupElapsedMs.coerceAtLeast(0L),
        )
        // A tighter network limit on the request still wins while waiting for the first byte.
        if (phase == WatchdogPhase.FIRST_MEDIA_BYTE) minOf(remaining, network.firstByteLimitMs()) else remaining
    } else when (phase) {
        WatchdogPhase.WAITING_FOR_SURFACE -> watchdogConfiguration.surfaceAttachmentProgressMs
        WatchdogPhase.FIRST_MEDIA_BYTE -> network.firstByteLimitMs()
        WatchdogPhase.BYTES_TO_TRACKS -> if (contentType == ContentType.LIVE) {
            watchdogConfiguration.liveBytesToTracksMs
        } else {
            watchdogConfiguration.vodBytesToTracksMs
        }
        WatchdogPhase.VIDEO_TRACKS_TO_READY -> decoderBudget(
            if (contentType == ContentType.LIVE) {
                watchdogConfiguration.liveTracksToReadyMs
            } else {
                watchdogConfiguration.vodTracksToReadyMs
            },
            videoDimensions,
        )
        WatchdogPhase.READY_TO_FIRST_VIDEO_FRAME -> decoderBudget(
            if (contentType == ContentType.LIVE) {
                watchdogConfiguration.liveReadyToFirstFrameMs
            } else {
                watchdogConfiguration.vodReadyToFirstFrameMs
            },
            videoDimensions,
        )
        WatchdogPhase.RUNTIME_VIDEO_PROGRESS -> watchdogConfiguration.runtimeVideoProgressWindowMs
        WatchdogPhase.LIVE_REBUFFER -> maxOf(
            watchdogConfiguration.liveRebufferMs,
            (customBuffer?.rebufferStartBufferMs?.toLong() ?: 0L) + 15_000L,
        )
    }

    /**
     * The decoder budgets are tuned for SD/HD. A hardware decoder takes several seconds to open a
     * 4K stream on Amlogic/MediaTek boxes, and treating that as a decoder failure hands the
     * stream off for nothing (field: 1.5.9 "starting takes seconds" on 4K channels). Track headers
     * expose the size before the decoder opens, so the budget can follow the resolution.
     */
    private fun decoderBudget(baseMs: Long, videoDimensions: VideoDimensions?): Long =
        if (videoDimensions?.isHighResolution == true) {
            maxOf(baseMs, watchdogConfiguration.highResolutionDecoderMs)
        } else {
            baseMs
        }

    /**
     * A timeout is classified from the last proven phase, never from a URL suffix or playhead.
     * Network/no-byte failures are intentionally kept out of engine compatibility domains.
     */
    fun watchdogFailure(
        phase: WatchdogPhase,
        evidence: StreamEvidence,
        live: Boolean = false,
        reconnecting: Boolean = false,
    ): PlaybackFailure = when (phase) {
        WatchdogPhase.WAITING_FOR_SURFACE -> PlaybackFailure(
            code = FailureCode.SURFACE_LOST,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.SURFACE_ATTACHMENT,
            retryability = Retryability.HANDOFF_ELIGIBLE,
        )
        WatchdogPhase.FIRST_MEDIA_BYTE -> PlaybackFailure(
            code = FailureCode.NETWORK_TIMEOUT,
            domain = FailureDomain.NETWORK,
            phase = FailurePhase.ENGINE_START,
            retryability = Retryability.RETRYABLE_WITH_FRESH_REQUEST,
        )
        WatchdogPhase.BYTES_TO_TRACKS -> {
            val manifestDelivery = evidence.delivery?.value in setOf(DeliveryType.HLS, DeliveryType.DASH)
            PlaybackFailure(
                code = if (manifestDelivery) FailureCode.MANIFEST_INVALID else FailureCode.DEMUX_FAILED,
                domain = if (manifestDelivery) FailureDomain.MANIFEST else FailureDomain.DEMUX,
                phase = FailurePhase.ENGINE_START,
                retryability = Retryability.HANDOFF_ELIGIBLE,
            )
        }
        WatchdogPhase.VIDEO_TRACKS_TO_READY -> PlaybackFailure(
            code = FailureCode.VIDEO_DECODER_FAILED,
            domain = FailureDomain.VIDEO_DECODER,
            phase = FailurePhase.ENGINE_START,
            retryability = Retryability.HANDOFF_ELIGIBLE,
        )
        WatchdogPhase.READY_TO_FIRST_VIDEO_FRAME -> PlaybackFailure(
            code = FailureCode.VIDEO_RENDERER_FAILED,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.ENGINE_START,
            retryability = Retryability.HANDOFF_ELIGIBLE,
        )
        WatchdogPhase.LIVE_REBUFFER -> PlaybackFailure(
            code = FailureCode.NETWORK_TIMEOUT,
            domain = FailureDomain.NETWORK,
            phase = FailurePhase.PLAYBACK,
            retryability = Retryability.RETRYABLE_WITH_FRESH_REQUEST,
        )
        WatchdogPhase.RUNTIME_VIDEO_PROGRESS -> PlaybackFailure(
            code = FailureCode.NO_PROGRESS,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.PLAYBACK,
            // Live: a frozen picture with no buffering signal is usually the source stalling, so
            // reconnect with a fresh link first (owner decision 2026-10-02). A freeze during that
            // reconnect, or on VOD, hands off to the other engine.
            retryability = if (live && !reconnecting) {
                Retryability.RETRYABLE_WITH_FRESH_REQUEST
            } else {
                Retryability.HANDOFF_ELIGIBLE
            },
        )
    }

    /** Null means the engine cannot expose the common rendered-frame fact. */
    fun renderedVideoAdvanced(
        before: PlaybackEngineMetricsSnapshot,
        after: PlaybackEngineMetricsSnapshot,
        live: Boolean = false,
        frameRate: Float? = null,
    ): Boolean? {
        // Live: "moving" is relative to the content's frame rate when it is known (a 25 fps stream
        // that renders one frame in five seconds is frozen for the viewer).
        if (live) {
            return LiveFreezePolicy.videoAdvanced(
                before,
                after,
                watchdogConfiguration.runtimeVideoProgressWindowMs,
                frameRate,
            )
        }
        if (before.generation != after.generation) return null
        val beforeFrames = before.videoFramesRendered ?: return null
        val afterFrames = after.videoFramesRendered ?: return null
        return afterFrames > beforeFrames
    }

    data class SelectionInput(
        val requirements: PlaybackRequirements,
        val candidates: List<PlaybackGraph>,
        val excludedEngines: Set<EngineType> = emptySet(),
        /** Only feeds the stream fact codes recorded on a rejection; never changes eligibility. */
        val evidence: StreamEvidence? = null,
    )

    sealed interface Selection {
        data class Selected(
            val graph: PlaybackGraph,
            val reason: SelectionReason,
        ) : Selection

        data class Rejected(val failure: PlaybackFailure) : Selection
    }

    enum class SelectionReason {
        EFFECTIVE_ENGINE_ORDER,
        MEDIA3_DEFAULT,
        GUIDE_MPV_DIRECT_FALLBACK,
        ONLY_ELIGIBLE_GRAPH,
    }

    fun selectPrimary(input: SelectionInput): Selection = select(input, handoff = false)

    fun selectHandoff(
        requirements: PlaybackRequirements,
        candidates: List<PlaybackGraph>,
        failedGraph: PlaybackGraph,
        evidence: StreamEvidence? = null,
        excludedEngines: Set<EngineType> = setOf(failedGraph.engine),
    ): Selection = select(
        SelectionInput(
            requirements = requirements,
            candidates = candidates,
            excludedEngines = excludedEngines,
            evidence = evidence,
        ),
        handoff = true,
    )

    fun liveReconnectDelayMs(attempt: Int): Long {
        require(attempt >= 0) { "Reconnect attempt must not be negative" }
        return RECONNECT_DELAYS_MS.getOrElse(attempt) { RECONNECT_DELAYS_MS.last() }
    }

    fun liveReconnectAllowed(
        attemptInIncident: Int,
        recentAttemptsEpochMs: Collection<Long>,
        nowEpochMs: Long,
        lastAttemptFailure: PlaybackFailure? = null,
    ): Boolean {
        if (attemptInIncident >= liveReconnectBudget(lastAttemptFailure)) return false
        val windowStart = nowEpochMs - liveReconnectConfiguration.rollingWindowMs
        return recentAttemptsEpochMs.count { it >= windowStart } <
            liveReconnectConfiguration.maxAttemptsPerRollingWindow
    }

    /** The per-incident attempt budget, shown to the viewer as "attempt N of M". */
    val liveReconnectMaxAttemptsPerIncident: Int
        get() = liveReconnectConfiguration.maxAttemptsPerIncident

    /**
     * The incident's budget given the failure that is being recovered: [REFUSED_RECONNECT_ATTEMPTS] for a refused
     * connection (F-3: deterministic — a server restarting gets its one quick retry, then the error + Retry),
     * otherwise [liveReconnectMaxAttemptsPerIncident]. A timeout or an unresolved host keeps the full budget.
     */
    fun liveReconnectBudget(lastAttemptFailure: PlaybackFailure?): Int =
        if (lastAttemptFailure?.connectionRefused == true) {
            minOf(REFUSED_RECONNECT_ATTEMPTS, liveReconnectConfiguration.maxAttemptsPerIncident)
        } else {
            liveReconnectConfiguration.maxAttemptsPerIncident
        }

    fun liveReconnectWindowStart(nowEpochMs: Long): Long =
        nowEpochMs - liveReconnectConfiguration.rollingWindowMs

    fun stablePlaybackResetsReconnectPressure(stableForMs: Long): Boolean =
        stableForMs >= liveReconnectConfiguration.minimumStablePlaybackBeforeResetMs

    /**
     * The terminal failure when the live reconnect budget is spent. When the last attempt was refused
     * by the provider (401/403), that is what the viewer is told — "the provider refused", not "the
     * network" — since every re-mint reached the provider and was turned away.
     */
    /**
     * What a spent live reconnect budget becomes.
     *
     * A provider refusal stays the refusal (terminal). A Media3 budget spent on a network failure
     * (an HTTP rejection Media3 maps to NETWORK_UNREACHABLE, or a timeout) becomes HANDOFF_ELIGIBLE:
     * the reducer then spends the incident's one handoff on libmpv before showing the error. Fleet
     * 11-17: TVs that played hours on libmpv started nothing once Media3 led live, because these
     * failures only ever retried Media3. libmpv exhausting is terminal (it already is the fallback),
     * and the reducer's handoffIssued flag stops any ping-pong.
     */
    fun liveReconnectExhaustedFailure(
        lastAttemptFailure: PlaybackFailure? = null,
        failedEngine: EngineType? = null,
    ): PlaybackFailure =
        if (lastAttemptFailure?.code == FailureCode.AUTHORIZATION_REJECTED) {
            lastAttemptFailure.copy(phase = FailurePhase.RECOVERY, retryability = Retryability.FATAL)
        } else {
            PlaybackFailure(
                code = FailureCode.LIVE_RECONNECT_EXHAUSTED,
                domain = FailureDomain.NETWORK,
                phase = FailurePhase.RECOVERY,
                retryability = if (exhaustionHandsOff(lastAttemptFailure, failedEngine)) {
                    Retryability.HANDOFF_ELIGIBLE
                } else {
                    Retryability.FATAL
                },
                // A provider that kept answering 5xx is a server problem, not the viewer's network:
                // the status survives so the final message can say so. (Every attempt's own diagnostic
                // already reports its http_status, 456 included.)
                httpStatus = lastAttemptFailure?.httpStatus?.takeIf { it in 500..599 },
                statusProvenance = lastAttemptFailure?.statusProvenance?.takeIf { lastAttemptFailure.httpStatus in 500..599 },
            )
        }

    private fun exhaustionHandsOff(lastAttemptFailure: PlaybackFailure?, failedEngine: EngineType?): Boolean =
        failedEngine == EngineType.MEDIA3 &&
            lastAttemptFailure != null &&
            // F-3: a refused port refuses libmpv too; handing it over only added another ~40 s before the error.
            !lastAttemptFailure.connectionRefused &&
            lastAttemptFailure.domain == FailureDomain.NETWORK &&
            lastAttemptFailure.code in setOf(FailureCode.NETWORK_UNREACHABLE, FailureCode.NETWORK_TIMEOUT)

    /** Adapters report authorization evidence; provider-link freshness is a core concern. */
    fun normalizeAuthorizationRecovery(
        failure: PlaybackFailure,
        providerCanMintFreshRequest: Boolean,
    ): PlaybackFailure {
        if (failure.domain != FailureDomain.AUTHORIZATION_PROVIDER_LIMIT ||
            failure.code != FailureCode.AUTHORIZATION_REJECTED
        ) return failure
        return failure.copy(
            retryability = if (providerCanMintFreshRequest) {
                Retryability.RETRYABLE_WITH_FRESH_REQUEST
            } else {
                Retryability.FATAL
            },
        )
    }

    private fun select(input: SelectionInput, handoff: Boolean): Selection {
        val requirements = input.requirements
        // The filters run in this order and each is pure; counting what each removes changes
        // nothing about which graphs survive, it only records why none did.
        val filters: List<Pair<GraphRejectionReason, (PlaybackGraph) -> Boolean>> = listOf(
            GraphRejectionReason.INVALID_GRAPH to PlaybackGraph::isStructurallyValid,
            GraphRejectionReason.ENGINE_OR_SURFACE to { it.engine in requirements.eligibleEngines },
            GraphRejectionReason.HANDOFF_EXCLUDED to { it.engine !in input.excludedEngines },
            GraphRejectionReason.SECURE_OUTPUT to { !requirements.secureOutputRequired || it.secureOutput },
            GraphRejectionReason.ENGINE_OR_SURFACE to { it.surfaceMode in requirements.allowedSurfaceModes },
            GraphRejectionReason.DECODER_PREFERENCE to { decoderEligible(it, requirements) },
            GraphRejectionReason.AUDIO_OUTPUT_PREFERENCE to { audioEligible(it, requirements.audioOutput) },
            GraphRejectionReason.GPU_RENDER to {
                it.outputProfile != GraphOutputProfile.MPV_RENDER ||
                    requirements.gpuRenderingAllowed && it.surfaceMode == SurfaceMode.GPU_RENDER
            },
            // Live always keeps the direct output (owner decision 2026-11-19): on a budget box the GPU
            // render path stutters at 4K, and subtitles are best-effort on live.
            GraphRejectionReason.SUBTITLE_FIDELITY to {
                requirements.liveContent || !(it.outputProfile == GraphOutputProfile.MPV_DIRECT &&
                    requirements.subtitlesEnabled &&
                    requirements.subtitleFidelity == SubtitleFidelity.FULL)
            },
        )
        var remaining = input.candidates
        val removedBy = linkedMapOf<GraphRejectionReason, Int>()
        var rejectedBy = GraphRejectionReason.NO_CANDIDATES
        for ((reason, keep) in filters) {
            if (remaining.isEmpty()) break
            var kept = remaining.filter(keep)
            // B50: in the guide, "no GPU render" is a preference (preview cost), not a ban: on a
            // software-decode-only box it left nothing to play once Media3 failed. A disallowed GPU
            // budget is still a hard limit, and the graph must still own a real GPU render surface.
            if (kept.isEmpty() && reason == GraphRejectionReason.GPU_RENDER &&
                requirements.profile == SessionProfile.GUIDE &&
                requirements.resourceBudget.gpuCost != ResourceAllowance.DISALLOWED
            ) {
                kept = remaining.filter {
                    it.outputProfile != GraphOutputProfile.MPV_RENDER || it.surfaceMode == SurfaceMode.GPU_RENDER
                }
            }
            // Video is priority, subtitles best-effort (owner decision 2026-08-28): subtitle fidelity
            // may steer the choice, never leave nothing to play. Without this, FULL fidelity on a box
            // with no GPU render budget failed every live channel (Onn 8YSK95Q6, 96 users / 30 days).
            if (reason in SOFT_FILTERS && kept.isEmpty()) continue
            val removed = remaining.size - kept.size
            if (removed > 0) {
                removedBy[reason] = (removedBy[reason] ?: 0) + removed
                if (kept.isEmpty()) rejectedBy = reason
            }
            remaining = kept
        }
        val eligible = remaining.distinctBy(PlaybackGraph::id)
        val rejected by lazy {
            Selection.Rejected(
                noEligibleGraphFailure(
                    GraphRejection(
                        rejectedBy = rejectedBy,
                        candidateGraphs = input.candidates.size,
                        removedBy = removedBy,
                        stream = StreamFactCodes.from(input.evidence),
                    ),
                ),
            )
        }

        if (eligible.isEmpty()) return rejected

        val engineOrder = effectiveEngineOrder(input.requirements)
        val selected = eligible.minWithOrNull(
            compareBy<PlaybackGraph>(
                { engineOrder.indexOf(it.engine).takeIf { rank -> rank >= 0 } ?: Int.MAX_VALUE },
                { outputRank(it, input.requirements) },
                { decoderRank(it) },
                PlaybackGraph::id,
            ),
        ) ?: return rejected

        val reason = when {
            eligible.size == 1 -> SelectionReason.ONLY_ELIGIBLE_GRAPH
            handoff && input.requirements.profile == SessionProfile.GUIDE &&
                selected.outputProfile == GraphOutputProfile.MPV_DIRECT -> {
                SelectionReason.GUIDE_MPV_DIRECT_FALLBACK
            }
            input.requirements.preferredEngineOrder.isNotEmpty() -> SelectionReason.EFFECTIVE_ENGINE_ORDER
            selected.engine == EngineType.MEDIA3 -> SelectionReason.MEDIA3_DEFAULT
            else -> SelectionReason.EFFECTIVE_ENGINE_ORDER
        }
        return Selection.Selected(selected, reason)
    }

    private fun effectiveEngineOrder(requirements: PlaybackRequirements): List<EngineType> {
        val requested = requirements.preferredEngineOrder
        if (requested.isNotEmpty()) return requested
        return DEFAULT_ENGINE_ORDER.filter(requirements.eligibleEngines::contains)
    }

    private fun outputRank(graph: PlaybackGraph, requirements: PlaybackRequirements): Int {
        // Live is zapped and judged on motion: the zero-copy direct embed wins in every profile
        // (the guide preview always ranked it first; fullscreen used to prefer the GPU render
        // path for subtitles/OSD, which copies every frame through OpenGL — at 4K on a budget SoC
        // that stuttered while the identical stream was smooth in the preview). Keeping the same
        // output path across guide and fullscreen also lets a promote reuse the graph instead of
        // rebuilding it. Non-live keeps GPU render first in fullscreen so mpv can draw subtitles.
        val directFirst = requirements.profile == SessionProfile.GUIDE || requirements.liveContent
        return when (graph.outputProfile) {
            GraphOutputProfile.MEDIA3_STANDARD -> 0
            GraphOutputProfile.MPV_DIRECT -> if (directFirst) 0 else 1
            GraphOutputProfile.MPV_RENDER ->
                if (requirements.profile == SessionProfile.FULLSCREEN && !requirements.liveContent) 0 else 2
        }
    }

    private fun decoderRank(graph: PlaybackGraph): Int = when (graph.decoderMode) {
        DecoderMode.HARDWARE -> 0
        DecoderMode.SOFTWARE -> 1
    }

    private fun decoderEligible(
        graph: PlaybackGraph,
        requirements: PlaybackRequirements,
    ): Boolean = when (requirements.decoderPreference) {
        DecoderPreference.HARDWARE_ONLY -> graph.decoderMode == DecoderMode.HARDWARE
        DecoderPreference.SOFTWARE_ONLY -> graph.decoderMode == DecoderMode.SOFTWARE
        DecoderPreference.AUTO ->
            graph.decoderMode == DecoderMode.HARDWARE || requirements.softwareDecodeFallbackAllowed
    }

    private fun audioEligible(
        graph: PlaybackGraph,
        output: AudioOutputPreference,
    ): Boolean = when (output) {
        AudioOutputPreference.AUTO -> true
        AudioOutputPreference.PASSTHROUGH -> graph.audioMode == AudioMode.PASSTHROUGH
        AudioOutputPreference.PCM -> graph.audioMode == AudioMode.DECODE
    }

    private fun noEligibleGraphFailure(rejection: GraphRejection) = PlaybackFailure(
        code = FailureCode.NO_ELIGIBLE_GRAPH,
        domain = FailureDomain.UNKNOWN,
        phase = FailurePhase.GRAPH_SELECTION,
        retryability = Retryability.FATAL,
        deterministic = true,
        graphRejection = rejection,
    )

    private fun PlaybackNetworkRequest.firstByteLimitMs(): Long =
        minOf(readTimeoutMs.toLong(), callTimeoutMs?.toLong() ?: Long.MAX_VALUE)

    private companion object {
        val DEFAULT_ENGINE_ORDER = listOf(EngineType.MEDIA3, EngineType.LIBMPV)
        val LIVE_STARTUP_PHASES = setOf(
            // 2026-11-19: a live provider that accepts the connection and sends nothing is given up on
            // within the same 15 s budget, not after the 60 s network read timeout.
            WatchdogPhase.FIRST_MEDIA_BYTE,
            WatchdogPhase.BYTES_TO_TRACKS,
            WatchdogPhase.VIDEO_TRACKS_TO_READY,
            WatchdogPhase.READY_TO_FIRST_VIDEO_FRAME,
        )
        /** A phase that begins late in the budget still gets this long to finish. */
        const val MIN_STARTUP_REMAINING_MS = 1_000L
        /** Preferences that rank graphs but must never be the reason nothing plays. */
        val SOFT_FILTERS = setOf(GraphRejectionReason.SUBTITLE_FIDELITY)
        val RECONNECT_DELAYS_MS = longArrayOf(0L, 1_000L, 2_000L, 5_000L, 10_000L, 20_000L)
    }
}

/** Pure, typed VOD audio ladder; video failures are deliberately outside this policy. */
object AudioOutputPolicy {
    fun nextRequirements(
        current: PlaybackRequirements,
        failure: PlaybackFailure,
        failedEngine: EngineType,
    ): PlaybackRequirements? = when (failure.domain) {
        FailureDomain.AUDIO_DECODER -> {
            val alternate = current.preferredEngineOrder.firstOrNull { it != failedEngine }
            if (alternate != null) {
                current.copy(preferredEngineOrder = listOf(alternate) + current.preferredEngineOrder.filterNot { it == alternate })
            } else if (current.audioOutput != AudioOutputPreference.PCM) {
                current.copy(audioOutput = AudioOutputPreference.PCM, audioDownmixToStereo = true)
            } else {
                null
            }
        }
        FailureDomain.AUDIO_SINK -> if (current.audioOutput != AudioOutputPreference.PCM) {
            current.copy(audioOutput = AudioOutputPreference.PCM, audioDownmixToStereo = true)
        } else {
            null
        }
        else -> null
    }
}

/**
 * Pure WP3 resolver: it translates effective intent and runtime evidence into one engine contract.
 * [liveBufferSeconds] is the user's F13 live buffer length ([LiveBufferPolicy]); AUTO keeps
 * LOW_LATENCY_LIVE. [liveFrameRate] is the Live TV "Match frame rate" choice (B316); live ignores the stored
 * VOD [DisplayPreference.frameRate].
 */
class DefaultPlaybackRequirementsResolver(
    private val liveBufferSeconds: Int = LiveBufferPolicy.AUTO,
    private val liveFrameRate: LiveFrameRateSetting = LiveFrameRateSetting.DEFAULT,
) : PlaybackRequirementsResolver {
    override suspend fun resolve(input: PlaybackRequirementsInput): PlaybackResult<PlaybackRequirements> {
        val environment = input.environment
        val capabilities = environment.runtimeCapabilities
        val secureOutputRequired = environment.secureOutputRequired
        val allowedSurfaces = resolveAllowedSurfaces(input, capabilities, secureOutputRequired)
        val engineResolution = resolveEligibleEngines(input, allowedSurfaces)
        val eligibleEngines = engineResolution.engines
        if (eligibleEngines.isEmpty() || allowedSurfaces.isEmpty()) {
            return rejectedRequirements(
                reason = if (allowedSurfaces.isEmpty()) {
                    GraphRejectionReason.ENGINE_OR_SURFACE
                } else {
                    engineResolution.emptiedBy ?: GraphRejectionReason.ENGINE_OR_SURFACE
                },
                evidence = input.evidence,
            )
        }

        val preferences = input.effectivePreferences
        val adaptive = input.evidence.adaptive?.value == true
        val adaptiveCeiling = if (adaptive) {
            resolveAdaptiveCeiling(input, capabilities)
        } else {
            null
        }
        val preferredDimensions = if (adaptive && input.profile == SessionProfile.GUIDE) {
            environment.previewViewport
                ?.cappedBy(capabilities.display.currentDimensions)
                ?.let { preferred -> adaptiveCeiling?.let { preferred.cappedBy(it) } ?: preferred }
        } else {
            null
        }
        val guide = input.profile == SessionProfile.GUIDE
        val gpuAllowed = !guide &&
            environment.resourceBudget.gpuCost != ResourceAllowance.DISALLOWED &&
            SurfaceMode.GPU_RENDER in allowedSurfaces
        val requestedHdr = preferences.video.hdr
        val effectiveHdr = if (guide) {
            if (requestedHdr == HdrPreference.SDR) HdrPreference.SDR else HdrPreference.AUTO
        } else {
            supportedHdr(requestedHdr, capabilities.display.hdrTypes)
        }
        val processingRequested = preferences.audio.downmixToStereo ||
            preferences.audio.normalization ||
            preferences.audio.skipSilence
        val requestedAudioOutput = if (guide) {
            if (processingRequested) AudioOutputPreference.PCM else AudioOutputPreference.AUTO
        } else {
            preferences.audio.output
        }
        val streamAudioCodec = input.evidence.audioCodec?.value
        val passthroughProven = streamAudioCodec != null &&
            streamAudioCodec != AudioCodec.UNKNOWN &&
            streamAudioCodec in capabilities.audioRoute.encodedFormats
        val effectiveAudioOutput = if (
            requestedAudioOutput == AudioOutputPreference.PASSTHROUGH && !passthroughProven
        ) {
            AudioOutputPreference.AUTO
        } else {
            requestedAudioOutput
        }
        val pcmProcessingAllowed = effectiveAudioOutput != AudioOutputPreference.PASSTHROUGH
        // Live uses the low-latency buffer in every profile. The buffer preference is a VOD
        // setting, and the legacy importer marks most upgraded devices CUSTOM without the user
        // ever choosing a buffer; honouring it in fullscreen made every guide->fullscreen promote
        // rebuild the player just to resize a buffer (field: changed_fields=BUFFERING on the Onn).
        val live = input.requestSummary.contentType == ContentType.LIVE
        // Media3 refuses these at ENGINE_START (no reliable generic implementation on the TV path).
        val media3UnsupportedProcessing = (preferences.audio.downmixToStereo && pcmProcessingAllowed) ||
            (preferences.audio.normalization && pcmProcessingAllowed) ||
            preferences.audio.delayMs != 0L ||
            preferences.subtitles.delayMs != 0L
        // Video is priority (owner decision 2026-10-02): when Media3 is the only engine left — a
        // handoff after libmpv failed, DRM, or an explicit pin — start it without the cosmetic
        // processing it cannot apply rather than fail every attempt.
        val dropMedia3Processing = media3UnsupportedProcessing && eligibleEngines == setOf(EngineType.MEDIA3)
        // Fork (B316): live uses its own Live TV choice (default: follow the box's system setting), not the
        // one-shot legacy VOD value. The old forced OFF -> ON_START override switched the HDMI mode even when
        // the box said "never"; the device gate now runs in the output controller (LiveDisplaySwitchPolicy).
        val effectiveFrameRate = if (live) {
            // A stronger stored choice (switch on every rate change) still wins unless Live TV is Off.
            liveFrameRate.toFrameRatePreference().let { live ->
                if (live != FrameRatePreference.OFF &&
                    preferences.display.frameRate == FrameRatePreference.ON_RATE_CHANGE
                ) FrameRatePreference.ON_RATE_CHANGE else live
            }
        } else {
            preferences.display.frameRate
        }
        // F13: a chosen live buffer length is a CUSTOM buffer for live in BOTH profiles (guide and
        // fullscreen agree, so a promote still applies in place); AUTO keeps LOW_LATENCY_LIVE.
        val liveCustomBuffer = if (live) LiveBufferPolicy.customBuffer(liveBufferSeconds) else null
        val effectiveBuffering = when {
            liveCustomBuffer != null -> BufferingPreference.CUSTOM
            live -> BufferingPreference.LOW_LATENCY_LIVE
            else -> preferences.buffering
        }

        return PlaybackResult.Success(
            PlaybackRequirements(
                profile = input.profile,
                priority = if (guide) SessionPriority.STARTUP_SPEED else SessionPriority.QUALITY_AND_STABILITY,
                qualityIntent = if (guide) VideoQualityIntent.PREVIEW else VideoQualityIntent.FULL,
                preferredAdaptiveDimensions = preferredDimensions,
                adaptiveDimensionCeiling = adaptiveCeiling,
                bitrateCeiling = environment.resourceBudget.networkBitrateCeiling.takeIf { adaptive },
                displayModeSwitchAllowed = !guide &&
                    capabilities.display.modeSwitchSupported &&
                    (effectiveFrameRate != FrameRatePreference.OFF ||
                        preferences.display.resolutionMatching),
                retainDisplayMode = guide && live,
                resolutionMatchingEnabled = !guide && preferences.display.resolutionMatching,
                frameRatePreference = if (guide) FrameRatePreference.OFF else effectiveFrameRate,
                liveFrameRateSetting = liveFrameRate.takeIf { live },
                hdrPreference = effectiveHdr,
                decoderPreference = preferences.decoder,
                softwareDecodeFallbackAllowed = preferences.softwareDecodeFallback &&
                    environment.resourceBudget.decoderCost != ResourceAllowance.DISALLOWED &&
                    !capabilities.resources.lowMemory &&
                    capabilities.resources.thermalState in setOf(ThermalState.NOMINAL, ThermalState.FAIR),
                subtitleFidelity = preferences.subtitles.fidelity,
                subtitlesEnabled = preferences.subtitles.enabled,
                audioOutput = effectiveAudioOutput,
                pcmProcessingAllowed = pcmProcessingAllowed,
                buffering = effectiveBuffering,
                customBuffer = liveCustomBuffer ?: preferences.customBuffer.takeIf {
                    effectiveBuffering == BufferingPreference.CUSTOM && !live
                },
                audioDownmixToStereo = preferences.audio.downmixToStereo && pcmProcessingAllowed &&
                    !dropMedia3Processing,
                audioNormalization = preferences.audio.normalization && pcmProcessingAllowed &&
                    !dropMedia3Processing,
                audioSkipSilence = preferences.audio.skipSilence && pcmProcessingAllowed,
                preferredAudioLanguage = preferences.audio.preferredLanguage,
                audioDelayMs = if (dropMedia3Processing) 0L else preferences.audio.delayMs,
                preferredSubtitleLanguage = preferences.subtitles.preferredLanguage,
                subtitleDelayMs = if (dropMedia3Processing) 0L else preferences.subtitles.delayMs,
                gpuRenderingAllowed = gpuAllowed,
                eligibleEngines = eligibleEngines,
                preferredEngineOrder = resolveEngineOrder(input, eligibleEngines, media3UnsupportedProcessing),
                allowedSurfaceModes = allowedSurfaces,
                secureOutputRequired = secureOutputRequired,
                resourceBudget = environment.resourceBudget,
                liveContent = input.requestSummary.contentType == ContentType.LIVE,
            ),
        )
    }

    private fun resolveAllowedSurfaces(
        input: PlaybackRequirementsInput,
        capabilities: RuntimeCapabilities,
        secureOutputRequired: Boolean,
    ): Set<SurfaceMode> {
        val environment = input.environment
        if (environment.resourceBudget.surfaceCost == ResourceAllowance.DISALLOWED) return emptySet()
        val supported = buildSet {
            if (capabilities.surfaces.surfaceViewSupported) add(SurfaceMode.SURFACE_VIEW)
            if (capabilities.surfaces.textureViewSupported) add(SurfaceMode.TEXTURE_VIEW)
            if (capabilities.surfaces.nativeEmbedSupported) add(SurfaceMode.NATIVE_EMBED)
            if (capabilities.surfaces.gpuRenderingSupported &&
                environment.resourceBudget.gpuCost != ResourceAllowance.DISALLOWED
            ) {
                add(SurfaceMode.GPU_RENDER)
            }
        }
        val secureSupported = if (secureOutputRequired) {
            buildSet {
                if (capabilities.surfaces.secureSurfaceSupported) add(SurfaceMode.SURFACE_VIEW)
                if (capabilities.surfaces.secureNativeEmbedSupported) add(SurfaceMode.NATIVE_EMBED)
                if (capabilities.surfaces.secureGpuRenderingSupported) add(SurfaceMode.GPU_RENDER)
            }
        } else {
            supported
        }
        return environment.allowedSurfaceModes
            .intersect(supported)
            .intersect(secureSupported)
    }

    /** [emptiedBy] names the constraint that left no engine; null while engines remain. */
    private class EngineResolution(val engines: Set<EngineType>, val emptiedBy: GraphRejectionReason?)

    private fun resolveEligibleEngines(
        input: PlaybackRequirementsInput,
        allowedSurfaces: Set<SurfaceMode>,
    ): EngineResolution {
        val surfaceEligible = buildSet {
            if (allowedSurfaces.any { it == SurfaceMode.SURFACE_VIEW || it == SurfaceMode.TEXTURE_VIEW }) {
                add(EngineType.MEDIA3)
            }
            if (allowedSurfaces.any { it == SurfaceMode.NATIVE_EMBED || it == SurfaceMode.GPU_RENDER }) {
                add(EngineType.LIBMPV)
            }
        }
        val hasDrm = input.requestSummary.hasDrm || input.evidence.drmScheme != null
        val drmEligible = if (hasDrm) setOf(EngineType.MEDIA3) else EngineType.entries.toSet()
        // No Media3 RTMP data source in the build, and Media3 only speaks RTP inside RTSP.
        val schemeEligible = if (input.requestSummary.scheme.lowercase() in MEDIA3_UNSUPPORTED_SCHEMES) {
            setOf(EngineType.LIBMPV)
        } else {
            EngineType.entries.toSet()
        }
        var eligible = input.environment.eligibleEngines.intersect(surfaceEligible)
        var emptiedBy = GraphRejectionReason.ENGINE_OR_SURFACE.takeIf { eligible.isEmpty() }
        eligible = eligible.intersect(drmEligible).intersect(schemeEligible)
        if (emptiedBy == null && eligible.isEmpty()) emptiedBy = GraphRejectionReason.DRM_OR_SCHEME
        val explicit = when (input.effectivePreferences.engine) {
            EnginePreference.AUTO -> null
            EnginePreference.MEDIA3 -> EngineType.MEDIA3
            EnginePreference.LIBMPV -> EngineType.LIBMPV
        }
        if (explicit != null && !input.effectivePreferences.automaticFallback) {
            eligible = eligible.intersect(setOf(explicit))
            if (emptiedBy == null && eligible.isEmpty()) emptiedBy = GraphRejectionReason.ENGINE_PREFERENCE
        }
        return EngineResolution(eligible, emptiedBy)
    }

    private fun resolveEngineOrder(
        input: PlaybackRequirementsInput,
        eligible: Set<EngineType>,
        media3UnsupportedProcessing: Boolean = false,
    ): List<EngineType> {
        val explicit = when (input.effectivePreferences.engine) {
            EnginePreference.AUTO -> emptyList()
            EnginePreference.MEDIA3 -> listOf(EngineType.MEDIA3)
            EnginePreference.LIBMPV -> listOf(EngineType.LIBMPV)
        }
        val productDefault = when (input.requestSummary.contentType) {
            ContentType.LIVE -> LIVE_ENGINE_ORDER
            ContentType.VOD, ContentType.CATCH_UP -> VOD_ENGINE_ORDER
        }
        // Environment order is deterministic compatibility/history evidence. It therefore ranks
        // after an explicit user override but before the product default.
        val requested = explicit + input.environment.preferredEngineOrder + productDefault
        val ordered = requested.distinct().filter(eligible::contains)
        // Never lead with a graph the adapter is certain to refuse; an explicit pin still wins.
        if (media3UnsupportedProcessing && explicit.isEmpty() && EngineType.LIBMPV in ordered) {
            return listOf(EngineType.LIBMPV) + ordered.filter { it != EngineType.LIBMPV }
        }
        return ordered
    }

    private fun resolveAdaptiveCeiling(
        input: PlaybackRequirementsInput,
        capabilities: RuntimeCapabilities,
    ): VideoDimensions? {
        val display = capabilities.display.currentDimensions
        val profileCeiling = if (input.profile == SessionProfile.GUIDE) {
            input.environment.previewViewport?.withHeadroom(PREVIEW_HEADROOM)?.cappedBy(display)
        } else {
            display
        }
        return listOfNotNull(
            profileCeiling,
            input.effectivePreferences.video.maximumDimensions,
            input.environment.resourceBudget.adaptiveDimensionCeiling,
        ).reduceOrNull { current, constraint -> current.cappedBy(constraint) }
    }

    private fun supportedHdr(requested: HdrPreference, available: Set<HdrType>): HdrPreference = when (requested) {
        HdrPreference.AUTO, HdrPreference.SDR -> requested
        HdrPreference.HDR10 -> if (HdrType.HDR10 in available) requested else HdrPreference.AUTO
        HdrPreference.DOLBY_VISION -> if (HdrType.DOLBY_VISION in available) requested else HdrPreference.AUTO
    }

    private fun rejectedRequirements(
        reason: GraphRejectionReason,
        evidence: StreamEvidence,
    ): PlaybackResult.Failure = PlaybackResult.Failure(
        PlaybackFailure(
            code = FailureCode.NO_ELIGIBLE_GRAPH,
            domain = FailureDomain.DEVICE_RESOURCE,
            phase = FailurePhase.GRAPH_SELECTION,
            retryability = Retryability.FATAL,
            deterministic = true,
            // Graphs are never built on this path, so there is no candidate count.
            graphRejection = GraphRejection(rejectedBy = reason, stream = StreamFactCodes.from(evidence)),
        ),
    )

    private fun VideoDimensions.cappedBy(other: VideoDimensions): VideoDimensions = VideoDimensions(
        width = minOf(width, other.width),
        height = minOf(height, other.height),
    )

    private fun VideoDimensions.withHeadroom(multiplier: Double): VideoDimensions = VideoDimensions(
        width = kotlin.math.ceil(width * multiplier).toInt(),
        height = kotlin.math.ceil(height * multiplier).toInt(),
    )

    private companion object {
        const val PREVIEW_HEADROOM = 1.5
        val LIVE_ENGINE_ORDER = listOf(EngineType.LIBMPV, EngineType.MEDIA3)
        val VOD_ENGINE_ORDER = listOf(EngineType.MEDIA3, EngineType.LIBMPV)
    }
}

/** Conservative transition classification; adapters do not weaken this contract implicitly. */
object PlaybackRequirementsDiffClassifier {
    fun classify(previous: PlaybackRequirements, next: PlaybackRequirements): PlaybackRequirementsDiff {
        val changed = buildSet {
            if (previous.profile != next.profile) add(RequirementsField.PROFILE)
            if (previous.preferredAdaptiveDimensions != next.preferredAdaptiveDimensions ||
                previous.adaptiveDimensionCeiling != next.adaptiveDimensionCeiling
            ) add(RequirementsField.ADAPTIVE_QUALITY)
            if (previous.bitrateCeiling != next.bitrateCeiling) add(RequirementsField.NETWORK_BITRATE)
            if (previous.displayModeSwitchAllowed != next.displayModeSwitchAllowed ||
                previous.retainDisplayMode != next.retainDisplayMode ||
                previous.resolutionMatchingEnabled != next.resolutionMatchingEnabled ||
                previous.frameRatePreference != next.frameRatePreference ||
                previous.liveFrameRateSetting != next.liveFrameRateSetting
            ) add(RequirementsField.DISPLAY_OUTPUT)
            if (previous.hdrPreference != next.hdrPreference) add(RequirementsField.HDR)
            if (previous.decoderPreference != next.decoderPreference ||
                previous.softwareDecodeFallbackAllowed != next.softwareDecodeFallbackAllowed
            ) add(RequirementsField.DECODER)
            if (previous.subtitlesEnabled != next.subtitlesEnabled ||
                previous.preferredSubtitleLanguage != next.preferredSubtitleLanguage ||
                previous.subtitleDelayMs != next.subtitleDelayMs
            ) add(RequirementsField.SUBTITLE_SELECTION)
            if (previous.subtitleFidelity != next.subtitleFidelity) {
                add(RequirementsField.SUBTITLE_RENDERER)
            }
            if (previous.audioOutput != next.audioOutput ||
                previous.pcmProcessingAllowed != next.pcmProcessingAllowed
            ) add(RequirementsField.AUDIO_OUTPUT)
            if (previous.audioDownmixToStereo != next.audioDownmixToStereo ||
                previous.audioNormalization != next.audioNormalization
            ) add(RequirementsField.AUDIO_PIPELINE)
            if (previous.audioSkipSilence != next.audioSkipSilence) {
                add(RequirementsField.AUDIO_RUNTIME_PROCESSING)
            }
            if (previous.preferredAudioLanguage != next.preferredAudioLanguage ||
                previous.audioDelayMs != next.audioDelayMs
            ) add(RequirementsField.AUDIO_SELECTION)
            if (previous.buffering != next.buffering || previous.customBuffer != next.customBuffer) {
                add(RequirementsField.BUFFERING)
            }
            if (previous.gpuRenderingAllowed != next.gpuRenderingAllowed) add(RequirementsField.GPU_RENDERING)
            if (previous.eligibleEngines != next.eligibleEngines) add(RequirementsField.ENGINE_ELIGIBILITY)
            if (previous.preferredEngineOrder != next.preferredEngineOrder) add(RequirementsField.ENGINE_ORDER)
            if (previous.allowedSurfaceModes != next.allowedSurfaceModes) add(RequirementsField.SURFACE_ELIGIBILITY)
            if (previous.secureOutputRequired != next.secureOutputRequired) add(RequirementsField.SECURE_OUTPUT)
            if (previous.resourceBudget != next.resourceBudget) add(RequirementsField.RESOURCE_BUDGET)
        }
        // For live content the direct embed outranks the GPU render path in every profile (see
        // PlaybackPolicy.outputRank), so a GPU permission flip alone can never change the selected
        // graph: a guide->fullscreen promote keeps the playing graph instead of rebuilding it.
        val reselectFields = if (next.liveContent) RESELECT_FIELDS - RequirementsField.GPU_RENDERING else RESELECT_FIELDS
        val impact = when {
            changed.any(reselectFields::contains) -> ChangeImpact.RESELECT_GRAPH
            changed.any(REBUILD_FIELDS::contains) -> ChangeImpact.REBUILD_CURRENT_GRAPH
            else -> ChangeImpact.APPLY_IN_PLACE
        }
        return PlaybackRequirementsDiff(impact, changed)
    }

    private val RESELECT_FIELDS = setOf(
        RequirementsField.DECODER,
        RequirementsField.SUBTITLE_RENDERER,
        RequirementsField.AUDIO_OUTPUT,
        RequirementsField.GPU_RENDERING,
        RequirementsField.ENGINE_ELIGIBILITY,
        RequirementsField.ENGINE_ORDER,
        RequirementsField.SURFACE_ELIGIBILITY,
        RequirementsField.SECURE_OUTPUT,
    )
    // DISPLAY_OUTPUT is deliberately absent: neither engine reads the display fields. The output
    // controller owns mode switching and the in-place apply path re-runs it on the same
    // generation, so it performs the one ON_START switch a rebuild used to buy (field: the
    // guide->fullscreen promote rebuilt the player for ~3.5s just to switch refresh rate).
    private val REBUILD_FIELDS = setOf(
        RequirementsField.HDR,
        RequirementsField.BUFFERING,
        RequirementsField.AUDIO_PIPELINE,
    )
}

/** URL schemes Media3 cannot open in this build; such links go to libmpv up front. */
private val MEDIA3_UNSUPPORTED_SCHEMES = setOf("rtmp", "rtmps", "rtmpe", "rtmpt", "rtmpte", "rtp")
