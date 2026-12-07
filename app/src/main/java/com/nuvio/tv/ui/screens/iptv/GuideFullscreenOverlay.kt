package com.nuvio.tv.ui.screens.iptv

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.contracts.LivePausePhase
import com.nuvio.tv.core.picture.aspectModeLabel
import com.nuvio.tv.core.picture.nextAspectMode
import com.nuvio.tv.playback.live.LiveZapDirection
import com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode
import com.nuvio.tv.ui.components.player.PlayerControlsTiming
import com.nuvio.tv.ui.screens.player.clean.CleanLivePlayerUiPolicy
import com.nuvio.tv.ui.screens.player.clean.livePauseProblemRes
import com.nuvio.tv.ui.screens.player.clean.live.LiveControlsOverlay
import com.nuvio.tv.ui.screens.player.clean.live.LiveControlsPolicy
import com.nuvio.tv.ui.screens.player.clean.live.LiveOverlayActions
import com.nuvio.tv.ui.screens.player.clean.live.LiveOverlayInfo
import com.nuvio.tv.ui.screens.player.clean.live.liveReconnectStatusText
import com.nuvio.tv.ui.screens.player.clean.live.LivePanel
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundNoticeGate
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundNoticeHolder
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingControl
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingNotice
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundTimingPanel
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * B180: the fullscreen overlay's own state. It used to be three `remember`ed vars inside the
 * 1.6k-line guide screen function, which READ them in composition (effect keys, `if (controlsVisible)`),
 * so every zap press restarted the whole hidden guide. Held here, the screen body only ever touches
 * them from event handlers (no composition read), and the two composables below are the only
 * readers: a press recomposes the overlay, not the guide.
 */
@Stable
internal class FullscreenControlsState {
    var visible by mutableStateOf(false)
    var moreOpen by mutableStateOf(false)
    /** Bumped by any activity that should restart the shared auto-hide. */
    var tick by mutableIntStateOf(0)
    /** The controls on screen came from a zap and nothing else has touched them since (LiveControlsPolicy). */
    var zapReveal by mutableStateOf(false)

    fun show() { visible = true; bannerVisible = false; tick++ }

    /** Redesign change 4: the zap banner (no focus target, leaves by itself; see [GuideZapBanner]). */
    var bannerVisible by mutableStateOf(false)
    var bannerTick by mutableIntStateOf(0)
    /** Why the banner is up: entering full screen names the channel playing for a shorter time (GuideBannerPolicy). */
    var bannerReason by mutableStateOf(GuideBannerPolicy.Reason.ZAP)
    fun showBanner(reason: GuideBannerPolicy.Reason = GuideBannerPolicy.Reason.ZAP) {
        bannerReason = reason
        bannerVisible = true
        bannerTick++
    }

    /** A zap: the banner while the control bar is down, else the bar stays up and names the channel. */
    fun onZap() { if (LiveZapModePolicy.showsBanner(visible)) showBanner() else keepAlive() }
    fun keepAlive() { tick++ }

    /**
     * Device pass 2, D1: a channel swap (number, "0" / LAST, CH+ / CH-). The bar goes when it was up
     * ([LiveZapModePolicy.swapHidesBar]) and the banner names the channel. True when the bar went, so the caller
     * parks focus behind the video.
     */
    fun onChannelSwap(): Boolean {
        val dropBar = LiveZapModePolicy.swapHidesBar(visible)
        if (dropBar) reset()
        showBanner()
        return dropBar
    }
    fun reset() { visible = false; zapReveal = false; moreOpen = false; bannerVisible = false }
}

/**
 * B180: what the hidden guide body is allowed to see. The aimed channel moves on every zap press;
 * nothing the body draws needs it (the preview pane and the overlay read it themselves), so the
 * body's state is the real state with that one field cleared. Two states that differ only by the
 * aim project equal, so a press emits nothing to the body.
 */
internal object GuideBodyProjection {
    fun of(state: LiveGuideUiState): LiveGuideUiState =
        if (state.focusedChannelId == null && state.historyLoad == LoadStatus.Idle && state.historyChannelId == null) state
        // The past-window load status belongs to the timeline row and the info pane (UX275), which read it
        // themselves: its Loading -> Loaded flips on every focus must not restart the body either.
        else state.copy(focusedChannelId = null, historyLoad = LoadStatus.Idle, historyChannelId = null)
}

