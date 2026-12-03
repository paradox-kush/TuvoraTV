package com.nuvio.tv.ui.screens.player.clean

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.playback.core.FailureCode
import com.nuvio.tv.playback.core.PlaybackTrackCatalog
import com.nuvio.tv.ui.screens.player.clean.live.LiveTrackChoices
import com.nuvio.tv.playback.core.PreviewAvailability
import com.nuvio.tv.playback.core.StreamAvailability
import com.nuvio.tv.playback.live.LiveZapDirection
import com.nuvio.tv.playback.ui.LivePlaybackUiErrorCode
import com.nuvio.tv.playback.ui.LivePlaybackUiState
import com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode
import com.nuvio.tv.ui.util.findActivity
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Navigation/Compose owner for the isolated clean fullscreen destination.
 *
 * Navigation is allowed to pop only after [CleanLivePlayerViewModel.releaseBeforeExit] confirms the
 * provider, engine, surface, MediaSession, lifecycle, and output release barrier. Process-restored
 * or already-consumed tokens fail closed and leave no transport material in the back stack.
 */
@Composable
internal fun CleanLivePlayerRoute(
    routeToken: String?,
    onReleasedExit: () -> Unit,
    /** Multiview with the playing channel as tile 0; called once the player has released. Null = no Multiview button. */
    onOpenMultiview: ((contentId: String) -> Unit)? = null,
    /** S1b: the game page for the game the channel is showing; called once the player has released. Null = no Game button. */
    onOpenGame: ((gameId: String) -> Unit)? = null,
    viewModel: CleanLivePlayerViewModel = hiltViewModel(),
    gameViewModel: LiveNowShowingViewModel = hiltViewModel(),
) {
    val routeState by viewModel.routeState.collectAsStateWithLifecycle()
    val picture by viewModel.picture.collectAsStateWithLifecycle()
    val livePause by viewModel.livePause.collectAsStateWithLifecycle()
    val report by viewModel.report.collectAsStateWithLifecycle()
    val soundTiming by viewModel.soundTiming.collectAsStateWithLifecycle()
    val liveSpeed by viewModel.liveSpeed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = context.findActivity()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val latestReleasedExit by rememberUpdatedState(onReleasedExit)
    val exitGate = remember { CleanLiveExitGate() }

    fun requestReleaseAndExit(next: (() -> Unit)? = null) {
        if (!exitGate.tryStart()) return
        scope.launch {
            withContext(NonCancellable) {
                val released = runCatching { viewModel.releaseBeforeExit() }.isSuccess
                if (released) {
                    // The same release barrier, then either the normal exit or the screen this hands over to.
                    if (next != null) next() else latestReleasedExit()
                } else {
                    // Keep the destination alive so the user can retry the release barrier.
                    exitGate.resetAfterFailure()
                }
            }
        }
    }

    // Keyed on the derived rejection, not the whole route state: a Ready refresh must not
    // cancel and relaunch this effect.
    val rejectionReason = (routeState as? CleanLivePlayerRouteState.Rejected)?.reason
    LaunchedEffect(rejectionReason) {
        if (rejectionReason != null && rejectionReason != CleanLivePlayerRejection.RELEASE_FAILED) {
            requestReleaseAndExit()
        }
    }
    LaunchedEffect(activity, routeToken) {
        if (activity == null || routeToken.isNullOrBlank()) requestReleaseAndExit()
    }

    val ready = routeState as? CleanLivePlayerRouteState.Ready
    // S1b: which Sports game this channel shows. Asked while the player is RESUMED only (lifecycle-bound), keyed on the
    // channel (a zap is a new channel); the lookup reads the guide at most once per programme.
    val gameId by gameViewModel.gameId.collectAsStateWithLifecycle()
    val playingTitle = ready?.metadata?.title
    LaunchedEffect(playingTitle, lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            while (true) {
                gameViewModel.check(viewModel.currentContentKey, playingTitle)
                kotlinx.coroutines.delay(LiveNowShowingViewModel.RECHECK_MS)
            }
        }
    }
    val releaseFailed = (routeState as? CleanLivePlayerRouteState.Rejected)?.reason ==
        CleanLivePlayerRejection.RELEASE_FAILED
    val uiState = when {
        ready != null -> ready.presentation
        releaseFailed -> RELEASE_FAILED_UI_STATE
        else -> INITIALIZING_UI_STATE
    }

    CleanLivePlayerScreen(
        sanitizedTitle = ready?.metadata?.title ?: DEFAULT_TITLE,
        sanitizedSubtitle = ready?.metadata?.subtitle,
        sanitizedStation = ready?.metadata?.station,
        uiState = uiState,
        onSurfaceOwnerReady = surfaceReady@{ surfaceOwner ->
            val hostActivity = activity ?: return@surfaceReady
            val token = routeToken?.takeIf(String::isNotBlank) ?: return@surfaceReady
            viewModel.attachDestination(
                routeToken = token,
                activity = hostActivity,
                lifecycle = lifecycle,
                surfaceOwner = surfaceOwner,
            )
        },
        onPause = { if (!exitGate.isStarted()) scope.launch { viewModel.pause() } },
        onResume = { if (!exitGate.isStarted()) scope.launch { viewModel.resume() } },
        onRetry = {
            when {
                releaseFailed -> requestReleaseAndExit()
                !exitGate.isStarted() -> scope.launch { viewModel.retry() }
            }
        },
        onZapPrevious = {
            if (!exitGate.isStarted()) viewModel.requestZap(LiveZapDirection.PREVIOUS)
        },
        onZapNext = {
            if (!exitGate.isStarted()) viewModel.requestZap(LiveZapDirection.NEXT)
        },
        onExitRequested = { requestReleaseAndExit() },
        onOpenGame = onOpenGame?.let { open ->
            gameId?.let { id ->
                {
                    // Released first, as for Multiview: the game page's own Play opens the channel again.
                    if (!exitGate.isStarted()) requestReleaseAndExit { open(id) }
                }
            }
        },
        onMultiview = onOpenMultiview?.let { open ->
            {
                // The player must be fully released first: Multiview opens its own tiles, and a second live
                // connection on the same account is what a provider refuses.
                viewModel.currentContentKey?.let { key -> if (!exitGate.isStarted()) requestReleaseAndExit { open(key) } }
            }
        },
        // F28: the shared overlay's audio/subtitle pickers and stream info, from the session's own
        // URL-free snapshot.
        trackCatalog = ready?.snapshot?.trackCatalog ?: PlaybackTrackCatalog(),
        streamInfo = ready?.snapshot?.let(LiveTrackChoices::streamInfo).orEmpty(),
        subtitlesDrawable = LiveTrackChoices.canDrawSubtitles(ready?.snapshot?.graph),
        onSelectAudio = { id -> if (!exitGate.isStarted()) scope.launch { viewModel.selectAudioTrack(id) } },
        onSelectSubtitle = { id -> if (!exitGate.isStarted()) scope.launch { viewModel.selectSubtitleTrack(id) } },
        picture = picture,
        onPictureChange = { update -> if (!exitGate.isStarted()) viewModel.requestPictureChange(update) },
        livePause = livePause,
        liveSpeed = liveSpeed,
        onLiveSpeed = { if (!exitGate.isStarted()) viewModel.setLiveSpeed(it) },
        onSeekInWindow = { positionMs -> if (!exitGate.isStarted()) viewModel.seekInLivePause(positionMs) },
        onGoLive = { if (!exitGate.isStarted()) viewModel.goLive() },
        reportState = report,
        onSendReport = { category, failureCode ->
            if (!exitGate.isStarted()) viewModel.sendReport(category, failureCode)
        },
        onClearReport = viewModel::clearReport,
        soundTiming = soundTiming,
        soundTimingActions = viewModel.soundTimingActions,
    )
}

