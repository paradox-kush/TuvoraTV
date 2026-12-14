package com.nuvio.tv.ui.screens.iptv

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.components.ContentCard
import com.nuvio.tv.ui.components.EmptyScreenState
import com.nuvio.tv.ui.components.ErrorState
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.components.PosterCardDefaults
import com.nuvio.tv.ui.components.PosterCardStyle
import com.nuvio.tv.ui.components.placeholderCardShimmer
import com.nuvio.tv.ui.components.rememberPlaceholderShimmerOffsetState
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlin.math.abs

/**
 * Top-level IPTV hub (a main-nav destination). Defaults to the first account with a dropdown to
 * switch playlists; Live/Movies/Series tabs; native category rows. Empty state sends the user to
 * Settings to add a provider.
 *
 * The Movies/Series rails deliberately mirror the Modern home layout metrics (52dp gutter,
 * 16sp SemiBold headers, 12dp item gap, the same poster-size-preference-derived card size) so the
 * hub reads as the same product as the home screen. No hero here — rows start immediately.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun XtreamHubScreen(
    onOpenDetail: (contentId: String, type: String) -> Unit,
    onAddProvider: () -> Unit,
    onManagePlaylists: () -> Unit = {},
    onPairFromPhone: () -> Unit = {},
    onEnterSetupCode: () -> Unit = {},
    /** The Recordings page (scheduled and saved catch-up recordings). */
    onOpenRecordings: () -> Unit = {},
    /** Multiview: [startKey] is the channel to open as tile 0, or null to open the queued channels / the last grid. */
    onOpenMultiview: (startKey: String?) -> Unit = {},
    /** Opens a catch-up replay in the full player — see LiveGuide's parameter of the same name. */
    onPlayCatchUp: (url: String, title: String, contentId: String, startMs: Long, endMs: Long) -> Unit =
        { _, _, _, _, _ -> },
    viewModel: XtreamHubViewModel = hiltViewModel(),
    searchViewModel: XtreamHubSearchViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val search by searchViewModel.state.collectAsStateWithLifecycle()
    var showAccountPicker by remember { mutableStateOf(false) }
    // B10: the Live guide's preview player expanded to fullscreen — hide the header row so the
    // video really covers the whole screen. Focus is locked inside the guide while true.
    var liveFullscreen by remember { mutableStateOf(false) }
    // ...and tell the rest of the app the player owns the screen, so chrome that lives OUTSIDE this
    // composable stands down too. The sidebar is drawn by MainActivity from the route alone, so
    // without this the nav rail stays on top of a fullscreen live channel (it became visible the
    // moment XtreamHub joined rootRoutes). Same gate the update banner already honours.
    DisposableEffect(liveFullscreen) {
        if (liveFullscreen) {
            com.nuvio.tv.updater.ImmersivePlaybackGate.setImmersive(true)
            onDispose { com.nuvio.tv.updater.ImmersivePlaybackGate.setImmersive(false) }
        } else {
            onDispose { }
        }
    }
    var openCategoryId by remember(uiState.selectedAccountId, uiState.section) { mutableStateOf<String?>(null) }
    val firstFocus = remember { FocusRequester() }
    // UX389: the first entry puts focus in the channel list (last-watched row, else row 1), not on the tab row.
    // One shot, and cancelled by the viewer's first key so a late list never steals focus from where they went.
    var entryFocusPending by remember { mutableStateOf(true) }
    // Device pass 1, finding 4: the content region RIGHT out of the side rail returns to.
    val contentReturn = remember { HubContentReturn() }
    val fixGuideViewModel: GuideFixActionViewModel = hiltViewModel()

    // Per-tab focus targets so D-pad UP from the first content row lands back on the
    // active tab, and focusRestorer restores focus to it when returning to the header.
    val liveTab = remember { FocusRequester() }
    val moviesTab = remember { FocusRequester() }
    val seriesTab = remember { FocusRequester() }
    // Disabled content types (per-playlist Content & Categories) hide their tab entirely.
    val account = uiState.selectedAccount
    val showLive = account?.typeEnabled(XtreamAccount.TYPE_LIVE) != false
    val showMovies = account?.typeEnabled(XtreamAccount.TYPE_MOVIES) != false
    // UX147: ...and so does a portal that positively reported it has no series (unknown keeps the tab). The
    // chip only goes once the viewer has LEFT Series: removing the focused, selected chip would leave focus
    // and the header restore target on a detached node, and the "no series" card is what Series shows.
    val showSeries = account?.typeEnabled(XtreamAccount.TYPE_SERIES) != false &&
        (account == null || account.id !in uiState.seriesUnavailableIds || uiState.section == XtreamSection.SERIES)
    val anyTypeEnabled = showLive || showMovies || showSeries
    val selectedTabRequester = when (uiState.section) {
        XtreamSection.LIVE -> liveTab
        XtreamSection.MOVIES -> moviesTab
        XtreamSection.SERIES -> seriesTab
    }
    // With every type disabled no tab requester is attached — restore focus to the account chip.
    val headerRestoreTarget = if (anyTypeEnabled) selectedTabRequester else firstFocus

    // F48: search inside the selected playlist's Movies / Series. OK on the chip opens the keyboard dialog;
    // submitting shows the results page; Back closes it and focus returns to the chip (checked, with the tab
    // restorer as the fallback), so the remote never lands nowhere.
    val searchChip = remember { FocusRequester() }
    // Back out of Multiview lands on its chip, not on "Live TV": the chip remembers that it opened Multiview, and the
    // return (this screen resuming) puts focus back on it. A request loop, because the header restores its own focus too.
    val multiviewChip = remember { FocusRequester() }
    var multiviewOpened by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var multiviewReturn by remember { mutableStateOf(0) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        if (multiviewOpened) multiviewReturn++
    }
    LaunchedEffect(multiviewReturn) {
        if (multiviewReturn == 0) return@LaunchedEffect
        multiviewOpened = false
        GuideFocusRequestLoop.requestUntilLanded { multiviewChip.requestFocusOrFalse() }
    }
    var showSearchDialog by remember { mutableStateOf(false) }
    val searchApplies = anyTypeEnabled && account != null && IptvHubSearchPolicy.contentTypeFor(uiState.section) != null
    // Live: the guide owns channel search (its Search row); the same chip asks it to open, so Search sits in one place on every section.
    val liveSearchApplies = anyTypeEnabled && account != null && uiState.section == XtreamSection.LIVE
    var liveSearchRequest by remember { mutableStateOf(0) }
    // Change 15: the guide's options panel, opened from the header while Live TV shows.
    var guideOptionsRequest by remember { mutableStateOf(0) }
    val guideOptionsChip = remember { FocusRequester() }
    LaunchedEffect(uiState.selectedAccountId, uiState.section) {
        showSearchDialog = false
        searchViewModel.close()
    }
    var searchWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(search.open) {
        val wasOpen = searchWasOpen
        searchWasOpen = search.open
        if (wasOpen && !search.open) {
            repeat(5) {
                if (runCatching { searchChip.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
                kotlinx.coroutines.delay(50)
            }
        }
    }
    if (showSearchDialog && account != null) {
        HubSearchDialog(
            playlistName = account.name,
            section = uiState.section,
            initialQuery = search.query,
            onSubmit = { q ->
                showSearchDialog = false
                searchViewModel.submit(account.id, uiState.section, q)
            },
            onDismiss = { showSearchDialog = false },
        )
    }

    // Movies/Series tile -> native detail. (Live is handled by the TiViMate guide below.)
    val onActivate: (XtreamHubItem) -> Unit = { hit ->
        hit.contentId?.let { onOpenDetail(it, hit.detailType) }
    }

    // Empty state -> prompt to add a provider in Settings. The initial wait for the accounts store is
    // bounded too: past its deadline the page stops waiting (BoundedLoad).
    val pageStatus = rememberEffectiveLoadStatus(uiState.categoriesLoad)
    if (pageStatus !is LoadStatus.Loading && uiState.accounts.isEmpty()) {
        HubNoProviderState(
            hasConfiguredAccounts = uiState.hasConfiguredAccounts,
            firstFocus = firstFocus,
            onAddProvider = onAddProvider,
            onPairFromPhone = onPairFromPhone,
            onEnterSetupCode = onEnterSetupCode
        )
        return
    }

    if (search.open && account != null) {
        val searchStatus = rememberEffectiveLoadStatus(search.load)
        val searchPortraitStyle = remember(uiState.posterCardWidthDp, uiState.posterCardHeightDp, uiState.posterCardCornerRadiusDp) {
            PosterCardDefaults.Style.copy(
                width = uiState.posterCardWidthDp.dp * HUB_PORTRAIT_CARD_SCALE,
                height = uiState.posterCardHeightDp.dp * HUB_PORTRAIT_CARD_SCALE,
                cornerRadius = uiState.posterCardCornerRadiusDp.dp,
            )
        }
        if (searchStatus == LoadStatus.Loaded) {
            HubCategoryPage(
                title = stringResource(
                    R.string.iptv_hub_search_results_title, search.query,
                    com.nuvio.tv.core.iptv.PlaylistDisplayPolicy.displayName(account.name),
                ),
                rowKey = "search_${account.id}_${uiState.section}_${search.query}",
                items = search.items,
                hasMore = false,
                portraitStyle = searchPortraitStyle,
                landscapeStyle = searchPortraitStyle,
                showLabels = uiState.posterLabelsEnabled,
                onNearEnd = {},
                onActivate = onActivate,
                onBack = searchViewModel::close,
            )
        } else {
            HubSearchStatePage(
                playlistName = account.name,
                search = search,
                status = searchStatus,
                skeleton = { HubSkeletonRows(cardStyle = searchPortraitStyle) },
                onSearchAgain = { showSearchDialog = true },
                onRetry = searchViewModel::retry,
                onBack = searchViewModel::close,
            )
        }
        return
    }

    val openCategory = openCategoryId?.let { id -> uiState.categories.firstOrNull { it.id == id } }
    if (openCategory != null) {
        HubCategoryPage(
            title = openCategory.name,
            rowKey = "${uiState.section}_${openCategory.id}",
            items = uiState.itemsByCategory[openCategory.id].orEmpty(),
            hasMore = uiState.hasMoreByCategory[openCategory.id] == true,
            portraitStyle = remember(uiState.posterCardWidthDp, uiState.posterCardHeightDp, uiState.posterCardCornerRadiusDp) {
                PosterCardDefaults.Style.copy(
                    width = uiState.posterCardWidthDp.dp * HUB_PORTRAIT_CARD_SCALE,
                    height = uiState.posterCardHeightDp.dp * HUB_PORTRAIT_CARD_SCALE,
                    cornerRadius = uiState.posterCardCornerRadiusDp.dp,
                )
            },
            landscapeStyle = remember(uiState.posterCardWidthDp, uiState.posterCardCornerRadiusDp) {
                val width = uiState.posterCardWidthDp.dp * HUB_LANDSCAPE_CARD_SCALE
                PosterCardDefaults.Style.copy(
                    width = width,
                    height = width / HUB_LANDSCAPE_CARD_ASPECT,
                    cornerRadius = uiState.posterCardCornerRadiusDp.dp,
                )
            },
            showLabels = uiState.posterLabelsEnabled,
            onNearEnd = { viewModel.loadMoreCategory(openCategory.id) },
            onActivate = onActivate,
            onBack = { openCategoryId = null },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = if (liveFullscreen) 0.dp else NuvioTheme.spacing.xl)
            // Device pass 1, finding 4: RIGHT out of the side rail returns to the control the viewer left.
            .hubContentFocusRestore(contentReturn)
            .onPreviewKeyEvent { event ->
                if (entryFocusPending && event.type == KeyEventType.KeyDown) entryFocusPending = false
                false
            },
    ) {
        // Header: section tabs lead, provider picker sits out on the right.
        //
        // The provider chip is NOT a section — it selects data, not a destination. Sitting first
        // in the row, in identical clothing, it read as a fourth tab and put a data control in
        // front of the navigation. Out on the right it stays one press away without competing,
        // and LEFT from the first tab now leaves the header for the sidebar, which is how every
        // other screen behaves.
        if (!liveFullscreen) {
          // B132: scoped to this composed row, so a header that left composition (category page, fullscreen,
          // another screen) comes back with "focus came from outside".
          val headerFocus = remember { HubHeaderFocus() }
          val section = uiState.section
          val selectSection: (XtreamSection) -> Unit = { entryFocusPending = false; viewModel.selectSection(it) }
          val notATab: () -> Unit = { headerFocus.onControlFocused(null, section) }
          Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = HubRowStartPadding, end = HubRowStartPadding, bottom = NuvioTheme.spacing.md)
                .hubHeaderFocusScope(headerFocus)
                // Leaving from the header (LEFT on Live TV) comes back to the header.
                .onFocusChanged { if (it.hasFocus) contentReturn.onHeaderFocused() }
                .focusRestorer(headerRestoreTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
          ) {
            if (showLive) HubSectionTab(stringResource(R.string.iptv_hub_tab_live), XtreamSection.LIVE, section,
                headerFocus, liveTab, selectSection)
            if (showMovies) HubSectionTab(stringResource(R.string.type_movies), XtreamSection.MOVIES, section,
                headerFocus, moviesTab, selectSection)
            if (showSeries) HubSectionTab(stringResource(R.string.type_series), XtreamSection.SERIES, section,
                headerFocus, seriesTab, selectSection)
            Spacer(Modifier.weight(1f))
            // F2: the playlist chip gets its width first, so a short header squeezes a utility chip, not it.
            HubHeaderTrailing(gap = NuvioTheme.spacing.sm, switcherCap = HubSwitcherMaxWidth) {
                if (searchApplies || liveSearchApplies) HubChip(
                    label = stringResource(R.string.iptv_hub_search),
                    selected = false,
                    focusRequester = searchChip,
                    onFocusGained = notATab,
                    onClick = { if (liveSearchApplies) liveSearchRequest++ else showSearchDialog = true }
                )
                if (uiState.section == XtreamSection.LIVE) HubChip(
                    label = stringResource(R.string.iptv_guide_options),
                    selected = false,
                    focusRequester = guideOptionsChip,
                    onFocusGained = notATab,
                    onClick = { guideOptionsRequest++ },
                )
                if (showLive) HubChip(
                    label = stringResource(R.string.multiview_entry),
                    selected = false,
                    focusRequester = multiviewChip,
                    onFocusGained = notATab,
                    onClick = { multiviewOpened = true; onOpenMultiview(null) },
                )
                HubChip(
                    label = stringResource(R.string.rec_hub_chip),
                    selected = false,
                    onFocusGained = notATab,
                    onClick = onOpenRecordings,
                )
                HubChip(
                    label = uiState.selectedAccount?.let { selected ->
                        com.nuvio.tv.core.iptv.PlaylistDisplayPolicy.labelOrNull(selected.name)
                            ?: stringResource(
                                R.string.multiview_picker_playlist_fallback,
                                uiState.accounts.indexOfFirst { it.id == selected.id } + 1,
                            )
                    } ?: stringResource(R.string.iptv_hub_account_fallback),
                    selected = false,
                    focusRequester = firstFocus,
                    onFocusGained = notATab,
                    showDropdownIcon = true,
                    onClick = { showAccountPicker = true }
                )
            }
          }
        }

        // Live TV = TiViMate-style guide (category col + live preview + EPG channel list).
        // Movies/Series = native poster rows.
        val liveAccount = uiState.selectedAccount
        if (!anyTypeEnabled) {
            EmptyScreenState(
                title = stringResource(R.string.iptv_hub_types_hidden_title),
                subtitle = stringResource(R.string.iptv_hub_types_hidden_subtitle),
                height = 320.dp
            )
        } else if (uiState.section == XtreamSection.LIVE && liveAccount != null) {
            LiveGuide(
                account = liveAccount,
                fullscreen = liveFullscreen,
                onFullscreenChange = { liveFullscreen = it },
                selectedTabRequester = selectedTabRequester,
                onPlayCatchUp = onPlayCatchUp,
                onSwitchAccount = viewModel::selectAccount,
                searchRequest = liveSearchRequest,
                guideOptionsRequest = guideOptionsRequest,
                onGuideOptionsClosed = { guideOptionsChip.requestFocusOrFalse() },
                onOpenRecordings = onOpenRecordings,
                onOpenMultiview = { onOpenMultiview(it) },
                entryFocusPending = entryFocusPending && uiState.section == XtreamSection.LIVE,
                onEntryFocusConsumed = { entryFocusPending = false },
                contentReturn = contentReturn,
                onFixGuide = { id -> fixGuideViewModel.openPlaylistSettings(id); onManagePlaylists() },
            )
        } else {
            HubBrowseContent(
                uiState = uiState,
                onActivate = onActivate,
                onRetry = viewModel::retry,
                onAddProvider = onAddProvider,
                onLoadCategory = viewModel::loadCategory,
                onRetryCategory = viewModel::retryCategory,
                onPrefetchCategory = viewModel::prefetchCategory,
                onLoadMoreCategory = viewModel::loadMoreCategory,
                onOpenCategory = { openCategoryId = it },
                selectedTabRequester = selectedTabRequester
            )
        }
    }

    if (showAccountPicker) {
        NuvioDialog(
            onDismiss = { showAccountPicker = false },
            title = stringResource(R.string.iptv_hub_choose_provider),
            scrollable = true, // many providers must all be reachable — don't clip past the dialog height
        ) {
            // Sim pass 2026-11-16 (UX): open on the playlist in use ("Current"), not on "Manage playlists".
            val currentIndex = HubPlaylistPickerPolicy.focusIndex(uiState.accounts.map { it.id }, uiState.selectedAccountId)
            val currentRowFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                if (currentIndex != null) GuideFocusRequestLoop.requestUntilLanded { currentRowFocus.requestFocusOrFalse() }
            }
            com.nuvio.tv.ui.screens.settings.SettingsActionRow(
                title = stringResource(R.string.iptv_manage_playlists),
                subtitle = null, value = null,
                onClick = { showAccountPicker = false; onManagePlaylists() }
            )
            uiState.accounts.forEachIndexed { position, acc ->
                com.nuvio.tv.ui.screens.settings.SettingsActionRow(
                    title = com.nuvio.tv.core.iptv.PlaylistDisplayPolicy.labelOrNull(acc.name)
                        ?: stringResource(R.string.multiview_picker_playlist_fallback, position + 1),
                    subtitle = com.nuvio.tv.core.iptv.PlaylistDisplayPolicy.maskedUrl(acc.baseUrl), // T7
                    value = if (acc.id == uiState.selectedAccountId) stringResource(R.string.iptv_hub_provider_current) else null,
                    onClick = { viewModel.selectAccount(acc.id); showAccountPicker = false },
                    modifier = if (position == currentIndex) Modifier.focusRequester(currentRowFocus) else Modifier,
                )
            }
        }
    }
}

