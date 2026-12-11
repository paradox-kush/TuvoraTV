package com.nuvio.tv.ui.screens.iptv


import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.core.picture.VideoZoom
import com.nuvio.tv.core.picture.VideoZoomPolicy
import com.nuvio.tv.core.picture.aspectModeLabel
import com.nuvio.tv.core.picture.nextAspectMode
import com.nuvio.tv.ui.components.player.VideoZoomDialog
import com.nuvio.tv.ui.screens.player.clean.live.LiveAspectIndicator
import androidx.activity.compose.BackHandler
import android.widget.FrameLayout
import com.nuvio.tv.playback.core.ProviderSelectionId
import com.nuvio.tv.playback.core.VideoDimensions
import com.nuvio.tv.playback.live.LiveZapDirection
import com.nuvio.tv.playback.ui.LivePlaybackUiErrorCode
import com.nuvio.tv.playback.core.PlaybackTrackCatalog
import com.nuvio.tv.playback.ui.LivePlaybackUiStatusCode
import com.nuvio.tv.ui.components.player.PlayerControlsTiming
import com.nuvio.tv.core.contracts.LivePausePhase
import com.nuvio.tv.ui.screens.player.clean.livePauseProblemRes
import com.nuvio.tv.ui.screens.player.clean.live.LiveControlsOverlay
import com.nuvio.tv.ui.screens.player.clean.live.LiveControlsPolicy
import com.nuvio.tv.ui.screens.player.clean.live.LiveOverlayActions
import com.nuvio.tv.ui.screens.player.clean.live.LiveOverlayInfo
import com.nuvio.tv.ui.screens.player.clean.live.liveReconnectStatusText
import com.nuvio.tv.ui.screens.player.clean.live.LivePanel
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundNoticeHolder
import com.nuvio.tv.ui.screens.player.clean.live.LiveSoundNoticeKeyPolicy
import com.nuvio.tv.ui.screens.player.clean.live.liveSoundTimingRowLabel
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy
import com.nuvio.tv.ui.screens.player.clean.live.LiveStreamInfoDialog
import com.nuvio.tv.ui.screens.player.clean.live.LiveSpeedDialog
import com.nuvio.tv.ui.screens.player.clean.live.LiveSpeedPolicy
import com.nuvio.tv.ui.screens.player.clean.live.LiveTrackChoices
import com.nuvio.tv.ui.screens.player.clean.live.LiveTrackDialog
import com.nuvio.tv.ui.util.findActivity
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import com.nuvio.tv.core.iptv.GuideDisplayPreferences
import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.GuideLayoutPreset
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.annotation.StringRes
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.XtreamItemRegistry
import com.nuvio.tv.core.iptv.XtreamProgram
import com.nuvio.tv.ui.components.EmptyScreenState
import com.nuvio.tv.ui.components.ErrorState
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.components.NuvioUndoToast
import com.nuvio.tv.ui.components.placeholderCardShimmer
import com.nuvio.tv.ui.components.rememberPlaceholderShimmerOffsetState
import androidx.compose.ui.platform.LocalContext
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.screens.player.clean.CleanLivePlayerUiPolicy
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * TiViMate-style catalogue/EPG guide rendered around one clean live host. Compose passes stable
 * content ids only; the clean owner controls playback, recovery, surfaces, and profile changes.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun LiveGuide(
    account: XtreamAccount,
    fullscreen: Boolean,
    onFullscreenChange: (Boolean) -> Unit,
    selectedTabRequester: FocusRequester? = null,
    /**
     * Launches a catch-up replay in the full player. Catch-up does NOT play in the guide's preview
     * surface: the three behaviours a recording must not have (channel zapping, live-edge resume,
     * channel-zap recovery) and the scrub bar all live in PlayerScreen, so the flag that turns them
     * off has to be carried there.
     */
    onPlayCatchUp: (url: String, title: String, contentId: String, startMs: Long, endMs: Long) -> Unit = { _, _, _, _, _ -> },
    /** F03: an All-favorites channel of another playlist was chosen — switch the guide to [accountId]. */
    onSwitchAccount: (accountId: String) -> Unit = {},
    /** F48: the hub header's Search chip was pressed on Live — opens this guide's own channel search (bumped per press). */
    searchRequest: Int = 0,
    /** The Recordings page, for "View recordings" on the record confirmation. */
    onOpenRecordings: () -> Unit = {},
    /** Opens Multiview with this channel as tile 0 (the fullscreen controls' Multiview button). */
    onOpenMultiview: (contentId: String?) -> Unit = {},
    /** UX389: true on the hub's first entry only. Focus then goes to the channel list (never the tab row, never a tune). */
    entryFocusPending: Boolean = false,
    onEntryFocusConsumed: () -> Unit = {},
    /** Device pass 1, finding 4: told which region holds focus, so RIGHT out of the side rail returns there. */
    contentReturn: HubContentReturn? = null,
    /** UX331: "Fix guide" — open this playlist's guide settings. */
    onFixGuide: (accountId: String) -> Unit = {},
    /** Change 15: the header's Guide options was pressed (bumped per press); [onGuideOptionsClosed] hands focus back. */
    guideOptionsRequest: Int = 0,
    onGuideOptionsClosed: () -> Unit = {},
    viewModel: XtreamLiveGuideViewModel = hiltViewModel(),
) {
    val playbackViewModel: CleanLiveGuidePlaybackViewModel = hiltViewModel()
    val recordings: GuideRecordingsViewModel = hiltViewModel()
    // The REC set is derived once in the view model and read once here (it changes only when a recording
    // is scheduled or finishes) - never a collection per cell, which would recompose the whole guide.
    val recKeys by recordings.badgeKeys.collectAsStateWithLifecycle()
    val recNotice by recordings.notice.collectAsStateWithLifecycle()
    val activityContext = LocalContext.current
    val sheetRestoreFocus = remember { FocusRequester() }
    var sheetOriginStart by remember { mutableStateOf<Long?>(null) }
    // B180: the body sees the state WITHOUT the aimed channel ([GuideBodyProjection]); the preview pane
    // and the fullscreen overlay read the aim themselves, so a zap press never restarts this function.
    val bodyFlow = remember(viewModel) { viewModel.uiState.map(GuideBodyProjection::of).distinctUntilChanged() }
    val uiState by bodyFlow.collectAsStateWithLifecycle(initialValue = GuideBodyProjection.of(viewModel.uiState.value))
    fun aimedChannel(): GuideChannel? = viewModel.uiState.value.focusedChannel
    val favoriteIds by viewModel.favoriteLiveIds.collectAsStateWithLifecycle()
    val qualityBadges by viewModel.qualityBadges.collectAsStateWithLifecycle()
    val appContext = LocalContext.current.applicationContext
    val displayPreferences = remember(appContext) { GuideDisplayPreferences(appContext) }
    val guideLayout by displayPreferences.layout.collectAsStateWithLifecycle(initialValue = GuideLayoutPreset.DEFAULT)
    val displayScope = rememberCoroutineScope()
    var layoutPickerOpen by remember { mutableStateOf(false) }
    // Change 15: the Guide options panel (size + resume-on-open), opened from the hub header.
    var guideOptionsOpen by remember { mutableStateOf(false) }
    // "Pin all N" line: MENU on it opens Not now / Stop suggesting. It never takes focus by itself (UP reaches it).
    var pinMenuOpen by remember { mutableStateOf(false) }
    val pinLineFocus = remember { FocusRequester() }
    // After an action removes the line, the cursor goes to the first row (of the category the action was taken in).
    var focusFirstRowAfterPinLine by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(guideOptionsRequest) { if (guideOptionsRequest > 0) guideOptionsOpen = true }
    val resumeOnOpen by displayPreferences.resumeOnOpen.collectAsStateWithLifecycle(initialValue = GuideOptionsPolicy.RESUME_ON_OPEN_DEFAULT)
    // A4: the last-watched channel the first entry may resume (set only with the opt-in on).
    var resumeEntryTarget by remember(account.id) { mutableStateOf<String?>(null) }
    val previewPaneHeight = guideLayout.previewHeightDp.dp

    // Keyed on the whole account (not just id) so option edits (category selections) re-filter.
    LaunchedEffect(account) { viewModel.setAccount(account) }

    // Minute tick drives the now-progress bar and rolls the timeline window at half-hour marks.
    // Lifecycle-bound: the clock runs only while the guide is RESUMED (never in the background,
    // never stacked), and reads the wall clock immediately on every resume so it is not stale after
    // returning from another app. No network request here — onMinuteTick only moves the window.
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val clockLifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(clockLifecycleOwner) {
        clockLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(GuideClockPolicy.delayToNextTickMs(nowMs))
            }
        }
    }
    LaunchedEffect(nowMs) { viewModel.onMinuteTick(nowMs) }
    val windowStartMs = uiState.windowStartMs

    // RIGHT from a category must land on the channel list — without this, focus search looks
    // rightward at the (non-focusable) preview pane and jumps up to the tabs instead.
    val channelListFocus = remember { FocusRequester() }

    // Moving right off the category list hands the whole width to the guide: the category column
    // collapses and the timeline gains roughly two more half-hour columns. LEFT brings it back.
    //
    // The column is never merely hidden — it animates to zero width and the way back is an
    // explicit key handler rather than Compose focus search, because a zero-width LazyColumn has
    // nothing focusable for a focus search to find. Expand first, then request focus.
    val categoryListFocus = remember { FocusRequester() }
    var inCategory by remember(uiState.selectedCategoryId) { mutableStateOf(false) }
    var pendingCategoryFocus by remember { mutableStateOf(false) }
    val categoryColWidth by animateDpAsState(
        targetValue = if (inCategory) 0.dp else CATEGORY_COL_WIDTH,
        label = "guideCategoryColumnWidth"
    )
    LaunchedEffect(pendingCategoryFocus, inCategory, categoryColWidth) {
        // A zero-width focus region cannot accept focus. Transfer after expansion, not in
        // the same frame that requests it; otherwise the viewer has to press Left twice.
        if (pendingCategoryFocus && !inCategory && categoryColWidth >= CATEGORY_COL_WIDTH) {
            withFrameNanos { }
            if (categoryListFocus.requestFocusOrFalse()) pendingCategoryFocus = false
        }
    }
    fun exitCategory() {
        inCategory = false
        pendingCategoryFocus = true
    }
    // focusRestorer with no saved child fails the enter and focus wanders — fall back to row 1.
    val firstChannelFocus = remember { FocusRequester() }
    val returnToNowFocus = remember { FocusRequester() }
    val channelListState = rememberLazyListState()
    // B238: with no remembered row, focus entering the category column lands on the entry row (the
    // selected category, never Search by default) instead of row 0. The row must be composed for
    // its requester to attach, so the list opens scrolled to it.
    val categoryEntryIndex = GuideCategoryEntryPolicy.entryIndex(
        uiState.categories.map { it.id }, uiState.selectedCategoryId,
    )
    val categoryEntryFocus = remember { FocusRequester() }
    // Change 8: one requester per group row, for the held-key letter jump.
    val categoryRowRequesters = remember(account.id) { mutableMapOf<String, FocusRequester>() }
    val categoryListState = rememberLazyListState(initialFirstVisibleItemIndex = categoryEntryIndex)
    var categoriesPositioned by remember(account.id) { mutableStateOf(uiState.categories.isNotEmpty()) }
    LaunchedEffect(uiState.categories.isNotEmpty()) {
        // Categories that land after first composition: bring the entry row into composition once.
        if (uiState.categories.isNotEmpty() && !categoriesPositioned) {
            categoryListState.scrollToItem(categoryEntryIndex)
            categoriesPositioned = true
        }
    }
    // Requester identity belongs to the channel, not to whichever row is currently focused.
    // Rebinding it during the Undo handoff can make LazyColumn restore its fallback row.
    val channelRowRequesters = remember(account.id) { mutableMapOf<String, FocusRequester>() }
    fun requestFocusedChannel(): Boolean = aimedChannel()?.entityId
        ?.let { channelRowRequesters[it]?.requestFocusOrFalse() } == true
    // Dedup by contentId once per list (a duplicate Compose key is a hard crash), not on every pass.
    val displayChannels = remember(uiState.channels) { uiState.channels.distinctBy { it.contentId } }
    var pendingRestoreEntityId by remember(account.id, uiState.selectedCategoryId) { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingRestoreEntityId, uiState.channels) {
        val origin = pendingRestoreEntityId ?: return@LaunchedEffect
        val index = displayChannels.indexOfFirst { it.entityId == origin }
        if (index < 0) return@LaunchedEffect // The overlay projection has not restored it yet.
        channelListState.scrollToItem(index)
        // Let the removed toast and restored lazy item settle before retiring the intent.
        // The permanent requester survives the intent being cleared. Keep asking until the row
        // really takes focus (a slow stick needs more than a few frames); if it never does, the
        // channel list takes it so focus does not rest on the group pill.
        val landed = GuideFocusRequestLoop.requestUntilLanded {
            channelRowRequesters[origin]?.requestFocusOrFalse() == true
        }
        if (!landed) channelListFocus.requestFocusOrFalse()
        pendingRestoreEntityId = null
    }

    // B11: "Browse All channels" from an empty view puts focus on row 1 once the new list has landed.
    var pendingFirstRowFocus by remember(account.id) { mutableStateOf(false) }
    LaunchedEffect(pendingFirstRowFocus, displayChannels) {
        if (!pendingFirstRowFocus || displayChannels.isEmpty()) return@LaunchedEffect
        channelListState.scrollToItem(0)
        // Same race as the entry landing: retire the intent (a key of this effect) only after the ask.
        GuidePendingFocusLanding.land(
            request = { firstChannelFocus.requestFocusOrFalse() },
            fallback = { channelListFocus.requestFocusOrFalse() },
            retire = { pendingFirstRowFocus = false },
        )
    }

    // B4: OK / RIGHT on a group lands on the row that group was left on (else row 1) once its list is in. Any key
    // pressed meanwhile cancels it, so a list that lands late never pulls the cursor away (A16).
    var pendingGroupRow by remember(account.id) { mutableStateOf<Pair<String, String?>?>(null) }
    LaunchedEffect(pendingGroupRow, displayChannels, uiState.selectedCategoryId, uiState.channelsLoad is LoadStatus.Loading) {
        val (groupId, remembered) = pendingGroupRow ?: return@LaunchedEffect
        // Device pass 1, finding 2: focus held on the group row until this group's own list is in (GuideGroupOpenPolicy);
        // the intent (a key of this effect) is retired only after the ask, or the recomposition cancelled the landing.
        val landing = GuideGroupOpenPolicy.landing(
            groupShown = uiState.selectedCategoryId == groupId,
            loading = uiState.channelsLoad is LoadStatus.Loading,
            empty = displayChannels.isEmpty(),
        )
        when (landing) {
            GuideGroupOpenPolicy.Landing.WAIT -> return@LaunchedEffect
            // An empty or failed group: its one action carries the channel list's requester.
            GuideGroupOpenPolicy.Landing.LIST_ACTION -> GuidePendingFocusLanding.land(
                request = { channelListFocus.requestFocusOrFalse() },
                fallback = { false },
                retire = { pendingGroupRow = null },
            )
            GuideGroupOpenPolicy.Landing.ROW -> {
                val target = GuideGroupMemoryPolicy.rowOnOpen(remembered, displayChannels.map { it.entityId })
                    ?: return@LaunchedEffect
                val index = displayChannels.indexOfFirst { it.entityId == target }
                channelListState.scrollToItem((index - 2).coerceAtLeast(0))
                GuidePendingFocusLanding.land(
                    request = { channelRowRequesters[target]?.requestFocusOrFalse() == true },
                    fallback = { channelListFocus.requestFocusOrFalse() },
                    retire = { pendingGroupRow = null },
                )
            }
        }
    }

    // UX389: entry focus. Once the list has landed on the hub's first entry, focus goes to the last-watched channel's
    // row (else row 1) - the channel list, not the tab row. Focus only: nothing tunes, so a single-use provider link
    // is not spent by opening the page. Never taken from a viewer who already moved (any key cancels the pending flag).
    val entryListLanded = displayChannels.isNotEmpty() && uiState.channelsLoad !is com.nuvio.tv.core.iptv.LoadStatus.Loading
    LaunchedEffect(entryFocusPending, entryListLanded) {
        if (!GuideEntryFocusPolicy.due(entryFocusPending, entryListLanded, focusAlreadyInGuide = inCategory)) return@LaunchedEffect
        val recentIds = viewModel.recentContentIds()
        val target = GuideEntryFocusPolicy.target(recentIds, displayChannels.map { it.contentId })
            ?: return@LaunchedEffect
        val index = displayChannels.indexOfFirst { it.contentId == target }
        val entityId = displayChannels.getOrNull(index)?.entityId ?: return@LaunchedEffect
        // A4: only with the viewer's opt-in does opening the guide tune (it spends a single-use link per visit).
        if (target in recentIds && displayPreferences.resumeOnOpen.first()) resumeEntryTarget = target
        channelListState.scrollToItem((index - 2).coerceAtLeast(0))
        // Device pass 1, finding 1: the pending flag is a key of this effect, so it is retired only AFTER the
        // ask (retiring it first cancelled this effect before the just-composed row could take focus).
        GuidePendingFocusLanding.land(
            request = { channelRowRequesters[entityId]?.requestFocusOrFalse() == true },
            fallback = { channelListFocus.requestFocusOrFalse() },
            retire = onEntryFocusConsumed,
        )
    }

    // UX331: one verdict per group, not one sentence per row. Only rows whose guide has been asked count.
    val noGuide = remember(uiState.epg, uiState.epgEmpty, displayChannels) {
        val sample = displayChannels.take(NO_GUIDE_SAMPLE_ROWS)
        val answered = HashMap<Int, Boolean>()
        for (ch in sample) {
            val epgRow = uiState.epg[ch.streamId]
            when {
                epgRow != null -> answered[ch.streamId] = epgRow.programmes.isNotEmpty() || epgRow.now != null
                ch.streamId in uiState.epgEmpty -> answered[ch.streamId] = false
            }
        }
        GuideNoGuidePolicy.groupHasNoGuide(displayChannels.size, answered)
    }
    val fixGuideFocus = remember { FocusRequester() }
    val pinLineShown = displayChannels.count { it.suggested } >= com.nuvio.tv.core.iptv.PinSuggestionPolicy.MIN_QUALIFYING &&
        uiState.channelsLoad !is com.nuvio.tv.core.iptv.LoadStatus.Loading && uiState.error == null
    LaunchedEffect(pinLineShown, focusFirstRowAfterPinLine, uiState.selectedCategoryId) {
        val askedIn = focusFirstRowAfterPinLine ?: return@LaunchedEffect
        if (pinLineShown) return@LaunchedEffect
        focusFirstRowAfterPinLine = null
        if (askedIn == uiState.selectedCategoryId) pendingFirstRowFocus = true
    }
    // UX275: the past-window history load, read by the timeline row only (the body projection leaves it out).
    val historyFlow = remember(viewModel) { viewModel.uiState.map { it.historyChannelId to it.historyLoad }.distinctUntilChanged() }
    val historyState = historyFlow.collectAsStateWithLifecycle(initialValue = viewModel.uiState.value.historyChannelId to viewModel.uiState.value.historyLoad)

    // Focus inside the timeline: which channel's cells the cursor is in, and which edge to restore
    // to after the window scrolls (the cell that was focused no longer exists once it rebuilds).
    var timelineChannelId by remember { mutableStateOf<String?>(null) }
    var inspectedProgramme by remember { mutableStateOf<XtreamProgram?>(null) }
    val awayFromNow = !GuideTimeTravel.isAtLiveEdge(windowStartMs, nowMs)
    // Keyed off the aim without reading it in composition (B180): a flow, not a state read.
    LaunchedEffect(viewModel, windowStartMs) {
        viewModel.uiState.map { it.focusedChannelId }.distinctUntilChanged().collect { inspectedProgramme = null }
    }
    // UX281: the "no recording" line belongs to the cell it was raised on: it clears when the inspected programme
    // changes or focus leaves the lane (a Retry notice is left alone, DR-12).
    LaunchedEffect(viewModel, inspectedProgramme) { viewModel.clearNoRecordingNotice() }
    var pendingEdgeFocus by remember { mutableStateOf(0) }
    // The window that page left from: the landing waits until the window has actually moved off it
    // (it arrives from the ViewModel a frame or more after the key).
    var pendingEdgeFromWindowMs by remember { mutableStateOf<Long?>(null) }
    val leadingCellFocus = remember { FocusRequester() }
    val trailingCellFocus = remember { FocusRequester() }
    // The timeline row's own strip: where the cursor waits when the window holds nothing to press
    // (the future, or the past of a channel with no archive), so LEFT/RIGHT keep travelling (B114).
    val timelineStripFocus = remember { FocusRequester() }
    // Shown only for the airing programme on an archive channel — the one state with two
    // reasonable destinations (see GuideCellIntent).
    var sheetProgramme by remember { mutableStateOf<XtreamProgram?>(null) }
    // F03: MENU on a favourite or a pinned channel: Move up / Move down / Remove or Hide.
    var channelMenuAsk by remember { mutableStateOf<Pair<GuideChannel, List<GuideChannelMenuPolicy.Action>>?>(null) }
    // F1: the copies read for the channel whose panel is open, and whether its "Sources" panel is up.
    var sourcesOf by remember { mutableStateOf<Pair<GuideChannel, List<com.nuvio.tv.core.iptv.ChannelCopies.Copy>>?>(null) }
    var sourcesOpen by remember { mutableStateOf(false) }
    // Redesign change 3: the panel row the cursor returns to after a row that keeps the panel open (Move up / down).
    var panelFocusRow by remember { mutableStateOf<GuideChannelPanelPolicy.Row?>(null) }
    // "Watch full screen" on a channel not yet playing: full screen once that channel is the one playing.
    var pendingFullscreenFor by remember(account.id) { mutableStateOf<String?>(null) }
    // F01: the channel-search keyboard dialog.
    var searchDialogOpen by remember { mutableStateOf(false) }
    // F5: the search box's text, kept while the box is closed so reopening it shows the same results.
    var searchText by remember { mutableStateOf(viewModel.uiState.value.searchQuery) }
    val reminderViewModel: com.nuvio.tv.ui.screens.reminders.ProgrammeReminderViewModel = hiltViewModel()
    LaunchedEffect(searchRequest) { if (searchRequest > 0) searchDialogOpen = true }

    // Launch a replay in the full player, once.
    val replayLaunch = uiState.replayLaunch
    LaunchedEffect(replayLaunch) {
        val launch = replayLaunch ?: return@LaunchedEffect
        viewModel.consumeReplayLaunch()
        onPlayCatchUp(launch.url, launch.title, launch.contentId, launch.programmeStartMs, launch.programmeEndMs)
    }

    // Restore the cursor to the window's new edge after travelling, so holding LEFT keeps going.
    LaunchedEffect(windowStartMs, pendingEdgeFocus) {
        // Run on the OLD window, this refocused the departing cell, which then left with the window
        // and dropped the cursor on row 1 (Onn). See GuideTimelineNavPolicy.landingDue.
        if (!GuideTimelineNavPolicy.landingDue(pendingEdgeFocus, pendingEdgeFromWindowMs, windowStartMs)) {
            return@LaunchedEffect
        }
        val target = if (pendingEdgeFocus < 0) leadingCellFocus else trailingCellFocus
        // The new window can hold nothing actionable (the future, or the past of a channel with no
        // archive). The cursor then holds the row's strip and stays in time, so the next LEFT/RIGHT
        // keeps travelling — dropping it on the channel row made the next RIGHT reset the guide to
        // now, which is how travel read as impossible (B114). See GuideTimelineNavPolicy.
        if (!target.requestFocusOrFalse() && !timelineStripFocus.requestFocusOrFalse()) {
            requestFocusedChannel()
            timelineChannelId = null
        }
        pendingEdgeFocus = 0
        pendingEdgeFromWindowMs = null
    }

    // BACK leaves the timeline (and returns the guide to now) before it collapses fullscreen or
    // exits the guide — LEFT/RIGHT are spent on travelling, so BACK is the way out.
    fun leaveTimelineToNow() {
        timelineChannelId = null
        inspectedProgramme = null
        sheetProgramme = null
        viewModel.resetWindowToLive()
        if (!requestFocusedChannel()) {
            firstChannelFocus.requestFocusOrFalse()
        }
    }
    // The timeline's cells answer BACK themselves (Compose turns a BACK on a cell into
    // FocusDirection.Exit before any BackHandler sees it); this covers the cursor on the row itself.
    BackHandler(enabled = !fullscreen && (timelineChannelId != null || awayFromNow)) { leaveTimelineToNow() }

    // ...and then BACK unwinds the category depth before it leaves the guide. Entering a category
    // is now a navigation step (the column collapses), so BACK has to undo that step rather than
    // exiting the screen from underneath it. Guarded against the timeline handler above (and
    // against fullscreen, whose own handler collapses the video) so exactly one is ever enabled.
    BackHandler(enabled = !fullscreen && timelineChannelId == null && !awayFromNow && inCategory) {
        exitCategory()
    }

    // Moving off the row (DOWN out of the timeline lands on the next channel) leaves the old row's
    // cells focusable behind the cursor — clear the timeline when the focused channel changes.
    LaunchedEffect(viewModel) {
        viewModel.uiState.map { it.focusedChannelId }.distinctUntilChanged().collect { aimed ->
            if (timelineChannelId != null && timelineChannelId != aimed) {
                timelineChannelId = null
                sheetProgramme = null
            }
        }
    }

    val playbackState by playbackViewModel.state.collectAsStateWithLifecycle()
    val liveSpeed by playbackViewModel.liveSpeed.collectAsStateWithLifecycle()
    val readyPlayback = playbackState as? CleanLiveGuidePlaybackState.Ready
    val playbackUi = readyPlayback?.presentation
    // Live pause / rewind: while the saved part is in play its own state is the truth.
    // Only the projection is collected: position ticks (about 2 Hz while shifted) must not recompose the guide.
    val pauseFlow = remember(playbackViewModel) {
        playbackViewModel.livePause.map { it.toGuideProjection() }.distinctUntilChanged()
    }
    val livePause by pauseFlow.collectAsStateWithLifecycle(
        initialValue = playbackViewModel.livePause.value.toGuideProjection(),
    )
    val pauseFailed = livePause.phase == LivePausePhase.FAILED
    val scrubbable = livePause.scrubbable
    val effectivePaused = LiveControlsPolicy.effectivePaused(livePause.phase, livePause.paused, hostPaused = playbackUi?.isPaused == true)
    com.nuvio.tv.ui.screens.ambient.AmbientPlaybackEffect(
        active = fullscreen || playbackUi?.playWhenReady == true
    )
    val playingContentId = readyPlayback?.target?.contentId?.value
    var requestedContentId by remember(account.id) { mutableStateOf<String?>(null) }
    var requestedName by remember(account.id) { mutableStateOf<String?>(null) }
    val pendingSelection by playbackViewModel.pendingSelection.collectAsStateWithLifecycle()
    val pendingContentId = pendingSelection?.value
    // B256: a wait the session never ended (the outcome backstop) reads as failed, with Retry.
    val playbackStalled by playbackViewModel.stalled.collectAsStateWithLifecycle()
    val playbackError = playbackErrorText(playbackState, playbackUi?.bottomErrorCode, playbackStalled)
    val errorChannelId = GuidePlaybackInteractionPolicy.errorChannelId(
        playingId = playingContentId, pendingId = pendingContentId, requestedId = requestedContentId,
        backupId = uiState.playingBackup?.contentId, pickedId = uiState.backupFor,
    )
    val context = LocalContext.current
    val activity = context.findActivity()
    val lifecycleOwner = LocalLifecycleOwner.current
    val surfaceOwner = remember(context) { FrameLayout(context) }
    val density = LocalDensity.current
    val previewViewport = remember(density, previewPaneHeight) {
        val heightPx = with(density) { previewPaneHeight.roundToPx() }
        VideoDimensions(width = heightPx * 16 / 9, height = heightPx)
    }
    var playbackAccountId by remember { mutableStateOf<String?>(null) }

    // Invalidate the old provider immediately. Opening a guide never commits channels.first():
    // single-use providers are touched only by an explicit preview/fullscreen selection.
    LaunchedEffect(account.id) {
        if (playbackAccountId != null && playbackAccountId != account.id) {
            playbackViewModel.requestProviderOwnershipChange()
        }
        playbackAccountId = account.id
    }
    fun commitPreview(contentId: String) {
        val selection = ProviderSelectionId(contentId)
        val hostActivity = activity ?: return
        requestedContentId = contentId
        requestedName = uiState.channels.firstOrNull { it.contentId == contentId }?.name
        if (readyPlayback == null) {
            playbackViewModel.attachGuide(
                initialContentId = selection,
                activity = hostActivity,
                lifecycle = lifecycleOwner.lifecycle,
                surfaceOwner = surfaceOwner,
                previewViewport = previewViewport,
            )
        } else {
            playbackViewModel.requestTune(selection)
        }
    }
    fun selectChannel(contentId: String) {
        when (GuidePlaybackInteractionPolicy.click(contentId, playingContentId, pendingContentId,
            playbackUi?.openFullscreenEnabled == true)) {
            GuidePlaybackInteractionPolicy.Click.TUNE -> commitPreview(contentId)
            GuidePlaybackInteractionPolicy.Click.FULLSCREEN -> onFullscreenChange(true)
            GuidePlaybackInteractionPolicy.Click.RETRY -> playbackViewModel.requestRetry()
        }
    }
    DisposableEffect(playbackViewModel) {
        onDispose { playbackViewModel.detachGuide() }
    }
    // F2: every change of the playing copy tells the guide (a viewer tune starts a new backup walk), and a terminal
    // failure (the session's own recovery spent) tunes the next copy of the channel instead of leaving the error up.
    LaunchedEffect(playingContentId) { viewModel.onPlaybackTarget(playingContentId) }
    LaunchedEffect(playbackViewModel, viewModel) {
        playbackViewModel.terminalFailures.collect { failure ->
            viewModel.onTerminalFailure(failure.contentId.value, failure.code)?.let { backup ->
                requestedContentId = backup.value
                playbackViewModel.requestTune(backup)
            }
        }
    }
    // F2: a switch the player refused (it could not select that copy) moves on to the next copy or ends in the error.
    LaunchedEffect(playbackViewModel, viewModel) {
        playbackViewModel.refusedTunes.collect { refused ->
            viewModel.onTuneRefused(refused.value)?.let { next ->
                requestedContentId = next.value
                playbackViewModel.requestTune(next)
            }
        }
    }
    LaunchedEffect(resumeEntryTarget) {
        val target = resumeEntryTarget ?: return@LaunchedEffect
        resumeEntryTarget = null
        if (GuideOptionsPolicy.resumeOnEntry(
                resumeOn = true, firstEntry = true, lastWatchedListed = true,
                somethingPlaying = playingContentId != null || pendingContentId != null,
            )
        ) commitPreview(target)
    }
    // "Watch full screen" from the panel: promote the same surface once the asked channel plays (instant, never
    // re-routed). A failure drops the ask; the preview then says why with OK = Try again.
    LaunchedEffect(pendingFullscreenFor, playingContentId, playbackUi?.openFullscreenEnabled, playbackError != null) {
        val asked = pendingFullscreenFor ?: return@LaunchedEffect
        when {
            playbackError != null -> pendingFullscreenFor = null
            playingContentId == asked && playbackUi?.openFullscreenEnabled == true -> {
                pendingFullscreenFor = null
                onFullscreenChange(true)
            }
        }
    }

    LaunchedEffect(fullscreen) {
        if (fullscreen) playbackViewModel.requestPromote() else playbackViewModel.requestCollapse()
    }

    // B180: overlay state lives in its own holder; this function never reads it in composition.
    val controls = remember { FullscreenControlsState() }
    // F08: the channel list over fullscreen video, and the previous channel for the LAST key.
    var channelListOpen by remember { mutableStateOf(false) }
    val fullscreenAnchor = remember { FocusRequester() }
    var browsingOrigin by remember(account.id) { mutableStateOf<String?>(null) }
    var wasFullscreen by remember(account.id) { mutableStateOf(false) }
    var restoreAfterFullscreen by remember(account.id) { mutableStateOf(false) }
    // F28: the shared live overlay's own state — the "More" row and the open picker.
    var livePanel by remember { mutableStateOf<LivePanel?>(null) }
    // B268: the sound-timing notice (shown/cleared by GuideSoundTimingNoticeHost) and where the panel was opened from.
    val soundNotice = remember { LiveSoundNoticeHolder() }
    var soundPanelFromFixed by remember { mutableStateOf(false) }
    val controlsPrimaryFocus = remember { FocusRequester() }
    // F28: the live picture (aspect + zoom) of the channel on screen, and the mode just chosen.
    val livePicture by playbackViewModel.picture.collectAsStateWithLifecycle()
    var aspectLabel by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(aspectLabel) { if (aspectLabel != null) { delay(1_500); aspectLabel = null } }
    LaunchedEffect(fullscreen) {
        if (fullscreen) {
            browsingOrigin = aimedChannel()?.entityId
            wasFullscreen = true
            // Sim pass 2026-11-16 (UX): entering full screen names the channel playing (GuideBannerPolicy).
            controls.showBanner(GuideBannerPolicy.Reason.ENTRY)
        } else if (wasFullscreen) {
            wasFullscreen = false
            channelListOpen = false
            restoreAfterFullscreen = true
        }
    }
    LaunchedEffect(restoreAfterFullscreen, fullscreen, uiState.channels) {
        if (restoreAfterFullscreen && !fullscreen && uiState.channels.isNotEmpty()) {
            pendingRestoreEntityId = GuideFocusRestorePolicy.target(
                playing = uiState.channels.firstOrNull { it.contentId == playingContentId }?.entityId,
                origin = browsingOrigin,
                visibleIds = uiState.channels.map { it.entityId })
            restoreAfterFullscreen = false
        }
    }
    // Redesign change 4 (A3): single-use links (Stalker) surf: UP / DOWN aim, OK or the countdown tunes.
    val zapMode = LiveZapModePolicy.mode(singleUseLinks = account.sourceType == XtreamAccount.SOURCE_STALKER)
    var surfAim by remember(account.id) { mutableStateOf<String?>(null) }
    var surfTick by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    fun commitSurf() {
        val aim = surfAim ?: return
        surfAim = null
        playbackViewModel.requestTune(ProviderSelectionId(aim))
    }
    fun cancelSurf() {
        surfAim = null
        // The aim goes back to the channel still playing, so the next UP / DOWN walks from it.
        playingContentId?.let(viewModel::focusChannel)
        controls.bannerVisible = false
    }
    // Read through snapshotFlow, not as effect keys: a surf press must not recompose the whole guide (B180).
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow { surfAim to surfTick }.collectLatest { (aim, _) ->
            if (aim == null) return@collectLatest
            delay(LiveZapModePolicy.SURF_COMMIT_MS)
            commitSurf()
        }
    }
    LaunchedEffect(fullscreen) { if (!fullscreen && surfAim != null) cancelSurf() }
    /** D1: after a channel swap the bar goes and the banner names the channel (LiveZapModePolicy.swapHidesBar). */
    fun afterChannelSwap() {
        // The bar's buttons leave composition: focus waits behind the video for the next key.
        if (controls.onChannelSwap()) fullscreenAnchor.requestFocusOrFalse()
    }
    /** UP / DOWN / CH+ / CH-: switch at once (settled) or aim (surf); the banner names where it landed. */
    fun zap(direction: LiveZapDirection) {
        val selection = when (direction) {
            LiveZapDirection.NEXT -> viewModel.moveChannelFocus(LiveZapDirection.NEXT, playingContentId)
            LiveZapDirection.PREVIOUS -> viewModel.moveChannelFocus(LiveZapDirection.PREVIOUS, playingContentId)
        } ?: return
        when (zapMode) {
            LiveZapModePolicy.Mode.SWITCH -> selection.let(playbackViewModel::requestSettledTune)
            LiveZapModePolicy.Mode.SURF -> { surfAim = selection.value; surfTick++ }
        }
        afterChannelSwap()
    }
    var zapBack by remember(account.id) { mutableStateOf(LiveZapBack()) }
    LaunchedEffect(playingContentId) { playingContentId?.let { zapBack = zapBack.onSettled(it) } }
    fun showControls() = controls.show()
    fun togglePause() {
        if (effectivePaused) playbackViewModel.requestResume()
        else playbackViewModel.requestPause()
        showControls()
    }
    val liveChrome = playbackUi?.let { CleanLivePlayerUiPolicy.present(it) }
    val liveFailed = playbackUi?.bottomErrorCode != null || playbackState is CleanLiveGuidePlaybackState.Rejected ||
        pauseFailed || playbackStalled
    val livePanelOpenCore = channelListOpen || livePanel != null || channelMenuAsk != null || sourcesOpen || layoutPickerOpen || uiState.hideNotice != null || uiState.favoriteNotice != null || uiState.multiviewNotice?.offersOpenNow == true || uiState.replayRetry != null
    // B268: the notice owns OK/Back like any panel; its pass-through keys are decided per press in the key handler.
    val livePanelOpen = livePanelOpenCore || soundNotice.kind != LiveSoundTimingPolicy.NoticeKind.NONE
    // A zap retunes: the aimed channel isn't the playing one yet, or the spinner is up. Read at event time
    // (B180: the body's uiState has the aim cleared, so it must come from the view model, not composition).
    fun liveTuningNow(): Boolean = GuideZapTuningPolicy.tuning(
        spinnerVisible = playbackUi?.spinnerVisible == true,
        aimedContentId = aimedChannel()?.contentId,
        playingContentId = playingContentId,
    )
    // Redesign change 7 + B1 + B2: the remote's own shortcuts. Number keys with a live match (guide: move the
    // highlight; full screen: tune), "0" or LAST = the previous channel, CH+ / CH- page the guide, Play/Pause in the
    // guide = full screen on what plays. Explicit handling: none of these is a focus move Compose could search.
    val numberEntry = remember { NumberEntryState() }
    fun previousChannelId(): String? = zapBack.target(viewModel.zapLineup().map { it.contentId })
    /** "0" / LAST. With no channel watched before it says so ("No previous channel") instead of doing nothing. */
    fun swapToPrevious() {
        surfAim = null
        val id = previousChannelId() ?: run { numberEntry.notice = NumberEntryPolicy.Commit.NoPrevious; return }
        viewModel.focusChannel(id)?.let(playbackViewModel::requestTune)
        if (fullscreen) afterChannelSwap()
        else pendingRestoreEntityId = displayChannels.firstOrNull { it.contentId == id }?.entityId
    }
    fun commitNumber() {
        val typed = numberEntry.take()
        if (typed.isEmpty()) return
        val index = when (val outcome = NumberEntryPolicy.commit(typed, displayChannels.size, hasPrevious = previousChannelId() != null)) {
            NumberEntryPolicy.Commit.Previous -> { swapToPrevious(); return }
            is NumberEntryPolicy.Commit.NoChannel, NumberEntryPolicy.Commit.NoPrevious -> { numberEntry.notice = outcome; return }
            is NumberEntryPolicy.Commit.Jump -> outcome.index
        }
        val channel = displayChannels[index]
        if (fullscreen) {
            surfAim = null
            viewModel.focusChannel(channel.contentId)?.let(playbackViewModel::requestTune)
            afterChannelSwap()
        } else {
            // In the guide a number only moves the highlight; OK then watches (browsing never tunes).
            pendingRestoreEntityId = channel.entityId
        }
    }
    fun pageGuide(down: Boolean) {
        if (displayChannels.isEmpty()) return
        val current = displayChannels.indexOfFirst { it.contentId == aimedChannel()?.contentId }.coerceAtLeast(0)
        val visible = channelListState.layoutInfo.visibleItemsInfo.size
        pendingRestoreEntityId = displayChannels[NumberEntryPolicy.pageTarget(current, visible, displayChannels.size, down)].entityId
    }
    /** True when the key was one of the remote's shortcuts (and is consumed). */
    fun remoteShortcut(event: androidx.compose.ui.input.key.KeyEvent, panelOpen: Boolean = livePanelOpen): Boolean {
        val overlayUp = channelMenuAsk != null || sourcesOpen || pinMenuOpen || layoutPickerOpen || guideOptionsOpen || searchDialogOpen || sheetProgramme != null ||
            (fullscreen && panelOpen)
        if (overlayUp) return false
        val down = event.type == KeyEventType.KeyDown
        event.key.remoteDigit()?.let { digit ->
            if (down && event.nativeKeyEvent.repeatCount == 0) numberEntry.digit(digit)
            return true
        }
        if (numberEntry.active) {
            when (event.key) {
                // OK goes now; consumed on both halves so the focused row never also clicks.
                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> { if (!down) commitNumber(); return true }
                // Back cancels; nothing tunes.
                Key.Back -> { if (!down) numberEntry.cancel(); return true }
                else -> Unit
            }
        }
        if (fullscreen) return false
        when (event.key) {
            // CH+ follows the remote's number (the next, higher-numbered rows), as in full screen.
            Key.ChannelUp, Key.PageDown -> { if (down) pageGuide(down = true); return true }
            Key.ChannelDown, Key.PageUp -> { if (down) pageGuide(down = false); return true }
            Key.LastChannel -> { if (down && event.nativeKeyEvent.repeatCount == 0) swapToPrevious(); return true }
            Key.MediaPlayPause -> {
                if (playingContentId == null) return false
                if (down && event.nativeKeyEvent.repeatCount == 0) onFullscreenChange(true)
                return true
            }
            else -> return false
        }
    }
    // Device pass 2, finding B: the timed commit calls the current commitNumber (the list on screen now).
    NumberEntryTimers(numberEntry) { commitNumber() }
    LaunchedEffect(fullscreen) { numberEntry.cancel() }

    fun hideControls() {
        controls.reset()
        // The buttons leave composition: focus waits behind the video for the next key.
        fullscreenAnchor.requestFocusOrFalse()
    }
    /** B268: the "Line up sound" panel. The control bar goes while it is open, so only the panel covers the picture. */
    fun openSoundPanel(fromFixed: Boolean) {
        soundPanelFromFixed = fromFixed
        soundNotice.clear()
        controls.reset()
        livePanel = LivePanel.SOUND_TIMING
    }
    fun dismissSoundNotice() {
        val kind = soundNotice.kind
        if (kind == LiveSoundTimingPolicy.NoticeKind.NONE) return
        playbackViewModel.soundTimingActions.onNoticeDismissed(kind)
        soundNotice.clear()
        fullscreenAnchor.requestFocusOrFalse()
    }
    // T10: a failed tune or a reconnect shows the overlay (and its reason) without waiting for OK.
    val liveReconnecting = playbackUi?.bottomStatusCode == LivePlaybackUiStatusCode.RECONNECTING ||
        playbackUi?.bottomStatusCode == LivePlaybackUiStatusCode.RECOVERING
    GuideFullscreenControlsEffects(
        fullscreen = fullscreen,
        controls = controls,
        viewModel = viewModel,
        playingContentId = playingContentId,
        spinnerVisible = playbackUi?.spinnerVisible == true,
        paused = effectivePaused,
        scrubbable = scrubbable,
        liveFailed = liveFailed,
        liveReconnecting = liveReconnecting,
        livePanelOpen = livePanelOpen,
        primaryFocus = controlsPrimaryFocus,
        onHide = ::hideControls,
        closablePanelOpen = channelListOpen || livePanel != null,
        onCloseForFailure = {
            channelListOpen = false
            livePanel = null
        },
    )
    LaunchedEffect(fullscreen) { if (!fullscreen) { controls.reset(); livePanel = null } }
    // F28 BACK: the channel list and the pickers answer it themselves; then hide the controls; then
    // back to the guide. B239/B227: in trouble (failed, reconnecting, tuning) one BACK leaves.
    fun fullscreenBack() {
        if (LiveZapModePolicy.backCancelsSurf(surfAim, playingContentId)) {
            cancelSurf()
            return
        }
        when (
            LiveControlsPolicy.backAction(
                panelOpen = false,
                controlsVisible = controls.visible,
                failed = liveFailed,
                reconnecting = liveReconnecting,
                tuning = liveTuningNow(),
            )
        ) {
            LiveControlsPolicy.BackAction.HIDE_CONTROLS -> hideControls()
            else -> {
                playbackViewModel.requestCollapse()
                onFullscreenChange(false)
            }
        }
    }
    BackHandler(enabled = fullscreen) { fullscreenBack() }

    // True between the OK press that showed the controls and its KeyUp (see LiveControlsPolicy.okUpOwed).
    val okUpOwed = remember { BooleanArray(1) }
    Box(
        Modifier
            .fillMaxSize()
            // Fullscreen key handling. Focus stays locked on the (hidden) channel row, so keys
            // arrive there — intercept them in the preview phase before the row's clickable.
            // BACK is NOT consumed (BackHandler collapses). UP/DOWN zap channels.
            .onPreviewKeyEvent { event ->
                // B4: a key pressed after opening a group means the viewer moved on; the late landing is dropped.
                if (!fullscreen && event.type == KeyEventType.KeyDown) pendingGroupRow = null
                // B268: Up/Down/CH+/CH-/number dismiss the sound notice AND do their normal job in the same press.
                val noticePasses = fullscreen && soundNotice.kind != LiveSoundTimingPolicy.NoticeKind.NONE &&
                    event.type == KeyEventType.KeyDown && LiveSoundNoticeKeyPolicy.passesThrough(event.key)
                if (noticePasses) dismissSoundNotice()
                val panelOpenNow = if (noticePasses) livePanelOpenCore else livePanelOpen
                if (remoteShortcut(event, panelOpenNow)) return@onPreviewKeyEvent true
                if (!fullscreen) return@onPreviewKeyEvent false
                // BACK as a key, answered here so nothing below can swallow it (LiveControlsPolicy.backKey).
                when (LiveControlsPolicy.backKey(event.key, event.type == KeyEventType.KeyDown, panelOpenNow)) {
                    LiveControlsPolicy.BackKey.PASS -> Unit
                    LiveControlsPolicy.BackKey.CONSUME -> return@onPreviewKeyEvent true
                    LiveControlsPolicy.BackKey.PERFORM -> { fullscreenBack(); return@onPreviewKeyEvent true }
                }
                // F28: the remote map lives in LiveControlsPolicy (shared with the clean live player).
                // An open panel (the channel list, a picker, a hide notice's Undo) keeps its own keys.
                val action = LiveControlsPolicy.keyAction(
                        key = event.key,
                        isKeyDown = event.type == KeyEventType.KeyDown,
                        controlsVisible = controls.visible,
                        paused = effectivePaused,
                        panelOpen = panelOpenNow,
                        isRepeat = event.nativeKeyEvent.repeatCount > 0,
                        hasLineup = true,
                        zapReveal = controls.zapReveal,
                        scrubbable = scrubbable,
                        okUpOwed = okUpOwed[0],
                    )
                if (event.type == KeyEventType.KeyUp && LiveControlsPolicy.isOkKey(event.key)) okUpOwed[0] = false
                when (action) {
                    LiveControlsPolicy.KeyAction.PASS -> return@onPreviewKeyEvent false
                    // The buttons own the D-pad while shown; each press keeps them up.
                    LiveControlsPolicy.KeyAction.PASS_AND_KEEP_ALIVE -> {
                        if (event.type == KeyEventType.KeyDown) { controls.keepAlive(); controls.zapReveal = false }
                        return@onPreviewKeyEvent false
                    }
                    // The KeyUp half of a handled key: consumed so the locked row never clicks.
                    LiveControlsPolicy.KeyAction.CONSUME -> Unit
                    LiveControlsPolicy.KeyAction.SHOW_CONTROLS -> {
                        val ok = LiveControlsPolicy.isOkKey(event.key)
                        if (ok && event.type == KeyEventType.KeyDown) okUpOwed[0] = true
                        if (ok && LiveZapModePolicy.okAction(surfAim, playingContentId) == LiveZapModePolicy.OkAction.TUNE_AIM_NOW) {
                            commitSurf()
                            controls.showBanner()
                        } else {
                            showControls(); controls.zapReveal = false
                        }
                    }
                    LiveControlsPolicy.KeyAction.TOGGLE_PAUSE -> { togglePause(); controls.zapReveal = false }
                    // Menu opens labeled actions; entering it never changes the channel lineup.
                    LiveControlsPolicy.KeyAction.OPEN_CHANNEL_MENU -> aimedChannel()?.let { channelMenuAsk = it to viewModel.channelMenu(it) }
                    LiveControlsPolicy.KeyAction.OPEN_CHANNEL_LIST -> { channelListOpen = true; controls.visible = false; controls.moreOpen = false }
                    // UP/DOWN (controls hidden) and CH+/CH- change channel; each press names the AIMED
                    // channel without stealing focus into the controls.
                    // Redesign change 4: a zap shows the compact banner, never the control bar (05-fullscreen).
                    LiveControlsPolicy.KeyAction.ZAP_PREVIOUS -> zap(LiveZapDirection.PREVIOUS)
                    LiveControlsPolicy.KeyAction.ZAP_NEXT -> zap(LiveZapDirection.NEXT)
                    // F08: back to the channel watched before (LAST/RECALL), if it is in this lineup.
                    LiveControlsPolicy.KeyAction.ZAP_BACK -> {
                        // T4: LAST stays in the playing playlist too (All favorites mixes playlists).
                        // LAST is one explicit choice: it tunes at once, also on a surf playlist. With nothing
                        // watched before it says "No previous channel" (sim pass 2026-11-16).
                        swapToPrevious()
                    }
                    // Time-shifted with the controls hidden: LEFT / RIGHT scrub inside the saved window.
                    LiveControlsPolicy.KeyAction.SCRUB_BACK,
                    LiveControlsPolicy.KeyAction.SCRUB_FORWARD -> {
                        val direction = if (action == LiveControlsPolicy.KeyAction.SCRUB_BACK) {
                            LiveControlsPolicy.ScrubDirection.BACK
                        } else {
                            LiveControlsPolicy.ScrubDirection.FORWARD
                        }
                        val view = playbackViewModel.livePause.value
                        playbackViewModel.requestSeekInLivePause(
                            LiveControlsPolicy.scrubTarget(
                                view.positionMs, view.windowStartMs, view.windowEndMs, direction,
                                LiveControlsPolicy.scrubStepMs(event.nativeKeyEvent.repeatCount),
                            ),
                        )
                        showControls(); controls.zapReveal = false
                    }
                }
                true
            }
    ) {
        // B56: both guide lists keep the app's scroll pivot but settle with Compose's own spring, so a
        // held D-pad cannot leave the scroll trailing the focus (GuideScrollSpec).
        val appScrollSpec = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
        val guideScrollSpec = remember(appScrollSpec) { GuideScrollSpec.around(appScrollSpec) }
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides guideScrollSpec,
        ) {
        // Breathing room: the guide's left edge sits on the same 52dp content gutter the rails
        // use (none while fullscreen — the video must cover the whole screen).
        Row(
            Modifier
                .fillMaxSize()
                .then(
                    if (fullscreen) Modifier
                    else Modifier.padding(start = GUIDE_START_PADDING, end = NuvioTheme.spacing.xl)
                ),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
        ) {
            // Category column — collapses to zero width once focus moves into the guide.
            LazyColumn(
                state = categoryListState,
                modifier = Modifier
                    .width(categoryColWidth)
                    .fillMaxHeight()
                    // Restyle B: the group list is one panel, not a stack of outlined rows.
                    .guidePanel()
                    .focusRequester(categoryListFocus)
                    // B254: leaving the column drops a switch still pending for a category only passed.
                    .onFocusChanged {
                        if (!it.hasFocus) viewModel.onCategoryColumnFocusLost()
                        // Reopening lands on the group left (else the shown group, the column's restorer fallback).
                        else contentReturn?.remember { categoryListFocus }
                    }
                    .guideKeyRepeatGate()
                    // Device pass 3, finding 2: collapsed to zero width, it is never a focus-search target.
                    .guideCategoryColumnEntry(collapsed = inCategory, entryFocus = categoryEntryFocus),
                contentPadding = PaddingValues(vertical = NuvioTheme.spacing.sm)
            ) {
                val firstRecentGroup = uiState.categories.indexOfFirst { it.aliasOf != null }
                val firstGroup = if (firstRecentGroup < 0) -1 else uiState.categories.indexOfFirst {
                    it.aliasOf == null && GuideGroupMemoryPolicy.countsAsRecentGroup(it.special)
                }
                itemsIndexed(uiState.categories, key = { _, it -> it.id }) { index, cat ->
                    GuideCategoryRow(
                        // B4: a caption over the recent groups and over the full list, only while recents exist.
                        sectionLabel = when (index) {
                            firstRecentGroup -> stringResource(R.string.iptv_guide_recent_groups)
                            firstGroup -> stringResource(R.string.iptv_guide_all_groups)
                            else -> null
                        },
                        entryFocusRequester = if (index == categoryEntryIndex) categoryEntryFocus else null,
                        focusRequester = categoryRowRequesters.getOrPut(cat.id) { FocusRequester() },
                        // Change 8: a held UP / DOWN in the groups part jumps a letter at a time (UX358).
                        onHeldVertical = { down ->
                            val cats = uiState.categories
                            val target = GuideLetterJumpPolicy.target(
                                names = cats.map { it.name },
                                inGroupsPart = cats.map { it.aliasOf == null && GuideGroupMemoryPolicy.countsAsRecentGroup(it.special) },
                                current = index,
                                down = down,
                            )
                            when (target) {
                                null -> false
                                index -> true
                                else -> {
                                    displayScope.launch {
                                        categoryListState.scrollToItem((target - 3).coerceAtLeast(0))
                                        GuideFocusRequestLoop.requestUntilLanded {
                                            categoryRowRequesters[cats[target].id]?.requestFocusOrFalse() == true
                                        }
                                    }
                                    true
                                }
                            }
                        },
                        label = when (val label = GuideCategoryLabelPolicy.of(cat.special, cat.name, uiState.searchQuery)) {
                            is GuideCategoryLabelPolicy.Label.Name -> label.name
                            GuideCategoryLabelPolicy.Label.SearchChannels -> stringResource(R.string.iptv_guide_search_row)
                            is GuideCategoryLabelPolicy.Label.SearchQuery -> stringResource(R.string.iptv_guide_search_label, label.query)
                        },
                        selected = cat.id == uiState.selectedCategoryId || cat.aliasOf == uiState.selectedCategoryId,
                        rightFocus = channelListFocus,
                        // First category routes UP back to the active tab so the tabs stay reachable.
                        upFocus = if (index == 0) selectedTabRequester else null,
                        onFocused = { viewModel.onCategoryFocused(cat.id) },
                        onEnter = {
                            val groupId = GuideGroupMemoryPolicy.resolve(cat)
                            // Device pass 1, finding 2: read before the commit, which swaps the list on screen.
                            val handoff = GuideGroupOpenPolicy.handoff(
                                opensShownGroup = groupId == uiState.selectedCategoryId,
                                listLanded = uiState.channelsLoad !is LoadStatus.Loading,
                            )
                            viewModel.commitFocusedCategory()
                            viewModel.onGroupEntered(cat)
                            // B4: the group reopens on the row it was left on (else row 1), once its list has landed.
                            // Search (OK opens the keyboard) only lands when RIGHT is held back for a list on its way.
                            if (cat.special != GuideSpecial.SEARCH || handoff == GuideGroupOpenPolicy.Handoff.HOLD_ON_GROUP) {
                                pendingGroupRow = groupId to GuideGroupMemory.row(account.id, groupId)
                            }
                            handoff == GuideGroupOpenPolicy.Handoff.INTO_LIST
                        },
                        // F02: MENU on a provider category offers to hide it (Favorites/Recent/All can't be hidden).
                        onMenu = if (cat.special == null && cat.aliasOf == null) { { viewModel.hideCategory(cat) } } else null,
                        // F01: OK on "Search" opens the keyboard (focus alone never does).
                        onClick = if (cat.special == GuideSpecial.SEARCH) { { searchDialogOpen = true } } else null,
                    )
                }
            }

            // TiviMate-style right side: video (left slot, overlay below covers it) + program
            // info, then a half-hour time header over the channel/EPG timeline grid.
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().height(previewPaneHeight)) {
                    Spacer(Modifier.fillMaxHeight().aspectRatio(16f / 9f))
                    FocusedPreviewInfoPane(
                        viewModel = viewModel,
                        nowMs = nowMs,
                        inspectedProgramme = inspectedProgramme,
                        viewedTimeMs = if (awayFromNow) windowStartMs else null,
                        // UX274: the pane decides its empty message itself (it reads the focused row's guide answer).
                        playlistHasNoGuide = noGuide,
                        timelineActive = timelineChannelId != null,
                        // A playback notice (stopped / can't open / no recording) shows here beside the
                        // channel name instead of over the channel grid, so the list stays visible.
                        playbackError = playbackError,
                        errorChannelId = errorChannelId,
                        categoryFocused = !inCategory,
                        playingContentId = playingContentId,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }

                if (awayFromNow) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = NuvioTheme.spacing.md),
                        horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.iptv_guide_browsing_schedule),
                            style = MaterialTheme.typography.labelMedium, color = NuvioTheme.colors.TextSecondary)
                        Spacer(Modifier.width(NuvioTheme.spacing.md))
                        Button(onClick = { leaveTimelineToNow() }, modifier = Modifier
                            .focusRequester(returnToNowFocus)
                            .focusProperties {
                                down = if (pinLineShown) pinLineFocus else firstChannelFocus
                                up = selectedTabRequester ?: FocusRequester.Default
                            }) { Text(stringResource(R.string.iptv_guide_return_now)) }
                    }
                }
                if (pinLineShown) {
                    PinSuggestionLine(
                        count = displayChannels.count { it.suggested },
                        focusRequester = pinLineFocus,
                        up = if (awayFromNow) returnToNowFocus else selectedTabRequester,
                        down = if (noGuide) fixGuideFocus else firstChannelFocus,
                        onPinAll = {
                            focusFirstRowAfterPinLine = uiState.selectedCategoryId
                            viewModel.pinSuggested()
                        },
                        onMenu = { pinMenuOpen = true },
                    )
                }
                // Restyle B: the time ruler, the notices and the rows share ONE panel.
                Column(Modifier.weight(1f).fillMaxWidth().guidePanel()) {
                GuideTimeHeaderWithDay(
                    windowStartMs = windowStartMs,
                    nowMs = nowMs,
                    labelWidth = guideLayout.channelWidthDp.dp,
                    // Change 8: with the group column collapsed, the shown group's name and size sit above the rows.
                    groupLabel = if (inCategory) uiState.categories.firstOrNull { it.id == uiState.selectedCategoryId }?.let {
                        stringResource(R.string.iptv_guide_group_label, it.name, displayChannels.size)
                    } else null,
                    // Change 10: in the cells or away from now, the schedule pill says where in time and how to get back.
                    scheduleLabel = if (GuideSchedulePillPolicy.shows(timelineChannelId != null, awayFromNow)) {
                        val at = GuideSchedulePillPolicy.timeMs(inspectedProgramme?.startMs, windowStartMs, nowMs, awayFromNow)
                        stringResource(R.string.iptv_guide_schedule_pill, guideDayLabel(at, nowMs), guideHhMm(at))
                    } else null,
                )
                if (noGuide && displayChannels.isNotEmpty() && uiState.channelsLoad !is com.nuvio.tv.core.iptv.LoadStatus.Loading) {
                    NoGuideBanner(
                        onFixGuide = { onFixGuide(account.id) },
                        focusRequester = fixGuideFocus,
                        down = firstChannelFocus,
                        up = if (pinLineShown) pinLineFocus else selectedTabRequester,
                    )
                }

                // Both waits end at their own deadline even if the work never returns (BoundedLoad).
                val channelsStatus = rememberEffectiveLoadStatus(uiState.channelsLoad)
                val categoriesStatus = rememberEffectiveLoadStatus(uiState.categoriesLoad)
                when {
                    // B11: a failure names its cause and offers Try again plus Playlist settings (settings first when
                    // the provider blocked us: a retry will not help). Retry re-runs what failed.
                    uiState.error != null -> GuideFailureState(
                        message = uiState.error!!,
                        actions = GuideFailureActionsPolicy.actions(uiState.errorBlocked),
                        focusRequester = channelListFocus,
                        upFocus = selectedTabRequester,
                        onRetry = viewModel::retry,
                        onPlaylistSettings = { onFixGuide(account.id) },
                    )
                    channelsStatus is com.nuvio.tv.core.iptv.LoadStatus.Failed ||
                        (categoriesStatus is com.nuvio.tv.core.iptv.LoadStatus.Failed && uiState.channels.isEmpty()) -> GuideFailureState(
                        message = stringResource(
                            if ((channelsStatus as? com.nuvio.tv.core.iptv.LoadStatus.Failed ?: categoriesStatus as? com.nuvio.tv.core.iptv.LoadStatus.Failed)?.timedOut == true) {
                                R.string.iptv_hub_error_timeout
                            } else {
                                R.string.iptv_hub_error_unreachable
                            }
                        ),
                        actions = GuideFailureActionsPolicy.actions(blockedByProvider = false),
                        focusRequester = channelListFocus,
                        upFocus = selectedTabRequester,
                        onRetry = viewModel::retry,
                        onPlaylistSettings = { onFixGuide(account.id) },
                    )
                    channelsStatus is com.nuvio.tv.core.iptv.LoadStatus.Loading -> GuideChannelListSkeleton(guideLayout)
                    // Before the category column lands there is nothing selected yet: still loading, not empty.
                    categoriesStatus is com.nuvio.tv.core.iptv.LoadStatus.Loading && uiState.channels.isEmpty() -> GuideChannelListSkeleton(guideLayout)
                    // B11: one cause, one focused action. RIGHT from the group column lands on the action (it carries
                    // the channel list's requester); nothing here moves focus by itself (A16).
                    uiState.channels.isEmpty() -> {
                        val kind = GuideEmptyStatePolicy.kind(
                            uiState.categories.firstOrNull { it.id == uiState.selectedCategoryId }?.special,
                            uiState.searchQuery,
                            filtersActive = viewModel.activeFilters().isNotEmpty(),
                        )
                        GuideEmptyActionState(
                            kind = kind,
                            searchQuery = uiState.searchQuery,
                            focusRequester = channelListFocus,
                            upFocus = selectedTabRequester,
                            onAction = { action ->
                                when (action) {
                                    GuideEmptyStatePolicy.Action.BROWSE_ALL -> {
                                        pendingFirstRowFocus = true
                                        viewModel.showAllChannels()
                                    }
                                    GuideEmptyStatePolicy.Action.TYPE_SEARCH -> searchDialogOpen = true
                                    GuideEmptyStatePolicy.Action.CLEAR_SEARCH -> viewModel.clearSearch()
                                    GuideEmptyStatePolicy.Action.PLAYLIST_SETTINGS -> onFixGuide(account.id)
                                    GuideEmptyStatePolicy.Action.PICK_GROUP -> exitCategory()
                                    GuideEmptyStatePolicy.Action.CLEAR_FILTERS -> viewModel.clearQuickFilters()
                                }
                            },
                        )
                    }
                    // F3: while a quick filter is on, a tag line above the list says so: a narrowed list is never a mystery.
                    else -> Column(Modifier.fillMaxSize()) {
                    GuideActiveFilterTags(viewModel.activeFilters())
                    LazyColumn(
                        state = channelListState,
                        modifier = Modifier.fillMaxSize()
                            .focusRequester(channelListFocus)
                            // Focus arriving anywhere in the guide means the viewer has committed
                            // to this category — give the grid the width.
                            .onFocusChanged {
                                if (it.hasFocus) {
                                    inCategory = true
                                    // The aimed channel is the row last focused (onChannelFocused).
                                    contentReturn?.remember {
                                        // An `enter` redirect to a row the lazy list has disposed would leave focus nowhere.
                                        val aimed = aimedChannel()?.contentId
                                        val composed = aimed != null && channelListState.layoutInfo.visibleItemsInfo.any { it.key == aimed }
                                        aimedChannel()?.entityId?.takeIf { composed }?.let { channelRowRequesters[it] } ?: channelListFocus
                                    }
                                }
                            }
                            .guideKeyRepeatGate()
                            .focusRestorer(firstChannelFocus),
                        contentPadding = PaddingValues(bottom = NuvioTheme.spacing.xxl)
                    ) {
                        // Dedup by contentId: a duplicate Compose key is a hard crash; index checks below are position-only.
                        itemsIndexed(displayChannels, key = { _, it -> it.contentId }) { index, ch ->
                            val isPlaying = ch.contentId == playingContentId
                            val isTimelineRow = timelineChannelId == ch.contentId
                            GuideChannelRow(
                                focusRequester = channelRowRequesters.getOrPut(ch.entityId) { FocusRequester() },
                                entryFocusRequester = if (index == 0) firstChannelFocus else null,
                                clampUp = index == 0,
                                upFocusRequester = when {
                                    awayFromNow && index == 0 -> returnToNowFocus
                                    // UX331: UP from row 1 reaches the group's "Fix guide" action.
                                    noGuide && index == 0 -> fixGuideFocus
                                    pinLineShown && index == 0 -> pinLineFocus
                                    else -> null
                                },
                                noGuide = noGuide,
                                historyView = historyState.value.let { (id, load) ->
                                    if (isTimelineRow && id == ch.contentId) {
                                        GuideHistoryStatusPolicy.view(awayFromNow, (uiState.epg[ch.streamId]?.programmes?.any { p -> p.endMs > windowStartMs && p.startMs < windowStartMs + GuideTimeTravel.WINDOW_MS } == true), com.nuvio.tv.core.iptv.BoundedLoad.effectiveAt(load, nowMs))
                                    } else GuideHistoryStatusPolicy.View.NONE
                                },
                                onRetryHistory = viewModel::retryHistory,
                                quality = qualityBadges[ch.contentId]?.label,
                                // B254: UP from row one reaches the tabs without the trip through Search.
                                onUpToTabs = selectedTabRequester?.let { tab -> { tab.requestFocusPastRestorer() } },
                                layout = guideLayout,
                                number = index + 1,
                                name = ch.name,
                                // A play glyph icon marks what the preview player is tuned to.
                                isPlaying = isPlaying,
                                logo = ch.logo,
                                epg = uiState.epg[ch.streamId],
                                windowStartMs = windowStartMs,
                                nowMs = nowMs,
                                isFavorite = ch.contentId in favoriteIds,
                                isPinned = ch.pinned,
                                // While fullscreen, focus is locked in place behind the video;
                                // keys are intercepted by the root onPreviewKeyEvent (controls
                                // overlay + play/pause + zapping), BACK collapses.
                                lockFocus = fullscreen,
                                // While fullscreen the aimed channel moves only by zapping/the channel
                                // list; a focus landing on a hidden row must not re-aim it (F08).
                                onFocused = { if (!fullscreen) viewModel.onChannelFocused(ch, index) },
                                // OK: tune the preview; OK on the tuned channel: go fullscreen.
                                onClick = {
                                    when {
                                        // F03: another playlist's favourite — the guide switches to it first.
                                        viewModel.requestCrossTune(ch) -> Unit
                                        else -> selectChannel(ch.contentId)
                                    }
                                },
                                onLongClick = { channelMenuAsk = ch to viewModel.channelMenu(ch) },
                                // MENU and long OK offer the same explicit actions as fullscreen —
                                // F03: on a favourite or a pinned channel it opens Move up / down first.
                                onHide = {
                                    val menu = viewModel.channelMenu(ch)
                                    channelMenuAsk = ch to menu
                                },
                                channel = ch,
                                recStarts = recKeys[ch.contentId] ?: NO_REC_STARTS,
                                restoreStart = sheetOriginStart,
                                restoreFocus = sheetRestoreFocus,
                                catchUpSupported = uiState.catchUpSupported,
                                timelineActive = isTimelineRow,
                                // LEFT off any channel returns to the category list. Wired
                                // unconditionally (not `if (inCategory)`): the gated version left a
                                // gap where a channel row focused before inCategory flipped true
                                // carried a null handler, so LEFT fell through to spatial search,
                                // found the zero-width category column, and escaped up to the tab
                                // bar (Live TV -> Movies). exitCategory() is safe in both states.
                                onExitCategory = { exitCategory() },
                                // RIGHT steps off the channel into its timeline (the artifact's
                                // model); only the focused row's cells are focusable, so the tree
                                // never carries thousands of targets.
                                onEnterTimeline = { timelineChannelId = ch.contentId },
                                onLeaveTimeline = {
                                    timelineChannelId = null
                                    viewModel.resetWindowToLive()
                                },
                                onTravel = { slots ->
                                    val from = windowStartMs
                                    viewModel.travelWindow(slots).also { moved ->
                                        if (moved) {
                                            pendingEdgeFromWindowMs = from
                                            pendingEdgeFocus = slots
                                        }
                                    }
                                },
                                onBackOutOfTimeline = { leaveTimelineToNow() },
                                onProgrammeFocused = { inspectedProgramme = it; viewModel.noteGuideActivity() },
                                onProgrammeClick = { programme ->
                                    when (GuideCellIntent.forProgramme(
                                        guideActionFor(programme, ch, nowMs, uiState.catchUpSupported),
                                        programme, nowMs, recordings.capabilities.canRecordLive,
                                    )) {
                                        GuideCellIntent.Intent.REPLAY -> viewModel.startReplay(ch, programme)
                                        GuideCellIntent.Intent.OPEN_SHEET -> {
                                            sheetOriginStart = programme.startMs
                                            sheetProgramme = programme
                                        }
                                        GuideCellIntent.Intent.PLAY_LIVE -> selectChannel(ch.contentId)
                                        GuideCellIntent.Intent.NONE ->
                                            if (GuideCellIntent.explainsNoRecording(
                                                    guideActionFor(programme, ch, nowMs, uiState.catchUpSupported), programme, nowMs,
                                                )
                                            ) viewModel.explainNoRecording(programme)
                                    }
                                },
                                leadingEdgeFocus = leadingCellFocus,
                                trailingEdgeFocus = trailingCellFocus,
                                stripFocus = timelineStripFocus,
                                nowFraction = if (GuideTimeTravel.containsNow(windowStartMs, nowMs)) {
                                    GuideTimeTravel.nowFraction(windowStartMs, nowMs)
                                } else null,
                            )
                        }
                    }
                    }
                }
                } // Restyle B guide panel
            }
        }
        } // B56 guide scroll spec

        // One persistent clean surface owner changes geometry only; GUIDE/FULLSCREEN never creates
        // a second player or moves provider transport through Compose.
        Box(
            modifier = (
                if (fullscreen) Modifier.fillMaxSize()
                else Modifier
                    .align(Alignment.TopStart)
                    .padding(start = GUIDE_START_PADDING + categoryColWidth + NuvioTheme.spacing.md)
                    .height(previewPaneHeight)
                    .aspectRatio(16f / 9f)
                ).background(Color.Black)
        ) {
            // Hold the screen awake while video is actually playing (or tuning) — the same policy
            // the standalone player uses. Without this the Android TV screensaver fires mid-stream
            // in the guide's fullscreen, which the legacy player prevented on its player view.
            val keepScreenOn = playbackUi?.let { CleanLivePlayerUiPolicy.present(it).keepScreenOn } == true
            AndroidView(factory = { surfaceOwner }, update = { it.keepScreenOn = keepScreenOn }, modifier = Modifier.fillMaxSize())
            // F08: where focus waits behind fullscreen video once the channel list has had it. The
            // guide's own rows can't take it back: the aimed channel's row may not be composed, and
            // landing on another would re-aim the guide.
            Box(
                Modifier
                    .fillMaxSize()
                    .focusRequester(fullscreenAnchor)
                    .focusProperties { canFocus = fullscreen }
                    .focusable()
            )
            // Cover a retained decoder frame without removing the persistent surface owner.
            if (GuidePlaybackInteractionPolicy.coverFailedFrame(playbackError != null)) {
                Box(Modifier.fillMaxSize().background(Color.Black))
            }
            // B301 / P9: a tune with no picture yet dims the previous channel's retained frame (owner: dim, not black).
            if (GuidePlaybackInteractionPolicy.dimPreviousFrame(playbackUi?.bottomStatusCode, playbackError != null)) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = GuidePlaybackInteractionPolicy.PREVIOUS_FRAME_DIM_ALPHA)))
            }
            if (playbackUi?.spinnerVisible == true) {
                LoadingIndicator(Modifier.align(Alignment.Center))
            }
            GuideZapBanner(
                fullscreen = fullscreen,
                controls = controls,
                viewModel = viewModel,
                playingContentId = playingContentId,
                nowMs = nowMs,
                surfAimOf = { surfAim },
                surfTickOf = { surfTick },
            )
            GuideSoundTimingNoticeHost(
                fullscreen = fullscreen,
                controls = controls,
                viewModel = viewModel,
                playbackViewModel = playbackViewModel,
                playingContentId = playingContentId,
                spinnerVisible = playbackUi?.spinnerVisible == true,
                paused = effectivePaused,
                liveFailed = liveFailed,
                liveReconnecting = liveReconnecting,
                otherPanelOpen = livePanelOpenCore,
                holder = soundNotice,
                onOpenPanel = { fromFixed -> openSoundPanel(fromFixed) },
                onDismissed = { fullscreenAnchor.requestFocusOrFalse() },
            )
            run {
                GuideFullscreenOverlay(
                    fullscreen = fullscreen,
                    controls = controls,
                    viewModel = viewModel,
                    playbackViewModel = playbackViewModel,
                    playbackState = playbackState,
                    playingContentId = playingContentId,
                    nowMs = nowMs,
                    favoriteIds = favoriteIds,
                    livePicture = livePicture,
                    primaryFocus = controlsPrimaryFocus,
                    onTogglePause = { togglePause() },
                    onHide = { hideControls() },
                    onOpenPanel = { if (it == LivePanel.SOUND_TIMING) openSoundPanel(false) else livePanel = it },
                    onAspectLabel = { aspectLabel = it },
                    onOpenChannelList = {
                        controls.visible = false
                        controls.moreOpen = false
                        channelListOpen = true
                    },
                    onOpenMultiview = onOpenMultiview,
                )
            }
            when (livePanel.takeIf { fullscreen }) {
                LivePanel.SUBTITLES -> {
                    // T6: a direct-output picture can't draw subtitles — say so rather than accept a pick.
                    val drawable = LiveTrackChoices.canDrawSubtitles(readyPlayback?.snapshot?.graph)
                    LiveTrackDialog(
                        title = stringResource(R.string.cd_subtitles),
                        choices = LiveTrackChoices.subtitles(
                            readyPlayback?.snapshot?.trackCatalog ?: PlaybackTrackCatalog(),
                            stringResource(R.string.live_subtitles_off),
                            closedCaptionsLabel = stringResource(R.string.live_subtitles_closed_captions),
                            drawable = drawable,
                        ),
                        onPick = { playbackViewModel.requestSubtitleTrack(it); livePanel = null },
                        onDismiss = { livePanel = null },
                        note = stringResource(R.string.live_subtitles_cannot_draw).takeUnless { drawable },
                    )
                }
                LivePanel.AUDIO -> LiveTrackDialog(
                    title = stringResource(R.string.cd_audio_tracks),
                    choices = LiveTrackChoices.audio(readyPlayback?.snapshot?.trackCatalog ?: PlaybackTrackCatalog()),
                    onPick = { id -> id?.let(playbackViewModel::requestAudioTrack); livePanel = null },
                    onDismiss = { livePanel = null },
                    extraRowLabel = playbackViewModel.soundTiming.value.takeIf { it.loaded }
                        ?.let { liveSoundTimingRowLabel(it.delayMs) },
                    onExtraRow = { openSoundPanel(false) },
                )
                LivePanel.SOUND_TIMING -> GuideSoundTimingPanelHost(
                    playbackViewModel = playbackViewModel,
                    playing = playbackUi?.isPlaying == true && !liveFailed && !liveReconnecting && !effectivePaused,
                    fromFixedNotice = soundPanelFromFixed,
                    onClose = {
                        livePanel = null
                        fullscreenAnchor.requestFocusOrFalse()
                    },
                )
                LivePanel.STREAM_INFO -> LiveStreamInfoDialog(
                    lines = readyPlayback?.snapshot?.let(LiveTrackChoices::streamInfo).orEmpty(),
                    onDismiss = { livePanel = null },
                )
                LivePanel.SPEED -> if (LiveSpeedPolicy.offered(livePause.phase)) {
                    LiveSpeedDialog(
                        current = liveSpeed,
                        onPick = { playbackViewModel.requestLiveSpeed(it); livePanel = null },
                        onDismiss = { livePanel = null },
                    )
                } else {
                    // Back at the live edge (Go live, a zap, a failure) there is nothing to change.
                    LaunchedEffect(Unit) { livePanel = null }
                }
                LivePanel.ZOOM -> VideoZoomDialog(
                    zoom = livePicture.zoom,
                    onAdjust = { axis, steps ->
                        playbackViewModel.requestPictureChange { it.copy(zoom = VideoZoomPolicy.adjust(it.zoom, axis, steps)) }
                    },
                    onReset = { playbackViewModel.requestPictureChange { it.copy(zoom = VideoZoom.IDENTITY) } },
                    onDismiss = { livePanel = null },
                )
                null -> Unit
            }
            aspectLabel?.takeIf { fullscreen }?.let { LiveAspectIndicator(it) }
            if (fullscreen && channelListOpen) {
                LiveChannelListOverlay(
                    // T4: the fullscreen list is the playing playlist's own lineup.
                    channels = viewModel.zapLineup(),
                    // UX107: with the playing channel hidden, the list opens on the aimed neighbour, not row 1.
                    aimedContentId = aimedChannel()?.contentId,
                    epg = uiState.epg,
                    playingContentId = playingContentId,
                    favoriteIds = favoriteIds,
                    nowMs = nowMs,
                    // Browsing fetches the row's now/next but never tunes or moves the aimed channel.
                    onBrowse = { viewModel.ensureEpg(it.streamId) },
                    onPick = { picked ->
                        channelListOpen = false
                        viewModel.focusChannel(picked.contentId)?.let(playbackViewModel::requestTune)
                        fullscreenAnchor.requestFocusOrFalse()
                        showControls()
                    },
                    onClose = {
                        channelListOpen = false
                        // Focus back behind the video so the root handler gets the keys again.
                        fullscreenAnchor.requestFocusOrFalse()
                    },
                )
            }
            if (!fullscreen) {
                // Words, never the enum: "Tuning…" until the first frame, "Reconnecting…" while it recovers.
                val pillRes = GuidePreviewStatusPolicy.pillRes(playbackUi?.bottomStatusCode, playbackUi?.spinnerVisible == true)
                val tuningNow = pillRes == R.string.iptv_guide_tuning
                // The reconnect pill names the attempt and why, like the fullscreen status line.
                val reconnectText = liveReconnectStatusText(playbackUi?.reconnect)
                pillRes?.let { res ->
                    LiveRetryStatus(
                        message = if (res == R.string.iptv_guide_preview_reconnecting && reconnectText != null) {
                            reconnectText
                        } else {
                            stringResource(res)
                        },
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = NuvioTheme.spacing.lg),
                    )
                }
                // B12: the idle preview says what OK does, with the quiet-moment quip.
                if (playingContentId == null && pillRes == null && pendingContentId == null && playbackError == null) {
                    Column(Modifier.align(Alignment.Center).padding(NuvioTheme.spacing.md), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (GuideVoicePolicy.joking(GuideVoicePolicy.Moment.IDLE_PREVIEW)) {
                            Text(stringResource(R.string.iptv_voice_idle_preview), style = MaterialTheme.typography.titleSmall,
                                color = NuvioTheme.colors.FocusRing, maxLines = 1)
                        }
                        Text(stringResource(R.string.iptv_guide_idle_preview_fact), style = MaterialTheme.typography.labelMedium,
                            color = NuvioTheme.colors.TextSecondary, maxLines = 2)
                    }
                }
                // "Playing: X" while focus is on another channel, so the picture is never read as the focused row.
                val playingName = uiState.channels.firstOrNull { it.contentId == playingContentId }?.name
                    ?: requestedName?.takeIf { requestedContentId == playingContentId }
                PreviewPlayingCaption(
                    viewModel = viewModel,
                    playingContentId = playingContentId,
                    playingName = playingName,
                    tuning = tuningNow,
                    failed = playbackError != null,
                    modifier = Modifier.align(Alignment.TopStart).padding(NuvioTheme.spacing.sm),
                )
            }
            // F2: after an automatic switch, say which playlist's copy is on screen (preview and full screen alike).
            uiState.playingBackup?.takeIf {
                GuidePlaybackInteractionPolicy.showBackupNotice(it.contentId, playingContentId, pendingContentId, playbackError != null)
            }?.let { backup ->
                LiveRetryStatus(
                    message = stringResource(R.string.iptv_backup_playing, backup.playlistName),
                    modifier = Modifier.align(Alignment.TopEnd).padding(NuvioTheme.spacing.sm),
                )
            }
        }

        NumberEntryReadout(
            numberEntry,
            displayChannels.size,
            previousIndex = {
                NumberEntryPolicy.previousTarget(
                    zapBack.target(viewModel.zapLineup().map { it.contentId }),
                    displayChannels.map { it.contentId },
                )
            },
        ) { displayChannels.getOrNull(it)?.name }

        // START_OVER is the only state with two destinations, so it is the only one that asks.
        val sheet = sheetProgramme
        // Read the aim only while the sheet is up (B180): focus changes clear the sheet anyway.
        val sheetChannel = if (sheet != null) aimedChannel() else null
        if (sheet != null && sheetChannel != null && !fullscreen) {
            val recState by recordings.state.collectAsStateWithLifecycle()
            val sheetAction = guideActionFor(sheet, sheetChannel, nowMs, uiState.catchUpSupported)
            val snapshot = remember(sheetChannel.contentId, account) { recordings.snapshot(account, sheetChannel) }
            val plan = remember(snapshot, sheet, recState, nowMs) {
                GuideRecordSheetPolicy.plan(
                    com.nuvio.tv.core.recordings.api.ProgrammeRecordPolicy.offer(
                        snapshot, sheet.startMs, sheet.endMs, nowMs, recordings.capabilities, recState,
                    ),
                    com.nuvio.tv.core.recordings.api.ProgrammeRecordPolicy.seriesOffer(
                        snapshot, sheet.title, recordings.capabilities, recState,
                    ),
                    startMs = sheet.startMs,
                    nowMs = nowMs,
                )
            }
            val sheetReminders by reminderViewModel.reminders.collectAsStateWithLifecycle()
            val sheetReminderId = com.nuvio.tv.core.reminders.ProgrammeReminderPolicy.idOf(sheetChannel.contentId, sheet.startMs)
            // Closing hands the cursor back to the cell that opened the sheet.
            fun closeSheet() {
                sheetProgramme = null
                if (!sheetRestoreFocus.requestFocusOrFalse()) requestFocusedChannel()
            }
            GuideStartOverSheet(
                channelName = sheetChannel.name,
                programme = sheet,
                plan = plan,
                onStartOver = if (GuideRecordSheetPolicy.showsStartOver(sheetAction)) {
                    {
                        sheetProgramme = null
                        viewModel.startReplay(sheetChannel, sheet)
                    }
                } else null,
                onWatchLive = if (GuideRecordSheetPolicy.showsWatchLive(sheetAction)) {
                    {
                        sheetProgramme = null
                        commitPreview(sheetChannel.contentId)
                    }
                } else null,
                onRecord = {
                    closeSheet()
                    recordings.record(account, sheetChannel, sheet)
                },
                onRecordSeries = {
                    closeSheet()
                    recordings.recordSeries(account, sheetChannel, sheet, uiState.epg[sheetChannel.streamId]?.programmes.orEmpty())
                },
                onStopSeries = {
                    closeSheet()
                    plan.stopSeriesRuleId?.let { recordings.stopSeries(it, sheet.title) }
                },
                onCancelRecording = {
                    closeSheet()
                    plan.scheduleId?.let { recordings.cancel(it, sheet.title) }
                },
                onClose = ::closeSheet,
                reminderSet = sheetReminders.any { it.id == sheetReminderId },
                onRemind = {
                    reminderViewModel.toggle(
                        com.nuvio.tv.core.reminders.ProgrammeReminder(
                            channelContentId = sheetChannel.contentId,
                            channelName = sheetChannel.name,
                            title = sheet.title,
                            startMs = sheet.startMs,
                            endMs = sheet.endMs,
                        ),
                    )
                },
                moreRules = GuideRecordSheetPolicy.moreRules(plan, recordings.rulesAvailable),
                onMoreRule = { choice ->
                    closeSheet()
                    when (choice) {
                        GuideRecordSheetPolicy.MoreRule.SERIES_NEW_ONLY -> recordings.recordSeries(
                            account, sheetChannel, sheet, uiState.epg[sheetChannel.streamId]?.programmes.orEmpty(), onlyNew = true,
                        )
                        GuideRecordSheetPolicy.MoreRule.DAILY ->
                            recordings.recordSlot(account, sheetChannel, sheet, com.nuvio.tv.core.recordings.api.RepeatCadence.DAILY)
                        GuideRecordSheetPolicy.MoreRule.WEEKDAYS ->
                            recordings.recordSlot(account, sheetChannel, sheet, com.nuvio.tv.core.recordings.api.RepeatCadence.WEEKDAYS)
                        GuideRecordSheetPolicy.MoreRule.WEEKLY ->
                            recordings.recordSlot(account, sheetChannel, sheet, com.nuvio.tv.core.recordings.api.RepeatCadence.WEEKLY)
                        GuideRecordSheetPolicy.MoreRule.TITLE_THIS_CHANNEL -> recordings.recordKeyword(account, sheetChannel, sheet)
                        GuideRecordSheetPolicy.MoreRule.TITLE_ANY_CHANNEL -> recordings.recordKeyword(account, null, sheet)
                    }
                },
            )
        }

        if (searchDialogOpen) {
            val channelCount by viewModel.searchChannelCount.collectAsStateWithLifecycle()
            val showState by viewModel.showSearch.state.collectAsStateWithLifecycle()
            val reminders by reminderViewModel.reminders.collectAsStateWithLifecycle()
            val reminderIds = remember(reminders) { reminders.mapTo(HashSet()) { it.id } }
            // Android TV records live, so every upcoming airing can be recorded on this device.
            LaunchedEffect(Unit) { viewModel.recordsLive = recordings.capabilities.canRecordLive }
            LaunchedEffect(Unit) { viewModel.onSearchText(searchText) }
            fun closeSearch() {
                searchDialogOpen = false
                viewModel.onSearchClosed()
            }
            GuideSearchPanel(
                query = searchText,
                onQueryChange = { searchText = it; viewModel.onSearchText(it) },
                channelCount = channelCount,
                showState = showState,
                nowMs = nowMs,
                reminderIds = reminderIds,
                onSearchChannels = { q ->
                    closeSearch()
                    viewModel.searchChannels(q)
                },
                onAction = { airing, action ->
                    val programme = XtreamProgram(
                        title = airing.title,
                        description = "",
                        startMs = airing.startMs,
                        endMs = airing.endMs,
                        nowPlaying = false,
                        hasArchive = airing.hasArchive.takeIf { it },
                        programmeId = airing.programmeId,
                    )
                    when (action) {
                        // Watch: tune it here and go full screen once it plays (the panel's "Watch full screen").
                        com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.Action.WATCH -> {
                            closeSearch()
                            commitPreview(airing.channel.contentId)
                            pendingFullscreenFor = airing.channel.contentId
                        }
                        // Replay: the same catch-up entry the guide's cells use.
                        com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.Action.REPLAY ->
                            viewModel.showSearchChannel(airing.channel.contentId)?.let { ch ->
                                closeSearch()
                                viewModel.startReplay(ch, programme)
                            }
                        // Record: the guide's own record path; its confirmation sheet (Undo, View recordings) shows
                        // over the guide, so the panel closes (reopening Search keeps the text).
                        com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.Action.RECORD ->
                            viewModel.showSearchChannel(airing.channel.contentId)?.let { ch ->
                                closeSearch()
                                recordings.record(account, ch, programme)
                            }
                        // Remind: toggles in place ("Reminder set"); the panel stays open.
                        com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.Action.REMIND ->
                            reminderViewModel.toggle(
                                com.nuvio.tv.core.reminders.ProgrammeReminder(
                                    channelContentId = airing.channel.contentId,
                                    channelName = airing.channel.name,
                                    title = airing.title,
                                    startMs = airing.startMs,
                                    endMs = airing.endMs,
                                ),
                            )
                    }
                },
                onRetry = viewModel.showSearch::retry,
                onDismiss = ::closeSearch,
            )
        }

        fun returnFromMenu() {
            channelMenuAsk = null
            panelFocusRow = null
            if (fullscreen) fullscreenAnchor.requestFocusOrFalse()
            else pendingRestoreEntityId = aimedChannel()?.entityId
        }
        // Redesign change 3 (04-channel-panel): channel options as a right-side panel over the guide, opening on
        // "Watch full screen" (full screen: "Open the guide"). Start over left the channel's options (UX392): it is
        // RIGHT into the schedule, then OK. Back or MENU close; Move up / Move down keep the panel open.
        channelMenuAsk?.let { (channel, _) ->
            // F1: the channel's copies across playlists, read from the on-device lineups when its panel opens.
            LaunchedEffect(channel.contentId) { sourcesOf = channel to viewModel.copiesOf(channel) }
            val sourceCount = sourcesOf?.takeIf { it.first.contentId == channel.contentId }?.second?.size ?: (1 + channel.alternates.size)
            // Live: a move changes the channel's index, so the rows follow the list rather than the opening snapshot.
            val actions = remember(uiState.channels, channel.contentId) { viewModel.channelMenu(channel) }
            val favorite = channel.contentId in favoriteIds
            val rows = GuideChannelPanelPolicy.rows(
                variant = if (fullscreen) GuideChannelPanelPolicy.Variant.FULLSCREEN else GuideChannelPanelPolicy.Variant.CHANNEL,
                favorite = favorite,
                menuActions = actions,
                noGuide = noGuide,
                // A9: the size lives in Guide options now.
                guideSizeHere = false,
                sourceCount = sourceCount,
                recheckQuality = !fullscreen,
            )
            val lastRows = remember(channel.contentId) { arrayOf(rows) }
            val focusRow = panelFocusRow?.let { GuideChannelPanelPolicy.focusAfter(it, lastRows[0], rows) }
            lastRows[0] = rows
            GuideChannelPanel(
                channelName = channel.name,
                rows = rows,
                focusRow = focusRow,
                guideSize = guideLayout,
                onRow = { row ->
                    when (row) {
                        GuideChannelPanelPolicy.Row.WATCH_FULLSCREEN -> {
                            returnFromMenu()
                            if (playingContentId == channel.contentId) onFullscreenChange(true)
                            else { commitPreview(channel.contentId); pendingFullscreenFor = channel.contentId }
                        }
                        GuideChannelPanelPolicy.Row.OPEN_GUIDE -> {
                            returnFromMenu()
                            playbackViewModel.requestCollapse()
                            onFullscreenChange(false)
                        }
                        GuideChannelPanelPolicy.Row.ADD_FAVORITE,
                        GuideChannelPanelPolicy.Row.REMOVE_FAVORITE -> {
                            // Removing from the Favorites view takes the row away: its Undo notice owns focus (UX168).
                            val leavesList = row == GuideChannelPanelPolicy.Row.REMOVE_FAVORITE &&
                                GuideChannelMenuPolicy.Action.REMOVE_FAVORITE in actions
                            if (fullscreen || !leavesList) returnFromMenu() else { channelMenuAsk = null; panelFocusRow = null }
                            viewModel.toggleFavorite(channel)
                        }
                        GuideChannelPanelPolicy.Row.ADD_TO_MULTIVIEW -> { returnFromMenu(); viewModel.addToMultiview(channel) }
                        GuideChannelPanelPolicy.Row.MOVE_UP -> { panelFocusRow = row; viewModel.moveChannel(channel, -1) }
                        GuideChannelPanelPolicy.Row.MOVE_DOWN -> { panelFocusRow = row; viewModel.moveChannel(channel, +1) }
                        GuideChannelPanelPolicy.Row.UNPIN -> { returnFromMenu(); viewModel.unpinChannel(channel) }
                        GuideChannelPanelPolicy.Row.FIX_GUIDE -> { returnFromMenu(); onFixGuide(account.id) }
                        GuideChannelPanelPolicy.Row.GUIDE_SIZE -> { channelMenuAsk = null; panelFocusRow = null; layoutPickerOpen = true }
                        GuideChannelPanelPolicy.Row.HIDE -> {
                            if (fullscreen) returnFromMenu() else { channelMenuAsk = null; panelFocusRow = null }
                            viewModel.hideChannel(channel)
                        }
                        GuideChannelPanelPolicy.Row.STREAM_INFO -> {
                            channelMenuAsk = null
                            panelFocusRow = null
                            livePanel = LivePanel.STREAM_INFO
                        }
                        GuideChannelPanelPolicy.Row.SOURCES -> {
                            channelMenuAsk = null
                            panelFocusRow = null
                            sourcesOpen = true
                        }
                        GuideChannelPanelPolicy.Row.RECHECK_QUALITY -> {
                            returnFromMenu()
                            viewModel.recheckQuality(channel, playingContentId)
                        }
                    }
                },
                onClose = ::returnFromMenu,
                sourceCount = sourceCount,
            )
        }
        // F1: every copy of the channel; OK tunes that copy (a viewer pick: the backup walk starts over from it).
        sourcesOf?.takeIf { sourcesOpen }?.let { (channel, copies) ->
            fun closeSources() { sourcesOpen = false; returnFromMenu() }
            GuideSidePanel(
                title = stringResource(R.string.iptv_sources_title, channel.name),
                subtitle = stringResource(R.string.iptv_sources_hint),
                items = copies.map { copy ->
                    val playing = copy.contentId == playingContentId
                    GuidePanelItem(
                        key = copy.contentId,
                        label = copy.channelName,
                        sub = if (playing) stringResource(R.string.iptv_sources_playing, copy.playlistName) else copy.playlistName,
                        selected = playing,
                    )
                },
                focusKey = playingContentId?.takeIf { id -> copies.any { it.contentId == id } },
                onItem = { id ->
                    closeSources()
                    if (id != playingContentId) commitPreview(id)
                },
                onClose = ::closeSources,
            )
        }
        if (guideOptionsOpen) {
            fun closeOptions() { guideOptionsOpen = false; onGuideOptionsClosed() }
            // F32 + F3: the sort modes and quick filters follow the size and opening rows.
            val listPrefs = uiState.listPrefs
            val rows = GuideOptionsPolicy.rows() + GuideOptionsPolicy.listRows(viewModel.offeredFilters())
            GuideSidePanel(
                title = stringResource(R.string.iptv_guide_options),
                subtitle = null,
                items = rows.map { row ->
                    when (row) {
                        is GuideOptionsPolicy.Row.Size -> GuidePanelItem<GuideOptionsPolicy.Row>(
                            key = row,
                            label = stringResource(guideSizeLabel(row.preset)),
                            // D3: the size in use says so, focused or not.
                            sub = if (GuideOptionsPolicy.isCurrent(row, guideLayout)) stringResource(R.string.iptv_guide_size_current) else null,
                            sectionLabel = if (row.preset == GuideLayoutPreset.entries.first()) stringResource(R.string.iptv_guide_size) else null,
                            selected = row.preset == guideLayout,
                        )
                        GuideOptionsPolicy.Row.ResumeOnOpen -> GuidePanelItem<GuideOptionsPolicy.Row>(
                            key = row,
                            label = stringResource(R.string.iptv_guide_options_resume),
                            sub = stringResource(if (resumeOnOpen) R.string.iptv_guide_options_resume_on else R.string.iptv_guide_options_resume_off),
                            sectionLabel = stringResource(R.string.iptv_guide_options_opening),
                            selected = resumeOnOpen,
                        )
                        is GuideOptionsPolicy.Row.ChannelSort -> GuidePanelItem<GuideOptionsPolicy.Row>(
                            key = row,
                            label = stringResource(guideSortLabel(row.mode)),
                            sub = if (GuideOptionsPolicy.isOn(row, listPrefs)) stringResource(R.string.iptv_guide_size_current) else null,
                            sectionLabel = if (row.mode == com.nuvio.tv.core.iptv.overlay.ChannelSortMode.entries.first()) stringResource(R.string.iptv_guide_sort_channels) else null,
                            selected = GuideOptionsPolicy.isOn(row, listPrefs),
                        )
                        is GuideOptionsPolicy.Row.CategorySort -> GuidePanelItem<GuideOptionsPolicy.Row>(
                            key = row,
                            label = stringResource(guideSortLabel(row.mode)),
                            sub = if (GuideOptionsPolicy.isOn(row, listPrefs)) stringResource(R.string.iptv_guide_size_current) else null,
                            sectionLabel = if (row.mode == com.nuvio.tv.core.iptv.overlay.ChannelSortMode.entries.first()) stringResource(R.string.iptv_guide_sort_categories) else null,
                            selected = GuideOptionsPolicy.isOn(row, listPrefs),
                        )
                        is GuideOptionsPolicy.Row.Filter -> GuidePanelItem<GuideOptionsPolicy.Row>(
                            key = row,
                            label = stringResource(guideFilterLabel(row.filter)),
                            sub = stringResource(if (GuideOptionsPolicy.isOn(row, listPrefs)) R.string.iptv_guide_filter_on else R.string.iptv_guide_filter_off),
                            sectionLabel = if (row == rows.firstOrNull { it is GuideOptionsPolicy.Row.Filter }) stringResource(R.string.iptv_guide_show_only) else null,
                            selected = GuideOptionsPolicy.isOn(row, listPrefs),
                        )
                    }
                },
                focusKey = GuideOptionsPolicy.entryRow(guideLayout),
                // OK applies at once and the panel stays open, so sizes can be compared (01).
                onItem = { row ->
                    when (row) {
                        is GuideOptionsPolicy.Row.Size -> displayScope.launch { displayPreferences.setLayout(row.preset) }
                        GuideOptionsPolicy.Row.ResumeOnOpen -> displayScope.launch { displayPreferences.setResumeOnOpen(!resumeOnOpen) }
                        is GuideOptionsPolicy.Row.ChannelSort -> viewModel.setChannelSort(row.mode)
                        is GuideOptionsPolicy.Row.CategorySort -> viewModel.setCategorySort(row.mode)
                        is GuideOptionsPolicy.Row.Filter -> viewModel.toggleQuickFilter(row.filter)
                    }
                },
                onClose = ::closeOptions,
            )
        }
        if (pinMenuOpen) {
            val rows = PinSuggestionMenuRow.entries
            GuideSidePanel(
                title = stringResource(R.string.iptv_pin_suggestion_menu_title),
                subtitle = null,
                items = rows.map { row ->
                    GuidePanelItem(
                        key = row,
                        label = stringResource(if (row == PinSuggestionMenuRow.NOT_NOW) R.string.iptv_pin_suggestion_not_now else R.string.iptv_pin_suggestion_stop),
                        sub = stringResource(if (row == PinSuggestionMenuRow.NOT_NOW) R.string.iptv_pin_suggestion_not_now_sub else R.string.iptv_pin_suggestion_stop_sub),
                    )
                },
                focusKey = PinSuggestionMenuRow.NOT_NOW,
                onItem = { row ->
                    pinMenuOpen = false
                    focusFirstRowAfterPinLine = uiState.selectedCategoryId
                    when (row) {
                        PinSuggestionMenuRow.NOT_NOW -> viewModel.snoozePinSuggestion()
                        PinSuggestionMenuRow.STOP -> viewModel.stopPinSuggestions()
                    }
                },
                onClose = { pinMenuOpen = false; pinLineFocus.requestFocusOrFalse() },
            )
        }
        if (layoutPickerOpen) {
            GuideLayoutPanel(guideLayout, onSelect = { selected ->
                displayScope.launch { displayPreferences.setLayout(selected) }
                layoutPickerOpen = false
                returnFromMenu()
            }, onClose = { layoutPickerOpen = false; returnFromMenu() })
        }

        // F03: All favorites spans playlists — another playlist's channel switches the guide to that
        // playlist (the host owns the account), then tunes the channel once it is listed there.
        LaunchedEffect(uiState.switchAccountRequest) {
            val target = uiState.switchAccountRequest ?: return@LaunchedEffect
            viewModel.consumeSwitchAccountRequest()
            onSwitchAccount(target)
        }
        LaunchedEffect(uiState.pendingTune, uiState.channels, uiState.accountId) {
            val pending = uiState.pendingTune ?: return@LaunchedEffect
            if (uiState.channels.none { it.contentId == pending }) return@LaunchedEffect
            if (!pending.startsWith(XtreamItemRegistry.accountPrefix(uiState.accountId ?: return@LaunchedEffect))) return@LaunchedEffect
            viewModel.consumePendingTune()
            pendingRestoreEntityId = uiState.channels.firstOrNull { it.contentId == pending }?.entityId
            commitPreview(pending)
        }

        // Record / Record series / Cancel recording: the confirmation says what will really happen.
        recNotice?.let { notice ->
            fun restoreRecordingFocus() {
                if (fullscreen) fullscreenAnchor.requestFocusOrFalse()
                else if (!sheetRestoreFocus.requestFocusOrFalse() && !requestFocusedChannel()) {
                    channelListFocus.requestFocusOrFalse()
                }
            }
            GuideRecordNoticeSheet(
                notice = notice,
                offerExactTimes = (notice as? GuideRecordNotice.Scheduled)?.confirmation?.offerExactAlarmSettings == true &&
                    recordings.exactAlarmSettingsIntent() != null,
                onDone = { restoreRecordingFocus(); recordings.dismissNotice() },
                onUndo = { restoreRecordingFocus(); recordings.undo(it) },
                onOpenExactSettings = {
                    recordings.exactAlarmSettingsIntent()?.let { launchExactAlarmSettings(activityContext, it) }
                    restoreRecordingFocus()
                    recordings.dismissNotice()
                },
                onViewRecordings = { recordings.dismissNotice(); onOpenRecordings() },
            )
        }

        // Series rules grow as the guide shows more airings of a recorded show on this channel.
        // B180: the body state hides the aim, so this reads the aimed channel's programmes from the view
        // model's own flow; it emits only when that channel or its programme list changes.
        LaunchedEffect(viewModel) {
            viewModel.uiState
                .map { st -> st.focusedChannel?.let { ch -> Triple(ch.contentId, ch.streamId, st.epg[ch.streamId]?.programmes) } }
                .distinctUntilChanged()
                .collect { aimed ->
                    val (contentId, _, programmes) = aimed ?: return@collect
                    if (programmes != null) recordings.expandSeriesFor(contentId, programmes)
                }
        }

        // A replay that failed to open (portal refusal, request failure) says why and offers Retry, which
        // mints a fresh link for the same programme. Retry takes focus; BACK or any arrow dismisses it
        // and puts focus back in the guide.
        uiState.replayRetry?.let { retry ->
            fun restoreAfterReplayNotice() {
                if (!requestFocusedChannel() && !channelListFocus.requestFocusOrFalse()) {
                    categoryListFocus.requestFocusOrFalse()
                }
            }
            NuvioUndoToast(
                message = uiState.replayMessage?.let { replayMessageText(it) } ?: uiState.actionError.orEmpty(),
                actionLabel = stringResource(R.string.action_retry),
                onAction = { viewModel.retryReplay() },
                onDismiss = {
                    restoreAfterReplayNotice()
                    viewModel.dismissError()
                },
                durationMillis = GuideReplayNoticePolicy.RETRY_NOTICE_MS,
                key = retry to uiState.actionError,
                modifier = Modifier
                    .align(if (fullscreen) Alignment.TopCenter else Alignment.BottomCenter)
                    .padding(vertical = NuvioTheme.spacing.xl, horizontal = NuvioTheme.spacing.xl),
            )
        }

        // F61: the Recheck outcome is PASSIVE like "Added to Multiview" — the row keeps focus, no button.
        uiState.qualityNotice?.let { message ->
            MultiviewPassiveNotice(
                message = message,
                onDismiss = viewModel::dismissQualityNotice,
                durationMillis = QUALITY_NOTICE_MS,
                modifier = Modifier
                    .align(if (fullscreen) Alignment.TopCenter else Alignment.BottomCenter)
                    .padding(vertical = NuvioTheme.spacing.xl, horizontal = NuvioTheme.spacing.xl),
            )
        }

        // "Add to Multiview": Added is PASSIVE (the row keeps focus); a duplicate or a full queue offers a focusable
        // "Open now". MultiviewQueueNotice decides from QueueResult.offersOpenNow; livePanelOpen counts only the latter.
        uiState.multiviewNotice?.let { result ->
            MultiviewQueueNotice(
                result = result,
                message = when (result) {
                    is com.nuvio.tv.core.multiview.QueueResult.Added ->
                        stringResource(R.string.multiview_notice_added, result.count, com.nuvio.tv.core.multiview.MultiviewQueue.MAX)
                    is com.nuvio.tv.core.multiview.QueueResult.AlreadyQueued -> stringResource(R.string.multiview_notice_already)
                    com.nuvio.tv.core.multiview.QueueResult.Full -> stringResource(R.string.multiview_notice_full)
                },
                openLabel = stringResource(R.string.multiview_notice_open),
                onOpen = { onOpenMultiview(null) },
                onDismiss = { viewModel.dismissMultiviewNotice() },
                onRestoreFocus = {
                    if (fullscreen) fullscreenAnchor.requestFocusOrFalse()
                    else if (!requestFocusedChannel() && !channelListFocus.requestFocusOrFalse()) {
                        categoryListFocus.requestFocusOrFalse()
                    }
                },
                durationMillis = GuideHideUndoPolicy.UNDO_WINDOW_MS,
                modifier = Modifier
                    .align(if (fullscreen) Alignment.TopCenter else Alignment.BottomCenter)
                    .padding(vertical = NuvioTheme.spacing.xl, horizontal = NuvioTheme.spacing.xl),
            )
        }

       // F03 (owner 2026-10-04): a favourite toggle is confirmed with Undo, like a hide.
        uiState.favoriteNotice?.let { notice ->
            fun restoreFavoriteFocus() {
                if (fullscreen) fullscreenAnchor.requestFocusOrFalse()
                else if (!requestFocusedChannel() && !channelListFocus.requestFocusOrFalse()) {
                    categoryListFocus.requestFocusOrFalse()
                }
            }
            NuvioUndoToast(
                message = stringResource(
                    if (notice.added) R.string.iptv_guide_favorite_added else R.string.iptv_guide_favorite_removed,
                    notice.channel.name,
                ),
                actionLabel = stringResource(R.string.iptv_guide_hidden_undo),
                onAction = {
                    restoreFavoriteFocus()
                    viewModel.undoFavorite()
                },
                onDismiss = {
                    restoreFavoriteFocus()
                    viewModel.dismissFavoriteNotice(notice)
                },
                durationMillis = GuideHideUndoPolicy.UNDO_WINDOW_MS,
                key = notice,
                modifier = Modifier
                    .align(if (fullscreen) Alignment.TopCenter else Alignment.BottomCenter)
                    .padding(vertical = NuvioTheme.spacing.xl, horizontal = NuvioTheme.spacing.xl),
            )
        }

        // UX36/UX73: a hide is confirmed with where to unhide it, and Undo. Undo takes focus (the row
        // that had it just left the list); leaving the notice puts focus back in the guide.
        uiState.hideNotice?.let { notice ->
            fun restoreGuideFocus() {
                when (notice.target) {
                    is GuideHideUndoPolicy.Target.Channel -> {
                        // UX168: one ask from the notice enters the list through its focusRestorer,
                        // whose remembered row is the one just hidden, so focus fell to row one. The
                        // bounded restore loop asks again from inside the list and lands on the aim
                        // (the row that slid up into the hidden one's place).
                        val aimed = aimedChannel()?.entityId
                        if (!fullscreen && aimed != null) pendingRestoreEntityId = aimed
                        else if (!requestFocusedChannel()) channelListFocus.requestFocusOrFalse()
                    }
                    is GuideHideUndoPolicy.Target.Group -> runCatching { categoryListFocus.requestFocus() }
                }
            }
            NuvioUndoToast(
                message = when (notice.sentence) {
                    GuideHideUndoPolicy.Sentence.WITH_PLAYLIST ->
                        stringResource(R.string.iptv_guide_hidden_notice, notice.name, notice.playlistName.orEmpty())
                    GuideHideUndoPolicy.Sentence.GENERIC ->
                        stringResource(R.string.iptv_guide_hidden_notice_generic, notice.name)
                },
                actionLabel = stringResource(R.string.iptv_guide_hidden_undo),
                onAction = {
                    if (fullscreen) fullscreenAnchor.requestFocusOrFalse()
                    else when (val target = notice.target) {
                        is GuideHideUndoPolicy.Target.Channel -> pendingRestoreEntityId = target.entityId
                        is GuideHideUndoPolicy.Target.Group -> { exitCategory() }
                    }
                    viewModel.undoHide()
                },
                onDismiss = {
                    restoreGuideFocus()
                    viewModel.dismissHideNotice(notice)
                },
                durationMillis = GuideHideUndoPolicy.UNDO_WINDOW_MS,
                key = notice,
                // Fullscreen keeps the bottom for the channel/EPG overlay.
                modifier = Modifier
                    .align(if (fullscreen) Alignment.TopCenter else Alignment.BottomCenter)
                    .padding(vertical = NuvioTheme.spacing.xl, horizontal = NuvioTheme.spacing.xl),
            )
        }
    }
}