/** Synchronous destination-local gate: back, UI exit, and rejection may race in the same frame. */
internal class CleanLiveExitGate {
    private val lock = Any()
    private var started = false

    fun tryStart(): Boolean = synchronized(lock) {
        if (started) {
            false
        } else {
            started = true
            true
        }
    }

    fun isStarted(): Boolean = synchronized(lock) { started }

    fun resetAfterFailure() = synchronized(lock) {
        started = false
    }
}

private const val DEFAULT_TITLE = "Tuvora"

private val INITIALIZING_UI_STATE = LivePlaybackUiState(
    spinnerVisible = true,
    bottomStatusCode = LivePlaybackUiStatusCode.STARTING,
    bottomErrorCode = null,
    controlsEnabled = false,
    openFullscreenEnabled = false,
    playWhenReady = true,
    isPlaying = false,
    isPaused = false,
    previewAvailability = PreviewAvailability.Unknown,
    streamAvailability = StreamAvailability.Unknown,
)

private val RELEASE_FAILED_UI_STATE = INITIALIZING_UI_STATE.copy(
    spinnerVisible = false,
    bottomStatusCode = null,
    bottomErrorCode = LivePlaybackUiErrorCode.PlaybackFailed(FailureCode.RESOURCE_RELEASE_FAILED),
    playWhenReady = false,
)
