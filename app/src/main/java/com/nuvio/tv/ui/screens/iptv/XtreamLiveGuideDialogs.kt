package com.nuvio.tv.ui.screens.iptv

import android.content.Context
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.tv.R
import com.nuvio.tv.core.iptv.GuideDisplayPreferences
import com.nuvio.tv.core.iptv.GuideLayoutPreset
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.XtreamProgram
import com.nuvio.tv.ui.screens.player.clean.live.LivePanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The sheets and side panels that open over the guide: the programme sheet (Record / Start over), programme search,
 * the channel panel (MENU / long OK), its Sources panel, Guide options, the "Pin all" menu, the size picker and the
 * recording confirmation.
 *
 * Why this is its own composable: it used to be the middle third of [LiveGuide], one ~2,000-line function. 1.30.0
 * shipped with that function at a size where the IPTV hub crashed on opening with a VerifyError on some devices, so
 * the guide is kept as several composables ([GuideShapeTest] fails when [LiveGuide] grows back). Behaviour is
 * unchanged. The guide still owns every piece of state it shares with its rows and key handler, which arrives here
 * as [MutableState] (read and written through the same names as before) and small lambdas.
 */
@Composable
internal fun BoxScope.GuideDialogs(
    uiState: LiveGuideUiState,
    viewModel: XtreamLiveGuideViewModel,
    recordings: GuideRecordingsViewModel,
    reminderViewModel: com.nuvio.tv.ui.screens.reminders.ProgrammeReminderViewModel,
    playbackViewModel: CleanLiveGuidePlaybackViewModel,
    account: XtreamAccount,
    fullscreen: Boolean,
    nowMs: Long,
    noGuide: Boolean,
    favoriteIds: Set<String>,
    guideLayout: GuideLayoutPreset,
    resumeOnOpen: Boolean,
    playingContentId: String?,
    recNotice: GuideRecordNotice?,
    activityContext: Context,
    displayScope: CoroutineScope,
    displayPreferences: GuideDisplayPreferences,
    sheetProgrammeState: MutableState<XtreamProgram?>,
    searchDialogOpenState: MutableState<Boolean>,
    searchTextState: MutableState<String>,
    channelMenuAskState: MutableState<Pair<GuideChannel, List<GuideChannelMenuPolicy.Action>>?>,
    sourcesOfState: MutableState<Pair<GuideChannel, List<com.nuvio.tv.core.iptv.ChannelCopies.Copy>>?>,
    sourcesOpenState: MutableState<Boolean>,
    panelFocusRowState: MutableState<GuideChannelPanelPolicy.Row?>,
    pendingFullscreenForState: MutableState<String?>,
    layoutPickerOpenState: MutableState<Boolean>,
    livePanelState: MutableState<LivePanel?>,
    guideOptionsOpenState: MutableState<Boolean>,
    pinMenuOpenState: MutableState<Boolean>,
    focusFirstRowAfterPinLineState: MutableState<String?>,
    pendingRestoreEntityIdState: MutableState<String?>,
    sheetRestoreFocus: FocusRequester,
    fullscreenAnchor: FocusRequester,
    channelListFocus: FocusRequester,
    pinLineFocus: FocusRequester,
    requestFocusedChannel: () -> Boolean,
    aimedChannel: () -> GuideChannel?,
    commitPreview: (String) -> Unit,
    onFullscreenChange: (Boolean) -> Unit,
    onFixGuide: (String) -> Unit,
    onGuideOptionsClosed: () -> Unit,
    onOpenRecordings: () -> Unit,
) {
    var sheetProgramme by sheetProgrammeState
    var searchDialogOpen by searchDialogOpenState
    var searchText by searchTextState
    var channelMenuAsk by channelMenuAskState
    var sourcesOf by sourcesOfState
    var sourcesOpen by sourcesOpenState
    var panelFocusRow by panelFocusRowState
    var pendingFullscreenFor by pendingFullscreenForState
    var layoutPickerOpen by layoutPickerOpenState
    var livePanel by livePanelState
    var guideOptionsOpen by guideOptionsOpenState
    var pinMenuOpen by pinMenuOpenState
    var focusFirstRowAfterPinLine by focusFirstRowAfterPinLineState
    var pendingRestoreEntityId by pendingRestoreEntityIdState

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
}