@Composable
internal fun playbackErrorText(
    state: CleanLiveGuidePlaybackState,
    error: LivePlaybackUiErrorCode?,
    stalled: Boolean = false,
): String? = LiveGuidePreviewErrorPolicy.messageRes(state, error, stalled)?.let { stringResource(it) }

/**
 * The guide preview's playback notice, as the same translated sentence the full player shows. It used
 * to print the raw error object (B50: Shield users saw "PreviewUnavailable(reasonCode=GUIDE_…)").
 */
internal object LiveGuidePreviewErrorPolicy {
    @StringRes
    fun messageRes(
        state: CleanLiveGuidePlaybackState,
        error: LivePlaybackUiErrorCode?,
        /** B256: the outcome backstop ended a wait the session never ended. */
        stalled: Boolean = false,
    ): Int? = when {
        error != null -> CleanLivePlayerUiPolicy.errorMessageRes(error)
        state is CleanLiveGuidePlaybackState.Rejected -> rejectionMessageRes(state.reason)
        stalled -> R.string.clean_live_error_no_progress
        else -> null
    }

    @StringRes
    fun rejectionMessageRes(reason: CleanLiveGuideFailure): Int = when (reason) {
        CleanLiveGuideFailure.SELECTION_UNAVAILABLE,
        CleanLiveGuideFailure.INVALID_TARGET,
        -> R.string.clean_live_error_stream_no_graph
        CleanLiveGuideFailure.HOST_CREATION_FAILED -> R.string.clean_live_error_resources
        CleanLiveGuideFailure.RELEASE_FAILED -> R.string.clean_live_error_release
        CleanLiveGuideFailure.PROFILE_CHANGED,
        CleanLiveGuideFailure.TUNE_FAILED,
        CleanLiveGuideFailure.COMMAND_FAILED,
        -> R.string.clean_live_error_unknown
    }
}

