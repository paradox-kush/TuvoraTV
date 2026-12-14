package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.contracts.LivePauseControl
import com.nuvio.tv.core.contracts.LivePauseControlFactory
import com.nuvio.tv.core.contracts.LivePauseControlRequest
import com.nuvio.tv.core.contracts.LivePausePhase
import com.nuvio.tv.core.contracts.LivePauseView
import com.nuvio.tv.core.picture.LivePicturePort
import com.nuvio.tv.ui.screens.player.clean.live.CleanLivePauseEngine
import com.nuvio.tv.core.picture.PictureChoice
import com.nuvio.tv.data.local.LivePicturePreferences
import com.nuvio.tv.data.local.LiveSoundTimingPreferences
import com.nuvio.tv.core.sound.LiveSoundTimingPort
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingActions
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingFollower
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingState
import com.nuvio.tv.ui.screens.player.clean.live.LivePictureFollower
import com.nuvio.tv.ui.screens.player.clean.live.LiveSpeedFollower
import android.app.Activity
import android.content.Context
import android.util.Log
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.playback.core.PlaybackProfileId
import com.nuvio.tv.playback.core.PlaybackSnapshot
import com.nuvio.tv.playback.core.PlaybackTrackId
import com.nuvio.tv.playback.core.ProviderSelectionId
import com.nuvio.tv.playback.core.SessionProfile
import com.nuvio.tv.core.analytics.PlaybackBreadcrumbTracker
import com.nuvio.tv.playback.live.LivePlaybackBreadcrumbs
import com.nuvio.tv.playback.core.VideoDimensions
import com.nuvio.tv.playback.host.AndroidCleanLiveHostFactory
import com.nuvio.tv.playback.host.AndroidCleanLiveHostInput
import com.nuvio.tv.playback.host.CleanLiveHost
import com.nuvio.tv.playback.host.CleanLiveHostFactory
import com.nuvio.tv.playback.live.LiveChannelNavigationPort
import com.nuvio.tv.playback.live.LiveTuneDeadlinePolicy
import com.nuvio.tv.playback.live.LivePlaybackOutcomePolicy
import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.LoadSurface
import com.nuvio.tv.playback.live.LiveZapSettlePolicy
import com.nuvio.tv.playback.live.LiveChannelSelectionPort
import com.nuvio.tv.playback.live.LiveChannelTarget
import com.nuvio.tv.playback.live.LiveInitialFailure
import com.nuvio.tv.playback.live.LiveInitialRequest
import com.nuvio.tv.playback.live.LiveInitialResult
import com.nuvio.tv.playback.live.LiveMediaFingerprint
import com.nuvio.tv.playback.live.LivePlayedHistoryPort
import com.nuvio.tv.playback.live.LivePlayedIdentity
import com.nuvio.tv.playback.live.LiveRelativeFailure
import com.nuvio.tv.playback.live.LiveRelativeRequest
import com.nuvio.tv.playback.live.LiveRelativeResult
import com.nuvio.tv.playback.live.LiveZapDirection
import com.nuvio.tv.playback.mediasession.CleanMediaSessionMetadata
import com.nuvio.tv.playback.ui.LivePlaybackUiPresenter
import com.nuvio.tv.playback.ui.LivePlaybackUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class CleanLiveGuideFailure {
    SELECTION_UNAVAILABLE,
    PROFILE_CHANGED,
    INVALID_TARGET,
    HOST_CREATION_FAILED,
    TUNE_FAILED,
    COMMAND_FAILED,
    RELEASE_FAILED,
}

/** URL-, engine-, and provider-neutral state exposed to the future guide UI. */
sealed interface CleanLiveGuidePlaybackState {
    data object Detached : CleanLiveGuidePlaybackState
    data object Initializing : CleanLiveGuidePlaybackState

    data class Ready(
        val target: LiveChannelTarget,
        val snapshot: PlaybackSnapshot,
        val presentation: LivePlaybackUiState,
        val sessionProfile: SessionProfile,
    ) : CleanLiveGuidePlaybackState {
        override fun toString(): String =
            "CleanLiveGuidePlaybackState.Ready(state=${snapshot.state}, " +
                "sessionProfile=$sessionProfile, target=[REDACTED])"
    }

    data class Rejected(val reason: CleanLiveGuideFailure) : CleanLiveGuidePlaybackState
    data object Released : CleanLiveGuidePlaybackState
}

internal fun interface CleanLiveGuideProfileSource {
    fun activeProfileId(): Int
}

internal fun interface CleanLiveGuideReleaseRetryWait {
    suspend fun await(delayMs: Long)
}

/**
 * Guide-scoped owner for one clean live host. Catalogue loading remains in the legacy guide
 * ViewModel; this owner accepts only stable channel identity and never observes playback URLs or
 * engine objects.
 */