/**
 * A zap retunes: the spinner is up, or the aimed channel is not the playing one yet. The aim only
 * counts when it names a channel that is in the list.
 */
internal object GuideZapTuningPolicy {
    /** [reconnecting]: the spinner belongs to a live reconnect, which is not a tune (its own status shows). */
    fun tuning(spinnerVisible: Boolean, aimedContentId: String?, playingContentId: String?, reconnecting: Boolean = false): Boolean =
        (spinnerVisible && !reconnecting) || (aimedContentId != null && aimedContentId != playingContentId)
}

/** The aimed channel's content id, as a State that changes only when the aim does. */
@Composable
private fun rememberAimedContentId(viewModel: XtreamLiveGuideViewModel): androidx.compose.runtime.State<String?> {
    val flow = remember(viewModel) {
        viewModel.uiState.map { it.focusedChannel?.contentId }.distinctUntilChanged()
    }
    return flow.collectAsStateWithLifecycle(initialValue = viewModel.uiState.value.focusedChannel?.contentId)
}

/**
 * The overlay's effects (trouble reveal, auto-hide, primary focus). They key on the controls state and the
 * aim, so they live here, in a scope of their own, instead of making the guide screen read them.
 */
@Composable
internal fun GuideFullscreenControlsEffects(
    fullscreen: Boolean,
    controls: FullscreenControlsState,
    viewModel: XtreamLiveGuideViewModel,
    playingContentId: String?,
    spinnerVisible: Boolean,
    paused: Boolean,
    liveFailed: Boolean,
    liveReconnecting: Boolean,
    livePanelOpen: Boolean,
    /** Live pause: the scrub bar is the default focus while shifted, so focus moves when it appears or goes. */
    scrubbable: Boolean,
    primaryFocus: FocusRequester,
    onHide: () -> Unit,
    /** B256: the channel list or a track picker is open over the video (closable by a failure). */
    closablePanelOpen: Boolean = false,
    /** B256: close that panel; the failure's reason and Retry take its place. */
    onCloseForFailure: () -> Unit = {},
) {
    val aimed by rememberAimedContentId(viewModel)
    val tuning = GuideZapTuningPolicy.tuning(spinnerVisible, aimed, playingContentId)
    // T10: a failed tune or a reconnect shows the overlay (and its reason) without waiting for OK.
    // B256: a terminal failure takes over from the channel list / a picker (it used to stay hidden behind it).
    LaunchedEffect(fullscreen, liveFailed, liveReconnecting) {
        if (!fullscreen) return@LaunchedEffect
        val reveal = LiveControlsPolicy.revealForTrouble(liveFailed, liveReconnecting, controls.visible, livePanelOpen)
        if (LiveControlsPolicy.closesPanelForFailure(liveFailed, closablePanelOpen)) {
            onCloseForFailure()
            controls.moreOpen = false
        }
        if (reveal) controls.show()
    }
    // F28: one auto-hide delay shared with VOD; never while paused, on an error, or with a panel open.
    LaunchedEffect(fullscreen, controls.tick, paused, liveFailed, livePanelOpen, tuning) {
        if (fullscreen && LiveControlsPolicy.mayAutoHide(controls.visible, paused, liveFailed, livePanelOpen, tuning = tuning)) {
            delay(PlayerControlsTiming.AUTO_HIDE_MS)
            onHide()
        }
    }
    // Shown controls take the D-pad, starting on Retry (when offered) or play/pause. UX341: keyed on the
    // failure too — a channel that fails while the controls are already up moves focus onto Retry
    // (it used to stay on the channel-list button, five LEFT presses away).
    LaunchedEffect(fullscreen, controls.visible, livePanelOpen, scrubbable, liveFailed) {
        if (fullscreen && controls.visible && !livePanelOpen) primaryFocus.requestFocusOrFalse()
    }
}

/**
 * The fullscreen live controls. The `fullscreen && controls.visible` gate is read HERE, in this
 * composable's own scope, so the first zap press (which flips `visible`) recomposes this function and
 * not the guide screen that hosts it. Collects the guide state itself.
 */