/** Shimmer stand-in for the channel list while a category loads — same row geometry as
 *  [GuideChannelRow] (label block + timeline cells) so the real rows land without a shift. */
@Composable
private fun GuideChannelListSkeleton(layout: GuideLayoutPreset) {
    val shimmerOffsetState = rememberPlaceholderShimmerOffsetState(label = "guideChannelSkeleton")
    Column(Modifier.fillMaxSize()) {
        repeat(GUIDE_SKELETON_ROW_COUNT) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(layout.rowHeightDp.dp)
                    .guideListRow(
                        look = GuideFocusLanguage.listLook(focused = false, selected = false),
                        divider = true,
                        barColor = Color.Transparent,
                        playingColor = Color.Transparent,
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .padding(start = NuvioTheme.spacing.md + NuvioTheme.spacing.sm)
                        .width(layout.channelWidthDp.dp)
                        .fillMaxHeight(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
                ) {
                    GuideSkeletonBlock(width = 30.dp, height = 12.dp, shimmerOffsetState = shimmerOffsetState)
                    GuideSkeletonBlock(
                        width = 30.dp, height = 30.dp,
                        cornerRadius = NuvioTheme.radii.xs,
                        shimmerOffsetState = shimmerOffsetState
                    )
                    GuideSkeletonBlock(width = 140.dp, height = 12.dp, shimmerOffsetState = shimmerOffsetState)
                }
                Spacer(Modifier.width(NuvioTheme.spacing.sm))
                // The lane: one darker strip, a tick at each (placeholder) programme start.
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(GuideListStyle.lane()),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    listOf(1f, 1.6f, 1.2f).forEach { cellWeight ->
                        Row(Modifier.weight(cellWeight).fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(GuideFocusLanguage.HAIRLINE_DP.dp).fillMaxHeight().background(GuideListStyle.Hairline))
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = NuvioTheme.spacing.sm)
                                    .weight(1f)
                                    .height(12.dp)
                                    .clip(RoundedCornerShape(NuvioTheme.radii.xxs))
                                    .placeholderCardShimmer(
                                        shimmerOffsetState = shimmerOffsetState,
                                        backgroundColor = NuvioTheme.colors.SurfaceVariant.copy(alpha = 0.5f)
                                    )
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideSkeletonBlock(
    width: Dp,
    height: Dp,
    shimmerOffsetState: androidx.compose.runtime.State<Float>,
    cornerRadius: Dp = NuvioTheme.radii.xxs
) {
    Box(
        modifier = Modifier
            .width(width)
            .height(height)
            .clip(RoundedCornerShape(cornerRadius))
            .placeholderCardShimmer(
                shimmerOffsetState = shimmerOffsetState,
                backgroundColor = NuvioTheme.colors.SurfaceVariant
            )
    )
}

@Composable
private fun GuideCategoryRow(
    label: String,
    /** B4: a non-focusable caption drawn above this row ("Recent groups", "Groups"). */
    sectionLabel: String? = null,
    focusRequester: FocusRequester? = null,
    /** Change 8: a held UP / DOWN (a key repeat). Returns true when it handled the press (a letter jump). */
    onHeldVertical: ((down: Boolean) -> Boolean)? = null,
    selected: Boolean,
    rightFocus: FocusRequester,
    upFocus: FocusRequester? = null,
    onFocused: () -> Unit,
    /** Opens the group; true = move into the channel list now, false = hold here until its list lands (GuideGroupOpenPolicy). */
    onEnter: () -> Boolean,
    onMenu: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    entryFocusRequester: FocusRequester? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val latestOnFocused by rememberUpdatedState(onFocused)
    LaunchedEffect(focused) { if (focused) latestOnFocused() }
    Column {
    if (sectionLabel != null) {
        Text(
            text = sectionLabel,
            style = MaterialTheme.typography.labelSmall,
            color = NuvioTheme.colors.TextTertiary,
            modifier = Modifier.padding(start = NuvioTheme.spacing.md, top = NuvioTheme.spacing.sm),
        )
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (entryFocusRequester != null) Modifier.focusRequester(entryFocusRequester) else Modifier)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .focusProperties {
                right = rightFocus
                if (upFocus != null) up = upFocus
            }
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(9.dp))
            // Restyle B: solid fill = cursor, quiet fill + thin bar = the group shown (GuideFocusLanguage.listLook).
            .guideListRow(
                look = GuideFocusLanguage.listLook(focused = focused, selected = selected),
                divider = false,
                barColor = NuvioTheme.colors.FocusRing,
                playingColor = NuvioTheme.colors.Error,
            )
            // ponytail: onFocusChanged MUST precede the focus target to observe it. And use
            // clickable (not plain focusable) — plain focusable() didn't reliably take D-pad focus
            // in this LazyColumn, so the category never highlighted and selectCategory never fired
            // (stayed on "All channels"). clickable focuses reliably; Enter selects, and moving
            // focus selects via the LaunchedEffect above. Matches GuideChannelRow.
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { event ->
                // Focus shows a category only once it settles (GuideCategorySettlePolicy); RIGHT
                // enters it, so it must be on screen before focus crosses into the channel list.
                // A group whose list is not in yet keeps the cursor (consumed): RIGHT would otherwise land on the
                // previous group's rows, which the switch disposes, dropping focus on the tab row (device pass 1).
                if (event.key == Key.DirectionRight && event.type == KeyEventType.KeyDown && !onEnter()) {
                    return@onPreviewKeyEvent true
                }
                if ((event.key == Key.DirectionUp || event.key == Key.DirectionDown) && event.type == KeyEventType.KeyDown &&
                    event.nativeKeyEvent.repeatCount > 0 && onHeldVertical?.invoke(event.key == Key.DirectionDown) == true
                ) return@onPreviewKeyEvent true
                if (onMenu == null || event.key != Key.Menu) return@onPreviewKeyEvent false
                if (event.type == KeyEventType.KeyDown) onMenu()
                true
            }
            // OK enters the category, the same as RIGHT, and like RIGHT it does not wait for the
            // settle delay.
            .clickable {
                val intoList = onEnter()
                if (onClick != null) {
                    onClick()
                } else if (intoList) {
                    runCatching { rightFocus.requestFocus() }
                }
            }
            .padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected || focused) FontWeight.Bold else null,
            color = when {
                focused -> GuideListStyle.FocusContent
                selected -> NuvioTheme.colors.TextPrimary
                else -> NuvioTheme.colors.TextSecondary
            },
        )
    }
    } // Column (B4 caption)
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun GuideChannelRow(
    number: Int,
    name: String,
    isPlaying: Boolean,
    logo: String?,
    epg: GuideEpg?,
    windowStartMs: Long,
    nowMs: Long,
    isFavorite: Boolean,
    isPinned: Boolean,
    lockFocus: Boolean,
    clampUp: Boolean = false,
    upFocusRequester: FocusRequester? = null,
    onUpToTabs: (() -> Unit)? = null,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    /** MENU on the focused row opens explicit channel actions. */
    onHide: () -> Unit,
    focusRequester: FocusRequester? = null,
    entryFocusRequester: FocusRequester? = null,
    channel: GuideChannel,
    catchUpSupported: Boolean,
    timelineActive: Boolean,
    onEnterTimeline: () -> Unit,
    /** LEFT off any channel returns to the category list (re-expanding it when collapsed). */
    onExitCategory: (() -> Unit)? = null,
    onLeaveTimeline: () -> Unit,
    onTravel: (Int) -> Boolean,
    /** BACK from inside the timeline: leave it and return the guide to now, in one press (B114). */
    onBackOutOfTimeline: () -> Unit,
    onProgrammeClick: (XtreamProgram) -> Unit,
    onProgrammeFocused: (XtreamProgram) -> Unit = {},
    recStarts: Set<Long> = NO_REC_STARTS,
    restoreStart: Long? = null,
    restoreFocus: FocusRequester? = null,
    leadingEdgeFocus: FocusRequester? = null,
    trailingEdgeFocus: FocusRequester? = null,
    /** The timeline strip's requester — where entering lands when no cell is actionable (B114). */
    stripFocus: FocusRequester? = null,
    nowFraction: Float? = null,
    layout: GuideLayoutPreset = GuideLayoutPreset.STANDARD,
    /** UX331: this playlist sent no guide: the strip shows the channel name, dim, instead of per-row text. */
    noGuide: Boolean = false,
    /** UX275: the past window's history load for this row (the timeline row only). */
    historyView: GuideHistoryStatusPolicy.View = GuideHistoryStatusPolicy.View.NONE,
    onRetryHistory: () -> Unit = {},
    /** F61: the channel's learned quality (`FHD 50`), null until it has played on this device. */
    quality: String? = null,
) {
    var isFocused by remember { mutableStateOf(false) }
    val latestOnFocused by rememberUpdatedState(onFocused)
    LaunchedEffect(isFocused) { if (isFocused) latestOnFocused() }
    // The cells only become focus targets once the viewer steps into the timeline, so the request
    // has to wait for that recomposition.
    LaunchedEffect(timelineActive) {
        if (timelineActive) {
            leadingEdgeFocus?.let { requester ->
                // Nothing actionable in this window: hold the strip rather than leaving (which
                // reset the guide to now and made travel impossible on a no-archive channel).
                if (!requester.requestFocusOrFalse() && stripFocus?.requestFocusOrFalse() != true) {
                    onLeaveTimeline()
                }
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(layout.rowHeightDp.dp)
            // Restyle B: solid fill = cursor (the label block; the lane stays dark), quiet fill + thin bar = the row whose
            // cells the cursor is in, red edge = playing, hairline between rows (GuideFocusLanguage.listLook).
            // Playing never draws a ring and never shortens the name.
            .guideListRow(
                look = GuideFocusLanguage.listLook(focused = isFocused, selected = timelineActive, playing = isPlaying),
                divider = true,
                barColor = NuvioTheme.colors.FocusRing,
                playingColor = NuvioTheme.colors.Error,
            )
            .then(entryFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .focusProperties {
                if (lockFocus) {
                    left = FocusRequester.Cancel
                    right = FocusRequester.Cancel
                    up = FocusRequester.Cancel
                    down = FocusRequester.Cancel
                } else if (clampUp) {
                    // In travelled time, the explicit recovery action is one Up from row one.
                    up = upFocusRequester ?: FocusRequester.Cancel
                }
            }
            .onFocusChanged { isFocused = it.isFocused }
            // RIGHT steps off the channel and into its timeline — the artifact's TV model. The
            // channel row itself keeps its own OK semantics untouched (preview, then fullscreen,
            // hold to favourite); the catch-up OK rule belongs to the CELLS, one level in.
            //
            // lockFocus short-circuits everything: while fullscreen the row is a hidden focus
            // anchor and every key belongs to the root handler (play/pause, zapping).
            .onPreviewKeyEvent { event ->
                // The decision lives in GuideChannelRowKeyPolicy (B106: MENU used to do nothing here).
                when (
                    GuideChannelRowKeyPolicy.actionFor(
                        key = event.key,
                        isKeyDown = event.type == KeyEventType.KeyDown,
                        rowFocused = isFocused,
                        lockFocus = lockFocus,
                        timelineActive = timelineActive,
                        canExitCategory = onExitCategory != null,
                        isFirstRow = clampUp,
                        awayFromNow = upFocusRequester != null,
                        hasTabTarget = onUpToTabs != null,
                        repeatCount = event.nativeKeyEvent.repeatCount,
                    )
                ) {
                    GuideChannelRowKeyPolicy.Action.PASS -> false
                    GuideChannelRowKeyPolicy.Action.CONSUME -> true
                    GuideChannelRowKeyPolicy.Action.ENTER_TIMELINE -> { onEnterTimeline(); true }
                    // LEFT re-opens the category column. Handled here rather than left to focus
                    // search: the column is collapsed to zero width at this point, so there is
                    // nothing for a search to land on.
                    GuideChannelRowKeyPolicy.Action.EXIT_CATEGORY -> { onExitCategory?.invoke(); true }
                    // The caller opens channel actions; hide remains an explicit menu choice.
                    GuideChannelRowKeyPolicy.Action.OPEN_CHANNEL_MENU -> { onHide(); true }
                    GuideChannelRowKeyPolicy.Action.FOCUS_TABS -> { onUpToTabs?.invoke(); true }
                }
            }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Fixed label block: number | logo | name (+favorite star) — the timeline lane fills the rest, flush to the panel edge.
        Row(
            modifier = Modifier
                .padding(start = NuvioTheme.spacing.md + NuvioTheme.spacing.sm)
                .width(layout.channelWidthDp.dp)
                .fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
        ) {
            Text(
                text = number.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = when {
                    isPlaying -> NuvioTheme.colors.Error
                    isFocused -> GuideListStyle.FocusContent
                    else -> NuvioTheme.colors.TextSecondary
                },
                fontWeight = if (isPlaying) FontWeight.Bold else null,
                modifier = Modifier.width(30.dp),
                maxLines = 1
            )
            // UX64: no logo is a monogram tile, not an empty square; F2: nor is a logo that fails to load.
            ChannelLogo(logo = logo, name = name, size = 30.dp, container = if (isFocused) Color(0xFF262626) else GuideListStyle.TileContainer)
            Text(
                text = name,
                style = MaterialTheme.typography.bodySmall,
                color = if (isFocused) GuideListStyle.FocusContent else NuvioTheme.colors.TextPrimary,
                fontWeight = if (isFocused) FontWeight.SemiBold else null,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (quality != null) {
                StreamQualityPill(
                    label = quality,
                    color = if (isFocused) GuideListStyle.FocusContent else NuvioTheme.colors.TextSecondary,
                )
            }
            // Personalization pin marker — matches the favorite star's trailing-glyph style/placement.
            // A distinct glyph from the star (favorite) and the play icon (currently tuned); does not
            // touch the row's focus modifiers, so the D-pad highlight stays intact.
            // Playing: level bars beside the name (UX328: the old play glyph sat in front and cut the name short).
            if (isPlaying) PlayingBars()
            if (isPinned) {
                Icon(
                    imageVector = Icons.Default.PushPin,
                    contentDescription = null,
                    tint = if (isFocused) GuideListStyle.FocusContent else NuvioTheme.colors.Primary,
                    modifier = Modifier.size(NuvioTheme.spacing.md)
                )
            }
            if (isFavorite) {
                Icon(
                    imageVector = Icons.Default.Star,
                    contentDescription = null,
                    tint = if (isFocused) GuideListStyle.FocusContent else NuvioTheme.colors.Primary,
                    modifier = Modifier.size(NuvioTheme.spacing.md)
                )
            }
        }
        Spacer(Modifier.width(NuvioTheme.spacing.sm))
        GuideProgrammeCells(
            programmes = epg?.programmes ?: emptyList(),
            channel = channel,
            windowStartMs = windowStartMs,
            nowMs = nowMs,
            catchUpSupported = catchUpSupported,
            interactive = timelineActive,
            onProgrammeClick = onProgrammeClick,
            onProgrammeFocused = onProgrammeFocused,
            recStarts = recStarts,
            restoreStart = restoreStart,
            restoreFocus = restoreFocus,
            onTravel = onTravel,
            leadingEdgeFocus = leadingEdgeFocus,
            trailingEdgeFocus = trailingEdgeFocus,
            stripFocus = stripFocus,
            nowFraction = nowFraction,
            onExitTimeline = onBackOutOfTimeline,
            emptyLabel = when {
                historyView == GuideHistoryStatusPolicy.View.LOADING -> stringResource(R.string.iptv_guide_history_loading)
                historyView == GuideHistoryStatusPolicy.View.FAILED -> stringResource(R.string.iptv_guide_history_failed)
                noGuide -> name
                else -> null
            },
            dimEmptyLabel = noGuide && historyView == GuideHistoryStatusPolicy.View.NONE,
            // OK on a failed past window is Retry (the viewer's call, never a loop); otherwise it leaves the timeline.
            onStripOk = if (historyView == GuideHistoryStatusPolicy.View.FAILED) onRetryHistory else null,
        )
    }
}

/**
 * Redesign change 2: draws a [GuideFocusLanguage.Look] — the FocusRing inside the element for the cursor, the soft
 * fill for "selected", a red left edge for "playing", and a hairline at rest so rows survive AMOLED black.
 */
internal fun Modifier.guideFocusLook(look: GuideFocusLanguage.Look, shape: androidx.compose.ui.graphics.Shape): Modifier = composed {
    val ring = NuvioTheme.colors.FocusRing
    val fill = NuvioTheme.colors.FocusBackground.copy(alpha = GuideFocusLanguage.SELECTED_FILL_ALPHA)
    val rest = NuvioTheme.colors.Border.copy(alpha = 0.6f)
    val playing = NuvioTheme.colors.Error
    this
        .background(if (look.softFill) fill else Color.Transparent, shape)
        .border(
            if (look.ring) GuideFocusLanguage.RING_DP.dp else GuideFocusLanguage.REST_OUTLINE_DP.dp,
            if (look.ring) ring else if (look.restOutline) rest else Color.Transparent,
            shape,
        )
        .then(
            if (look.playingMarks) Modifier.drawBehind {
                drawRect(playing, size = androidx.compose.ui.geometry.Size(PLAYING_EDGE_DP.dp.toPx(), size.height))
            } else Modifier
        )
}

/** Three level bars: the "playing" mark beside the name. Static on purpose: no per-frame work on a 2 GB box. */
@Composable
private fun PlayingBars() {
    val color = NuvioTheme.colors.Error
    Row(
        modifier = Modifier.height(NuvioTheme.spacing.md),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        listOf(0.55f, 1f, 0.75f).forEach { h ->
            Box(Modifier.width(3.dp).fillMaxHeight(h).background(color, RoundedCornerShape(1.dp)))
        }
    }
}

private const val PLAYING_EDGE_DP = 4

/** UX64: the channel's first letter on a tile in the app's neutral surface, for a channel with no logo. */
/** A channel's logo, or its [MonogramTile] when it has none or the logo fails to load ([GuideNoGuidePolicy.showMonogram]). */
@Composable
internal fun ChannelLogo(
    logo: String?,
    name: String,
    size: androidx.compose.ui.unit.Dp,
    container: Color = NuvioTheme.colors.BackgroundElevated,
) {
    var loadFailed by androidx.compose.runtime.remember(logo) { androidx.compose.runtime.mutableStateOf(false) }
    if (GuideNoGuidePolicy.showMonogram(logo, loadFailed)) {
        MonogramTile(name = name, modifier = Modifier.size(size), container = container)
    } else {
        AsyncImage(
            model = logo,
            contentDescription = null,
            modifier = Modifier.size(size).clip(RoundedCornerShape(NuvioTheme.radii.xs)),
            onError = { loadFailed = true },
        )
    }
}

@Composable
internal fun MonogramTile(name: String, modifier: Modifier = Modifier, container: Color = NuvioTheme.colors.BackgroundElevated) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(NuvioTheme.radii.xs))
            .background(container),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = GuideNoGuidePolicy.monogram(name),
            style = MaterialTheme.typography.labelLarge,
            color = NuvioTheme.colors.TextSecondary,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Right of the video: focused channel's current programme, TiviMate-style — title, time range
 *  with a progress bar and minutes remaining, then the description. */
@Composable
internal fun PreviewInfoPane(
    channelName: String?,
    epg: GuideEpg?,
    nowMs: Long,
    previewError: String?,
    modifier: Modifier = Modifier,
    inspectedProgramme: XtreamProgram? = null,
    viewedTimeMs: Long? = null,
    emptyGuideMessage: String? = null,
    categoryFocused: Boolean = false,
    /** D5: the focused row is the one in the preview, so OK goes straight to full screen. */
    aimedIsPlaying: Boolean = false,
    /** UX327: a playback failure on the focused channel says OK retries (see GuidePlaybackInteractionPolicy.click). */
    retryHint: Boolean = false,
    /** UX277: a neutral status line (Opening replay…) in the slot the error uses. */
    statusLine: String? = null,
    /** UX271: what OK does on the focused programme cell; null when focus is not on one. */
    programmeHint: GuideRemoteHintPolicy.ProgrammeHint? = null,
) {
    Column(
        modifier = modifier.padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.md)
    ) {
        // B253: with the category column focused, the programme block is dimmed so it does not read as
        // channel row 1 holding focus. The block fills the space above the hint, so the hint stays at the bottom.
        Column(
            Modifier.weight(1f).alpha(if (GuideRemoteHintPolicy.dimChannelInfo(categoryFocused)) 0.5f else 1f)
        ) {
        Text(
            text = channelName ?: "",
            style = MaterialTheme.typography.labelLarge,
            color = NuvioTheme.colors.Primary,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        val currentEpg = remember(epg, nowMs, viewedTimeMs) { epg?.let { GuideWindowRows.atTime(it, viewedTimeMs ?: nowMs) } }
        val now = inspectedProgramme ?: currentEpg?.now
        val airingNow = now != null && nowMs in now.startMs until now.endMs
        if (statusLine != null) {
            Spacer(Modifier.height(NuvioTheme.spacing.sm))
            Text(
                text = statusLine,
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        } else if (previewError != null) {
            // A playback notice for the focused channel — takes the info slot so it never covers
            // the channel grid; the list stays focusable so OK on the channel re-tunes.
            Spacer(Modifier.height(NuvioTheme.spacing.sm))
            Text(
                text = previewError,
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.Error,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
            if (retryHint) {
                Text(
                    text = stringResource(R.string.iptv_guide_preview_retry_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else if (now != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = now.title,
                style = MaterialTheme.typography.titleMedium,
                color = NuvioTheme.colors.TextPrimary,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = timeRange(now),
                    style = MaterialTheme.typography.labelMedium,
                    color = NuvioTheme.colors.TextSecondary
                )
                Spacer(Modifier.width(NuvioTheme.spacing.md))
                if (airingNow) {
                // Progress belongs to an airing broadcast, not a future/past inspection.
                val durationMs = (now.endMs - now.startMs).coerceAtLeast(1L)
                val progress = ((nowMs - now.startMs).toFloat() / durationMs).coerceIn(0f, 1f)
                Box(
                    Modifier
                        .weight(1f)
                        .height(3.dp)
                        .clip(RoundedCornerShape(NuvioTheme.radii.xxs))
                        .background(NuvioTheme.colors.Border)
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(progress)
                            .fillMaxHeight()
                            .background(NuvioTheme.colors.Primary)
                    )
                }
                Spacer(Modifier.width(NuvioTheme.spacing.md))
                val remainingMin = ((now.endMs - nowMs) / 60_000L).coerceAtLeast(0L)
                Text(
                    text = stringResource(R.string.iptv_guide_min_left, remainingMin),
                    style = MaterialTheme.typography.labelMedium,
                    color = NuvioTheme.colors.TextSecondary,
                    maxLines = 1
                )
                }
            }
            if (now.description.isNotBlank()) {
                Spacer(Modifier.height(NuvioTheme.spacing.sm))
                Text(
                    text = now.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            Spacer(Modifier.height(2.dp))
            Text(
                text = emptyGuideMessage ?: stringResource(R.string.iptv_guide_no_information),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary
            )
        }
        Spacer(Modifier.weight(1f))
        val nextProgramme = if (inspectedProgramme != null) {
            epg?.programmes?.filter { it.startMs >= inspectedProgramme.endMs }?.minByOrNull { it.startMs }
        } else currentEpg?.next
        nextProgramme?.let { next ->
            Text(
                text = stringResource(R.string.iptv_guide_next_programme, timeRange(next), next.title),
                style = MaterialTheme.typography.labelMedium,
                color = NuvioTheme.colors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        }
        // Two lines: with the category column open the panel is narrow, and one line cut the hint
        // off at "hold OK to" — the part that says what holding does (seen on the emulator).
        Text(
            text = stringResource(
                when (GuideRemoteHintPolicy.hintFor(categoryFocused, aimedIsPlaying, programmeHint)) {
                    GuideRemoteHintPolicy.Hint.CATEGORY -> R.string.iptv_guide_remote_hint_category
                    GuideRemoteHintPolicy.Hint.CHANNEL -> R.string.iptv_guide_remote_hint
                    GuideRemoteHintPolicy.Hint.CHANNEL_PLAYING -> R.string.iptv_guide_remote_hint_playing
                    GuideRemoteHintPolicy.Hint.PROGRAMME_REPLAY -> R.string.iptv_guide_remote_hint_replay
                    GuideRemoteHintPolicy.Hint.PROGRAMME_LIVE_CHOICE -> R.string.iptv_guide_remote_hint_live_choice
                    GuideRemoteHintPolicy.Hint.PROGRAMME_LIVE -> R.string.iptv_guide_remote_hint_live
                    GuideRemoteHintPolicy.Hint.PROGRAMME_UPCOMING -> R.string.iptv_guide_remote_hint_upcoming
                    GuideRemoteHintPolicy.Hint.PROGRAMME_BROWSE -> R.string.iptv_guide_remote_hint_browse
                }
            ),
            style = MaterialTheme.typography.labelSmall,
            color = NuvioTheme.colors.TextSecondary.copy(alpha = 0.7f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Bottom-of-video, non-terminal live reconnect notice. The guide remains navigable while it runs. */
@Composable
private fun LiveRetryStatus(
    message: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black.copy(alpha = 0.82f))
            .padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
    ) {
        LoadingIndicator(modifier = Modifier.size(18.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * "Playing: X" over the docked preview while focus is on another channel (UX333, UX357), or "Tuning…" before the
 * first frame. Reads the aim in a scope of its own (B180), so a zap press recomposes this and not the guide.
 */
@Composable
private fun PreviewPlayingCaption(
    viewModel: XtreamLiveGuideViewModel,
    playingContentId: String?,
    playingName: String?,
    tuning: Boolean,
    failed: Boolean,
    modifier: Modifier = Modifier,
) {
    val aimedIsPlaying by remember(viewModel, playingContentId) {
        viewModel.uiState.map { it.focusedChannelId == null || it.focusedChannelId == playingContentId }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = true)
    val label = GuidePreviewStatusPolicy.label(tuning, playingName, aimedIsPlaying, failed)
    if (label is GuidePreviewStatusPolicy.Label.Playing) {
        Text(
            text = stringResource(R.string.iptv_guide_preview_playing, label.name),
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier
                .clip(RoundedCornerShape(NuvioTheme.radii.xs))
                .background(Color.Black.copy(alpha = 0.72f))
                .padding(horizontal = NuvioTheme.spacing.sm, vertical = 2.dp),
        )
    }
}

private enum class PinSuggestionMenuRow { NOT_NOW, STOP }

/**
 * "Pin all N": one unboxed line in the guide's message slot, one action. It never takes focus when the tab opens
 * (UP from the first row, or DOWN from the tabs, reaches it); MENU on it offers "Not now" and "Stop suggesting". The
 * caption is read-only text, so only the button is a focus target (the app's own [Button]: FocusRing outline).
 */
@Composable
private fun PinSuggestionLine(
    count: Int,
    focusRequester: FocusRequester,
    up: FocusRequester?,
    down: FocusRequester,
    onPinAll: () -> Unit,
    onMenu: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.xs),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.iptv_pin_suggestion_menu_hint),
            style = MaterialTheme.typography.labelSmall,
            color = NuvioTheme.colors.TextTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(NuvioTheme.spacing.md))
        Text(
            text = androidx.compose.ui.res.pluralStringResource(R.plurals.iptv_pin_suggestion_line, count, count),
            style = MaterialTheme.typography.labelMedium,
            color = NuvioTheme.colors.TextSecondary,
        )
        Spacer(Modifier.width(NuvioTheme.spacing.md))
        Button(
            onClick = onPinAll,
            modifier = Modifier
                .focusRequester(focusRequester)
                .focusProperties {
                    this.down = down
                    this.up = up ?: FocusRequester.Default
                }
                .onPreviewKeyEvent { event ->
                    if (event.key != Key.Menu) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) onMenu()
                    true
                },
        ) {
            Icon(Icons.Filled.PushPin, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(NuvioTheme.spacing.xs))
            Text(androidx.compose.ui.res.pluralStringResource(R.plurals.iptv_pin_suggestion_pin_all, count, count))
        }
    }
}

/**
 * UX331: one line for the whole group when its playlist sent no guide, with an action to the playlist's guide
 * settings. A real focus target in the app's own vocabulary (the TV [Button]: FocusRing outline), reached by UP from
 * row 1 and left by DOWN to row 1 or UP to the tabs.
 */
@Composable
private fun NoGuideBanner(
    onFixGuide: () -> Unit,
    focusRequester: FocusRequester,
    down: FocusRequester,
    up: FocusRequester?,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.xs),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.iptv_guide_no_guide_group) +
                if (GuideVoicePolicy.joking(GuideVoicePolicy.Moment.NO_GUIDE)) " " + stringResource(R.string.iptv_voice_no_guide) else "",
            style = MaterialTheme.typography.labelMedium,
            color = NuvioTheme.colors.TextSecondary,
        )
        Spacer(Modifier.width(NuvioTheme.spacing.md))
        Button(
            onClick = onFixGuide,
            modifier = Modifier
                .focusRequester(focusRequester)
                .focusProperties {
                    this.down = down
                    this.up = up ?: FocusRequester.Default
                },
        ) { Text(stringResource(R.string.iptv_guide_fix_guide)) }
    }
}

/**
 * B11: an empty channel list with its cause and exactly one focused action (03-guide-states). The action carries the
 * channel list's requester so RIGHT from the group column reaches it; UP goes to the active tab, LEFT to the groups.
 */
@Composable
private fun GuideEmptyActionState(
    kind: GuideEmptyStatePolicy.Kind,
    searchQuery: String,
    focusRequester: FocusRequester,
    upFocus: FocusRequester?,
    onAction: (GuideEmptyStatePolicy.Action) -> Unit,
) {
    val title = when (kind) {
        GuideEmptyStatePolicy.Kind.FAVORITES_HINT -> stringResource(R.string.iptv_guide_empty_favorites_title)
        GuideEmptyStatePolicy.Kind.RECENT_EMPTY -> stringResource(R.string.iptv_guide_empty_recent_title)
        GuideEmptyStatePolicy.Kind.SEARCH_PROMPT -> stringResource(R.string.iptv_guide_search_empty_title)
        GuideEmptyStatePolicy.Kind.SEARCH_NO_MATCH -> stringResource(R.string.iptv_guide_search_no_match, searchQuery)
        GuideEmptyStatePolicy.Kind.PLAYLIST_EMPTY -> stringResource(R.string.iptv_guide_empty_playlist_title)
        GuideEmptyStatePolicy.Kind.NO_CHANNELS -> stringResource(R.string.iptv_guide_no_channels)
        GuideEmptyStatePolicy.Kind.FILTERED -> stringResource(R.string.iptv_guide_filtered_empty_title)
    }
    val fact = when (kind) {
        GuideEmptyStatePolicy.Kind.FAVORITES_HINT -> stringResource(R.string.iptv_guide_favorites_empty)
        GuideEmptyStatePolicy.Kind.RECENT_EMPTY -> stringResource(R.string.iptv_guide_empty_recent_fact)
        GuideEmptyStatePolicy.Kind.SEARCH_PROMPT -> stringResource(R.string.iptv_guide_empty_search_fact)
        GuideEmptyStatePolicy.Kind.SEARCH_NO_MATCH -> stringResource(R.string.iptv_guide_empty_search_miss_fact)
        GuideEmptyStatePolicy.Kind.PLAYLIST_EMPTY -> stringResource(R.string.iptv_guide_empty_playlist_fact)
        GuideEmptyStatePolicy.Kind.NO_CHANNELS -> stringResource(R.string.iptv_guide_empty_group_fact)
        GuideEmptyStatePolicy.Kind.FILTERED -> stringResource(R.string.iptv_guide_filtered_empty_fact)
    }
    // B12 / A7: a quip above the plain lines in the quiet moments; the facts below never change.
    val quip = if (GuideVoicePolicy.joking(GuideVoicePolicy.momentOf(kind))) {
        when (kind) {
            GuideEmptyStatePolicy.Kind.FAVORITES_HINT -> R.string.iptv_voice_empty_favorites
            GuideEmptyStatePolicy.Kind.RECENT_EMPTY -> R.string.iptv_voice_empty_recent
            GuideEmptyStatePolicy.Kind.SEARCH_NO_MATCH -> R.string.iptv_voice_search_miss
            GuideEmptyStatePolicy.Kind.PLAYLIST_EMPTY -> R.string.iptv_voice_empty_playlist
            GuideEmptyStatePolicy.Kind.NO_CHANNELS -> R.string.iptv_voice_empty_group
            GuideEmptyStatePolicy.Kind.SEARCH_PROMPT, GuideEmptyStatePolicy.Kind.FILTERED -> null
        }?.let { stringResource(it) }
    } else null
    val action = GuideEmptyStatePolicy.action(kind)
    val label = stringResource(
        when (action) {
            GuideEmptyStatePolicy.Action.BROWSE_ALL -> R.string.iptv_guide_empty_browse_all
            GuideEmptyStatePolicy.Action.TYPE_SEARCH -> R.string.iptv_guide_search_title
            GuideEmptyStatePolicy.Action.CLEAR_SEARCH -> R.string.iptv_guide_empty_clear_search
            GuideEmptyStatePolicy.Action.PLAYLIST_SETTINGS -> R.string.iptv_guide_playlist_settings
            GuideEmptyStatePolicy.Action.PICK_GROUP -> R.string.iptv_guide_empty_pick_group
            GuideEmptyStatePolicy.Action.CLEAR_FILTERS -> R.string.iptv_guide_clear_filters
        }
    )
    Column(
        Modifier.fillMaxWidth().padding(top = NuvioTheme.spacing.xxl, start = NuvioTheme.spacing.xl, end = NuvioTheme.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (quip != null) {
            Text(quip, style = MaterialTheme.typography.titleMedium, color = NuvioTheme.colors.FocusRing, maxLines = 2)
            Spacer(Modifier.height(NuvioTheme.spacing.xs))
        }
        Text(title, style = MaterialTheme.typography.headlineSmall, color = NuvioTheme.colors.TextPrimary, maxLines = 2)
        Spacer(Modifier.height(NuvioTheme.spacing.sm))
        Text(fact, style = MaterialTheme.typography.bodyMedium, color = NuvioTheme.colors.TextSecondary, maxLines = 3)
        Spacer(Modifier.height(NuvioTheme.spacing.lg))
        Button(
            onClick = { onAction(action) },
            modifier = Modifier.focusRequester(focusRequester).focusProperties { up = upFocus ?: FocusRequester.Default },
        ) { Text(label) }
    }
}

/**
 * B11: a failed load says what failed and offers its actions in [actions] order (03-guide-states "Load failed"). The
 * first one carries the channel list's requester, so RIGHT from the group column lands on it.
 */
@Composable
private fun GuideFailureState(
    message: String,
    actions: List<GuideFailureActionsPolicy.Action>,
    focusRequester: FocusRequester,
    upFocus: FocusRequester?,
    onRetry: () -> Unit,
    onPlaylistSettings: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(top = NuvioTheme.spacing.xxl, start = NuvioTheme.spacing.xl, end = NuvioTheme.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = com.nuvio.tv.ui.components.buildErrorStateAnnotatedMessage(message),
            style = MaterialTheme.typography.bodyLarge,
            color = NuvioTheme.colors.TextSecondary,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Spacer(Modifier.height(NuvioTheme.spacing.lg))
        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            actions.forEachIndexed { index, action ->
                Button(
                    onClick = when (action) {
                        GuideFailureActionsPolicy.Action.TRY_AGAIN -> onRetry
                        GuideFailureActionsPolicy.Action.PLAYLIST_SETTINGS -> onPlaylistSettings
                    },
                    modifier = Modifier
                        .then(if (index == 0) Modifier.focusRequester(focusRequester) else Modifier)
                        .focusProperties { up = upFocus ?: FocusRequester.Default },
                ) {
                    Text(stringResource(when (action) {
                        GuideFailureActionsPolicy.Action.TRY_AGAIN -> R.string.action_retry
                        GuideFailureActionsPolicy.Action.PLAYLIST_SETTINGS -> R.string.iptv_guide_playlist_settings
                    }))
                }
            }
        }
    }
}

internal fun timeRange(p: XtreamProgram): String = "${guideHhMm(p.startMs)}–${guideHhMm(p.endMs)}"

private const val NO_GUIDE_SAMPLE_ROWS = 100
private val CATEGORY_COL_WIDTH = 220.dp
private val GUIDE_START_PADDING = 52.dp                   // the app-wide content gutter (Modern rails)
private const val GUIDE_SKELETON_ROW_COUNT = 10

/** F01: type a channel name for the guide's Search row. The keyboard opens with the dialog. */
@Composable
internal fun GuideSearchDialog(initialQuery: String, onSearch: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initialQuery) }
    val fieldFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { fieldFocus.requestFocus() } }
    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.iptv_guide_search_title),
        subtitle = stringResource(R.string.iptv_guide_search_dialog_subtitle),
        width = 520.dp
    ) {
        androidx.compose.material3.OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                imeAction = androidx.compose.ui.text.input.ImeAction.Search,
                autoCorrectEnabled = false,
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { onSearch(text) }),
            colors = androidx.compose.material3.TextFieldDefaults.colors(
                focusedContainerColor = NuvioTheme.colors.BackgroundCard,
                unfocusedContainerColor = NuvioTheme.colors.BackgroundCard,
                focusedIndicatorColor = NuvioTheme.colors.FocusRing,
                unfocusedIndicatorColor = NuvioTheme.colors.Border,
                focusedTextColor = NuvioTheme.colors.TextPrimary,
                unfocusedTextColor = NuvioTheme.colors.TextPrimary,
                cursorColor = NuvioTheme.colors.FocusRing,
            ),
        )
        Button(onClick = { onSearch(text) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.iptv_hub_search)) }
        Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) }
    }
}