/**
 * The Movies/Series browse area below the header: Modern-home-parity category rails with shimmer
 * placeholders while loading, the shared [ErrorState]/[EmptyScreenState] for failures/emptiness.
 */
@Composable
private fun HubBrowseContent(
    uiState: XtreamHubUiState,
    onActivate: (XtreamHubItem) -> Unit,
    onRetry: () -> Unit,
    onAddProvider: () -> Unit,
    onLoadCategory: (String) -> Unit,
    onRetryCategory: (String) -> Unit,
    onPrefetchCategory: (String) -> Unit,
    onLoadMoreCategory: (String) -> Unit,
    onOpenCategory: (String) -> Unit,
    selectedTabRequester: FocusRequester
) {
    // The hub's card size derives from the SAME poster-size preference as Modern home, scaled by
    // Modern's catalog factors, so both surfaces resize together from Layout settings.
    val portraitStyle = remember(uiState.posterCardWidthDp, uiState.posterCardHeightDp, uiState.posterCardCornerRadiusDp) {
        PosterCardDefaults.Style.copy(
            width = uiState.posterCardWidthDp.dp * HUB_PORTRAIT_CARD_SCALE,
            height = uiState.posterCardHeightDp.dp * HUB_PORTRAIT_CARD_SCALE,
            cornerRadius = uiState.posterCardCornerRadiusDp.dp
        )
    }
    val landscapeStyle = remember(uiState.posterCardWidthDp, uiState.posterCardCornerRadiusDp) {
        val width = uiState.posterCardWidthDp.dp * HUB_LANDSCAPE_CARD_SCALE
        PosterCardDefaults.Style.copy(
            width = width,
            height = width / HUB_LANDSCAPE_CARD_ASPECT,
            cornerRadius = uiState.posterCardCornerRadiusDp.dp
        )
    }

    // The wait ends at the load's own deadline even if the work never returns (BoundedLoad).
    val pageStatus = rememberEffectiveLoadStatus(uiState.categoriesLoad)
    when {
        uiState.error != null -> ErrorState(message = uiState.error, onRetry = onRetry)
        // UX164: the portal answered that this section is empty on its side: plain words, no Retry.
        uiState.unavailableSection == uiState.section -> EmptyScreenState(
            title = stringResource(R.string.iptv_hub_no_series_title),
            subtitle = stringResource(R.string.iptv_hub_no_section_message)
        )
        pageStatus is LoadStatus.Failed && uiState.categories.isEmpty() ->
            ErrorState(message = stringResource(R.string.iptv_hub_error_timeout), onRetry = onRetry)
        pageStatus is LoadStatus.Loading && uiState.categories.isEmpty() -> HubSkeletonRows(cardStyle = portraitStyle)
        // UX273: rows that all loaded empty collapse to nothing; say so instead of leaving a blank page.
        uiState.categories.isEmpty() ||
            HubEntrySectionPolicy.allRowsEmpty(uiState.categories.map { it.id }, uiState.itemsByCategory) -> HubEmptyWithRetry(
            presentation = HubEmptyStatePolicy.forEmpty(uiState.userRetried, pageStatus),
            onRetry = onRetry,
            onAddPlaylist = onAddProvider
        )
        else -> {
            val sharedShimmerOffsetState = rememberPlaceholderShimmerOffsetState(label = "hubRowShimmer")
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xl),
                contentPadding = PaddingValues(top = NuvioTheme.spacing.sm, bottom = NuvioTheme.spacing.xxxl)
            ) {
                // The first row that is actually drawn routes UP to the tab: a row that loaded empty collapses (F60's
                // Recently-added row can, once hidden groups are filtered out), and the next row must take the link.
                val firstShownIndex = uiState.categories.indexOfFirst { c ->
                    !(uiState.itemsByCategory.containsKey(c.id) && uiState.itemsByCategory[c.id].isNullOrEmpty())
                }
                itemsIndexed(uiState.categories, key = { _, it -> "${uiState.section}_${it.id}" }) { index, category ->
                    // Keyed on the account/section too: a category id that survives a section
                    // switch would otherwise keep its stale effect and never reload.
                    LaunchedEffect(uiState.selectedAccountId, uiState.section, category.id, uiState.catalogueGeneration) {
                        onLoadCategory(category.id)
                        // Give the next few rows a head start so they land with posters and names
                        // instead of shimmer. The view model caps how many of these can actually be
                        // in flight and drops the rest.
                        for (offset in 1..CATEGORY_PREFETCH_LOOKAHEAD) {
                            val next = uiState.categories.getOrNull(index + offset) ?: break
                            onPrefetchCategory(next.id)
                        }
                    }
                    val loaded = uiState.itemsByCategory.containsKey(category.id)
                    val items = uiState.itemsByCategory[category.id].orEmpty()
                    val rowStatus = rememberEffectiveLoadStatus(uiState.rowLoads[category.id] ?: LoadStatus.Idle)
                    if (!loaded && rowStatus is LoadStatus.Failed) {
                        // The row stays, with Retry: a failure used to read as "empty" and the row vanished.
                        HubFailedRow(
                            title = category.name,
                            cardStyle = portraitStyle,
                            onRetry = { onRetryCategory(category.id) },
                            upFocusRequester = if (index == firstShownIndex) selectedTabRequester else null,
                        )
                    } else if (!loaded || items.isNotEmpty()) {
                        HubPosterRow(
                            title = category.name,
                            rowKey = "${uiState.section}_${category.id}",
                            items = items,
                            isLoading = !loaded,
                            hasMore = uiState.hasMoreByCategory[category.id] == true,
                            onNearEnd = { onLoadMoreCategory(category.id) },
                            portraitStyle = portraitStyle,
                            landscapeStyle = landscapeStyle,
                            showLabels = uiState.posterLabelsEnabled,
                            placeholderShimmerOffsetState = sharedShimmerOffsetState,
                            onActivate = onActivate,
                            onViewAll = { onOpenCategory(category.id) },
                            // First shown row routes UP to the active tab.
                            upFocusRequester = if (index == firstShownIndex) selectedTabRequester else null
                        )
                    }
                }
            }
        }
    }
}