@Composable
internal fun BoxScope.GuideFullscreenOverlay(
    fullscreen: Boolean,
    controls: FullscreenControlsState,
    viewModel: XtreamLiveGuideViewModel,
    playbackViewModel: CleanLiveGuidePlaybackViewModel,
    playbackState: CleanLiveGuidePlaybackState,
    playingContentId: String?,
    nowMs: Long,
    favoriteIds: Set<String>,
    livePicture: com.nuvio.tv.core.picture.PictureChoice,
    primaryFocus: FocusRequester,
    onTogglePause: () -> Unit,
    onHide: () -> Unit,
    onOpenPanel: (LivePanel) -> Unit,
    onAspectLabel: (String) -> Unit,
    onOpenChannelList: () -> Unit,
    /** Multiview with [contentId] (the channel playing) as tile 0. */
    onOpenMultiview: (String) -> Unit = {},
) {
    FullscreenOverlayGate(fullscreen, controls) {
        GuideFullscreenOverlayContent(
            controls, viewModel, playbackViewModel, playbackState, playingContentId, nowMs, favoriteIds,
            livePicture, primaryFocus, onTogglePause, onHide, onOpenPanel, onAspectLabel, onOpenChannelList,
            onOpenMultiview,
        )
    }
}

/**
 * The only composition-time reader of [FullscreenControlsState.visible] for the overlay. Its own
 * (non-inline) scope is what keeps a visibility flip away from the hosting guide; the isolation test
 * drives this real gate.
 */
@Composable
internal fun BoxScope.FullscreenOverlayGate(
    fullscreen: Boolean,
    controls: FullscreenControlsState,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!fullscreen || !controls.visible) return
    content()
}