/**
 * B180: the docked preview's name/now-next pane, reading the aimed channel in a scope of its own so a
 * zap press recomposes this pane (cheap) and not the whole guide.
 */
@Composable
private fun FocusedPreviewInfoPane(
    viewModel: XtreamLiveGuideViewModel,
    nowMs: Long,
    inspectedProgramme: XtreamProgram?,
    viewedTimeMs: Long?,
    playlistHasNoGuide: Boolean,
    timelineActive: Boolean,
    playbackError: String?,
    errorChannelId: String?,
    categoryFocused: Boolean,
    playingContentId: String? = null,
    modifier: Modifier = Modifier,
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val focused = ui.focusedChannel
    val playbackFailure = playbackError.takeIf {
        GuidePlaybackInteractionPolicy.showFocusedError(ui.focusedChannelId, errorChannelId)
    }
    // UX275: a past window with no programmes says Loading / Failed, not "No guide data for this time".
    val historyStatus = rememberEffectiveLoadStatus(if (focused != null && ui.historyChannelId == focused.contentId) ui.historyLoad else LoadStatus.Idle)
    val focusedEpg = focused?.let { ui.epg[it.streamId] }
    val history = GuideHistoryStatusPolicy.view(
        awayFromNow = viewedTimeMs != null,
        hasProgrammesInWindow = viewedTimeMs != null && focusedEpg?.programmes?.any {
            it.endMs > viewedTimeMs && it.startMs < viewedTimeMs + GuideTimeTravel.WINDOW_MS
        } == true,
        load = historyStatus,
    )
    // UX274: the message for a pane with no programme, decided by GuideEmptyMessagePolicy.
    val guideAnswered = focused != null && (focused.streamId in ui.epg || focused.streamId in ui.epgEmpty)
    val emptyKind = GuideEmptyMessagePolicy.kind(
        awayFromNow = viewedTimeMs != null,
        selectedCategoryId = ui.selectedCategoryId,
        channelsEmpty = ui.channels.isEmpty(),
        history = history,
        searchQueryBlank = ui.searchQuery.isBlank(),
        noChannelFocused = categoryFocused || focused == null,
        guideAnswered = guideAnswered,
        groupHasNoGuide = playlistHasNoGuide,
    )
    // "Loading guide…" waits GuideEmptyMessagePolicy.LOADING_SHOW_AFTER_MS; it ends when the guide answers (or the
    // answer lands in epgEmpty), so it needs no flag of its own.
    var loadingDue by remember { mutableStateOf(false) }
    val waitingOnGuide = emptyKind == GuideEmptyMessagePolicy.Kind.GUIDE_LOADING
    LaunchedEffect(focused?.streamId, waitingOnGuide) {
        loadingDue = false
        if (waitingOnGuide) {
            delay(GuideEmptyMessagePolicy.LOADING_SHOW_AFTER_MS)
            loadingDue = true
        }
    }
    val emptyMessage = when (emptyKind) {
        GuideEmptyMessagePolicy.Kind.FAVORITES_EMPTY -> stringResource(R.string.iptv_guide_favorites_empty)
        GuideEmptyMessagePolicy.Kind.SEARCH_HINT -> stringResource(R.string.iptv_guide_search_hint)
        GuideEmptyMessagePolicy.Kind.EMPTY_WINDOW -> stringResource(R.string.iptv_guide_empty_window)
        GuideEmptyMessagePolicy.Kind.DATA_UNAVAILABLE -> stringResource(R.string.iptv_guide_data_unavailable)
        GuideEmptyMessagePolicy.Kind.HISTORY_LOADING -> stringResource(R.string.iptv_guide_history_loading)
        GuideEmptyMessagePolicy.Kind.HISTORY_FAILED -> stringResource(R.string.iptv_guide_history_failed)
        GuideEmptyMessagePolicy.Kind.CHANNEL_NO_GUIDE -> stringResource(R.string.iptv_guide_channel_no_guide)
        GuideEmptyMessagePolicy.Kind.GUIDE_LOADING -> if (loadingDue) stringResource(R.string.iptv_guide_loading) else ""
        GuideEmptyMessagePolicy.Kind.NONE -> ""
    }
    // UX271 / DR-63: the hint names only keys that act on the focused programme.
    val programmeHint = if (!categoryFocused && focused != null && (inspectedProgramme != null || timelineActive)) {
        inspectedProgramme?.let { p ->
            GuideRemoteHintPolicy.programmeHint(
                GuideCellIntent.forProgramme(guideActionFor(p, focused, nowMs, ui.catchUpSupported), p, nowMs, viewModel.recordsLive),
                p.startMs, p.endMs, nowMs,
            )
        } ?: GuideRemoteHintPolicy.ProgrammeHint.BROWSE
    } else null
    // UX277: the attempt shows while a replay opens (1 s after it starts), ending with the load's own deadline.
    val openStatus = rememberEffectiveLoadStatus(ui.replayOpen)
    var openingDue by remember { mutableStateOf(false) }
    LaunchedEffect(ui.replayOpen) {
        openingDue = false
        GuideReplayOpenPolicy.showDelayMs(ui.replayOpen, BoundedLoad.clock())?.let {
            delay(it)
            openingDue = true
        }
    }
    val opening = openingDue && openStatus is LoadStatus.Loading
    PreviewInfoPane(
        channelName = focused?.name,
        epg = focusedEpg,
        nowMs = nowMs,
        inspectedProgramme = inspectedProgramme,
        viewedTimeMs = viewedTimeMs,
        emptyGuideMessage = emptyMessage,
        // A Retry notice shows its own message; a no-recording line is resolved from the string table.
        previewError = playbackFailure ?: ui.replayMessage?.takeIf { ui.replayRetry == null }?.let { replayMessageText(it) }
            ?: ui.actionError.takeIf { ui.replayRetry == null },
        statusLine = if (opening) stringResource(R.string.iptv_replay_opening) else null,
        retryHint = GuidePreviewStatusPolicy.offersRetryHint(playbackFailure != null),
        categoryFocused = categoryFocused,
        aimedIsPlaying = focused != null && focused.contentId == playingContentId,
        programmeHint = programmeHint,
        modifier = modifier,
    )
}