/**
 * One hub rail with the Modern home row metrics: 16sp SemiBold [MaterialTheme.typography.titleMedium]
 * header at the 52dp gutter with a 14dp bottom gap, 52dp rail content padding, 12dp item gap.
 * While loading it renders "placeholder://empty" previews, which [ContentCard] draws as the same
 * shimmer cards the home rows use.
 */
@OptIn(ExperimentalTvMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun HubPosterRow(
    title: String,
    rowKey: String,
    items: List<XtreamHubItem>,
    isLoading: Boolean,
    hasMore: Boolean = false,
    onNearEnd: (() -> Unit)? = null,
    portraitStyle: PosterCardStyle,
    landscapeStyle: PosterCardStyle,
    showLabels: Boolean,
    placeholderShimmerOffsetState: State<Float>,
    onActivate: (XtreamHubItem) -> Unit,
    onViewAll: () -> Unit,
    upFocusRequester: FocusRequester? = null,
) {
    // Loading rows render shimmer placeholders through the same "placeholder://empty" contract
    // the home pipeline uses (HomeViewModelCatalogPipeline), so ContentCard shows its shimmer.
    val previews = remember(rowKey, items, isLoading) {
        if (isLoading && items.isEmpty()) {
            List(HUB_PLACEHOLDER_CARDS) { i ->
                MetaPreview(
                    id = "__placeholder_${rowKey}_$i",
                    type = ContentType.MOVIE,
                    name = " ",
                    poster = "placeholder://empty",
                    posterShape = PosterShape.POSTER,
                    background = null, logo = null, description = null,
                    releaseInfo = null, imdbRating = null, genres = emptyList()
                )
            }
        } else {
            items.map { it.toMetaPreview() }
        }
    }

    Column {
        val titleMediumStyle = MaterialTheme.typography.titleMedium
        val rowTitleStyle = remember(titleMediumStyle) { titleMediumStyle.copy(fontWeight = FontWeight.SemiBold) }
        val hasViewAll = !isLoading && previews.isNotEmpty()
        val viewAllFocusRequester = remember { FocusRequester() }
        val itemFocusRequesters = remember { mutableMapOf<Int, FocusRequester>() }
        val firstItemFocusRequester = itemFocusRequesters.getOrPut(0) { FocusRequester() }
        Row(
            modifier = Modifier.padding(start = HubRowStartPadding, bottom = HubRowTitleBottom),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
        ) {
            Text(
                text = title,
                style = rowTitleStyle,
                color = NuvioTheme.colors.TextPrimary,
            )
            if (hasViewAll) {
                HubHeaderSeeAllButton(
                    onClick = onViewAll,
                    focusRequester = viewAllFocusRequester,
                    upFocusRequester = upFocusRequester,
                    downFocusRequester = firstItemFocusRequester,
                )
            }
        }

        // Placeholder -> data swap replaces the LazyRow keys; if focus was sitting on a
        // placeholder it would be dropped mid-swap. Same rescue trick as CatalogRowSection:
        // notice the swap while the row has focus and re-request the first real card.
        val rowHasFocusRef = remember { mutableStateOf(false) }
        val wasPlaceholderRef = remember { mutableStateOf(previews.firstOrNull()?.id?.startsWith("__placeholder_") == true) }
        val isNowReal = previews.firstOrNull()?.id?.startsWith("__placeholder_") != true
        val needsFocusRescue = remember { mutableStateOf(false) }
        if (wasPlaceholderRef.value && isNowReal && rowHasFocusRef.value) {
            needsFocusRescue.value = true
        }
        wasPlaceholderRef.value = !isNowReal
        LaunchedEffect(needsFocusRescue.value) {
            if (!needsFocusRescue.value) return@LaunchedEffect
            repeat(15) {
                val ok = itemFocusRequesters[0]?.let { req ->
                    runCatching { req.requestFocus() }.isSuccess
                } == true
                if (ok) {
                    needsFocusRescue.value = false
                    return@LaunchedEffect
                }
                withFrameNanos { }
            }
            needsFocusRescue.value = false
        }

        // Left-align the focused card to the 52dp gutter while scrolling, like the Modern rows.
        val density = LocalDensity.current
        val defaultBringIntoViewSpec = LocalBringIntoViewSpec.current
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val horizontalBringIntoViewSpec = remember(density, defaultBringIntoViewSpec, isRtl) {
            val startPx = with(density) { HubRowStartPadding.roundToPx() }
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            object : BringIntoViewSpec {
                override val scrollAnimationSpec: AnimationSpec<Float> =
                    defaultBringIntoViewSpec.scrollAnimationSpec

                override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                    val childSize = abs(size)
                    val childSmallerThanParent = childSize <= containerSize
                    if (isRtl) {
                        val initialTarget = containerSize - startPx.toFloat()
                        val targetForTrailingEdge =
                            if (childSmallerThanParent && initialTarget < childSize) childSize else initialTarget
                        return (offset + size) - targetForTrailingEdge
                    }
                    val target = startPx.toFloat()
                    val space = containerSize - target
                    val leading = if (childSmallerThanParent && space < childSize) containerSize - childSize else target
                    return offset - leading
                }
            }
        }

        CompositionLocalProvider(LocalBringIntoViewSpec provides horizontalBringIntoViewSpec) {
            LazyRow(
                modifier = Modifier
                    .onFocusChanged { rowHasFocusRef.value = it.hasFocus }
                    .focusRestorer { itemFocusRequesters[0] ?: FocusRequester.Default }
                    .focusGroup(),
                contentPadding = PaddingValues(horizontal = HubRowStartPadding),
                horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
            ) {
                // Dedup by id before rendering: a provider can list the same stream_id twice in one
                // window, and a duplicate Compose key is a hard crash. Reference the deduped list for
                // the index/lastIndex logic too so the endless-scroll trigger stays consistent.
                val shownPreviews = previews.distinctBy { it.id }
                itemsIndexed(shownPreviews, key = { _, preview -> preview.id }) { index, preview ->
                    // Item-5 window append: composing the LAST loaded tile of a longer category
                    // pulls the next window in — endless-scroll inside the row.
                    if (hasMore && onNearEnd != null && index == shownPreviews.lastIndex) {
                        LaunchedEffect(rowKey, shownPreviews.size) { onNearEnd() }
                    }
                    val isPlaceholder = preview.id.startsWith("__placeholder_")
                    // ContentCard sizes LANDSCAPE cards from a fixed constant — hand it a
                    // POSTER-shaped item with landscape dimensions instead so live tiles track the
                    // Modern landscape variant sizing (and the user's card-size preference).
                    val isLandscape = preview.posterShape == PosterShape.LANDSCAPE
                    val cardItem = if (isLandscape) preview.copy(posterShape = PosterShape.POSTER) else preview
                    val requester = itemFocusRequesters.getOrPut(index) { FocusRequester() }
                    ContentCard(
                        item = cardItem,
                        posterCardStyle = if (isLandscape) landscapeStyle else portraitStyle,
                        showLabels = showLabels,
                        placeholderShimmerOffsetState = placeholderShimmerOffsetState,
                        focusRequester = requester,
                        onClick = {
                            if (!isPlaceholder) items.firstOrNull { it.cardId == preview.id }?.let(onActivate)
                        },
                        modifier = Modifier
                            .then(
                                if (hasViewAll || upFocusRequester != null) {
                                    Modifier.focusProperties {
                                        up = if (hasViewAll) viewAllFocusRequester else upFocusRequester!!
                                    }
                                } else Modifier
                            )
                            .then(
                                if (isPlaceholder && index > 0) {
                                    Modifier.focusProperties { canFocus = false }
                                } else Modifier
                            )
                    )
                }
            }
        }
    }
}