@Composable
private fun BoxScope.GuideFullscreenOverlayContent(
    controls: FullscreenControlsState,
    viewModel: XtreamLiveGuideViewModel,
    playbackViewModel: CleanLiveGuidePlaybackViewModel,
    playbackState: CleanLiveGuidePlaybackState,
    playingContentId: String?,
    nowMs: Long,
    favoriteIds: Set<String>,
    livePicture: com.nuvio.tv.core.picture.PictureChoice,
    primaryFocus: FocusRequester,
    onTogglePause: () -> Unit,
    onHide: () -> Unit,
    onOpenPanel: (LivePanel) -> Unit,
    onAspectLabel: (String) -> Unit,
    onOpenChannelList: () -> Unit,
    onOpenMultiview: (String) -> Unit,
) {
    val context = LocalContext.current
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val readyPlayback = playbackState as? CleanLiveGuidePlaybackState.Ready
    val playbackUi = readyPlayback?.presentation
    val liveChrome = playbackUi?.let { CleanLivePlayerUiPolicy.present(it) }
    // Live pause / rewind: while the saved part is in play its own state is the truth.
    val livePause by playbackViewModel.livePause.collectAsStateWithLifecycle()
    // B268: the sound-timing control's value (collected here: the screen itself never reads it).
    val soundTiming by playbackViewModel.soundTiming.collectAsStateWithLifecycle()
    val pauseFailed = livePause.phase == LivePausePhase.FAILED
    val scrubbable = LiveControlsPolicy.isScrubbable(livePause.phase)
    val effectivePaused = LiveControlsPolicy.effectivePaused(livePause.phase, livePause.paused, hostPaused = playbackUi?.isPaused == true)
    // The focused channel is the AIMED one during a settled zap; it converges with the playing
    // channel once the tune commits. Naming the aim (not the frame still on screen) is what makes
    // a multi-press zap legible.
    val overlayChannel = ui.focusedChannel
        ?: ui.channels.firstOrNull { it.contentId == playingContentId }
    val loadedOverlayEpg = overlayChannel?.let { ui.epg[it.streamId] }
    val overlayEpg = remember(loadedOverlayEpg, nowMs) {
        loadedOverlayEpg?.let { GuideWindowRows.atTime(it, nowMs) }
    }
    val catalog = readyPlayback?.snapshot?.trackCatalog
    // B256: a wait the session never ended reads as failed, with Retry.
    val stalled by playbackViewModel.stalled.collectAsStateWithLifecycle()
    // Same message the docked preview shows; without it a failed tune read "Live".
    val errorText = playbackErrorText(playbackState, playbackUi?.bottomErrorCode, stalled)
    val status = playbackUi?.bottomStatusCode
    val tuningNow = GuideZapTuningPolicy.tuning(
        spinnerVisible = playbackUi?.spinnerVisible == true,
        aimedContentId = ui.focusedChannel?.contentId,
        playingContentId = playingContentId,
        reconnecting = status == LivePlaybackUiStatusCode.RECONNECTING || status == LivePlaybackUiStatusCode.RECOVERING,
    )
    val playbackFailed = liveChrome?.retryEnabled == true || stalled
    val currentButtons = LiveControlsPolicy.buttons(
        failed = playbackFailed || pauseFailed,
        subtitleTracks = catalog?.subtitles?.size ?: 0,
        audioTracks = catalog?.audio?.size ?: 0,
        hasLineup = true,
        // UX341 / UX255: nothing to pause on a failed channel, Retry or not.
        playbackFailed = playbackFailed || liveChrome?.messageIsError == true,
    )
    // Zapping retunes every press: hold the track buttons steady until the stream settles.
    var settledButtons by remember { mutableStateOf<LiveControlsPolicy.Buttons?>(null) }
    if (!tuningNow) settledButtons = currentButtons
    LiveControlsOverlay(
        info = LiveOverlayInfo(
            channelName = overlayChannel?.name.orEmpty(),
            logoUrl = overlayChannel?.logo,
            reserveLogoSlot = true,
            nowTitle = overlayEpg?.now?.let { "${timeRange(it)}  ${it.title}" },
            nowStartMs = overlayEpg?.now?.startMs,
            nowEndMs = overlayEpg?.now?.endMs,
            nextLine = overlayEpg?.next?.let { stringResource(R.string.iptv_guide_next_programme, timeRange(it), it.title) },
            status = LiveControlsPolicy.withLivePause(
                base = LiveControlsPolicy.status(
                    tuning = tuningNow,
                    reconnecting = status == LivePlaybackUiStatusCode.RECONNECTING ||
                        status == LivePlaybackUiStatusCode.RECOVERING,
                    paused = effectivePaused,
                    failed = errorText != null,
                ),
                phase = livePause.phase,
                paused = effectivePaused,
            ),
            errorText = errorText.takeIf { livePause.phase == LivePausePhase.OFF },
            reconnectText = liveReconnectStatusText(playbackUi?.reconnect),
            pauseErrorText = livePause.problem?.let { stringResource(livePauseProblemRes(it)) },
            soundTiming = LiveSoundTimingControl(
                placement = LiveSoundTimingPolicy.placement(soundTiming.repaired, soundTiming.delayMs),
                delayMs = soundTiming.delayMs,
            ).takeIf { soundTiming.loaded },
        ),
        nowMs = nowMs,
        buttons = LiveControlsPolicy.holdWhileTuning(settledButtons, currentButtons, tuningNow),
        paused = effectivePaused,
        favourite = overlayChannel?.contentId?.let { it in favoriteIds } == true,
        moreOpen = controls.moreOpen,
        primaryFocus = primaryFocus,
        actions = LiveOverlayActions(
            onPlayPause = onTogglePause,
            onZapPrevious = {
                viewModel.moveChannelFocus(LiveZapDirection.PREVIOUS, playingContentId)
                    ?.let(playbackViewModel::requestSettledTune)
                controls.keepAlive()
            },
            onZapNext = {
                viewModel.moveChannelFocus(LiveZapDirection.NEXT, playingContentId)
                    ?.let(playbackViewModel::requestSettledTune)
                controls.keepAlive()
            },
            onRetry = { playbackViewModel.requestRetry(); controls.keepAlive() },
            onSubtitles = { onOpenPanel(LivePanel.SUBTITLES) },
            onAudio = { onOpenPanel(LivePanel.AUDIO) },
            // F28: lane F's picture model, per channel. One press = next aspect mode.
            onAspect = {
                val next = nextAspectMode(livePicture.aspectMode)
                playbackViewModel.requestPictureChange { it.copy(aspectMode = next) }
                onAspectLabel(aspectModeLabel(next, context::getString))
                controls.keepAlive()
            },
            onZoom = { onOpenPanel(LivePanel.ZOOM) },
            onSoundTiming = { onOpenPanel(LivePanel.SOUND_TIMING) }.takeIf { soundTiming.loaded },
            onChannelList = onOpenChannelList,
            onToggleFavourite = overlayChannel?.let { ch -> { viewModel.toggleFavorite(ch); controls.keepAlive() } },
            onStreamInfo = { onOpenPanel(LivePanel.STREAM_INFO) }.takeIf { readyPlayback != null },
            // The channel on screen, not the aimed one: a zap still settling would otherwise open the wrong channel.
            onMultiview = playingContentId?.let { id -> { onOpenMultiview(id) } },
            onToggleMore = { controls.moreOpen = !controls.moreOpen; controls.keepAlive() },
            onKeepAlive = { controls.keepAlive() },
            onHide = onHide,
            onSeekWindow = { positionMs: Long -> playbackViewModel.requestSeekInLivePause(positionMs) }.takeIf { scrubbable },
            onGoLive = { playbackViewModel.requestGoLive(); controls.keepAlive() }
                .takeIf { livePause.phase != LivePausePhase.OFF },
            // F58: drawn by the overlay only while time-shifted (LiveSpeedPolicy).
            onSpeed = { onOpenPanel(LivePanel.SPEED) },
        ),
        pause = livePause,
    )
}