@HiltViewModel
internal class CleanLiveGuidePlaybackViewModel private constructor(
    private val appContext: Context,
    private val profileSource: CleanLiveGuideProfileSource,
    private val hostFactory: CleanLiveHostFactory,
    private val liveSelection: LiveChannelSelectionPort,
    private val liveNavigation: LiveChannelNavigationPort,
    private val playedHistory: LivePlayedHistoryPort,
    ownerDispatcher: CoroutineDispatcher,
    private val releaseRetryWait: CleanLiveGuideReleaseRetryWait,
    picturePort: LivePicturePort,
    soundPort: LiveSoundTimingPort,
    private val livePauseFactory: LivePauseControlFactory,
    private val clock: () -> Long,
    /** F61: the channel quality badge learns from what this preview shows; a no-op in tests that do not care. */
    qualityPort: com.nuvio.tv.playback.live.LiveStreamQualityPort = com.nuvio.tv.playback.live.LiveStreamQualityPort.None,
) : ViewModel() {
    @Inject
    internal constructor(
        @ApplicationContext context: Context,
        profileManager: ProfileManager,
        hostFactory: AndroidCleanLiveHostFactory,
        liveSelection: LiveChannelSelectionPort,
        liveNavigation: LiveChannelNavigationPort,
        playedHistory: LivePlayedHistoryPort,
        livePicture: LivePicturePreferences,
        liveSound: LiveSoundTimingPreferences,
        livePauseFactory: LivePauseControlFactory,
        qualityPort: com.nuvio.tv.playback.live.LiveStreamQualityPort,
    ) : this(
        appContext = context.applicationContext,
        profileSource = CleanLiveGuideProfileSource { profileManager.activeProfileId.value },
        hostFactory = hostFactory,
        liveSelection = liveSelection,
        liveNavigation = liveNavigation,
        playedHistory = playedHistory,
        ownerDispatcher = Dispatchers.Main.immediate,
        releaseRetryWait = CleanLiveGuideReleaseRetryWait { delay(it) },
        picturePort = livePicture,
        soundPort = liveSound,
        livePauseFactory = livePauseFactory,
        clock = { System.currentTimeMillis() },
        qualityPort = qualityPort,
    )

    internal constructor(
        context: Context,
        profileSource: CleanLiveGuideProfileSource,
        hostFactory: CleanLiveHostFactory,
        liveSelection: LiveChannelSelectionPort,
        liveNavigation: LiveChannelNavigationPort,
        playedHistory: LivePlayedHistoryPort = LivePlayedHistoryPort {},
        ownerDispatcher: CoroutineDispatcher,
        releaseRetryWait: CleanLiveGuideReleaseRetryWait = CleanLiveGuideReleaseRetryWait {},
        picturePort: LivePicturePort = LivePicturePort.Unremembered,
        soundPort: LiveSoundTimingPort = LiveSoundTimingPort.Unremembered,
        livePauseFactory: LivePauseControlFactory = LivePauseControlFactory { null },
        clock: () -> Long = { System.currentTimeMillis() },
        @Suppress("UNUSED_PARAMETER") testOnly: Unit = Unit,
    ) : this(
        appContext = context.applicationContext,
        profileSource = profileSource,
        hostFactory = hostFactory,
        liveSelection = liveSelection,
        liveNavigation = liveNavigation,
        playedHistory = playedHistory,
        ownerDispatcher = ownerDispatcher,
        releaseRetryWait = releaseRetryWait,
        picturePort = picturePort,
        soundPort = soundPort,
        livePauseFactory = livePauseFactory,
        clock = clock,
    )

    /** F61: one quality session for the guide; it resets itself whenever the tuned channel changes. */
    private val qualitySession = qualityPort.session()
    private val ownerJob = SupervisorJob()
    private val ownerScope = CoroutineScope(ownerJob + ownerDispatcher)
    private val ownershipMutex = Mutex()
    private val tuneRequests = Channel<ProviderSelectionId>(Channel.CONFLATED)
    private val settledTuneRequests = Channel<ProviderSelectionId>(Channel.CONFLATED)
    private val zapRequests = Channel<LiveZapDirection>(Channel.CONFLATED)
    private val mutableState =
        MutableStateFlow<CleanLiveGuidePlaybackState>(CleanLiveGuidePlaybackState.Detached)

    val state: StateFlow<CleanLiveGuidePlaybackState> = mutableState.asStateFlow()
    private val mutablePendingSelection = MutableStateFlow<ProviderSelectionId?>(null)
    val pendingSelection: StateFlow<ProviderSelectionId?> = mutablePendingSelection.asStateFlow()

    private fun finishSelection(contentId: ProviderSelectionId) {
        mutablePendingSelection.compareAndSet(contentId, null)
    }

    // F28: the picture (aspect + manual zoom) follows the channel on screen, per channel.
    private val pictureFollower = LivePictureFollower(picturePort, ownerScope)
    val picture: StateFlow<PictureChoice> = pictureFollower.picture

    // B268: the channel on screen's sound timing (notice, "Line up sound" panel, per-channel record).
    private val soundFollower = LiveSoundTimingFollower(
        port = soundPort,
        scope = ownerScope,
        applyOffset = { offsetMs -> command { it.setAudioDelayOffsetMs(offsetMs) } },
    )
    val soundTiming: StateFlow<LiveSoundTimingState> = soundFollower.state
    internal val soundTimingActions: LiveSoundTimingActions = soundFollower.actions

    // Live pause / rewind: one control per playing channel, rebuilt on every channel change and
    // disposed with the host (links are minted from the channel it was built for).
    private val mutableLivePause = MutableStateFlow(LivePauseView.OFF)
    val livePause: StateFlow<LivePauseView> = mutableLivePause.asStateFlow()
    private var livePauseControl: LivePauseControl? = null
    private var livePauseJob: Job? = null
    private var livePauseSeq = 0
    private val livePauseInstance = "guide-live-" + System.identityHashCode(this).toString(16)

    private fun bindLivePause(current: CleanLiveHost, target: LiveChannelTarget, profile: PlaybackProfileId) {
        unbindLivePause()
        lateinit var created: LivePauseControl
        val engine = CleanLivePauseEngine(
            host = current,
            metadata = { mediaMetadata(target) },
            retuneLive = {
                current.tune(target.selection, sessionProfile, mediaMetadata(target))
                created.onLiveStarted()
            },
            onNewSession = speedFollower::onSessionStarted,
        )
        created = livePauseFactory.create(
            LivePauseControlRequest(
                instanceId = livePauseInstance + "-" + (++livePauseSeq),
                scope = ownerScope,
                engine = engine,
                profileId = profile,
                selection = target.selection,
            ),
        ) ?: return
        livePauseControl = created
        livePauseJob = ownerScope.launch {
            created.view.collect {
                mutableLivePause.value = it
                speedFollower.onView(it)
            }
        }
        created.onLiveStarted()
    }

    private fun unbindLivePause() {
        livePauseJob?.cancel()
        livePauseJob = null
        livePauseControl?.dispose()
        livePauseControl = null
        mutableLivePause.value = LivePauseView.OFF
        speedFollower.onView(LivePauseView.OFF)
    }

    // F58: speed while time-shifted only (LiveSpeedPolicy). Leaving the shift (Go live, a zap) is 1x again.
    private val speedFollower = LiveSpeedFollower { rate -> ownerScope.launch { command { it.setPlaybackRate(rate) } } }
    val liveSpeed: StateFlow<Float> = speedFollower.speed

    fun requestLiveSpeed(rate: Float) = speedFollower.request(rate)

    private var host: CleanLiveHost? = null
    private var attachedSurfaceOwner: FrameLayout? = null
    private var boundProfileId: PlaybackProfileId? = null
    private var activeTarget: LiveChannelTarget? = null
    private var sessionProfile = SessionProfile.GUIDE
    private var presentationJob: Job? = null
    private var historyRecordTail: Job? = null
    private var pendingPlayed: LivePlayedIdentity? = null
    private var releaseCompleted = false
    private var clearedReleaseLoopStarted = false
    private var attachGeneration = 0L
    private var pendingTuneContentId: ProviderSelectionId? = null
    private var lastAttachInput: GuideAttachInput? = null

    // Playback breadcrumbs (app_exit was_playing, memory sampling): started on rendered output —
    // the preview included, as surface "preview" — and stopped on every exit path: failure
    // snapshot, rebind, release, reject, detach, leave. Promote/collapse is a surface change.
    private val playbackBreadcrumbs = PlaybackBreadcrumbTracker()

    // B256: the viewing's terminal outcome (bounded-load rule). One tracker per host; owner thread only.
    private var outcomeTracker = LivePlaybackOutcomePolicy.Tracker()
    private var outcomeHost: CleanLiveHost? = null
    private var outcomeBackstopJob: Job? = null
    private var outcomeBackstopAtMs: Long? = null
    private val mutableStalled = MutableStateFlow(false)

    /**
     * The wait passed [LivePlaybackOutcomePolicy.WAIT_BACKSTOP_MS] with no picture and no failure: the
     * screen shows it as failed (reason + Retry) even though the session never answered.
     */
    val stalled: StateFlow<Boolean> = mutableStalled.asStateFlow()

    /** F2: one event per terminal live failure (the session's own recovery spent); the guide may fail over on it. */
    class TerminalFailure(val contentId: ProviderSelectionId, val code: com.nuvio.tv.playback.core.FailureCode?) {
        override fun toString(): String = "TerminalFailure(code=$code)"
    }
    private val mutableTerminalFailures = kotlinx.coroutines.flow.MutableSharedFlow<TerminalFailure>(extraBufferCapacity = 4)
    val terminalFailures: kotlinx.coroutines.flow.SharedFlow<TerminalFailure> = mutableTerminalFailures

    /**
     * F2 / bounded-load rule: a tune that never reached the player (the selection refused it, or the zap threw) used to
     * vanish, so a guide waiting on it (the backup failover) never ended. Each such tune is announced once.
     */
    private val mutableRefusedTunes = kotlinx.coroutines.flow.MutableSharedFlow<ProviderSelectionId>(extraBufferCapacity = 4)
    val refusedTunes: kotlinx.coroutines.flow.SharedFlow<ProviderSelectionId> = mutableRefusedTunes

    private val tuneWorker = ownerScope.launch {
        for (contentId in tuneRequests) {
            try {
                performTune(contentId)
            } finally {
                // A request deferred until initial host creation still belongs to attach().
                if (host != null || pendingTuneContentId != contentId) finishSelection(contentId)
            }
        }
    }

    private val settledTuneWorker = ownerScope.launch {
        for (initial in settledTuneRequests) {
            var destination = initial
            delay(LiveZapSettlePolicy.SETTLE_MS)
            while (true) {
                destination = settledTuneRequests.tryReceive().getOrNull() ?: break
            }
            performTune(destination)
        }
    }

    private val zapWorker = ownerScope.launch {
        for (direction in zapRequests) performZap(direction)
    }

    /** Compose-safe entry point; accepted work belongs to the ViewModel scope. */
    fun attachGuide(
        initialContentId: ProviderSelectionId,
        activity: Activity,
        lifecycle: Lifecycle,
        surfaceOwner: FrameLayout,
        previewViewport: VideoDimensions? = null,
    ) {
        if (releaseCompleted || clearedReleaseLoopStarted) return
        mutablePendingSelection.value = initialContentId
        launchContained(CleanLiveGuideFailure.HOST_CREATION_FAILED) {
            attach(initialContentId, activity, lifecycle, surfaceOwner, previewViewport)
        }
    }

    internal suspend fun attach(
        initialContentId: ProviderSelectionId,
        activity: Activity,
        lifecycle: Lifecycle,
        surfaceOwner: FrameLayout,
        previewViewport: VideoDimensions? = null,
    ) {
        try {
            performAttach(initialContentId, activity, lifecycle, surfaceOwner, previewViewport)
        } finally {
            finishSelection(initialContentId)
        }
    }

    private suspend fun performAttach(
        initialContentId: ProviderSelectionId,
        activity: Activity,
        lifecycle: Lifecycle,
        surfaceOwner: FrameLayout,
        previewViewport: VideoDimensions?,
    ) {
        val basis = ownershipMutex.withLock {
            if (releaseCompleted) return
            if (host != null && attachedSurfaceOwner === surfaceOwner) return
            require(surfaceOwner.childCount == 0) {
                "Clean guide playback surface owner must start empty"
            }

            val retainedTarget = activeTarget
            if (host != null && !releaseHostForSurfaceRebind()) return

            val profile = boundProfileId ?: activeProfileIdOrReject() ?: return
            lastAttachInput = GuideAttachInput(
                activity = activity,
                lifecycle = lifecycle,
                surfaceOwner = surfaceOwner,
                previewViewport = previewViewport,
            )
            attachGeneration += 1
            mutableState.value = CleanLiveGuidePlaybackState.Initializing
            AttachBasis(
                generation = attachGeneration,
                profile = profile,
                retainedTarget = retainedTarget,
                activity = activity,
                lifecycle = lifecycle,
                surfaceOwner = surfaceOwner,
                previewViewport = previewViewport,
            )
        }

        // Provider selection may block on storage/provider work. Never hold the ownership lock here:
        // detach/release must remain an affirmative barrier even when this lookup hangs.
        val selected = basis.retainedTarget?.let { LiveInitialResult.Target(it) }
            ?: selectResult(initialContentId, basis.profile)

        var supersedingContentId: ProviderSelectionId? = null
        ownershipMutex.withLock {
            if (!basis.isStillCurrent()) return@withLock
            val pending = pendingTuneContentId
            if (pending != null && pending != initialContentId) {
                pendingTuneContentId = null
                attachGeneration += 1
                supersedingContentId = pending
                return@withLock
            }
            val target = when (selected) {
                is LiveInitialResult.Target -> selected.target
                is LiveInitialResult.Rejected -> {
                    mutableState.value =
                        CleanLiveGuidePlaybackState.Rejected(selected.reason.toGuideFailure())
                    return@withLock
                }
            }
            if (!profileMatches(basis.profile)) {
                mutableState.value =
                    CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.PROFILE_CHANGED)
                return@withLock
            }
            if (!validTarget(target, basis.profile)) {
                mutableState.value =
                    CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.INVALID_TARGET)
                return@withLock
            }
            createAndTune(
                target = target,
                profile = basis.profile,
                activity = basis.activity,
                lifecycle = basis.lifecycle,
                surfaceOwner = basis.surfaceOwner,
                previewViewport = basis.previewViewport,
            )
            val pendingAfterTune = pendingTuneContentId
            pendingTuneContentId = null
            if (host != null && pendingAfterTune != null && pendingAfterTune != target.contentId) {
                tuneRequests.trySend(pendingAfterTune)
            }
        }
        supersedingContentId?.let { latest ->
            attach(
                initialContentId = latest,
                activity = basis.activity,
                lifecycle = basis.lifecycle,
                surfaceOwner = basis.surfaceOwner,
                previewViewport = basis.previewViewport,
            )
        }
    }

    /** Accepted direct-channel work is independent of a Compose caller's coroutine lifetime. */
    fun requestTune(contentId: ProviderSelectionId) {
        if (!releaseCompleted && !clearedReleaseLoopStarted) {
            mutablePendingSelection.value = contentId
            tuneRequests.trySend(contentId)
        }
    }

    /** Exact highlighted destinations are debounced; relative D-pad deltas never enter playback. */
    fun requestSettledTune(contentId: ProviderSelectionId) {
        if (!releaseCompleted && !clearedReleaseLoopStarted) settledTuneRequests.trySend(contentId)
    }

    /**
     * Invalidates playback ownership as soon as the guide selects a different provider/account.
     * Catalogue success is deliberately not a prerequisite: a broken or empty replacement can
     * never leave the previous provider audible behind its error UI.
     */
    fun requestProviderOwnershipChange() {
        if (releaseCompleted || clearedReleaseLoopStarted) return
        launchContained(CleanLiveGuideFailure.RELEASE_FAILED) { invalidateProviderOwnership() }
    }

    internal suspend fun invalidateProviderOwnership() = ownershipMutex.withLock {
        if (releaseCompleted) return@withLock
        attachGeneration += 1
        pendingTuneContentId = null
        mutablePendingSelection.value = null
        activeTarget = null
        pendingPlayed = null
        unbindLivePause()
        val current = host
        if (current != null && !releaseHostForSurfaceRebind()) return@withLock
        mutableState.value = CleanLiveGuidePlaybackState.Detached
    }

    private suspend fun performTune(contentId: ProviderSelectionId) {
        var restart: GuideAttachInput? = null
        val basis: ChannelBasis? = ownershipMutex.withLock {
            if (releaseCompleted) return
            val currentHost = host
            if (currentHost == null) {
                // An account/category update can arrive while initial selection is in flight.
                // Retain the latest request and apply it after the one host has tuned.
                pendingTuneContentId = contentId
                if (mutableState.value !is CleanLiveGuidePlaybackState.Initializing) {
                    restart = lastAttachInput
                }
                return@withLock null
            }
            val currentTarget = activeTarget ?: return
            val profile = boundProfileId ?: return
            if (!profileMatches(profile)) {
                rejectAfterRelease(currentHost, CleanLiveGuideFailure.PROFILE_CHANGED)
                return
            }
            ChannelBasis(currentHost, currentTarget, profile)
        }
        if (basis == null) {
            restart?.let { input ->
                attach(
                    initialContentId = contentId,
                    activity = input.activity,
                    lifecycle = input.lifecycle,
                    surfaceOwner = input.surfaceOwner,
                    previewViewport = input.previewViewport,
                )
            }
            return
        }

        val selected = selectResult(contentId, basis.profile)

        ownershipMutex.withLock {
            if (!basis.isStillCurrent()) return@withLock
            val target = when (selected) {
                is LiveInitialResult.Target -> selected.target
                is LiveInitialResult.Rejected -> {
                    if (selected.reason == LiveInitialFailure.PROFILE_CHANGED) {
                        rejectAfterRelease(basis.host, CleanLiveGuideFailure.PROFILE_CHANGED)
                    } else {
                        mutableRefusedTunes.tryEmit(contentId)
                    }
                    return@withLock
                }
            }
            if (!profileMatches(basis.profile)) {
                rejectAfterRelease(basis.host, CleanLiveGuideFailure.PROFILE_CHANGED)
                return@withLock
            }
            if (!validTarget(target, basis.profile)) {
                mutableRefusedTunes.tryEmit(contentId)
                return@withLock
            }
            // Every channel change after the initial tune uses the session's zap release barrier.
            acceptTarget(basis.host, target, basis.profile)
        }
    }

    /** Remote repeats are serialized, with only the newest pending repeat retained. */
    fun requestZap(direction: LiveZapDirection) {
        if (!releaseCompleted && !clearedReleaseLoopStarted) zapRequests.trySend(direction)
    }

    private suspend fun performZap(direction: LiveZapDirection) {
        val basis = ownershipMutex.withLock {
            if (releaseCompleted) return
            val currentHost = host ?: return
            val target = activeTarget ?: return
            val profile = boundProfileId ?: return
            if (!profileMatches(profile)) {
                rejectAfterRelease(currentHost, CleanLiveGuideFailure.PROFILE_CHANGED)
                return
            }
            ChannelBasis(currentHost, target, profile)
        }

        val relative = try {
            liveNavigation.relative(
                LiveRelativeRequest(
                    currentContentId = basis.target.contentId,
                    direction = direction,
                    boundProfileId = basis.profile,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }

        ownershipMutex.withLock {
            if (!basis.isStillCurrent()) return@withLock
            val next = when (relative) {
                is LiveRelativeResult.Target -> relative.target
                is LiveRelativeResult.Rejected -> {
                    if (relative.reason == LiveRelativeFailure.PROFILE_CHANGED) {
                        rejectAfterRelease(basis.host, CleanLiveGuideFailure.PROFILE_CHANGED)
                    }
                    return@withLock
                }
            }
            if (!profileMatches(basis.profile)) {
                rejectAfterRelease(basis.host, CleanLiveGuideFailure.PROFILE_CHANGED)
                return@withLock
            }
            if (!validTarget(next, basis.profile)) return@withLock
            acceptTarget(basis.host, next, basis.profile)
        }
    }

    fun requestPromote() {
        if (!releaseCompleted && !clearedReleaseLoopStarted) {
            launchContained(CleanLiveGuideFailure.COMMAND_FAILED) {
                changeSessionProfile(SessionProfile.FULLSCREEN)
            }
        }
    }

    fun requestCollapse() {
        if (!releaseCompleted && !clearedReleaseLoopStarted) {
            launchContained(CleanLiveGuideFailure.COMMAND_FAILED) {
                // The profile first: the live retune reads sessionProfile, and must not tune FULLSCREEN.
                val shifted = GuideLivePausePolicy.goLiveOnCollapse(mutableLivePause.value.phase)
                changeSessionProfile(SessionProfile.GUIDE)
                // The docked preview has no controls to resume a saved part: it shows the live edge.
                if (shifted) livePauseControl?.goLive()
            }
        }
    }

    private suspend fun changeSessionProfile(next: SessionProfile) = ownershipMutex.withLock {
        if (releaseCompleted || sessionProfile == next) return@withLock
        val currentHost = host ?: run {
            // The viewer can ask for fullscreen while initial provider selection is suspended.
            // createAndTune consumes this profile when the single host becomes available.
            sessionProfile = next
            return@withLock
        }
        val profile = boundProfileId ?: return@withLock
        if (!profileMatches(profile)) {
            rejectAfterRelease(currentHost, CleanLiveGuideFailure.PROFILE_CHANGED)
            return@withLock
        }
        try {
            currentHost.changeProfile(next)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableState.value =
                CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.COMMAND_FAILED)
            return@withLock
        }
        if (!profileMatches(profile)) {
            rejectAfterRelease(currentHost, CleanLiveGuideFailure.PROFILE_CHANGED)
            return@withLock
        }
        sessionProfile = next
        publishSnapshot(currentHost.snapshot.value)
    }

    // With live pause bound, Pause / Play go through its controller: it pauses plainly where the stream
    // cannot be buffered and starts the buffer where it can.
    /** Muted previews (game screen): audio track off, not just volume 0. */
    fun requestAudioEnabled(enabled: Boolean) = requestCommand { host -> host.setAudioEnabled(enabled) }

    fun requestPause() = requestCommand { host -> livePauseControl?.onPause() ?: host.pause() }
    fun requestResume() = requestCommand { host -> livePauseControl?.onPlay() ?: host.resume() }
    fun requestRetry() {
        // B256 backstop: a session that never ended its wait has nothing for host.retry() to restart
        // (it restarts only from FAILED/STOPPED), so Retry tunes the channel again.
        if (mutableStalled.value) {
            activeTarget?.contentId?.let(::requestTune)
            return
        }
        requestRetryCommand()
    }

    private fun requestRetryCommand() = requestCommand { host ->
        val control = livePauseControl
        if (control != null && GuideLivePausePolicy.retryGoesToPause(mutableLivePause.value.phase)) {
            control.retry()
        } else {
            host.retry()
        }
    }

    /** Scrub inside the saved window (ms on the window's timeline). */
    fun requestSeekInLivePause(positionMs: Long) = requestCommand { livePauseControl?.seekInWindow(positionMs) }

    /** "Live": leave the saved part and go back to the live edge. */
    fun requestGoLive() = requestCommand { livePauseControl?.goLive() }

    /** F28: change the picture of the channel on screen (aspect cycle, zoom step, reset). */
    fun requestPictureChange(update: (PictureChoice) -> PictureChoice) {
        if (releaseCompleted || clearedReleaseLoopStarted) return
        pictureFollower.change(update) { choice -> command { it.applyPicture(choice.aspectMode, choice.zoom) } }
    }

    private fun followPicture(target: LiveChannelTarget) {
        pictureFollower.follow(target.contentId.value) { choice ->
            command { it.applyPicture(choice.aspectMode, choice.zoom) }
        }
        soundFollower.follow(target.contentId.value)
    }

    /** F28: the live overlay's audio/subtitle pickers. Null subtitle = Off. */
    fun requestAudioTrack(trackId: PlaybackTrackId) = requestCommand { it.selectAudioTrack(trackId) }
    fun requestSubtitleTrack(trackId: PlaybackTrackId?) = requestCommand {
        if (trackId == null) it.disableSubtitles() else it.selectSubtitleTrack(trackId)
    }

    private fun requestCommand(action: suspend (CleanLiveHost) -> Unit) {
        if (!releaseCompleted && !clearedReleaseLoopStarted) {
            launchContained(CleanLiveGuideFailure.COMMAND_FAILED) { command(action) }
        }
    }

    private suspend fun command(action: suspend (CleanLiveHost) -> Unit) =
        ownershipMutex.withLock {
            if (releaseCompleted) return@withLock
            val currentHost = host ?: return@withLock
            val profile = boundProfileId ?: return@withLock
            if (!profileMatches(profile)) {
                rejectAfterRelease(currentHost, CleanLiveGuideFailure.PROFILE_CHANGED)
                return@withLock
            }
            try {
                action(currentHost)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableState.value =
                    CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.COMMAND_FAILED)
                return@withLock
            }
            if (!profileMatches(profile)) {
                rejectAfterRelease(currentHost, CleanLiveGuideFailure.PROFILE_CHANGED)
            }
        }

    private suspend fun createAndTune(
        target: LiveChannelTarget,
        profile: PlaybackProfileId,
        activity: Activity,
        lifecycle: Lifecycle,
        surfaceOwner: FrameLayout,
        previewViewport: VideoDimensions?,
    ) {
        mutableState.value = CleanLiveGuidePlaybackState.Initializing
        val created = try {
            hostFactory.create(
                AndroidCleanLiveHostInput(
                    context = appContext,
                    preferenceProfileId = profile,
                    parentScope = ownerScope,
                    activity = activity,
                    lifecycle = lifecycle,
                    surfaceOwner = surfaceOwner,
                    previewViewport = previewViewport,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logBoundaryFailure("host-create", error)
            mutableState.value =
                CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.HOST_CREATION_FAILED)
            return
        }
        host = created
        attachedSurfaceOwner = surfaceOwner

        if (!profileMatches(profile)) {
            rejectAfterRelease(created, CleanLiveGuideFailure.PROFILE_CHANGED)
            return
        }
        // B247: a tune that never returns would hold the ownership lock forever. null == OUR deadline
        // expired (a caller cancellation throws instead and takes the branch below).
        val acceptedGeneration = try {
            withTimeoutOrNull(LiveTuneDeadlinePolicy.DEADLINE_MS) {
                created.tune(target.selection, sessionProfile, mediaMetadata(target))
            }
        } catch (cancelled: CancellationException) {
            releaseCreatedHost(created)
            throw cancelled
        } catch (_: Exception) {
            rejectAfterRelease(created, CleanLiveGuideFailure.TUNE_FAILED)
            return
        }
        if (acceptedGeneration == null) {
            rejectAfterRelease(created, CleanLiveGuideFailure.TUNE_FAILED)
            return
        }
        if (!profileMatches(profile)) {
            rejectAfterRelease(created, CleanLiveGuideFailure.PROFILE_CHANGED)
            return
        }

        boundProfileId = profile
        activeTarget = target
        followPicture(target)
        pendingPlayed = LivePlayedIdentity(target, profile, acceptedGeneration)
        bindLivePause(created, target, profile)
        publishReady(created)
    }

    private suspend fun acceptTarget(
        currentHost: CleanLiveHost,
        target: LiveChannelTarget,
        profile: PlaybackProfileId,
    ) {
        val previous = activeTarget ?: return
        presentationJob?.cancelAndJoin()
        presentationJob = null
        // The buffer belongs to the channel being left.
        // The control says whether it released the live source / dropped a buffer; the view can lag it.
        val hadBuffer = livePauseControl?.onChannelChanged() ?: false
        val acceptedGeneration = try {
            // B247: bounded, see LiveTuneDeadlinePolicy. A wedged host is released, not kept.
            withTimeoutOrNull(LiveTuneDeadlinePolicy.DEADLINE_MS) {
                currentHost.zap(target.selection, sessionProfile, mediaMetadata(target))
            }
        } catch (cancelled: CancellationException) {
            publishReady(currentHost)
            throw cancelled
        } catch (_: Exception) {
            activeTarget = previous
            mutableRefusedTunes.tryEmit(target.contentId)
            if (hadBuffer) {
                // The host may still be on the buffer that was just deleted: put the channel being left back
                // on its live source, or fail visibly. Never leave a black screen.
                try {
                    val retuned = withTimeoutOrNull(LiveTuneDeadlinePolicy.DEADLINE_MS) {
                        currentHost.tune(previous.selection, sessionProfile, mediaMetadata(previous))
                    }
                    if (retuned == null) {
                        rejectAfterRelease(currentHost, CleanLiveGuideFailure.TUNE_FAILED)
                        return
                    }
                    // Back on live: reapply the mpv live cache plan the buffer had replaced.
                    livePauseControl?.onLiveStarted()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    mutableState.value =
                        CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.TUNE_FAILED)
                    return
                }
            }
            publishReady(currentHost)
            return
        }
        if (acceptedGeneration == null) {
            activeTarget = previous
            rejectAfterRelease(currentHost, CleanLiveGuideFailure.TUNE_FAILED)
            return
        }
        if (!profileMatches(profile)) {
            rejectAfterRelease(currentHost, CleanLiveGuideFailure.PROFILE_CHANGED)
            return
        }

        activeTarget = target
        followPicture(target)
        pendingPlayed = LivePlayedIdentity(target, profile, acceptedGeneration)
        bindLivePause(currentHost, target, profile)
        publishReady(currentHost)
    }

    private suspend fun selectResult(
        contentId: ProviderSelectionId,
        profile: PlaybackProfileId,
    ): LiveInitialResult = try {
        liveSelection.select(LiveInitialRequest(contentId, profile))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        LiveInitialResult.Rejected(LiveInitialFailure.UNAVAILABLE)
    }

    private fun validTarget(target: LiveChannelTarget, profile: PlaybackProfileId): Boolean =
        target.mediaFingerprint == LiveMediaFingerprint.create(target.selection, profile)

    private fun activeProfileIdOrReject(): PlaybackProfileId? {
        val value = profileSource.activeProfileId().takeIf { it > 0 }
        if (value == null) {
            mutableState.value =
                CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.INVALID_TARGET)
        }
        return value?.let { PlaybackProfileId(it.toString()) }
    }

    private fun profileMatches(profile: PlaybackProfileId): Boolean {
        val expected = profile.value.toIntOrNull()?.takeIf { it > 0 } ?: return false
        return profileSource.activeProfileId() == expected
    }

    private fun publishReady(current: CleanLiveHost) {
        if (outcomeHost !== current) {
            outcomeHost = current
            outcomeTracker = LivePlaybackOutcomePolicy.Tracker()
            outcomeBackstopJob?.cancel()
            outcomeBackstopJob = null
            outcomeBackstopAtMs = null
            mutableStalled.value = false
        }
        publishSnapshot(current.snapshot.value)
        presentationJob = ownerScope.launch {
            current.snapshot.collect(::publishSnapshot)
        }
    }

    private fun publishSnapshot(snapshot: PlaybackSnapshot) {
        // TUVORA-ANDROID-TV-R: the provider kind joins libmpv's `native_player` crash context (enum name only).
        activeTarget?.let { com.nuvio.tv.core.diagnostics.NativePlayerBlackBox.noteSourceType(it.selection.sourceType.name) }
        playbackBreadcrumbs.onPhase(
            LivePlaybackBreadcrumbs.phaseOf(snapshot),
            // After onCleared the viewer has left: a late frame must not reopen the viewing.
            activeTarget?.takeUnless { clearedReleaseLoopStarted }
                ?.let { LivePlaybackBreadcrumbs.identityOf(snapshot, it.selection, sessionProfile) },
        )
        val target = activeTarget ?: return
        learnQuality(snapshot, target)
        // The guide renders presentation/target only; live position ticks (500ms) embedded in
        // Ready defeated StateFlow equality and recomposed the whole (already main-thread-bound)
        // guide at 2Hz for zero visual change. The published snapshot is tick-stable; rendered-
        // frame evidence below still consumes the raw snapshot. mpv reports time-pos every frame
        // and moves its live cache window (seekable start/end, duration) with it, so every
        // timeline field is cleared, not just position — the guide reads none of them (live
        // pause has its own flow).
        mutableState.value = CleanLiveGuidePlaybackState.Ready(
            target = target,
            snapshot = snapshot.copy(
                positionMs = 0L,
                bufferedPositionMs = 0L,
                durationMs = null,
                seekableStartMs = null,
                seekableEndMs = null,
            ),
            presentation = LivePlaybackUiPresenter.present(snapshot),
            sessionProfile = sessionProfile,
        )
        acceptRenderedVideoEvidence(snapshot)
        trackOutcome(snapshot, target)
    }

    /** B256: one report per failed or timed-out incident; the backstop ends a wait the session never ends. */
    /** F61: report what is showing so the channel's quality badge is learned for free (LiveStreamQualityPort). */
    private fun learnQuality(snapshot: PlaybackSnapshot, target: LiveChannelTarget) {
        val dims = snapshot.videoOutputFacts.dimensions ?: snapshot.tracks.videoDimensions
        qualitySession.onSnapshot(
            contentId = target.contentId.value,
            started = snapshot.progress.renderedVideoFrame && !snapshot.isBuffering && !snapshot.isReconnecting,
            width = dims?.width,
            height = dims?.height,
            fps = snapshot.videoOutputFacts.frameRate,
            nowMs = clock(),
        )
    }

    private fun trackOutcome(snapshot: PlaybackSnapshot, target: LiveChannelTarget) {
        if (clearedReleaseLoopStarted) return
        outcomeTracker.observe(
            generation = snapshot.generation,
            phase = LivePlaybackOutcomePolicy.phaseOf(snapshot.state),
            failureCode = snapshot.failure?.code,
            nowMs = clock(),
        )?.let { reportOutcome(it, target) }
        mutableStalled.value = outcomeTracker.stalled
        armOutcomeBackstop()
    }

    private fun armOutcomeBackstop() {
        val deadline = outcomeTracker.deadlineAtMs
        if (deadline == null) {
            outcomeBackstopJob?.cancel()
            outcomeBackstopJob = null
            outcomeBackstopAtMs = null
            return
        }
        if (outcomeBackstopAtMs == deadline && outcomeBackstopJob?.isActive == true) return
        outcomeBackstopJob?.cancel()
        outcomeBackstopAtMs = deadline
        val tracker = outcomeTracker
        outcomeBackstopJob = ownerScope.launch {
            delay((deadline - clock()).coerceAtLeast(0L))
            if (tracker !== outcomeTracker) return@launch
            tracker.expire(clock())?.let { report -> activeTarget?.let { reportOutcome(report, it) } }
            mutableStalled.value = tracker.stalled
        }
    }

    /** Closed vocabulary only (bounded-load rule 5): never a host, URL, account or channel name. */
    private fun reportOutcome(report: LivePlaybackOutcomePolicy.Report, target: LiveChannelTarget) {
        // F2: the same once-per-incident point is the terminal failure the guide's backup failover listens for.
        mutableTerminalFailures.tryEmit(TerminalFailure(target.contentId, report.failureCode))
        BoundedLoad.report(
            surface = LoadSurface.LIVE_PLAYBACK,
            timedOut = report.outcome == LivePlaybackOutcomePolicy.Outcome.TIMED_OUT,
            durationMs = report.durationMs,
            extra = buildMap {
                put("source_type", target.selection.sourceType.name.lowercase())
                put("view", sessionProfile.name.lowercase())
                report.failureCode?.let { put("failure_code", it.name) }
            },
        )
    }

    private fun acceptRenderedVideoEvidence(snapshot: PlaybackSnapshot) {
        val pending = pendingPlayed ?: return
        when {
            snapshot.generation == pending.generation && snapshot.progress.renderedVideoFrame -> {
                pendingPlayed = null
                val predecessor = historyRecordTail
                historyRecordTail = ownerScope.launch {
                    predecessor?.join()
                    if (!profileMatches(pending.boundProfileId)) return@launch
                    try {
                        playedHistory.record(pending)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Recent-channel persistence is best effort and never fails playback.
                    }
                }
            }
            snapshot.generation > pending.generation -> pendingPlayed = null
        }
    }

    private suspend fun releaseHostForSurfaceRebind(): Boolean {
        val current = host ?: return true
        presentationJob?.cancelAndJoin()
        presentationJob = null
        playbackBreadcrumbs.stop()
        pendingPlayed = null
        unbindLivePause()
        mutableState.value = CleanLiveGuidePlaybackState.Initializing
        return try {
            withContext(NonCancellable) { current.release() }
            if (host === current) host = null
            attachedSurfaceOwner = null
            true
        } catch (_: Exception) {
            mutableState.value =
                CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.RELEASE_FAILED)
            false
        }
    }

    private suspend fun rejectAfterRelease(
        current: CleanLiveHost,
        reason: CleanLiveGuideFailure,
    ) {
        try {
            releaseCreatedHost(current)
            mutableState.value = CleanLiveGuidePlaybackState.Rejected(reason)
        } catch (_: Exception) {
            mutableState.value =
                CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.RELEASE_FAILED)
        }
    }

    private suspend fun releaseCreatedHost(current: CleanLiveHost) {
        presentationJob?.cancelAndJoin()
        presentationJob = null
        playbackBreadcrumbs.stop()
        unbindLivePause()
        withContext(NonCancellable) { current.release() }
        if (host === current) host = null
        attachedSurfaceOwner = null
        pendingPlayed = null
    }

    /**
     * Nonterminal guide disposal. The old host's affirmative barrier completes before a later
     * attach can recreate it; target/profile identity remains available for that reattachment.
     */
    fun detachGuide() {
        if (!releaseCompleted && !clearedReleaseLoopStarted) {
            launchContained(CleanLiveGuideFailure.RELEASE_FAILED) { detach() }
        }
    }

    internal suspend fun detach() = withContext(NonCancellable) {
        ownershipMutex.withLock {
            if (releaseCompleted) return@withLock
            attachGeneration += 1
            pendingTuneContentId = null
            mutablePendingSelection.value = null
            presentationJob?.cancelAndJoin()
            presentationJob = null
            playbackBreadcrumbs.stop()
            unbindLivePause()
            val current = host
            if (current != null) {
                try {
                    current.release()
                } catch (error: Exception) {
                    mutableState.value =
                        CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.RELEASE_FAILED)
                    throw error
                }
                host = null
            }
            attachedSurfaceOwner = null
            pendingPlayed = null
            sessionProfile = SessionProfile.GUIDE
            // The attach input retains an Activity/view tree/lifecycle; keeping it across a
            // detach leaks a destroyed Activity through configuration changes and lets a late
            // tune rebuild against a dead lifecycle. A detached guide waits for the next real
            // attach instead of restarting from stale inputs.
            lastAttachInput = null
            mutableState.value = CleanLiveGuidePlaybackState.Detached
        }
    }

    /** Returns only after the host's provider/engine release barrier has completed. */
    suspend fun releaseBeforeExit() = withContext(NonCancellable) {
        ownershipMutex.withLock {
            if (releaseCompleted) return@withLock
            attachGeneration += 1
            pendingTuneContentId = null
            mutablePendingSelection.value = null
            presentationJob?.cancelAndJoin()
            presentationJob = null
            playbackBreadcrumbs.stop()
            unbindLivePause()
            val current = host
            if (current != null) {
                try {
                    current.release()
                } catch (cancelled: CancellationException) {
                    mutableState.value =
                        CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.RELEASE_FAILED)
                    throw cancelled
                } catch (error: Exception) {
                    mutableState.value =
                        CleanLiveGuidePlaybackState.Rejected(CleanLiveGuideFailure.RELEASE_FAILED)
                    throw error
                }
                host = null
            }
            completeRelease()
        }
    }

    override fun onCleared() {
        // Leaving the guide ends the viewing even if the release barrier has to retry.
        playbackBreadcrumbs.stop()
        if (!ownerJob.isActive || clearedReleaseLoopStarted) return
        clearedReleaseLoopStarted = true
        ownerScope.launch {
            var backoffMs = INITIAL_CLEAR_RELEASE_BACKOFF_MS
            while (ownerJob.isActive && !releaseCompleted) {
                if (runCatching { releaseBeforeExit() }.isSuccess) return@launch
                releaseRetryWait.await(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_CLEAR_RELEASE_BACKOFF_MS)
            }
        }
    }

    private fun completeRelease() {
        playbackBreadcrumbs.stop()
        releaseCompleted = true
        tuneRequests.close()
        settledTuneRequests.close()
        settledTuneWorker.cancel()
        tuneWorker.cancel()
        zapRequests.close()
        zapWorker.cancel()
        pendingPlayed = null
        pendingTuneContentId = null
        mutablePendingSelection.value = null
        historyRecordTail = null
        presentationJob?.cancel()
        presentationJob = null
        unbindLivePause()
        host = null
        attachedSurfaceOwner = null
        boundProfileId = null
        activeTarget = null
        lastAttachInput = null
        mutableState.value = CleanLiveGuidePlaybackState.Released
        ownerJob.cancel()
    }

    private fun mediaMetadata(target: LiveChannelTarget): CleanMediaSessionMetadata =
        CleanMediaSessionMetadata.fromIngress(
            redactedContentFingerprint = target.mediaFingerprint,
            title = target.title,
        )

    private fun ChannelBasis.isStillCurrent(): Boolean =
        !releaseCompleted &&
            host === this.host &&
            activeTarget === target &&
            boundProfileId == profile

    private fun AttachBasis.isStillCurrent(): Boolean =
        !releaseCompleted &&
            attachGeneration == generation &&
            host == null &&
            attachedSurfaceOwner == null

    private fun launchContained(
        failure: CleanLiveGuideFailure,
        block: suspend () -> Unit,
    ) {
        ownerScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logBoundaryFailure("contained-${failure.name.lowercase()}", error)
                mutableState.value = CleanLiveGuidePlaybackState.Rejected(failure)
            }
        }
    }

    /** Failure class and throw site only: useful on TV hardware without logging provider data. */
    private fun logBoundaryFailure(boundary: String, error: Exception) {
        val throwSite = error.stackTrace.firstOrNull()?.toString().orEmpty()
        Log.e(LOG_TAG, "$boundary failed: ${error::class.java.name} at $throwSite")
    }

    private data class ChannelBasis(
        val host: CleanLiveHost,
        val target: LiveChannelTarget,
        val profile: PlaybackProfileId,
    )

    private data class AttachBasis(
        val generation: Long,
        val profile: PlaybackProfileId,
        val retainedTarget: LiveChannelTarget?,
        val activity: Activity,
        val lifecycle: Lifecycle,
        val surfaceOwner: FrameLayout,
        val previewViewport: VideoDimensions?,
    )

    private data class GuideAttachInput(
        val activity: Activity,
        val lifecycle: Lifecycle,
        val surfaceOwner: FrameLayout,
        val previewViewport: VideoDimensions?,
    )

    private fun LiveInitialFailure.toGuideFailure(): CleanLiveGuideFailure = when (this) {
        LiveInitialFailure.UNAVAILABLE -> CleanLiveGuideFailure.SELECTION_UNAVAILABLE
        LiveInitialFailure.PROFILE_CHANGED -> CleanLiveGuideFailure.PROFILE_CHANGED
        LiveInitialFailure.INVALID_TARGET -> CleanLiveGuideFailure.INVALID_TARGET
    }

    private companion object {
        const val LOG_TAG = "CleanLiveGuide"
        const val INITIAL_CLEAR_RELEASE_BACKOFF_MS = 100L
        const val MAX_CLEAR_RELEASE_BACKOFF_MS = 5_000L
    }
}