/**
 * A row whose fetch failed or timed out: its real title over ONE focusable tile, poster-sized so the rail
 * keeps its rhythm, that says it couldn't load and retries on OK. Focus is unmistakable (TV focus rule):
 * the fill brightens to the focus surface, the FocusRing border appears and the tile scales like a card.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HubFailedRow(
    title: String,
    cardStyle: PosterCardStyle,
    onRetry: () -> Unit,
    upFocusRequester: FocusRequester?,
) {
    val titleMediumStyle = MaterialTheme.typography.titleMedium
    val rowTitleStyle = remember(titleMediumStyle) { titleMediumStyle.copy(fontWeight = FontWeight.SemiBold) }
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(cardStyle.cornerRadius)
    Column {
        Text(
            text = title,
            style = rowTitleStyle,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.padding(start = HubRowStartPadding, bottom = HubRowTitleBottom),
        )
        Card(
            onClick = onRetry,
            modifier = Modifier
                .padding(start = HubRowStartPadding)
                .width(cardStyle.width)
                .height(cardStyle.height)
                .onFocusChanged { focused = it.isFocused }
                .then(upFocusRequester?.let { Modifier.focusProperties { up = it } } ?: Modifier),
            shape = CardDefaults.shape(shape = shape),
            colors = CardDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundCard,
                focusedContainerColor = NuvioTheme.colors.FocusBackground,
            ),
            border = CardDefaults.border(
                focusedBorder = Border(
                    border = BorderStroke(cardStyle.focusedBorderWidth, NuvioTheme.colors.FocusRing),
                    shape = shape,
                ),
            ),
            scale = CardDefaults.scale(focusedScale = cardStyle.focusedScale),
        ) {
            val contentColor = if (focused) NuvioTheme.colors.FocusContent else NuvioTheme.colors.TextSecondary
            Column(
                modifier = Modifier.fillMaxSize().padding(NuvioTheme.spacing.md),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(NuvioTheme.spacing.xl),
                )
                Spacer(Modifier.height(NuvioTheme.spacing.sm))
                Text(
                    text = stringResource(R.string.iptv_hub_row_failed),
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HubHeaderSeeAllButton(
    onClick: () -> Unit,
    focusRequester: FocusRequester,
    upFocusRequester: FocusRequester?,
    downFocusRequester: FocusRequester,
) {
    Button(
        onClick = onClick,
        modifier = Modifier
            .focusRequester(focusRequester)
            .focusProperties { down = downFocusRequester }
            .then(
                upFocusRequester?.let { requester ->
                    Modifier.focusProperties { up = requester }
                } ?: Modifier,
            ),
        colors = ButtonDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            contentColor = NuvioTheme.colors.TextSecondary,
            focusedContainerColor = NuvioTheme.colors.FocusBackground,
            focusedContentColor = NuvioTheme.colors.FocusContent,
        ),
        shape = ButtonDefaults.shape(RoundedCornerShape(NuvioTheme.radii.sm)),
        contentPadding = PaddingValues(
            horizontal = NuvioTheme.spacing.md,
            vertical = NuvioTheme.spacing.xs,
        ),
    ) {
        Text(
            text = stringResource(R.string.action_see_all),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HubCategoryPage(
    title: String,
    rowKey: String,
    items: List<XtreamHubItem>,
    hasMore: Boolean,
    portraitStyle: PosterCardStyle,
    landscapeStyle: PosterCardStyle,
    showLabels: Boolean,
    onNearEnd: () -> Unit,
    onActivate: (XtreamHubItem) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(items.isNotEmpty()) {
        if (items.isNotEmpty()) runCatching { firstFocus.requestFocus() }
    }
    Column(Modifier.fillMaxSize().padding(top = NuvioTheme.spacing.xl)) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = NuvioTheme.colors.TextPrimary,
            modifier = Modifier.padding(start = HubRowStartPadding, bottom = NuvioTheme.spacing.lg),
        )
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = portraitStyle.width + NuvioTheme.spacing.md),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = HubRowStartPadding,
                end = HubRowStartPadding,
                bottom = NuvioTheme.spacing.xxxl,
            ),
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xl),
        ) {
            val shownItems = items.uniqueCards() // B288: cardId is the grid key
            gridItemsIndexed(
                items = shownItems,
                key = { _, item -> item.cardId },
            ) { index, item ->
                if (hasMore && index == shownItems.lastIndex) {
                    LaunchedEffect(rowKey, shownItems.size) { onNearEnd() }
                }
                val preview = item.toMetaPreview()
                val landscape = preview.posterShape == PosterShape.LANDSCAPE
                ContentCard(
                    item = if (landscape) preview.copy(posterShape = PosterShape.POSTER) else preview,
                    posterCardStyle = if (landscape) landscapeStyle else portraitStyle,
                    showLabels = showLabels,
                    focusRequester = if (index == 0) firstFocus else null,
                    onClick = { onActivate(item) },
                )
            }
        }
    }
}

/**
 * Full-screen loading stand-in for the first category fetch (no titles known yet): shimmer title
 * bars over shimmer card rows at the exact rail metrics, so the real rows land without a shift.
 */