/**
 * B268: the sound-timing notice for the channel playing in the guide's fullscreen. Its own scope on purpose: it
 * reads the control bar and banner state here, so a bar flip never recomposes the guide screen (B180). The screen
 * only sees [holder], which changes when the notice shows or ends.
 */
@Composable
internal fun BoxScope.GuideSoundTimingNoticeHost(
    fullscreen: Boolean,
    controls: FullscreenControlsState,
    viewModel: XtreamLiveGuideViewModel,
    playbackViewModel: CleanLiveGuidePlaybackViewModel,
    playingContentId: String?,
    spinnerVisible: Boolean,
    paused: Boolean,
    liveFailed: Boolean,
    liveReconnecting: Boolean,
    /** Any panel or notice other than this one is up (the channel list, a picker, the channel menu, a toast). */
    otherPanelOpen: Boolean,
    holder: LiveSoundNoticeHolder,
    onOpenPanel: (fromFixed: Boolean) -> Unit,
    onDismissed: () -> Unit,
) {
    val soundTiming by playbackViewModel.soundTiming.collectAsStateWithLifecycle()
    val livePause by playbackViewModel.livePause.collectAsStateWithLifecycle()
    val aimed by rememberAimedContentId(viewModel)
    val tuning = GuideZapTuningPolicy.tuning(spinnerVisible, aimed, playingContentId)
    val actions = playbackViewModel.soundTimingActions
    val playing = fullscreen && playingContentId != null && soundTiming.channelId == playingContentId &&
        !tuning && !liveReconnecting && !liveFailed && !paused && livePause.phase == LivePausePhase.OFF
    LiveSoundNoticeGate(
        holder = holder,
        state = soundTiming,
        channelKey = soundTiming.channelId,
        playing = playing,
        quiet = fullscreen && !controls.visible && !controls.bannerVisible && !otherPanelOpen,
        onShown = actions.onNoticeShown,
    )
    val kind = holder.kind
    if (fullscreen && kind != LiveSoundTimingPolicy.NoticeKind.NONE) {
        LiveSoundTimingNotice(
            kind = kind,
            delayMs = soundTiming.delayMs,
            onAction = { onOpenPanel(kind == LiveSoundTimingPolicy.NoticeKind.FIXED) },
            onDismiss = {
                actions.onNoticeDismissed(kind)
                holder.clear()
                onDismissed()
            },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(vertical = NuvioTheme.spacing.xl, horizontal = NuvioTheme.spacing.xl),
        )
    }
}

/** B268: the "Line up sound" panel over the guide's fullscreen; collects the follower's state itself. */
@Composable
internal fun GuideSoundTimingPanelHost(
    playbackViewModel: CleanLiveGuidePlaybackViewModel,
    playing: Boolean,
    fromFixedNotice: Boolean,
    onClose: () -> Unit,
) {
    val soundTiming by playbackViewModel.soundTiming.collectAsStateWithLifecycle()
    LiveSoundTimingPanel(
        state = soundTiming,
        actions = playbackViewModel.soundTimingActions,
        playing = playing,
        initialFocus = LiveSoundTimingPolicy.initialFocus(soundTiming.delayMs, fromFixedNotice),
        onClose = onClose,
    )
}
