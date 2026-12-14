package com.nuvio.tv.ui.screens.player.clean

import com.nuvio.tv.ui.screens.player.clean.live.LiveSpeedFollower
import com.nuvio.tv.core.contracts.LivePauseControl
import com.nuvio.tv.core.contracts.LivePauseControlFactory
import com.nuvio.tv.core.contracts.LivePauseControlRequest
import com.nuvio.tv.core.contracts.LivePausePhase
import com.nuvio.tv.core.contracts.LivePauseView
import com.nuvio.tv.ui.screens.player.clean.live.CleanLivePauseEngine
import com.nuvio.tv.core.picture.LivePicturePort
import com.nuvio.tv.core.picture.PictureChoice
import com.nuvio.tv.data.local.LivePicturePreferences
import com.nuvio.tv.data.local.LiveSoundTimingPreferences
import com.nuvio.tv.core.sound.LiveSoundTimingPort
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingActions
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingFollower
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingState
import com.nuvio.tv.ui.screens.player.clean.live.LivePictureFollower
import com.nuvio.tv.ui.screens.player.clean.live.LiveReportController
import com.nuvio.tv.ui.screens.player.clean.live.LiveReportState
import com.nuvio.tv.core.telemetry.ReportCategory
import com.nuvio.tv.core.telemetry.ReportResult
import com.nuvio.tv.core.telemetry.ReportSurface
import com.nuvio.tv.core.telemetry.DiagEntry
import com.nuvio.tv.core.telemetry.TelemetryPort
import com.nuvio.tv.core.telemetry.TelemetryService
import android.app.Activity
import android.content.Context
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.playback.core.PlaybackSnapshot
import com.nuvio.tv.playback.core.PlaybackTrackId
import com.nuvio.tv.playback.core.PlaybackProfileId
import com.nuvio.tv.playback.core.SessionProfile
import com.nuvio.tv.core.analytics.PlaybackBreadcrumbTracker
import com.nuvio.tv.playback.live.LivePlaybackBreadcrumbs
import com.nuvio.tv.playback.host.AndroidCleanLiveHostFactory
import com.nuvio.tv.playback.host.AndroidCleanLiveHostInput
import com.nuvio.tv.playback.host.CleanLiveHost
import com.nuvio.tv.playback.host.CleanLiveHostFactory
import com.nuvio.tv.playback.live.LiveChannelNavigationPort
import com.nuvio.tv.playback.live.LiveChannelTarget
import com.nuvio.tv.playback.live.LiveZapSettlePolicy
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
import com.nuvio.tv.ui.navigation.CleanLiveLaunchConsumeFailure
import com.nuvio.tv.ui.navigation.CleanLiveLaunchConsumeResult
import com.nuvio.tv.ui.navigation.CleanLiveLaunchEntry
import com.nuvio.tv.ui.navigation.CleanLiveLaunchMetadata
import com.nuvio.tv.ui.navigation.CleanLiveLaunchOrigin
import com.nuvio.tv.ui.navigation.CleanLiveLaunchStore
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

enum class CleanLivePlayerRejection {
    MISSING,
    EXPIRED,
    PROFILE_MISMATCH,
    HOST_CREATION_FAILED,
    TUNE_FAILED,
    RELEASE_FAILED,
}

sealed interface CleanLivePlayerRouteState {
    data object Initializing : CleanLivePlayerRouteState

    data class Ready(
        val metadata: CleanLiveLaunchMetadata,
        val origin: CleanLiveLaunchOrigin,
        val snapshot: PlaybackSnapshot,
        val presentation: LivePlaybackUiState,
    ) : CleanLivePlayerRouteState {
        override fun toString(): String =
            "CleanLivePlayerRouteState.Ready(origin=$origin, state=${snapshot.state}, " +
                "hasStatus=${presentation.bottomStatusCode != null}, " +
                "hasError=${presentation.bottomErrorCode != null})"
    }

    data class Rejected(
        val reason: CleanLivePlayerRejection,
    ) : CleanLivePlayerRouteState
}

internal fun interface CleanLiveDestinationLaunchConsumer {
    fun consume(routeToken: String, currentProfileId: Int): CleanLiveLaunchConsumeResult
}