@Composable
private fun HubSkeletonRows(cardStyle: PosterCardStyle) {
    val shimmerOffsetState = rememberPlaceholderShimmerOffsetState(label = "hubSkeleton")
    val cardShape = RoundedCornerShape(cardStyle.cornerRadius)
    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xl)) {
        repeat(HUB_SKELETON_ROWS) {
            Column {
                Box(
                    modifier = Modifier
                        .padding(start = HubRowStartPadding, bottom = HubRowTitleBottom)
                        .width(160.dp)
                        .height(16.dp)
                        .clip(RoundedCornerShape(NuvioTheme.radii.xs))
                        .placeholderCardShimmer(
                            shimmerOffsetState = shimmerOffsetState,
                            backgroundColor = NuvioTheme.colors.SurfaceVariant
                        )
                )
                Row(
                    modifier = Modifier.padding(horizontal = HubRowStartPadding),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
                ) {
                    repeat(HUB_PLACEHOLDER_CARDS) {
                        Box(
                            modifier = Modifier
                                .width(cardStyle.width)
                                .height(cardStyle.height)
                                .clip(cardShape)
                                .placeholderCardShimmer(
                                    shimmerOffsetState = shimmerOffsetState,
                                    backgroundColor = NuvioTheme.colors.BackgroundCard
                                )
                        )
                    }
                }
            }
        }
    }
}

