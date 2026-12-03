package com.nuvio.tv.playback.android.output

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import com.nuvio.tv.playback.core.ActiveWorkReleaseReason
import com.nuvio.tv.playback.core.DeviceMatchPreference
import com.nuvio.tv.playback.core.FrameRatePreference
import com.nuvio.tv.playback.core.LiveDisplaySwitchLog
import com.nuvio.tv.playback.core.LiveExitRestorePolicy
import com.nuvio.tv.playback.core.LiveFrameRateSetting
import com.nuvio.tv.playback.core.LiveDisplaySwitchPolicy
import com.nuvio.tv.playback.core.LiveDisplaySwitchReport
import com.nuvio.tv.playback.core.LiveDisplaySwitchReportLimiter
import com.nuvio.tv.playback.core.LiveDisplaySwitchSink
import com.nuvio.tv.playback.core.LiveSwitchOutcome
import com.nuvio.tv.playback.core.PlaybackOutputHold
import com.nuvio.tv.playback.core.PlaybackOutputApplication
import com.nuvio.tv.playback.core.PlaybackOutputController
import com.nuvio.tv.playback.core.PlaybackOutputRequest
import com.nuvio.tv.playback.core.PlaybackOutputStatus
import com.nuvio.tv.playback.core.PlaybackResult
import com.nuvio.tv.playback.mediasession.DisplaySwitchLedger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface AndroidDisplayModeHost {
    fun snapshot(): AndroidDisplayModeSnapshot?
    fun requestMode(modeId: Int)

    /** Fork (B316): the box's own "Match content frame rate" choice. UNKNOWN when the host cannot read it. */
    fun deviceMatchPreference(): DeviceMatchPreference = DeviceMatchPreference.UNKNOWN
}