internal fun interface CleanLiveDestinationProfileSource {
    fun activeProfileId(): Int
}

internal fun interface CleanLiveReleaseRetryWait {
    suspend fun await(delayMs: Long)
}

/** Injectable settle wait so tests drive the window; production uses [LiveZapSettlePolicy]. */
internal fun interface CleanLiveZapSettleWait {
    suspend fun awaitSettle()
}

/**
 * Destination-scoped clean Live TV owner. Its route is registered in isolation while production
 * live ingresses remain detached until their atomic switch.
 */
@HiltViewModel
internal class CleanLivePlayerViewModel private constructor(
    private val appContext: Context,
    private val launchConsumer: CleanLiveDestinationLaunchConsumer,
    private val profileSource: CleanLiveDestinationProfileSource,
    private val hostFactory: CleanLiveHostFactory,
    private val liveNavigation: LiveChannelNavigationPort,
    private val playedHistory: LivePlayedHistoryPort,
    ownerDispatcher: CoroutineDispatcher,
    private val releaseRetryWait: CleanLiveReleaseRetryWait,
    private val zapSettleWait: CleanLiveZapSettleWait,
    picturePort: LivePicturePort,
    soundPort: LiveSoundTimingPort,
    private val livePauseFactory: LivePauseControlFactory,
    telemetry: TelemetryPort,
    reportDispatcher: CoroutineDispatcher,
    private val playingChannels: com.nuvio.tv.core.contracts.SportsAlertsPlayingChannels,
    /** F61: the channel quality badge learns from what this player shows; a no-op in tests. */
    qualityPort: com.nuvio.tv.playback.live.LiveStreamQualityPort = com.nuvio.tv.playback.live.LiveStreamQualityPort.None,
) : ViewModel() {
    @Inject
    internal constructor(
        @ApplicationContext context: Context,
        launchStore: CleanLiveLaunchStore,
        profileManager: ProfileManager,
        hostFactory: AndroidCleanLiveHostFactory,
        liveNavigation: LiveChannelNavigationPort,
        playedHistory: LivePlayedHistoryPort,
        livePicture: LivePicturePreferences,
        liveSound: LiveSoundTimingPreferences,
        livePauseFactory: LivePauseControlFactory,
        telemetry: TelemetryService,
        playingChannels: com.nuvio.tv.core.contracts.SportsAlertsPlayingChannels,
        qualityPort: com.nuvio.tv.playback.live.LiveStreamQualityPort,
    ) : this(
        appContext = context.applicationContext,
        launchConsumer = CleanLiveDestinationLaunchConsumer(launchStore::consume),
        profileSource = CleanLiveDestinationProfileSource { profileManager.activeProfileId.value },
        hostFactory = hostFactory,
        liveNavigation = liveNavigation,
        playedHistory = playedHistory,
        ownerDispatcher = Dispatchers.Main.immediate,
        releaseRetryWait = CleanLiveReleaseRetryWait { delay(it) },
        zapSettleWait = CleanLiveZapSettleWait { delay(LiveZapSettlePolicy.SETTLE_MS) },
        picturePort = livePicture,
        soundPort = liveSound,
        livePauseFactory = livePauseFactory,
        telemetry = telemetry,
        reportDispatcher = Dispatchers.IO,
        playingChannels = playingChannels,
        qualityPort = qualityPort,
    )

    internal constructor(
        context: Context,
        launchConsumer: CleanLiveDestinationLaunchConsumer,
        profileSource: CleanLiveDestinationProfileSource,
        hostFactory: CleanLiveHostFactory,
        liveNavigation: LiveChannelNavigationPort = LiveChannelNavigationPort {
            LiveRelativeResult.Rejected(LiveRelativeFailure.UNAVAILABLE)
        },
        playedHistory: LivePlayedHistoryPort = LivePlayedHistoryPort {},
        ownerDispatcher: CoroutineDispatcher,
        releaseRetryWait: CleanLiveReleaseRetryWait = CleanLiveReleaseRetryWait {},
        zapSettleWait: CleanLiveZapSettleWait = CleanLiveZapSettleWait {},
        picturePort: LivePicturePort = LivePicturePort.Unremembered,
        soundPort: LiveSoundTimingPort = LiveSoundTimingPort.Unremembered,
        livePauseFactory: LivePauseControlFactory = LivePauseControlFactory { null },
        telemetry: TelemetryPort = UnsentTelemetryPort,
        playingChannels: com.nuvio.tv.core.contracts.SportsAlertsPlayingChannels = com.nuvio.tv.core.contracts.SportsAlertsPlayingChannels.None,
        @Suppress("UNUSED_PARAMETER") testOnly: Unit = Unit,
    ) : this(
        appContext = context.applicationContext,
        launchConsumer = launchConsumer,
        profileSource = profileSource,
        hostFactory = hostFactory,
        liveNavigation = liveNavigation,
        playedHistory = playedHistory,
        ownerDispatcher = ownerDispatcher,
        releaseRetryWait = releaseRetryWait,
        zapSettleWait = zapSettleWait,
        picturePort = picturePort,
        soundPort = soundPort,
        livePauseFactory = livePauseFactory,
        telemetry = telemetry,
        reportDispatcher = ownerDispatcher,
        playingChannels = playingChannels,
    )

    /** F61: one quality session per player; it resets itself when the channel changes. */
    private val qualitySession = qualityPort.session()
    private val ownerJob = SupervisorJob()
    private val ownerScope = CoroutineScope(ownerJob + ownerDispatcher)
    private val ownershipMutex = Mutex()
    private val zapSignal = Channel<Unit>(Channel.CONFLATED)
    private val pendingZapSteps = java.util.concurrent.atomic.AtomicInteger(0)
    private val mutableRouteState =
        MutableStateFlow<CleanLivePlayerRouteState>(CleanLivePlayerRouteState.Initializing)

    val routeState: StateFlow<CleanLivePlayerRouteState> = mutableRouteState.asStateFlow()

    // F28: the picture (aspect + manual zoom) follows the channel on screen, per channel.
    private val pictureFollower = LivePictureFollower(picturePort, ownerScope)
    val picture: StateFlow<PictureChoice> = pictureFollower.picture

    /** F28: change the picture of the channel on screen (aspect cycle, zoom step, reset). */
    fun requestPictureChange(update: (PictureChoice) -> PictureChoice) {
        pictureFollower.change(update) { choice -> command { it.applyPicture(choice.aspectMode, choice.zoom) } }
    }

    // B268: the channel on screen's sound timing (notice, "Line up sound" panel, per-channel record).
    private val soundFollower = LiveSoundTimingFollower(
        port = soundPort,
        scope = ownerScope,
        applyOffset = { offsetMs -> command { it.setAudioDelayOffsetMs(offsetMs) } },
    )
    val soundTiming: StateFlow<LiveSoundTimingState> = soundFollower.state
    internal val soundTimingActions: LiveSoundTimingActions = soundFollower.actions

    // Telemetry v2: the overlay's one-press "Send report", owned here so recomposition can't drop it.
    private val reportController = LiveReportController(telemetry, ownerScope, reportDispatcher)
    val report: StateFlow<LiveReportState> = reportController.state

    /** One press = one send; a press while one is in flight does nothing. */
    fun sendReport(category: ReportCategory, failureCode: String?) {
        if (releaseCompleted || clearedReleaseLoopStarted) return
        reportController.send(category, failureCode)
    }

    /** The error on screen cleared: its report result goes with it. */
    fun clearReport() = reportController.clear()

    /** The channel this player published to sports alerts; it clears only its own. */
    private var publishedChannel: String? = null

    private fun followPicture(channelId: String) {
        // Sports alerts: the channel now playing, so no banner spoils the game being watched.
        publishedChannel?.let(playingChannels::clear)
        playingChannels.set(channelId)
        publishedChannel = channelId
        pictureFollower.follow(channelId) { choice -> command { it.applyPicture(choice.aspectMode, choice.zoom) } }
    }

    // Live pause / rewind: one control per player instance, rebuilt for every channel (links are minted from it).
    private val mutableLivePause = MutableStateFlow(LivePauseView.OFF)
    val livePause: StateFlow<LivePauseView> = mutableLivePause.asStateFlow()
    private var livePauseControl: LivePauseControl? = null
    private var livePauseJob: Job? = null
    private var livePauseSeq = 0
    private val livePauseInstance = "clean-live-" + System.identityHashCode(this).toString(16)

    private fun bindLivePause(current: CleanLiveHost, launch: CleanLiveLaunchEntry) {
        unbindLivePause()
        val engine = CleanLivePauseEngine(
            host = current,
            metadata = { activeMetadata ?: mediaSessionMetadata(launch) },
            retuneLive = { retuneActive(current) },
            onNewSession = speedFollower::onSessionStarted,
        )
        val control = livePauseFactory.create(
            LivePauseControlRequest(
                instanceId = livePauseInstance + "-" + (++livePauseSeq),
                scope = ownerScope,
                engine = engine,
                profileId = launch.playbackProfileId(),
                selection = launch.selection,
            ),
        ) ?: return
        livePauseControl = control
        livePauseJob = ownerScope.launch {
            control.view.collect {
                mutableLivePause.value = it
                speedFollower.onView(it)
            }
        }
        control.onLiveStarted()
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

    fun setLiveSpeed(rate: Float) = speedFollower.request(rate)

    /** "Live": the normal channel open path again (re-mints a single-use link). */
    private suspend fun retuneActive(current: CleanLiveHost) {
        val launch = activeLaunch ?: return
        val metadata = activeMetadata ?: return
        current.tune(launch.selection, SessionProfile.FULLSCREEN, metadata)
        livePauseControl?.onLiveStarted()
    }

    fun seekInLivePause(positionMs: Long) {
        livePauseControl?.seekInWindow(positionMs)
    }

    fun goLive() {
        livePauseControl?.goLive()
    }

    private var initialized = false
    private var releaseCompleted = false
    private var host: CleanLiveHost? = null
    private var activeLaunch: CleanLiveLaunchEntry? = null

    /** The channel's stable id (never a link), for handing the channel on to Multiview. Owner thread (main). */
    val currentContentKey: String? get() = activeLaunch?.target?.contentId?.value
    private var activeMetadata: CleanMediaSessionMetadata? = null
    private var attachedSurfaceOwner: FrameLayout? = null
    private var presentationJob: Job? = null
    private var historyRecordTail: Job? = null
    private var pendingPlayed: LivePlayedIdentity? = null
    private var clearedReleaseLoopStarted = false

    // Playback breadcrumbs (app_exit was_playing, memory sampling): started on rendered output,
    // stopped on every exit path — failure snapshot, rebind, release, reject, leave.
    private val playbackBreadcrumbs = PlaybackBreadcrumbTracker()

    private val zapWorker = ownerScope.launch {
        // Held-remote presses accumulate into signed steps; after the shared settle window
        // (LiveZapSettlePolicy) exactly ONE tune commits, landing precisely N channels away —
        // walking N channels costs one provider connection, not N. Presses that arrive during
        // an in-flight commit re-signal and settle into the next single tune.
        for (signal in zapSignal) {
            zapSettleWait.awaitSettle()
            val steps = pendingZapSteps.getAndSet(0)
            if (steps != 0) performZap(steps)
        }
    }

    /**
     * Enqueues destination attachment on the ViewModel-owned scope. Compose disposal must never
     * cancel initial tune or turn a configuration change into a terminal released destination.
     */
    fun attachDestination(
        routeToken: String,
        activity: Activity,
        lifecycle: Lifecycle,
        surfaceOwner: FrameLayout,
    ) {
        if (clearedReleaseLoopStarted || releaseCompleted) return
        ownerScope.launch {
            initialize(routeToken, activity, lifecycle, surfaceOwner)
        }
    }

    internal suspend fun initialize(
        routeToken: String,
        activity: Activity,
        lifecycle: Lifecycle,
        surfaceOwner: FrameLayout,
    ) = ownershipMutex.withLock {
        if (releaseCompleted) return@withLock
        if (initialized) {
            if (attachedSurfaceOwner === surfaceOwner) return@withLock
            require(surfaceOwner.childCount == 0) {
                "Clean live destination surface owner must start empty"
            }
            val retainedLaunch = activeLaunch ?: return@withLock
            val retainedMetadata = activeMetadata ?: return@withLock
            if (!releaseHostForSurfaceRebind()) return@withLock
            createAndTune(retainedLaunch, retainedMetadata, activity, lifecycle, surfaceOwner)
            return@withLock
        }
        require(surfaceOwner.childCount == 0) {
            "Clean live destination surface owner must start empty"
        }
        initialized = true

        val capturedProfileId = profileSource.activeProfileId()
        val launch = when (
            val consumed = launchConsumer.consume(routeToken, capturedProfileId)
        ) {
            is CleanLiveLaunchConsumeResult.Ready -> consumed.entry
            is CleanLiveLaunchConsumeResult.Rejected -> {
                mutableRouteState.value = CleanLivePlayerRouteState.Rejected(consumed.reason.toRouteReason())
                completeRelease()
                return@withLock
            }
        }
        val metadata = mediaSessionMetadata(launch)
        activeLaunch = launch
        activeMetadata = metadata
        createAndTune(launch, metadata, activity, lifecycle, surfaceOwner)
    }

    private suspend fun createAndTune(
        launch: CleanLiveLaunchEntry,
        metadata: CleanMediaSessionMetadata,
        activity: Activity,
        lifecycle: Lifecycle,
        surfaceOwner: FrameLayout,
    ) {
        val created = try {
            hostFactory.create(
                AndroidCleanLiveHostInput(
                    context = appContext,
                    preferenceProfileId = PlaybackProfileId(launch.activeProfileId.toString()),
                    parentScope = ownerScope,
                    activity = activity,
                    lifecycle = lifecycle,
                    surfaceOwner = surfaceOwner,
                ),
            )
        } catch (cancelled: CancellationException) {
            completeRelease()
            throw cancelled
        } catch (_: Exception) {
            mutableRouteState.value =
                CleanLivePlayerRouteState.Rejected(CleanLivePlayerRejection.HOST_CREATION_FAILED)
            completeRelease()
            return
        }
        host = created
        attachedSurfaceOwner = surfaceOwner

        if (profileSource.activeProfileId() != launch.activeProfileId) {
            rejectAfterRelease(created, CleanLivePlayerRejection.PROFILE_MISMATCH)
            return
        }

        val acceptedGeneration = try {
            created.tune(launch.selection, SessionProfile.FULLSCREEN, metadata)
        } catch (cancelled: CancellationException) {
            releaseCreatedHost(created)
            throw cancelled
        } catch (_: Exception) {
            rejectAfterRelease(created, CleanLivePlayerRejection.TUNE_FAILED)
            return
        }
        if (profileSource.activeProfileId() != launch.activeProfileId) {
            rejectAfterRelease(created, CleanLivePlayerRejection.PROFILE_MISMATCH)
            return
        }

        pendingPlayed = LivePlayedIdentity(
            target = launch.target,
            boundProfileId = launch.playbackProfileId(),
            generation = acceptedGeneration,
        )
        followPicture(launch.target.contentId.value)
        soundFollower.follow(launch.target.contentId.value)
        bindLivePause(created, launch)
        publishReady(created, launch.metadata, launch.origin)
    }

    // With live pause bound, Pause / Play go through its controller: it pauses plainly where the stream
    // cannot be buffered and starts the buffer where it can.
    suspend fun pause() {
        val control = livePauseControl
        if (control != null) control.onPause() else command { it.pause() }
    }

    suspend fun resume() {
        val control = livePauseControl
        if (control != null) control.onPlay() else command { it.resume() }
    }

    suspend fun retry() {
        val control = livePauseControl
        if (control != null && mutableLivePause.value.phase == LivePausePhase.FAILED) {
            control.retry()
        } else {
            command { it.retry() }
        }
    }

    /** F28: the live overlay's audio/subtitle pickers. Null subtitle = Off. */
    suspend fun selectAudioTrack(trackId: PlaybackTrackId) = command { it.selectAudioTrack(trackId) }
    suspend fun selectSubtitleTrack(trackId: PlaybackTrackId?) = command {
        if (trackId == null) it.disableSubtitles() else it.selectSubtitleTrack(trackId)
    }

    /**
     * Remote presses accumulate as signed steps behind one ViewModel-owned settled worker; the
     * committed tune lands exactly where the presses aimed. Compose lifetime never owns an
     * accepted channel command.
     */
    fun requestZap(direction: LiveZapDirection) {
        if (releaseCompleted || clearedReleaseLoopStarted) return
        // No report state survives a zap: the new channel has its own story.
        reportController.clear()
        pendingZapSteps.addAndGet(if (direction == LiveZapDirection.NEXT) 1 else -1)
        zapSignal.trySend(Unit)
    }

    private suspend fun performZap(steps: Int) {
        val basis = ownershipMutex.withLock {
            if (releaseCompleted) return
            val currentHost = host ?: return
            val currentLaunch = activeLaunch ?: return
            if (profileSource.activeProfileId() != currentLaunch.activeProfileId) {
                rejectAfterRelease(currentHost, CleanLivePlayerRejection.PROFILE_MISMATCH)
                return
            }
            ZapBasis(currentHost, currentLaunch)
        }

        // The accumulated steps walk the provider-neutral ring from the playing channel to the
        // exact aimed channel; lookups are local, only the final target costs a connection.
        val direction = if (steps > 0) LiveZapDirection.NEXT else LiveZapDirection.PREVIOUS
        var profileChanged = false
        var resolvedTarget: LiveChannelTarget? = null
        var currentContentId = basis.launch.target.contentId
        run {
            repeat(kotlin.math.abs(steps)) {
                val relative = try {
                    liveNavigation.relative(
                        LiveRelativeRequest(
                            currentContentId = currentContentId,
                            direction = direction,
                            boundProfileId = basis.launch.playbackProfileId(),
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@run
                }
                when (relative) {
                    is LiveRelativeResult.Target -> {
                        resolvedTarget = relative.target
                        currentContentId = relative.target.contentId
                    }
                    is LiveRelativeResult.Rejected -> {
                        if (relative.reason == LiveRelativeFailure.PROFILE_CHANGED) {
                            profileChanged = true
                        }
                        return@run
                    }
                }
            }
        }

        ownershipMutex.withLock {
            if (
                releaseCompleted ||
                host !== basis.host ||
                activeLaunch !== basis.launch
            ) {
                return@withLock
            }
            val currentHost = basis.host
            if (profileChanged) {
                rejectAfterRelease(currentHost, CleanLivePlayerRejection.PROFILE_MISMATCH)
                return@withLock
            }
            val target = resolvedTarget ?: return@withLock
            if (profileSource.activeProfileId() != basis.launch.activeProfileId) {
                rejectAfterRelease(currentHost, CleanLivePlayerRejection.PROFILE_MISMATCH)
                return@withLock
            }
            if (
                target.mediaFingerprint != LiveMediaFingerprint.create(
                    target.selection,
                    basis.launch.playbackProfileId(),
                )
            ) {
                return@withLock
            }

            presentationJob?.cancelAndJoin()
            presentationJob = null
            // The buffer belongs to the channel being left.
            val hadBuffer = livePauseControl?.onChannelChanged() ?: false
            val nextDisplay = CleanLiveLaunchMetadata.sanitized(target.title)
            val nextLaunch = CleanLiveLaunchEntry(
                target = target,
                activeProfileId = basis.launch.activeProfileId,
                metadata = nextDisplay,
                origin = basis.launch.origin,
            )
            val nextMediaMetadata = mediaSessionMetadata(nextLaunch)
            val acceptedGeneration = try {
                currentHost.zap(
                    selection = target.selection,
                    profile = SessionProfile.FULLSCREEN,
                    metadata = nextMediaMetadata,
                )
            } catch (cancelled: CancellationException) {
                publishReady(currentHost, basis.launch.metadata, basis.launch.origin)
                throw cancelled
            } catch (_: Exception) {
                if (hadBuffer) {
                    // The host may still be on the buffer that was just deleted: put the channel being left
                    // back on its live source, or fail visibly. Never leave a black screen.
                    try {
                        currentHost.tune(
                            basis.launch.target.selection,
                            SessionProfile.FULLSCREEN,
                            mediaSessionMetadata(basis.launch),
                        )
                        // Back on live: reapply the mpv live cache plan the buffer had replaced.
                        livePauseControl?.onLiveStarted()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        rejectAfterRelease(currentHost, CleanLivePlayerRejection.TUNE_FAILED)
                        return@withLock
                    }
                }
                publishReady(currentHost, basis.launch.metadata, basis.launch.origin)
                return@withLock
            }
            if (profileSource.activeProfileId() != basis.launch.activeProfileId) {
                rejectAfterRelease(currentHost, CleanLivePlayerRejection.PROFILE_MISMATCH)
                return@withLock
            }

            activeLaunch = nextLaunch
            activeMetadata = nextMediaMetadata
            followPicture(target.contentId.value)
            soundFollower.follow(target.contentId.value)
            bindLivePause(currentHost, nextLaunch)
            pendingPlayed = LivePlayedIdentity(
                target = target,
                boundProfileId = nextLaunch.playbackProfileId(),
                generation = acceptedGeneration,
            )
            publishReady(currentHost, nextDisplay, nextLaunch.origin)
        }
    }

    /** Returns only after the host's affirmative provider/engine release barrier completes. */
    suspend fun releaseBeforeExit() = withContext(NonCancellable) {
        ownershipMutex.withLock {
            if (releaseCompleted) return@withLock
            val current = host
            if (current != null) {
                try {
                    current.release()
                } catch (cancelled: CancellationException) {
                    mutableRouteState.value =
                        CleanLivePlayerRouteState.Rejected(CleanLivePlayerRejection.RELEASE_FAILED)
                    throw cancelled
                } catch (error: Exception) {
                    mutableRouteState.value =
                        CleanLivePlayerRouteState.Rejected(CleanLivePlayerRejection.RELEASE_FAILED)
                    throw error
                }
                host = null
            }
            completeRelease()
        }
    }

    override fun onCleared() {
        // Leaving the destination ends the viewing even if the release barrier has to retry.
        playbackBreadcrumbs.stop()
        publishedChannel?.let(playingChannels::clear)
        publishedChannel = null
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

    private suspend fun command(action: suspend (CleanLiveHost) -> Unit) =
        ownershipMutex.withLock {
            if (!releaseCompleted) host?.let { action(it) }
        }

    private fun publishReady(
        current: CleanLiveHost,
        metadata: CleanLiveLaunchMetadata,
        origin: CleanLiveLaunchOrigin,
    ) {
        fun publish(snapshot: PlaybackSnapshot) {
            // Tick-stable like the guide: live position ticks in the route state recomposed the
            // fullscreen route (and relaunched its keyed effects) at 2Hz for zero visual change.
            mutableRouteState.value = CleanLivePlayerRouteState.Ready(
                metadata = metadata,
                origin = origin,
                snapshot = snapshot.copy(positionMs = 0L, bufferedPositionMs = 0L),
                presentation = LivePlaybackUiPresenter.present(snapshot),
            )
            acceptRenderedVideoEvidence(snapshot)
            activeLaunch?.let { launch ->
                val dims = snapshot.videoOutputFacts.dimensions ?: snapshot.tracks.videoDimensions
                qualitySession.onSnapshot(
                    contentId = launch.target.contentId.value,
                    started = snapshot.progress.renderedVideoFrame && !snapshot.isBuffering && !snapshot.isReconnecting,
                    width = dims?.width,
                    height = dims?.height,
                    fps = snapshot.videoOutputFacts.frameRate,
                    nowMs = System.currentTimeMillis(),
                )
            }
            // TUVORA-ANDROID-TV-R: the provider kind joins libmpv's `native_player` crash context (enum name only).
            activeLaunch?.let { com.nuvio.tv.core.diagnostics.NativePlayerBlackBox.noteSourceType(it.target.selection.sourceType.name) }
            playbackBreadcrumbs.onPhase(
                LivePlaybackBreadcrumbs.phaseOf(snapshot),
                // After onCleared the viewer has left: a late frame from a retrying release
                // must not reopen the viewing.
                activeLaunch?.takeUnless { clearedReleaseLoopStarted }?.let {
                    LivePlaybackBreadcrumbs.identityOf(snapshot, it.target.selection, SessionProfile.FULLSCREEN)
                },
            )
        }

        val initialSnapshot = current.snapshot.value
        publish(initialSnapshot)
        presentationJob = ownerScope.launch {
            current.snapshot.collect { snapshot -> publish(snapshot) }
        }
    }

    private fun acceptRenderedVideoEvidence(snapshot: PlaybackSnapshot) {
        val pending = pendingPlayed ?: return
        when {
            snapshot.generation == pending.generation && snapshot.progress.renderedVideoFrame -> {
                // Clear before launching persistence: duplicate adapter facts can never enqueue twice.
                pendingPlayed = null
                val predecessor = historyRecordTail
                historyRecordTail = ownerScope.launch {
                    predecessor?.join()
                    try {
                        playedHistory.record(pending)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Recent-channel persistence is best effort and never fails playback.
                    }
                }
            }
            snapshot.generation > pending.generation -> {
                // Retry currently has no accepted-generation acknowledgement. Never infer that a
                // later generation still belongs to this identity.
                pendingPlayed = null
            }
        }
    }

    private suspend fun releaseHostForSurfaceRebind(): Boolean {
        val current = host ?: return true
        presentationJob?.cancelAndJoin()
        presentationJob = null
        playbackBreadcrumbs.stop()
        pendingPlayed = null
        unbindLivePause()
        mutableRouteState.value = CleanLivePlayerRouteState.Initializing
        return try {
            withContext(NonCancellable) { current.release() }
            if (host === current) host = null
            attachedSurfaceOwner = null
            true
        } catch (_: Exception) {
            mutableRouteState.value =
                CleanLivePlayerRouteState.Rejected(CleanLivePlayerRejection.RELEASE_FAILED)
            false
        }
    }

    private suspend fun rejectAfterRelease(
        created: CleanLiveHost,
        reason: CleanLivePlayerRejection,
    ) {
        try {
            releaseCreatedHost(created)
            mutableRouteState.value = CleanLivePlayerRouteState.Rejected(reason)
        } catch (error: Exception) {
            mutableRouteState.value =
                CleanLivePlayerRouteState.Rejected(CleanLivePlayerRejection.RELEASE_FAILED)
        }
    }

    private suspend fun releaseCreatedHost(created: CleanLiveHost) {
        withContext(NonCancellable) { created.release() }
        if (host === created) host = null
        attachedSurfaceOwner = null
        completeRelease()
    }

    private fun completeRelease() {
        playbackBreadcrumbs.stop()
        unbindLivePause()
        releaseCompleted = true
        zapSignal.close()
        zapWorker.cancel()
        pendingPlayed = null
        presentationJob?.cancel()
        presentationJob = null
        historyRecordTail = null
        host = null
        activeLaunch = null
        activeMetadata = null
        attachedSurfaceOwner = null
        ownerJob.cancel()
    }

    private fun mediaSessionMetadata(launch: CleanLiveLaunchEntry): CleanMediaSessionMetadata =
        CleanMediaSessionMetadata.fromIngress(
            redactedContentFingerprint = launch.mediaFingerprint,
            title = launch.metadata.title,
            subtitle = launch.metadata.subtitle,
            station = launch.metadata.station,
        )

    private fun CleanLiveLaunchEntry.playbackProfileId(): PlaybackProfileId =
        PlaybackProfileId(activeProfileId.toString())

    private data class ZapBasis(
        val host: CleanLiveHost,
        val launch: CleanLiveLaunchEntry,
    )

    private fun CleanLiveLaunchConsumeFailure.toRouteReason(): CleanLivePlayerRejection = when (this) {
        CleanLiveLaunchConsumeFailure.MISSING -> CleanLivePlayerRejection.MISSING
        CleanLiveLaunchConsumeFailure.EXPIRED -> CleanLivePlayerRejection.EXPIRED
        CleanLiveLaunchConsumeFailure.PROFILE_MISMATCH -> CleanLivePlayerRejection.PROFILE_MISMATCH
    }

    private companion object {
        const val INITIAL_CLEAR_RELEASE_BACKOFF_MS = 100L
        const val MAX_CLEAR_RELEASE_BACKOFF_MS = 5_000L
    }
}

/** Test default only: reports nothing and says so (never a fake success). */
private object UnsentTelemetryPort : TelemetryPort {
    override val supportCode: String = ""
    override fun record(entry: DiagEntry) = Unit
    override suspend fun sendUserReport(
        category: ReportCategory,
        surface: ReportSurface,
        failureCode: String?,
    ): ReportResult = ReportResult.ConsentOff
}