/**
 * "Nothing here yet": Retry (focused by default, so one OK press asks again) next to Add Playlist. Both are
 * real buttons with the standard focus highlight; the body and the "checked" line are not focusable.
 */
@Composable
private fun HubEmptyWithRetry(
    presentation: HubEmptyStatePolicy.Presentation,
    onRetry: () -> Unit,
    onAddPlaylist: () -> Unit
) {
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { retryFocus.requestFocus() } }
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        EmptyScreenState(
            title = stringResource(R.string.iptv_hub_empty_title),
            subtitle = stringResource(R.string.iptv_hub_empty_subtitle),
            height = if (presentation.showCheckedJustNow) 130.dp else 110.dp
        )
        if (presentation.showCheckedJustNow) {
            Text(
                text = stringResource(R.string.iptv_hub_empty_checked),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextTertiary
            )
        }
        Spacer(Modifier.height(NuvioTheme.spacing.lg))
        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            if (presentation.offersRetry) {
                HubActionButton(text = stringResource(R.string.action_retry), onClick = onRetry, focusRequester = retryFocus)
            }
            HubActionButton(text = stringResource(R.string.iptv_hub_empty_add_playlist), onClick = onAddPlaylist)
        }
    }
}

/** "No IPTV provider yet": the shared empty-state visuals plus the two provider-adding actions. */
@Composable
private fun HubNoProviderState(
    hasConfiguredAccounts: Boolean,
    firstFocus: FocusRequester,
    onAddProvider: () -> Unit,
    onPairFromPhone: () -> Unit,
    onEnterSetupCode: () -> Unit
) {
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        EmptyScreenState(
            title = if (hasConfiguredAccounts) "No IPTV playlists enabled" else stringResource(R.string.iptv_hub_no_provider_title),
            subtitle = if (hasConfiguredAccounts) stringResource(R.string.iptv_hub_blocked_subtitle) else stringResource(R.string.iptv_hub_no_provider_subtitle),
            icon = Icons.Default.LiveTv,
            height = 240.dp
        )
        Spacer(Modifier.height(NuvioTheme.spacing.lg))
        Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
            HubActionButton(
                text = if (hasConfiguredAccounts) stringResource(R.string.iptv_hub_playlists_on_device) else stringResource(R.string.iptv_hub_add_provider),
                focusRequester = firstFocus,
                onClick = if (hasConfiguredAccounts) ({ com.nuvio.tv.core.sources.DeviceSources.showSettings.value = true }) else onAddProvider
            )
            if (hasConfiguredAccounts) HubActionButton(text = stringResource(R.string.iptv_hub_manage_playlists), onClick = onAddProvider)
            else {
            // Typing on a TV is painful (and the TV may be signed out) — offer the phone-pairing
            // path as an equal-weight alternative right on the empty state (P5).
            HubActionButton(
                text = stringResource(R.string.iptv_pairing_entry_title),
                onClick = onPairFromPhone
            )
            // Step 2: a provider's setup code, right on the empty state.
            HubActionButton(
                text = stringResource(R.string.iptv_setup_entry_title),
                onClick = onEnterSetupCode
            )
            }
        }
    }
}