/** UX281: the replay message from the string table (curly quotes, one sentence shape). */
@Composable
internal fun replayMessageText(message: GuideReplayMessage): String = when (message) {
    is GuideReplayMessage.Failed -> stringResource(R.string.iptv_replay_failed, message.title)
    is GuideReplayMessage.Refused -> stringResource(R.string.iptv_replay_refused, message.title, message.reason)
    is GuideReplayMessage.NoRecording -> stringResource(R.string.iptv_replay_no_recording, message.title)
}

/** F32: the sort mode's label in Guide options. */
private fun guideSortLabel(mode: com.nuvio.tv.core.iptv.overlay.ChannelSortMode): Int = when (mode) {
    com.nuvio.tv.core.iptv.overlay.ChannelSortMode.PLAYLIST -> R.string.iptv_guide_sort_playlist
    com.nuvio.tv.core.iptv.overlay.ChannelSortMode.ALPHABETICAL -> R.string.iptv_guide_sort_az
    com.nuvio.tv.core.iptv.overlay.ChannelSortMode.CUSTOM -> R.string.iptv_guide_sort_custom
}

/** F3: the quick filter's label in Guide options and in the tag above the list. */
private fun guideFilterLabel(filter: com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter): Int = when (filter) {
    com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter.FAVOURITES -> R.string.iptv_guide_filter_favorites
    com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter.HAS_GUIDE -> R.string.iptv_guide_filter_has_guide
    com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter.CATCH_UP -> R.string.iptv_guide_filter_catch_up
}

/** F3: "Showing only: Favorites · Has guide" above the channel list while any quick filter is on. */
@Composable
private fun GuideActiveFilterTags(active: List<com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter>) {
    if (active.isEmpty()) return
    val labels = active.map { stringResource(guideFilterLabel(it)) }.joinToString(" · ")
    Text(
        text = stringResource(R.string.iptv_guide_filters_active, labels),
        style = MaterialTheme.typography.labelMedium,
        color = NuvioTheme.colors.TextSecondary,
        maxLines = 1,
        modifier = Modifier.padding(horizontal = NuvioTheme.spacing.md, vertical = NuvioTheme.spacing.sm),
    )
}

/** F61: how long a "Recheck quality" outcome stays on screen. */
private const val QUALITY_NOTICE_MS = 5_000L