internal class ActivityDisplayModeHost(
    private val activity: Activity,
) : AndroidDisplayModeHost {
    override fun snapshot(): AndroidDisplayModeSnapshot? {
        val display = activity.window.decorView.display ?: return null
        return AndroidDisplayModeSnapshot(
            currentModeId = display.mode.modeId,
            supportedModes = display.supportedModes.map { mode ->
                AndroidDisplayMode(
                    modeId = mode.modeId,
                    width = mode.physicalWidth,
                    height = mode.physicalHeight,
                    refreshRate = mode.refreshRate,
                    alternativeRefreshRates = if (Build.VERSION.SDK_INT >= 31) {
                        mode.alternativeRefreshRates.toList()
                    } else {
                        emptyList()
                    },
                )
            },
        )
    }

    // Fork (B316): DisplayManager.getMatchContentFrameRateUserPreference() exists from API 31 (0 never,
    // 1 seamless only, 2 always, -1 unknown). Raw ints keep the call below the API guard.
    override fun deviceMatchPreference(): DeviceMatchPreference {
        if (Build.VERSION.SDK_INT < 31) return DeviceMatchPreference.PRE_31
        val value = runCatching {
            (activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .matchContentFrameRateUserPreference
        }.getOrNull()
        return DeviceMatchPreference.fromPlatform(Build.VERSION.SDK_INT, value)
    }

    override fun requestMode(modeId: Int) {
        val attributes = activity.window.attributes
        attributes.preferredDisplayModeId = modeId
        activity.window.attributes = attributes
    }
}

internal data class DisplayModeVerificationPolicy(
    val pollIntervalMs: Long = 60L,
    // Fork (B316): ~3 s for the display to report the new mode (was ~1.5 s) before playback is released anyway.
    val maximumPolls: Int = 50,
    val stablePollsRequired: Int = 2,
) {
    init {
        require(pollIntervalMs >= 0)
        require(maximumPolls > 0)
        require(stablePollsRequired > 0 && stablePollsRequired <= maximumPolls)
    }
}

/**
 * Per-player-host Android display owner. All Window access is serialized on Main; ownership is
 * retained across internal graph work and restored only when the session relinquishes playback.
 */
class AndroidPlaybackOutputController internal constructor(
    private val host: AndroidDisplayModeHost,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val verification: DisplayModeVerificationPolicy = DisplayModeVerificationPolicy(),
    private val hold: DisplaySwitchHoldPolicy = DisplaySwitchHoldPolicy(),
    private val clockMs: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val liveSwitchSink: LiveDisplaySwitchSink = LiveDisplaySwitchSink.None,
) : PlaybackOutputController {
    constructor(activity: Activity) : this(
        host = ActivityDisplayModeHost(activity),
        liveSwitchSink = com.nuvio.tv.playback.wiring.PostHogLiveDisplaySwitchSink,
    )

    private val liveReportLimiter = LiveDisplaySwitchReportLimiter()

    private val mutex = Mutex()
    private var latestGeneration: Long? = null
    private var latestFactsRevision: Long = 0
    private var ownerGeneration: Long? = null
    private var originalModeId: Int? = null
    /** The original mode's shape, so restore survives Android renumbering mode ids after standby. */
    private var originalMode: AndroidDisplayMode? = null
    private var lastRequestedModeId: Int? = null
    private var lastRequestedGeneration: Long? = null
    private var lastRequestedFactsRevision: Long? = null
    private var onStartEffectiveGeneration: Long? = null
    /** Fork (B316): the Live TV choice behind the switch this controller owns; null for VOD. */
    private var ownerLiveSetting: LiveFrameRateSetting? = null

    override suspend fun apply(
        request: PlaybackOutputRequest,
    ): PlaybackResult<PlaybackOutputApplication> = withContext(mainDispatcher) {
        mutex.withLock {
            val latest = latestGeneration
            if (latest != null && request.generation < latest) {
                return@withLock success(PlaybackOutputStatus.NOT_REQUESTED)
            }
            if (latest == request.generation && request.facts.revision < latestFactsRevision) {
                return@withLock success(PlaybackOutputStatus.NOT_REQUESTED)
            }
            if (latest != request.generation) {
                latestFactsRevision = 0
                if (originalModeId != null) ownerGeneration = request.generation
            }
            latestGeneration = request.generation
            latestFactsRevision = maxOf(latestFactsRevision, request.facts.revision)

            if (!request.requirements.displayModeSwitchAllowed ||
                (request.requirements.frameRatePreference == FrameRatePreference.OFF &&
                    !request.requirements.resolutionMatchingEnabled)
            ) {
                if (request.requirements.retainDisplayMode) {
                    return@withLock success(PlaybackOutputStatus.DISABLED)
                }
                reportLiveSettingOff(request)
                return@withLock when (val restored = restoreOwnedMode(request.generation)) {
                    RestoreResult.Failed -> success(PlaybackOutputStatus.APPLY_FAILED)
                    RestoreResult.NotConfirmed -> success(PlaybackOutputStatus.APPLY_NOT_CONFIRMED)
                    RestoreResult.Done -> success(PlaybackOutputStatus.DISABLED)
                }
            }
            if (!request.committed) return@withLock success(PlaybackOutputStatus.WAITING_FOR_COMMIT)

            val frameRatePreference = request.requirements.frameRatePreference
            val dimensionsRequired = request.requirements.resolutionMatchingEnabled &&
                (frameRatePreference == FrameRatePreference.OFF ||
                    frameRatePreference == FrameRatePreference.ON_START)
            if (dimensionsRequired && request.facts.dimensions == null) {
                return@withLock success(PlaybackOutputStatus.WAITING_FOR_VIDEO_SIZE)
            }
            val frameRate = request.facts.frameRate
            if (frameRatePreference != FrameRatePreference.OFF &&
                (frameRate == null ||
                    com.nuvio.tv.playback.core.ContentFrameRatePolicy.validOrNull(frameRate) == null)
            ) {
                return@withLock success(PlaybackOutputStatus.WAITING_FOR_FRAME_RATE)
            }
            if (frameRatePreference == FrameRatePreference.ON_START &&
                onStartEffectiveGeneration == request.generation
            ) {
                return@withLock success(PlaybackOutputStatus.ALREADY_EFFECTIVE)
            }

            val snapshot = try {
                host.snapshot()
            } catch (_: Exception) {
                return@withLock success(PlaybackOutputStatus.APPLY_FAILED)
            } ?: return@withLock success(PlaybackOutputStatus.UNSUPPORTED)
            val rawSelection = AndroidDisplayModeSelector.select(
                AndroidDisplayModeSelectionInput(
                    display = snapshot,
                    factualFrameRate = frameRate.takeIf {
                        frameRatePreference != FrameRatePreference.OFF
                    },
                    factualDimensions = request.facts.dimensions,
                    resolutionMatchingEnabled = request.requirements.resolutionMatchingEnabled,
                ),
            )
            // Fork (B316): live frame-rate switches obey the box's own setting and the Live TV choice.
            val gate = if (request.requirements.liveFrameRateSetting != null &&
                frameRatePreference != FrameRatePreference.OFF
            ) {
                gateLiveSwitch(request, snapshot, frameRate, rawSelection)
            } else {
                null
            }
            val selection = gate?.selection ?: rawSelection
            when (selection) {
                AndroidDisplayModeSelection.NoCompatibleMode ->
                    success(PlaybackOutputStatus.NO_COMPATIBLE_MODE)

                AndroidDisplayModeSelection.AlreadyEffective -> {
                    markEffective(request.generation)
                    success(PlaybackOutputStatus.ALREADY_EFFECTIVE)
                }

                is AndroidDisplayModeSelection.Switch -> {
                    if (originalModeId == null) {
                        originalModeId = snapshot.currentModeId
                        originalMode = snapshot.supportedModes.firstOrNull { it.modeId == snapshot.currentModeId }
                    }
                    ownerGeneration = request.generation
                    ownerLiveSetting = request.requirements.liveFrameRateSetting
                    val targetModeId = selection.mode.modeId
                    // Playback is held still from the request until the display has settled, then released
                    // whatever happened (bounded by DisplaySwitchHoldPolicy.maxHoldMs).
                    val startedAt = clockMs()
                    var outcome = LiveSwitchOutcome.DECLINED
                    var switchMs: Long? = null
                    DisplaySwitchLedger.switchStarted()
                    request.hold.begin()
                    try {
                        val requested = requestModeIfNeeded(
                            modeId = targetModeId,
                            generation = request.generation,
                            factsRevision = request.facts.revision,
                        )
                        if (!requested) return@withLock success(PlaybackOutputStatus.APPLY_FAILED)

                        val verified = verifyMode(targetModeId)
                        switchMs = clockMs() - startedAt
                        outcome = when (verified) {
                            VerificationResult.Confirmed -> LiveSwitchOutcome.VERIFIED
                            VerificationResult.NotConfirmed -> LiveSwitchOutcome.TIMEOUT
                            VerificationResult.Failed -> LiveSwitchOutcome.DECLINED
                        }
                        delay(hold.settleAfterConfirmationMs(clockMs() - startedAt))
                        when (verified) {
                            VerificationResult.Confirmed -> {
                                markEffective(request.generation)
                                success(PlaybackOutputStatus.APPLIED)
                            }
                            VerificationResult.NotConfirmed ->
                                success(PlaybackOutputStatus.APPLY_NOT_CONFIRMED)
                            VerificationResult.Failed -> success(PlaybackOutputStatus.APPLY_FAILED)
                        }
                    } finally {
                        withContext(NonCancellable) {
                            DisplaySwitchLedger.switchCompleted(clockMs())
                            request.hold.end()
                            gate?.let { finishLiveSwitch(request, it, outcome, switchMs) }
                        }
                    }
                }
            }
        }
    }

    private class LiveGate(
        val selection: AndroidDisplayModeSelection,
        val report: LiveDisplaySwitchReport,
    )

    /**
     * Runs [LiveDisplaySwitchPolicy] for a live tune. A blocked rate change falls back to resolution matching
     * only (or no switch); the decision is reported once per tune, and a switch is reported after it ends.
     */
    private fun gateLiveSwitch(
        request: PlaybackOutputRequest,
        snapshot: AndroidDisplayModeSnapshot,
        frameRate: Float?,
        raw: AndroidDisplayModeSelection,
    ): LiveGate {
        val setting = checkNotNull(request.requirements.liveFrameRateSetting)
        val devicePref = runCatching { host.deviceMatchPreference() }.getOrDefault(DeviceMatchPreference.UNKNOWN)
        val current = snapshot.supportedModes.firstOrNull { it.modeId == snapshot.currentModeId }
        val target = (raw as? AndroidDisplayModeSelection.Switch)?.mode
        val seamless = target == null || current == null ||
            LiveDisplaySwitchPolicy.isSeamless(target.refreshRate, current.alternativeRefreshRates)
        var decision = LiveDisplaySwitchPolicy.decide(
            LiveDisplaySwitchPolicy.Input(
                appSetting = setting,
                devicePref = devicePref,
                currentHz = current?.refreshRate,
                contentFps = frameRate,
                guide = false,
                seamlessAvailable = seamless,
            ),
        )
        if (decision.switches && raw !is AndroidDisplayModeSelection.Switch) {
            decision = if (raw is AndroidDisplayModeSelection.NoCompatibleMode) {
                LiveDisplaySwitchPolicy.Decision.SKIPPED_UNSUPPORTED
            } else {
                LiveDisplaySwitchPolicy.Decision.SKIPPED_ALREADY_MULTIPLE
            }
        }
        val report = LiveDisplaySwitchReport(
            decision = decision,
            fromHz = current?.refreshRate,
            toHz = target?.refreshRate ?: current?.refreshRate,
            contentFps = frameRate,
            devicePref = devicePref,
            appSetting = setting,
            paused = request.hold !== PlaybackOutputHold.None,
        )
        if (decision.switches) return LiveGate(raw, report)
        reportLive(request.generation, report)
        val selection = if (request.requirements.resolutionMatchingEnabled && request.facts.dimensions != null) {
            AndroidDisplayModeSelector.select(
                AndroidDisplayModeSelectionInput(
                    display = snapshot,
                    factualFrameRate = null,
                    factualDimensions = request.facts.dimensions,
                    resolutionMatchingEnabled = true,
                ),
            )
        } else {
            AndroidDisplayModeSelection.AlreadyEffective
        }
        return LiveGate(selection, report)
    }

    private fun finishLiveSwitch(
        request: PlaybackOutputRequest,
        gate: LiveGate,
        outcome: LiveSwitchOutcome,
        switchMs: Long?,
    ) {
        if (!gate.report.decision.switches) return
        LiveDisplaySwitchLog.recordSwitch(outcome)
        reportLive(request.generation, gate.report.copy(outcome = outcome, switchMs = switchMs))
    }

    /** A live fullscreen tune that will not switch (setting Off, or no mode switching): one report. */
    private fun reportLiveSettingOff(request: PlaybackOutputRequest) {
        val setting = request.requirements.liveFrameRateSetting ?: return
        val current = runCatching { host.snapshot() }.getOrNull()
            ?.let { s -> s.supportedModes.firstOrNull { it.modeId == s.currentModeId } }
        reportLive(
            request.generation,
            LiveDisplaySwitchReport(
                decision = if (setting == com.nuvio.tv.playback.core.LiveFrameRateSetting.OFF) {
                    LiveDisplaySwitchPolicy.Decision.SKIPPED_SETTING_OFF
                } else {
                    LiveDisplaySwitchPolicy.Decision.SKIPPED_UNSUPPORTED
                },
                fromHz = current?.refreshRate,
                toHz = current?.refreshRate,
                contentFps = request.facts.frameRate,
                devicePref = runCatching { host.deviceMatchPreference() }.getOrDefault(DeviceMatchPreference.UNKNOWN),
                appSetting = setting,
            ),
        )
    }

    private fun reportLive(generation: Long, report: LiveDisplaySwitchReport) {
        if (!liveReportLimiter.shouldReport(generation, report.decision, clockMs())) return
        liveSwitchSink.report(report)
    }

    override suspend fun reset(
        releasedGeneration: Long?,
        reason: ActiveWorkReleaseReason,
    ): PlaybackResult<Unit> = withContext(mainDispatcher) {
        mutex.withLock {
            if (reason in PRESERVE_REASONS) return@withLock PlaybackResult.Success(Unit)
            val owner = ownerGeneration
            if (releasedGeneration != null && owner != null && releasedGeneration != owner) {
                return@withLock PlaybackResult.Success(Unit)
            }
            if (!LiveExitRestorePolicy.restoreOnRelease(ownerLiveSetting, reason)) {
                // B316 "On when a channel starts": leaving Live TV keeps the switched mode.
                clearOwnership()
                return@withLock PlaybackResult.Success(Unit)
            }
            when (val restored = restoreOwnedMode(releasedGeneration)) {
                RestoreResult.Done, RestoreResult.NotConfirmed, RestoreResult.Failed ->
                    PlaybackResult.Success(Unit)
            }
        }
    }

    private suspend fun restoreOwnedMode(releasedGeneration: Long?): RestoreResult {
        val originalId = originalModeId ?: run {
            clearGenerationState(releasedGeneration)
            return RestoreResult.Done
        }
        val snapshot = try {
            host.snapshot()
        } catch (_: Exception) {
            return RestoreResult.Failed
        } ?: return RestoreResult.NotConfirmed
        val targetModeId = resolveOriginalModeId(snapshot, originalId) ?: run {
            clearOwnership()
            return RestoreResult.Done
        }
        if (snapshot.currentModeId == targetModeId) {
            clearOwnership()
            return RestoreResult.Done
        }
        val requested = requestModeIfNeeded(
            modeId = targetModeId,
            generation = releasedGeneration,
            factsRevision = null,
        )
        if (!requested) return RestoreResult.Failed
        return when (verifyMode(targetModeId)) {
            VerificationResult.Confirmed -> {
                clearOwnership()
                RestoreResult.Done
            }
            VerificationResult.NotConfirmed -> {
                clearLastRequest()
                RestoreResult.NotConfirmed
            }
            VerificationResult.Failed -> RestoreResult.Failed
        }
    }

    /**
     * Android reassigns non-default mode ids after standby/wake (Kodi PR #27892): a cached id is
     * silently ignored. Prefer the id only while it still names the same shape; otherwise find the
     * mode with the original resolution and refresh rate.
     */
    private fun resolveOriginalModeId(snapshot: AndroidDisplayModeSnapshot, originalId: Int): Int? {
        val shape = originalMode
        val byId = snapshot.supportedModes.firstOrNull { it.modeId == originalId }
        if (byId != null && (shape == null || byId.hasShapeOf(shape))) return byId.modeId
        if (shape == null) return null
        return snapshot.supportedModes.firstOrNull { it.hasShapeOf(shape) }?.modeId
    }

    private fun AndroidDisplayMode.hasShapeOf(other: AndroidDisplayMode): Boolean =
        width == other.width && height == other.height &&
            kotlin.math.abs(refreshRate - other.refreshRate) < SAME_REFRESH_TOLERANCE_HZ

    private fun requestModeIfNeeded(
        modeId: Int,
        generation: Long?,
        factsRevision: Long?,
    ): Boolean {
        if (lastRequestedModeId == modeId &&
            lastRequestedGeneration == generation &&
            lastRequestedFactsRevision == factsRevision
        ) {
            return true
        }
        return try {
            host.requestMode(modeId)
            lastRequestedModeId = modeId
            lastRequestedGeneration = generation
            lastRequestedFactsRevision = factsRevision
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun verifyMode(modeId: Int): VerificationResult {
        var stablePolls = 0
        repeat(verification.maximumPolls) { index ->
            val snapshot = try {
                host.snapshot()
            } catch (_: Exception) {
                return VerificationResult.Failed
            }
            if (snapshot?.currentModeId == modeId) {
                stablePolls += 1
                if (stablePolls >= verification.stablePollsRequired) {
                    return VerificationResult.Confirmed
                }
            } else {
                stablePolls = 0
            }
            if (index < verification.maximumPolls - 1) delay(verification.pollIntervalMs)
        }
        return VerificationResult.NotConfirmed
    }

    private fun markEffective(generation: Long) {
        ownerGeneration = if (originalModeId == null) ownerGeneration else generation
        onStartEffectiveGeneration = generation
    }

    private fun clearGenerationState(generation: Long?) {
        if (generation == null || onStartEffectiveGeneration == generation) {
            onStartEffectiveGeneration = null
        }
    }

    private fun clearOwnership() {
        originalModeId = null
        originalMode = null
        ownerGeneration = null
        ownerLiveSetting = null
        clearLastRequest()
        onStartEffectiveGeneration = null
    }

    private fun clearLastRequest() {
        lastRequestedModeId = null
        lastRequestedGeneration = null
        lastRequestedFactsRevision = null
    }

    private fun success(status: PlaybackOutputStatus) =
        PlaybackResult.Success(PlaybackOutputApplication(status))

    private sealed interface RestoreResult {
        data object Done : RestoreResult
        data object NotConfirmed : RestoreResult
        data object Failed : RestoreResult
    }

    private sealed interface VerificationResult {
        data object Confirmed : VerificationResult
        data object NotConfirmed : VerificationResult
        data object Failed : VerificationResult
    }

    private companion object {
        val PRESERVE_REASONS = setOf(
            ActiveWorkReleaseReason.REBUILD,
            ActiveWorkReleaseReason.RESELECT,
            ActiveWorkReleaseReason.HANDOFF,
            ActiveWorkReleaseReason.SURFACE_LOST,
            // A live zap: the next channel decides; restoring here would cost a second HDMI
            // blackout per channel change.
            ActiveWorkReleaseReason.REPLACE_REQUEST,
        )
        const val SAME_REFRESH_TOLERANCE_HZ = 0.01f
    }
}