/** The app's standard button treatment (matches ErrorState's Retry): card fill, Primary on focus. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HubActionButton(
    text: String,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null
) {
    Button(
        onClick = onClick,
        modifier = focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier,
        colors = ButtonDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            contentColor = NuvioTheme.colors.TextPrimary,
            focusedContainerColor = NuvioTheme.colors.FocusBackground,
            focusedContentColor = NuvioTheme.colors.FocusContent
        ),
        shape = ButtonDefaults.shape(RoundedCornerShape(NuvioTheme.radii.md))
    ) {
        Text(text)
    }
}

private fun XtreamHubItem.toMetaPreview(): MetaPreview = MetaPreview(
    id = cardId,
    type = if (isLive) ContentType.TV else ContentType.MOVIE,
    name = name,
    poster = poster,
    posterShape = if (isLive) PosterShape.LANDSCAPE else PosterShape.POSTER,
    background = null, logo = null, description = null, releaseInfo = null,
    imdbRating = null, genres = emptyList()
)

/**
 * B132: marks the hub header row as the one place where focus travel may switch sections. When the
 * row loses focus, the next tab landing counts as an arrival from outside ([HubSectionFocusPolicy]).
 * The loss is confirmed on the next main-loop turn: an arrow between tabs passes through "no focus".
 */
internal fun Modifier.hubHeaderFocusScope(headerFocus: HubHeaderFocus): Modifier =
    onFocusChanged { headerFocus.onHeaderFocusChanged(it.hasFocus, hubHeaderMainHandler::post) }

private val hubHeaderMainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

/**
 * A section tab: OK selects it. A2 (redesign 2026-11-15): focus alone never switches the section
 * ([HubSectionFocusPolicy.SWITCH_ON_FOCUS]); with that flag on, only travel along the header would (B132).
 */
@Composable
internal fun HubSectionTab(
    label: String,
    section: XtreamSection,
    currentSection: XtreamSection,
    headerFocus: HubHeaderFocus,
    focusRequester: FocusRequester,
    onSelect: (XtreamSection) -> Unit,
) {
    HubChip(
        label = label,
        selected = currentSection == section,
        focusRequester = focusRequester,
        onFocusGained = { headerFocus.onControlFocused(section, currentSection)?.let(onSelect) },
    ) { onSelect(section) }
}

/**
 * Header control for the provider picker + section tabs. Section tabs change on OK (A2,
 * [HubSectionFocusPolicy.SWITCH_ON_FOCUS]); see [HubSectionTab].
 *
 * Speaks the sidebar's dialect ([SidebarNavigation]) rather than a header vocabulary of its own:
 * nothing is drawn at rest, the active section takes a soft neutral fill, and focus takes a solid
 * accent fill. No outlined capsules around idle controls and no underline bar — neither idiom
 * exists anywhere else in the app, and together they were what made this screen read as a
 * different product bolted on.
 *
 * Focus and selection stay visually distinct (hard product rule), and now differ by *surface*
 * rather than by alpha of the same colour — see [hubChipSurface].
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun HubChip(
    label: String,
    selected: Boolean,
    focusRequester: FocusRequester? = null,
    /** Runs synchronously on the focus event, so the header can tell travel from an arrival (B132). */
    onFocusGained: (() -> Unit)? = null,
    showDropdownIcon: Boolean = false,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val latestOnFocusGained by rememberUpdatedState(onFocusGained)
    // The sidebar's nav-item radius, not a full pill: the hub is app navigation, so it should
    // look like the app's navigation.
    val chipShape = NuvioTheme.shapes.button
    // Redesign change 2: the FocusRing is the cursor, the soft fill marks the active section (GuideFocusLanguage).
    val look = GuideFocusLanguage.look(focused = focused, selected = selected)
    val containerColor = if (look.softFill) {
        NuvioTheme.colors.FocusBackground.copy(alpha = GuideFocusLanguage.SELECTED_FILL_ALPHA)
    } else Color.Transparent
    val contentColor = if (focused || selected) NuvioTheme.colors.TextPrimary else NuvioTheme.colors.TextSecondary
    Card(
        onClick = onClick,
        modifier = Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged {
                val gained = it.isFocused && !focused
                focused = it.isFocused
                if (gained) latestOnFocusGained?.invoke()
            },
        shape = CardDefaults.shape(shape = chipShape),
        colors = CardDefaults.colors(
            containerColor = containerColor,
            focusedContainerColor = containerColor,
        ),
        border = CardDefaults.border(
            border = Border.None,
            focusedBorder = Border(
                border = androidx.compose.foundation.BorderStroke(GuideFocusLanguage.RING_DP.dp, NuvioTheme.colors.FocusRing),
                shape = chipShape,
            ),
        ),
        // The ring is drawn inside; no scale, so a focused chip never grows into its neighbour.
        scale = CardDefaults.scale(focusedScale = 1f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.xs)
        ) {
            // Sim pass 2026-11-16 (UX): a long playlist name wrapped mid-word ("MockStal / ker8911"): one line, ellipsized,
            // and the dropdown arrow stays visible.
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
                fontWeight = if (look.boldText) androidx.compose.ui.text.font.FontWeight.Bold else null,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (showDropdownIcon) {
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(NuvioTheme.spacing.lg)
                )
            }
        }
    }
}

/** The most the playlist chip may take; a longer name ellipsizes inside it. */
private val HubSwitcherMaxWidth = 280.dp

/**
 * The header's right-hand cluster. Its LAST child must be the playlist chip: [HubHeaderWidthPolicy] gives it
 * its natural width first (up to [switcherCap]), then the other chips left to right from what remains.
 */
@Composable
private fun HubHeaderTrailing(
    gap: androidx.compose.ui.unit.Dp,
    switcherCap: androidx.compose.ui.unit.Dp,
    content: @Composable () -> Unit,
) {
    androidx.compose.ui.layout.Layout(content) { measurables, constraints ->
        val gapPx = gap.roundToPx()
        val natural = measurables.map { it.maxIntrinsicWidth(constraints.maxHeight) }
        val gaps = gapPx * (measurables.size - 1).coerceAtLeast(0)
        val available = if (constraints.hasBoundedWidth) constraints.maxWidth else natural.sum() + gaps
        val widths = HubHeaderWidthPolicy.allot(natural, available, gapPx, switcherCap.roundToPx())
        val placeables = measurables.mapIndexed { i, m ->
            m.measure(androidx.compose.ui.unit.Constraints(maxWidth = widths[i], maxHeight = constraints.maxHeight))
        }
        val width = (placeables.sumOf { it.width } + gaps).coerceAtMost(available)
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(width, height) {
            var x = 0
            placeables.forEach { p ->
                p.placeRelative(x, (height - p.height) / 2)
                x += p.width + gapPx
            }
        }
    }
}

// Modern home's rail metrics (ModernHomeRowsList/ModernHomeRows) — the hub mirrors them exactly.
private val HubRowStartPadding = 52.dp
private val HubRowTitleBottom = 14.dp
// Modern home's card-size derivation (ModernHomeContent): poster-size preference x catalog scale.
private const val HUB_PORTRAIT_CARD_SCALE = 0.84f * 1.08f
private const val HUB_LANDSCAPE_CARD_SCALE = 1.24f * 1.34f
private const val HUB_LANDSCAPE_CARD_ASPECT = 1.77f
private const val HUB_PLACEHOLDER_CARDS = 8
private const val HUB_SKELETON_ROWS = 3

/**
 * How many rows past the one that just composed get their items fetched early. Deliberately small:
 * category responses are large, so the win (rows arriving filled in) has to stay cheap. The hard
 * bounds live in XtreamHubViewModel, which caps concurrent fetches and drops prefetches once
 * enough are outstanding.
 */
private const val CATEGORY_PREFETCH_LOOKAHEAD = 3
