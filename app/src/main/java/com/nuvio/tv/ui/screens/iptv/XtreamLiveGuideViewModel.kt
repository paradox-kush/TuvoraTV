package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.stalker.runCatchingCancellable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.IptvClientFactory
import com.nuvio.tv.core.iptv.IptvImportProgress
import com.nuvio.tv.core.iptv.IptvLoadFailurePolicy
import com.nuvio.tv.core.iptv.LoadOutcome
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.LoadSurface
import com.nuvio.tv.core.iptv.IptvPanelGuard
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.XtreamItemRegistry
import com.nuvio.tv.core.iptv.XtreamKind
import com.nuvio.tv.core.iptv.XtreamLiveChannelIdentity
import com.nuvio.tv.core.iptv.XtreamLivePlaylist
import com.nuvio.tv.core.iptv.XtreamProgram
import com.nuvio.tv.core.iptv.XtreamResolvedItem
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LiveChannelRef
import com.nuvio.tv.data.local.XtreamLiveStore
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.playback.core.PlaybackProfileId
import com.nuvio.tv.playback.core.ProviderSelectionId
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** A category entry in the guide's left column. [special] marks the synthetic ones. */
enum class GuideSpecial { SEARCH, FAVORITES, RECENT, ALL, GROUP, ALL_FAVORITES }
/** [aliasOf]: B4, a "recent groups" copy of the group with that id (its own id keeps LazyColumn keys unique). */
data class GuideCategory(val id: String, val name: String, val special: GuideSpecial? = null, val aliasOf: String? = null)

/** One channel row in the guide. [categoryId] is null for synthetic rows (Favorites/Recent
 *  restores), which are never category-filtered. */
data class GuideChannel(
    val contentId: String,
    val name: String,
    val logo: String?,
    val streamUrl: String,
    val streamId: Int,
    val categoryId: String? = null,
    /** The panel's channel-level `tv_archive` flag — the ⟲ beside the channel name. */
    val hasArchive: Boolean = false,
    /** `tv_archive_duration` in days; 0 = the panel did not say (see XtreamCatchUp.isWithinWindow). */
    val catchUpDays: Int = 0,
    /** An M3U playlist's own catch-up settings for this channel; null on Xtream/Stalker and for channels without any. */
    val m3uCatchUp: com.nuvio.tv.core.iptv.M3uCatchUpInfo? = null,
    /** A Stalker channel: a replay is addressed by the portal's own programme id, so a programme without one has none. */
    val replayNeedsProgrammeId: Boolean = false,
    /** The channel's durable canon-v1 identity — the key the personalization overlay + D-pad toggle use. */
    val entityId: String = "",
    /** True when this channel is pinned in the personalization overlay — drives the guide's pin marker.
     *  Stamped by [displayChannels] from the overlay; synthetic Favorites/Recent rows stay false. */
    val pinned: Boolean = false,
    /** True on the (up to 4) channels "Pin all N" offers; they are listed first. Stamped by [displayChannels]. */
    val suggested: Boolean = false,
    /** The channel's guide id (tvg-id / epg_channel_id); F1 matches copies of one channel on it. */
    val guideId: String? = null,
    /**
     * F1: the other copies of this channel in this list ("BBC One FHD" beside "BBC One HD"), folded into this row by
     * [com.nuvio.tv.core.iptv.DuplicateChannelGrouping]. Still pickable from the channel panel's "Sources"; F2 fails
     * over to them.
     */
    val alternates: List<GuideChannel> = emptyList(),
    /**
     * F32: the row's index in the provider list [displayChannels] ordered — the key the Custom sort falls
     * back to when the channel has no manual position, so Move up/down can swap real sort keys.
     */
    val orderKey: Int = 0,
)

internal object GuideRapidZapPolicy {
    fun advance(currentIndex: Int, channelCount: Int, direction: com.nuvio.tv.playback.live.LiveZapDirection): Int {
        require(channelCount > 0)
        val delta = if (direction == com.nuvio.tv.playback.live.LiveZapDirection.NEXT) 1 else -1
        return Math.floorMod(currentIndex + delta, channelCount)
    }

    /**
     * B180 dropped press: the lineup index a zap press lands on. The aimed (focused) channel is the
     * origin; when it is not in the lineup (a focus on a cross-playlist favourite, or a row hidden
     * since) the PLAYING channel is, and only with neither does the press enter the lineup at its
     * near end. The old fallback was index 0 for every direction, so NEXT jumped to row 1 and
     * skipped row 0, and PREVIOUS stepped to the last row only by accident of floorMod.
     */
    fun target(
        lineupIds: List<String>,
        focusedId: String?,
        playingId: String?,
        direction: com.nuvio.tv.playback.live.LiveZapDirection,
    ): Int {
        require(lineupIds.isNotEmpty())
        val origin = focusedId?.let(lineupIds::indexOf)?.takeIf { it >= 0 }
            ?: playingId?.let(lineupIds::indexOf)?.takeIf { it >= 0 }
        return when {
            origin != null -> advance(origin, lineupIds.size, direction)
            direction == com.nuvio.tv.playback.live.LiveZapDirection.NEXT -> 0
            else -> lineupIds.lastIndex
        }
    }
}

/**
 * T4 (W2 device pass): the channels a zap (UP/DOWN, CH+/CH-, LAST, the fullscreen channel list) may
 * land on. A guide list is normally one playlist's, but F03's "All favorites" mixes every playlist's
 * favourites; walking it zapped into another playlist's channel, which this guide's playback lineup
 * does not hold. Zapping stays inside the playing playlist — the published lineup is that playlist's.
 */
internal object GuideZapLineupPolicy {
    fun <T> zappable(channels: List<T>, accountId: String?, contentIdOf: (T) -> String): List<T> {
        accountId ?: return channels
        val prefix = XtreamItemRegistry.accountPrefix(accountId)
        return channels.filter { contentIdOf(it).startsWith(prefix) }
    }
}

/** Programs for a channel: now/next plus the raw list feeding the guide's timeline cells. */
data class GuideEpg(
    val now: XtreamProgram?,
    val next: XtreamProgram?,
    val programmes: List<XtreamProgram> = emptyList(),
    /** [programmes] came from a windowed read of stored rows — see [GuideWindowRows.mergeNowNext]. */
    val storedWindow: Boolean = false,
)

/** Everything the player needs for one replay — see CatchUpPlaybackCoordinator. */
data class ReplayLaunch(
    val url: String,
    val contentId: String,
    val title: String,
    val programmeStartMs: Long,
    val programmeEndMs: Long,
    /** End of the window the link asks for (see CatchUpContinuationPolicy); the programme's end when it does not extend. */
    val windowEndMs: Long = programmeEndMs,
)

/** The guide's replay notices. */
internal object GuideReplayMessages {
    fun noRecording(title: String) = GuideReplayMessage.NoRecording(title).english()
    fun openFailed(title: String) = GuideReplayMessage.Failed(title).english()
}

internal fun XtreamAccount.isM3uPlaylist(): Boolean = sourceType == XtreamAccount.SOURCE_URL || sourceType == XtreamAccount.SOURCE_FILE

data class LiveGuideUiState(
    /** Account whose catalog identity all channel rows below are bound to. */
    val accountId: String? = null,
    /** F32/F3: the viewer's sort modes and quick filters (the synced overlay "sort" row). */
    val listPrefs: com.nuvio.tv.core.iptv.overlay.LiveListPrefs = com.nuvio.tv.core.iptv.overlay.LiveListPrefs.DEFAULT,
    /** F3: this playlist has a stored guide, so "Has guide" can be offered (false = unknown, never "none"). */
    val guideKnown: Boolean = false,
    val categories: List<GuideCategory> = emptyList(),
    val selectedCategoryId: String? = null,
    val channels: List<GuideChannel> = emptyList(),
    /** F01: the channel search the "Search" row shows results for (blank = not searched yet). */
    val searchQuery: String = "",
    val epg: Map<Int, GuideEpg> = emptyMap(),
    /**
     * UX331/UX337/UX359: stream ids whose guide the source ladder answered EMPTY (no row, no cell). The grid reads
     * them, with [epg], to tell "this playlist sent no guide" from "still asking". Reset with the guide's data.
     */
    val epgEmpty: Set<Int> = emptySet(),
    /** UX275: the focused channel's catch-up history fetch (bounded), and whose it is. */
    val historyLoad: LoadStatus = LoadStatus.Idle,
    val historyChannelId: String? = null,
    val focusedChannelId: String? = null,
    /** The category column's load (the playlist import for M3U/Stalker). Entered only through [BoundedLoad]. */
    val categoriesLoad: LoadStatus = LoadStatus.Idle,
    /** The selected category's channel-list load. Entered only through [BoundedLoad], so it always ends. */
    val channelsLoad: LoadStatus = LoadStatus.Idle,
    /** Channel-list (or category-column) load failure, rendered in place of the grid with Retry. */
    val error: String? = null,
    /** B11: [error] is the provider blocking us (a retry will not help), so Playlist settings leads. */
    val errorBlocked: Boolean = false,
    /** Non-playback action notice, currently used by catch-up availability. */
    val actionError: String? = null,
    /** The replay [actionError] can re-run (Retry); null when the notice has nothing to retry. */
    val replayRetry: GuideReplayRetry? = null,
    /** UX281: the structured form of [actionError] for a replay notice; the screen resolves it from the string table. */
    val replayMessage: GuideReplayMessage? = null,
    /** UX277: the replay open in flight (BoundedLoad on LIVE_RESOLVE); Idle when none. */
    val replayOpen: LoadStatus = LoadStatus.Idle,
    /**
     * Start of the visible two hours. Travels backward with LEFT past the window's edge; the minute
     * tick only rolls it forward while it is still anchored at live, so a viewer reading yesterday
     * is never yanked back to now.
     */
    val windowStartMs: Long = GuideTimeTravel.liveWindowStartMs(System.currentTimeMillis()),
    /**
     * Whether this playlist can build catch-up URLs at all (Xtream with credentials). False turns
     * every cell action back into plain live, so a Stalker or M3U playlist never shows a replay
     * badge it could not honour.
     */
    val catchUpSupported: Boolean = false,
    /** Set when a replay is ready to launch; the screen consumes it and navigates. */
    val replayLaunch: ReplayLaunch? = null,
    /** UX36/UX73: the confirmation (with Undo) for the hide just made; null when none is showing. */
    val hideNotice: GuideHideUndoPolicy.Notice? = null,
    /** F03: the confirmation (with Undo) for the favourite toggle just made. */
    val favoriteNotice: FavoriteNotice? = null,
    /** F03: an All-favorites channel of ANOTHER playlist was chosen — the host switches the guide to it. */
    val switchAccountRequest: String? = null,
    /** F2: the backup copy now playing after an automatic failover (its playlist is named on screen); null otherwise. */
    val playingBackup: com.nuvio.tv.core.iptv.SourceFailoverPolicy.Source? = null,
    /** F2: the copy the viewer picked when [playingBackup] took over; the backup's error shows on its row. */
    val backupFor: String? = null,
    /** F03: tune this channel once it is in the list (after such a switch). */
    val pendingTune: String? = null,
    /** The answer to "Add to Multiview" for the screen to say aloud; null when none is showing. */
    val multiviewNotice: com.nuvio.tv.core.multiview.QueueResult? = null,
    /** F61: the last "Recheck quality" outcome, shown as a passive notice. */
    val qualityNotice: String? = null,
) {
    val focusedChannel: GuideChannel? get() = channels.firstOrNull { it.contentId == focusedChannelId }
    val loadingChannels: Boolean get() = channelsLoad is LoadStatus.Loading
}

/** F03: "“X” added to / removed from Favorites", with Undo preserving its previous order. */
data class FavoriteNotice(
    val channel: GuideChannel,
    val added: Boolean,
    val previousSavedAt: Long? = null,
    val profileId: Int = 0,
)

/** Immutable authority carried by account-scoped guide work across suspension points. */
internal data class LiveGuideAccountCommitToken(
    val accountId: String,
    val generation: Long,
)

/**
 * Latest-account-wins fence. Cancellation keeps provider switches cheap; this token is the
 * correctness boundary when an HTTP or storage implementation returns after cancellation.
 */
internal class LiveGuideAccountCommitFence {
    private var accountId: String? = null
    private var generation = 0L

    fun activate(nextAccountId: String): LiveGuideAccountCommitToken {
        require(nextAccountId.isNotBlank()) { "Guide account id must not be blank" }
        if (accountId != nextAccountId) {
            check(generation < Long.MAX_VALUE) { "Guide account generation exhausted" }
            generation += 1
            accountId = nextAccountId
        }
        return LiveGuideAccountCommitToken(nextAccountId, generation)
    }

    fun capture(expectedAccountId: String): LiveGuideAccountCommitToken? =
        expectedAccountId.takeIf { it == accountId }
            ?.let { LiveGuideAccountCommitToken(it, generation) }

    fun accepts(token: LiveGuideAccountCommitToken): Boolean =
        token.accountId == accountId && token.generation == generation
}

/**
 * Drives the TiViMate-style Live TV guide: category column -> channel list with now/next EPG
 * -> clean live playback selected by stable channel identity. Channels register in the registry;
 * the separate guide playback owner resolves and controls live media.
 *
 * ponytail: EPG is fetched per focused/visible channel via get_short_epg (1 call each, cached).
 * Bulk xmltv is the upgrade path if per-channel calls ever feel slow.
 */
@HiltViewModel
class XtreamLiveGuideViewModel @Inject constructor(
    private val clientFactory: IptvClientFactory,
    private val registry: XtreamItemRegistry,
    private val liveStore: XtreamLiveStore,
    private val livePlaylist: XtreamLivePlaylist,
    private val profileManager: ProfileManager,
    private val libraryRepository: LibraryRepository,
    private val epgMirror: com.nuvio.tv.core.epg.EpgMirrorRepository,
    private val contentDb: com.nuvio.tv.core.iptv.content.IptvContentDb,
    private val catchUp: com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator,
    private val matchIndex: com.nuvio.tv.core.iptv.match.XtreamMatchIndex,
    private val xmltv: com.nuvio.tv.core.iptv.epg.XmltvClient,
    private val overlayRepository: com.nuvio.tv.core.iptv.overlay.IptvOverlayRepository,
    private val accountStore: com.nuvio.tv.data.local.XtreamAccountStore,
    /** On-device play counts and the suggestion's switch/snooze: what "Pin all N" is built from. */
    private val pinSuggestions: com.nuvio.tv.core.iptv.PinSuggestionStore,
    /** "Add to Multiview" fills this; the Multiview screen takes it. One instance app-wide (Hilt singleton). */
    private val multiviewQueue: com.nuvio.tv.core.multiview.MultiviewQueue = com.nuvio.tv.core.multiview.MultiviewQueue(),
    /** F61: learned channel quality badges; null in tests that do not care. */
    private val qualityStore: com.nuvio.tv.core.iptv.quality.StreamQualityBadgeStore? = null,
) : ViewModel() {

    /**
     * Historical guide for the FOCUSED channel only — `get_simple_data_table`, which is the one
     * endpoint that returns past programmes and therefore the one that makes "days back" real.
     * Deliberately not prefetched across channels (a full week per channel is how 2 MB becomes
     * 40 MB on a 192 MB heap), gated on the stored copy's age, and single-flighted so the focus
     * debounce, the timeline opening and a re-focus cannot become three requests.
     */
    private val historyFetcher = com.nuvio.tv.core.iptv.CatchUpEpgFetcher(
        fetchedAt = { playlistId, channelId -> contentDb.epgChannelFetchedAt(playlistId, channelId) },
        refill = { playlistId, channelId, catchUpDays, nowMs ->
            refillHistory(playlistId, channelId, catchUpDays, nowMs)
        },
    )

    private val _uiState = MutableStateFlow(LiveGuideUiState())
    val uiState: StateFlow<LiveGuideUiState> = _uiState.asStateFlow()

    // Personalization overlay: the last unfiltered channel list + account, so a hide/pin edit (D-pad or
    // synced from the web) re-applies live without a re-fetch. DECLARED BEFORE init on purpose:
    // viewModelScope dispatches on Dispatchers.Main.immediate and a StateFlow replays its current value
    // to a new collector INLINE, so the init-block overlay collector observes that first emission during
    // construction. If these were declared after init they'd still be JVM-null at that moment and
    // `lastRawChannels.isNotEmpty()` would NPE, killing the app the instant IPTV opens (the v1.6.0/1.6.1
    // "when I go to IPTV it just closes" crash).
    private var lastRawChannels: List<GuideChannel> = emptyList()
    private var lastOverlayAccountId: String? = null
    // Whether [lastRawChannels] is the default "All channels" view, which is capped at ALL_CAP AFTER the
    // overlay floats pins (GuideAllChannelsCapPolicy). Kept so an overlay change arriving via sync while
    // the guide is open re-applies through the same cap path. (Declared before init for the inline-emit
    // reason above; the collector only reads it once lastRawChannels is non-empty, so its default is safe.)
    private var lastAllChannelsView: Boolean = false
    // Same for the CATEGORY column: the raw provider categories + account, so a category reorder/hide/rename
    // from the website re-applies live. (Also declared before init, for the same inline-emit reason.)
    private var lastRawCategories: List<GuideCategory> = emptyList()
    private var lastCategoryAccountId: String? = null
    // Bumped by "Not now" / "Stop suggesting" so the shown list re-derives its suggestion (declared before init, as above).
    private val suggestionRevision = MutableStateFlow(0)
    // Caches so revisiting an account/category is instant (no spinner flash, no re-fetch). Declared before
    // init for the same inline-emit reason: the overlay collector's first emission clears the capped
    // "All channels" entries when the saved sort differs from the default, during construction
    // (TUVORA-ANDROID-TV-S: NPE on channelsCache.keys for anyone with a non-default channel sort).
    private val cacheCheckedAt = mutableMapOf<String, Long>()
    private val categoriesCache = mutableMapOf<String, List<GuideCategory>>()   // accountId -> RAW provider cats (overlay applied at display)
    private val channelsCache = mutableMapOf<String, List<GuideChannel>>()      // "accountId|categoryId"

    init {
        overlayRepository.ensureLoaded()
        overlayRepository.pull()
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                // F32/F3: the sort/filter choice re-derives the list too.
                overlayRepository.uiState.map { Triple(it.channels, it.categories, it.groups) to it.listPrefs }.distinctUntilChanged(),
                // A favourite added or removed changes who may be suggested; "Not now" / "Stop" bump the revision.
                libraryRepository.libraryItems.map { items -> items.filter { XtreamItemRegistry.isLiveContentId(it.id) }.map { it.id }.toSet() }.distinctUntilChanged(),
                suggestionRevision,
            ) { overlayParts, _, _ -> overlayParts }
                .collect { (_, prefs) ->
                if (prefs.channelSort != _uiState.value.listPrefs.channelSort) {
                    // The cached "All channels" list is CAPPED after sorting: a new sort must re-cap the full list.
                    channelsCache.keys.removeAll { it.endsWith("|$ALL_ID") }
                }
                _uiState.update { it.copy(listPrefs = prefs) }
                if (lastRawChannels.isNotEmpty()) {
                    val raw = lastRawChannels
                    val accountId = lastOverlayAccountId
                    val shown = quickFiltered(displayChannels(accountId, raw, lastAllChannelsView))
                    if (lastRawChannels === raw && lastOverlayAccountId == accountId) {
                        // UX168: a hide removes the focused row; aim the highlight at its neighbour now,
                        // or the notice-expiry restore has no row to request and the list picks one.
                        _uiState.update { st ->
                            st.copy(
                                channels = shown,
                                focusedChannelId = GuideFocusRestorePolicy.afterListChange(
                                    st.focusedChannelId, st.channels.map { it.contentId }, shown.map { it.contentId },
                                ),
                            )
                        }
                    }
                }
                // The overlay pull is async, so the category column is often built before the website's
                // edits land — re-apply the category overlay whenever the snapshot changes.
                val acc = account
                if (lastRawCategories.isNotEmpty() && acc != null && lastCategoryAccountId == acc.id) {
                    val full = withCategoryOverlay(lastCategoryAccountId, lastRawCategories)
                    _uiState.update { st -> st.copy(categories = filteredCategories(acc, full)) }
                }
                // Custom groups bypass the normal provider-order path. Rebuild an open group from
                // its already-loaded lineup when names, hides or membership change: no panel fetch.
                val group = _uiState.value.categories.firstOrNull {
                    it.id == _uiState.value.selectedCategoryId && it.special == GuideSpecial.GROUP
                }
                val token = acc?.let { accountCommitFence.capture(it.id) }
                if (acc != null && group != null && token != null && lineupPool?.first == acc.id) {
                    val raw = groupChannels(acc, group.id)
                    if (raw != null && isCurrentAccount(token) && _uiState.value.selectedCategoryId == group.id) {
                        publishChannels(acc, group, raw, token, preserveFocus = true)
                    }
                }
            }
        }
        // Warm the canonical-EPG mirror (12h TTL, no-op when fresh) — it backs the guide's
        // now/next whenever the panel's own EPG is missing.
        //
        // NOT on viewModelScope: the sync is minutes long and dies the moment the viewer leaves
        // the guide. Measured on an Onn (2026-08-18): it reached the match phase and was then
        // cancelled, twice, so the mirror downloaded nothing at all.
        epgMirror.warm()
        viewModelScope.launch {
            // Self-heal, event-driven (never a poll): the catalog the guide gave up waiting on landed.
            IptvImportProgress.completed.collect { onCatalogLanded(it) }
        }
        // If programmes land while this screen is still open, the "nothing for this channel"
        // verdicts taken before them are stale — retire them so rows can resolve.
        viewModelScope.launch {
            epgMirror.programmesCommitted.collect { onGuideDataCommitted(playlistId = null) }
        }
        // Same for the playlist's own XMLTV ingest (F4): a guide opened while it was still
        // downloading asked its rows, got "nothing stored", and must re-ask when the swap lands.
        viewModelScope.launch {
            xmltv.guideCommitted.collect { onGuideDataCommitted(playlistId = it) }
        }
    }

    /**
     * New guide data landed ([playlistId] null = mirror, any playlist): retire the stale "no guide"
     * verdicts and re-ask the focused row plus the visible rows that still show nothing — see
     * [GuideDataRefreshPolicy]. Without the re-ask an idle open guide stays on "No information".
     */
    private fun onGuideDataCommitted(playlistId: String?) {
        if (!GuideDataRefreshPolicy.appliesTo(playlistId, account?.id)) return
        epgAdmission.invalidate()
        epgRequested.clear()
        _uiState.update { it.copy(epgEmpty = emptySet()) }
        val state = _uiState.value
        val focused = state.channels.indexOfFirst { it.contentId == state.focusedChannelId }
        val ids = GuideDataRefreshPolicy.streamIdsToReask(
            focusedIndex = focused,
            streamIds = state.channels.map { it.streamId },
            hasProgramme = { state.epg[it]?.now != null },
        )
        ids.forEach(::ensureEpg)
        // A travelled window reads its cells from the store, which just changed under it.
        if (readsStoredWindow(state.windowStartMs)) publishVisibleWindows()
    }

    /** See [GuideWindowRows.readsStoredWindowOnFocus]; an M3U playlist's history is its stored XMLTV. */
    private fun readsStoredWindow(windowStartMs: Long): Boolean = GuideWindowRows.readsStoredWindowOnFocus(
        atLiveEdge = GuideTimeTravel.isAtLiveEdge(windowStartMs, System.currentTimeMillis()),
        historyFromStore = GuideWindowRows.historyFromStore(
            isM3u = account?.isM3uPlaylist() == true,
            isStalker = account?.sourceType == XtreamAccount.SOURCE_STALKER,
        ),
    )

    /** Live channel ids currently in the platform Library (drives the ★ + add/remove). */
    val favoriteLiveIds: StateFlow<Set<String>> = libraryRepository.libraryItems
        .map { items -> items.filter { XtreamItemRegistry.isLiveContentId(it.id) }.map { it.id }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    private var account: XtreamAccount? = null
    private val accountCommitFence = LiveGuideAccountCommitFence()
    private var categoriesJob: Job? = null
    private var channelsJob: Job? = null
    private var epgFocusJob: Job? = null
    /** The one history fetch in flight for this playlist, and the channel it is for ([ensureHistory]). */
    private var historyJob: Job? = null
    private var historyJobChannelId: String? = null
    /**
     * Per-playlist memory of a panel that refuses get_simple_data_table (3 failures → 10 min without asking).
     * PROCESS-wide, not per ViewModel: a per-guide copy gave a refusing panel three fresh failures every time the
     * guide opened. Internal for the test that a new guide sees the old one's refusals.
     */
    internal val historyRefusal: com.nuvio.tv.core.iptv.GuideHistoryRefusalPolicy =
        com.nuvio.tv.core.iptv.GuideHistoryRefusalPolicy.shared
    /** A category under focus is shown once focus rests on it, not on every row passed. */
    private val categorySettler = GuideCategorySettler(viewModelScope) { selectCategory(it) }
    /** The latest "rows follow the window" read; a newer travel step cancels the older one. */
    private var windowPublishJob: Job? = null
    private val epgRequested = mutableSetOf<Int>()

    /**
     * The one gate to this panel's EPG endpoint, and the memory of which channels are not worth
     * asking again yet — the TV counterparts of the mobile/desktop TileEpgQueue's two workers and
     * TileEpgAdmission's per-channel cooldown, so every platform is polite in the same way.
     */
    private val epgFetchGate = kotlinx.coroutines.sync.Semaphore(EPG_FETCH_PERMITS)
    private val epgAdmission = com.nuvio.tv.core.iptv.TileEpgAdmission()

    init {
        viewModelScope.launch {
            var seen = emptyMap<com.nuvio.tv.core.iptv.IptvCatalogKey, Long>()
            com.nuvio.tv.core.iptv.IptvCatalogChanges.state.collect { revisions ->
                revisions.forEach { (key, revision) ->
                    val id = key.accountId
                    if (seen[key] != revision && (key.kind == null || key.kind == "LIVE")) {
                        categoriesCache.remove(id)
                        channelsCache.keys.removeAll { it.startsWith("$id|") }
                        account?.takeIf { it.id == id }?.let { acc ->
                            channelsJob?.cancel()
                            val token = accountCommitFence.activate(id)
                            loadCategoryColumn(acc, token)
                        }
                    }
                }
                seen = revisions
            }
        }
    }
    // B120: catalog twins of Favourites/Recent rows (content id -> real row; a handful, not the catalog),
    // and the accounts whose lineup was already fetched once to find them.
    private val syntheticTwins = HashMap<String, GuideChannel>()
    private val syntheticLineupTried = HashSet<String>()

    /**
     * Turns the raw provider channel list into what the user sees: the personalization overlay
     * (hidden dropped, pinned/reordered, renamed) applied via the shared policy. Degrades to
     * [channels] on any error — the overlay is optional and must never crash the guide.
     *
     * [isAllView] is the default "All channels" tab, which is capped at [ALL_CAP]. There the overlay
     * MUST be applied to the FULL list BEFORE the cap (GuideAllChannelsCapPolicy) — capping first
     * dropped a channel pinned past the cap before its pin could float it (the "web pin never shows
     * on TV" bug). Every other tab (a single category, Favorites, Recent) is uncapped.
     *
     * The raw list + account + view flag are remembered so an overlay change (a D-pad edit, or a web
     * edit arriving via sync while the guide is open) re-applies through here without a re-fetch —
     * including re-floating a beyond-cap pin, because the FULL pre-cap list is what is kept here.
     */
    /**
     * F1: [displayChannelsUngrouped], then copies of one channel collapse into the first copy's row (the focused channel
     * leads its group). After the overlay and the cap, so hidden copies stay hidden and the viewer's order decides
     * where the entry sits.
     */
    private suspend fun displayChannels(accountId: String?, channels: List<GuideChannel>, isAllView: Boolean): List<GuideChannel> {
        val shown = displayChannelsUngrouped(accountId, channels, isAllView)
        val preferred = _uiState.value.focusedChannelId
        return withContext(Dispatchers.Default) { groupDuplicateRows(shown, preferred) }
    }

    private suspend fun displayChannelsUngrouped(accountId: String?, channels: List<GuideChannel>, isAllView: Boolean): List<GuideChannel> {
        lastRawChannels = channels; lastOverlayAccountId = accountId; lastAllChannelsView = isAllView
        // F10: cleaned names when the user opted in for this playlist — before the overlay, so an
        // explicit rename still wins. The raw list above stays raw (identity is computed from it).
        val cleanFor = account?.takeIf { it.id == accountId && it.cleanChannelNames }
        val overlaySnapshot = overlayRepository.uiState.value
        val categorySnapshot = categoriesCache[accountId].orEmpty()
        return withContext(Dispatchers.Default) {
            @Suppress("NAME_SHADOWING")
            val channels = if (cleanFor == null) channels else channels.map { it.copy(name = cleanFor.displayChannelName(it.name)) }
            try {
                val overlay = overlaySnapshot.channels
                // F32: the viewer's channel sort (Custom with no edits is provider order).
                val sort = overlaySnapshot.listPrefs.channelSort
                val displayed = if (isAllView) {
                    // B65: "All channels" also drops the channels of a category hidden on the website or
                    // on this TV, as the category column already drops the category itself. (Categories
                    // switched off in the playlist's settings were filtered when the list was fetched.)
                    val hiddenIds = if (accountId == null) emptySet() else com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.hiddenCategoryIds(
                        playlistId = accountId,
                        contentType = XtreamAccount.TYPE_LIVE,
                        categories = categorySnapshot.map { com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.NamedCategory(it.id, it.name) },
                        overlay = overlaySnapshot.categories,
                    )
                    val visible = com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.guideChannels(
                        channels, hiddenIds, allowedBySelection = { true }, categoryOf = { it.categoryId },
                    )
                    val capped = com.nuvio.tv.core.iptv.GuideAllChannelsCapPolicy.capped(
                        channels = visible.mapIndexed { i, c -> c.copy(orderKey = i) },
                        overlay = overlay,
                        cap = ALL_CAP,
                        entityId = { it.entityId },
                        withName = { row, newName -> row.copy(name = newName) },
                        sort = sort,
                        nameOf = { it.name },
                    )
                    // "Pin all N": the channels the viewer keeps coming back to are listed first. Chosen from the
                    // whole visible catalogue (not the capped one) so a rarely-scrolled-to channel can still qualify.
                    val suggested = suggestedChannels(visible, overlay)
                    val cappedById = capped.associateBy { it.contentId }
                    com.nuvio.tv.core.iptv.PinSuggestionPolicy.listedFirst(
                        rows = capped.map { if (it.suggested) it.copy(suggested = false) else it },
                        suggested = suggested.map { row -> (cappedById[row.contentId] ?: row).copy(suggested = true) },
                        idOf = { it.contentId },
                    )
                } else if (overlay.isEmpty() && sort != com.nuvio.tv.core.iptv.overlay.ChannelSortMode.ALPHABETICAL) {
                    channels.mapIndexed { i, c -> c.copy(orderKey = i) }
                } else {
                    val tagged = channels.mapIndexed { i, c -> com.nuvio.tv.core.iptv.overlay.IptvChannelOverlayPolicy.Tagged(c.entityId, i, c.copy(orderKey = i)) }
                    com.nuvio.tv.core.iptv.overlay.IptvChannelOverlayPolicy.displayed(
                        tagged, overlay, honorOrder = true, withName = { row, newName -> row.copy(name = newName) },
                        sort = sort, nameOf = { it.name },
                    )
                }
                // Stamp the visible pin marker's source onto each displayed row (pure; a row without an
                // entity id — the synthetic Favorites/Recent rows — stays pinned=false).
                com.nuvio.tv.core.iptv.overlay.IptvChannelOverlayPolicy.withPinned(
                    displayed, overlay, entityId = { it.entityId }, setPinned = { row, pinned -> row.copy(pinned = pinned) },
                )
            } catch (e: Throwable) {
                android.util.Log.w("IptvOverlay", "displayChannels failed: ${e.message}", e)
                channels
            }
        }
    }

    /**
     * The channels to offer in the "Pin all N" line, best first (empty = no line). Reads only the device's own play
     * counts; nothing is fetched. Degrades to none on any error: a suggestion must never break the guide.
     */
    private suspend fun suggestedChannels(
        visible: List<GuideChannel>,
        overlay: Map<String, com.nuvio.tv.core.iptv.overlay.ChannelOverlay>,
    ): List<GuideChannel> {
        try {
            val snapshot = pinSuggestions.snapshot()
            if (snapshot.plays.isEmpty()) return emptyList()
            val played = visible.filter { it.contentId in snapshot.plays && it.entityId.isNotBlank() }
            if (played.isEmpty()) return emptyList()
            val favourites = libraryRepository.libraryItems.first()
                .filter { XtreamItemRegistry.isLiveContentId(it.id) }.map { it.id }.toSet()
            // Hidden and already-pinned channels are not offered either.
            val excluded = favourites + played.filter { overlay[it.entityId]?.let { o -> o.hidden || o.pinned } == true }.map { it.contentId }
            val byId = played.associateBy { it.contentId }
            val ids = com.nuvio.tv.core.iptv.PinSuggestionPolicy.suggest(
                plays = snapshot.plays.filterKeys { it in byId },
                excluded = excluded,
                prefs = snapshot.prefs,
                nowMs = System.currentTimeMillis(),
            )
            return ids.mapNotNull { byId[it] }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("PinSuggestion", "suggestion skipped: ${e.javaClass.simpleName}")
            return emptyList()
        }
    }

    /** "Pin all N": pins the listed suggestion through the overlay's existing channel pin (the one the website sets). */
    fun pinSuggested() {
        val targets = _uiState.value.channels.filter { it.suggested }.map {
            com.nuvio.tv.core.iptv.PinSuggestionActions.Target(
                entityId = it.entityId,
                playlistId = XtreamItemRegistry.parseId(it.contentId)?.accountId ?: lastOverlayAccountId,
            )
        }
        com.nuvio.tv.core.iptv.PinSuggestionActions.pinAll(targets) { batch ->
            overlayRepository.setChannelsPinned(batch.map { it.entityId to it.playlistId }, pinned = true)
        }
    }

    /** "Unpin" in the channel options: undoes a pin (from "Pin all" or set elsewhere). */
    fun unpinChannel(channel: GuideChannel) {
        if (channel.entityId.isBlank()) return
        val playlistId = XtreamItemRegistry.parseId(channel.contentId)?.accountId ?: lastOverlayAccountId
        overlayRepository.setChannelPinned(channel.entityId, playlistId, false)
    }

    /** "Not now" on the line: hide it for 14 days. */
    fun snoozePinSuggestion() {
        viewModelScope.launch { pinSuggestions.snooze(); suggestionRevision.update { it + 1 } }
    }

    /** "Stop suggesting" on the line: off until the viewer turns it back on in IPTV settings. */
    fun stopPinSuggestions() {
        viewModelScope.launch { pinSuggestions.setEnabled(false); suggestionRevision.update { it + 1 } }
    }

    /** Provider categories reordered / hidden / renamed by the CATEGORY overlay (the website's edits),
     *  with the synthetic Favorites/Recent/All rows kept on top. This is the layer TV was missing — the
     *  data + policy shipped but nothing applied them, so TV showed provider order regardless. Custom
     *  groups aren't surfaced on TV yet (they need member-channel loading — a follow-up), hence
     *  customGroups = emptyList(). Degrades to provider order on any error; never crashes. */
    private fun withCategoryOverlay(accountId: String?, rawCats: List<GuideCategory>): List<GuideCategory> {
        lastRawCategories = rawCats; lastCategoryAccountId = accountId
        val specials = listOf(
            GuideCategory(SEARCH_ID, "Search", GuideSpecial.SEARCH),
            // F03 (owner 2026-10-04): the favourites of EVERY playlist, in the synced order.
            GuideCategory(ALL_FAVORITES_ID, "All favorites", GuideSpecial.ALL_FAVORITES),
            GuideCategory("__fav", "Favorites", GuideSpecial.FAVORITES),
            GuideCategory("__recent", "Recent", GuideSpecial.RECENT),
            GuideCategory(ALL_ID, "All channels", GuideSpecial.ALL),
        )
        return try {
            val overlay = overlayRepository.uiState.value.categories
            // F02: custom groups (made on the website) list as rows above the provider categories.
            val groups = if (accountId == null) emptyList() else com.nuvio.tv.core.iptv.overlay.IptvCustomGroupPolicy.groupsFor(
                accountId, XtreamAccount.TYPE_LIVE, overlayRepository.uiState.value.groups,
            )
            // F32: the viewer's category sort (Custom with no edits is provider order).
            val sort = overlayRepository.uiState.value.listPrefs.categorySort
            if ((overlay.isEmpty() && groups.isEmpty() && sort != com.nuvio.tv.core.iptv.overlay.ChannelSortMode.ALPHABETICAL) || accountId == null) return specials + rawCats
            val tagged = rawCats.mapIndexed { i, c ->
                com.nuvio.tv.core.iptv.overlay.IptvCategoryOverlayPolicy.TaggedCategory(
                    key = com.nuvio.tv.core.iptv.identity.IptvIdentity.categoryKey(accountId, "live", c.name),
                    providerIndex = i, id = c.id, name = c.name,
                )
            }
            specials + com.nuvio.tv.core.iptv.overlay.IptvCategoryOverlayPolicy
                .displayed(tagged, overlay, customGroups = groups, sort = sort)
                .map {
                    if (it.custom) GuideCategory(com.nuvio.tv.core.iptv.overlay.IptvCustomGroupPolicy.rowId(it.id), it.name, GuideSpecial.GROUP)
                    else GuideCategory(it.id, it.name)
                }
        } catch (e: Throwable) {
            android.util.Log.w("IptvOverlay", "withCategoryOverlay failed: ${e.message}", e)
            specials + rawCats
        }
    }

    /** The whole lineup (category settings applied) that Search and custom groups read; null until needed. */
    private var lineupPool: Pair<String, List<GuideChannel>>? = null

    private suspend fun lineupFor(acc: XtreamAccount): List<GuideChannel>? =
        lineupPool?.takeIf { it.first == acc.id }?.second
            ?: retryOnce { fetchChannels(acc, null) }
                ?.filter { acc.allowsCategory(XtreamAccount.TYPE_LIVE, it.categoryId) }
                ?.also { lineupPool = acc.id to it }

    /** F02: a custom group's channels, in the group's order, without hidden ones. Null = lineup failed. */
    private suspend fun groupChannels(acc: XtreamAccount, rowId: String): List<GuideChannel>? {
        val groupId = com.nuvio.tv.core.iptv.overlay.IptvCustomGroupPolicy.groupIdOf(rowId) ?: return emptyList()
        val overlay = overlayRepository.uiState.value
        val group = overlay.groups.firstOrNull { it.id == groupId } ?: return emptyList()
        val pool = lineupFor(acc) ?: return null
        return withContext(Dispatchers.Default) {
            com.nuvio.tv.core.iptv.overlay.IptvCustomGroupPolicy.members(group, pool.associateBy { it.entityId }, overlay.channels)
        }
    }

    /** B11: the group shown before a search, for "Clear search". */
    private var categoryBeforeSearch: String? = null

    /** B11: "Browse All channels" from an empty Favorites or Recent view. */
    fun showAllChannels() {
        val all = _uiState.value.categories.firstOrNull { it.special == GuideSpecial.ALL }?.id ?: return
        selectCategory(all)
    }

    /** B11: "Clear search": drop the query and go back to the group shown before it (else All channels). */
    fun clearSearch() {
        val back = categoryBeforeSearch?.takeIf { id -> _uiState.value.categories.any { it.id == id } }
            ?: _uiState.value.categories.firstOrNull { it.special == GuideSpecial.ALL }?.id
        _uiState.update { it.copy(searchQuery = "") }
        selectCategory(back)
    }

    /** F01: run [query] on the Search row (OK on "Search" opens the keyboard; submitting lands here). */
    fun searchChannels(query: String) {
        val acc = account ?: return
        val token = accountCommitFence.capture(acc.id) ?: return
        _uiState.value.selectedCategoryId?.takeIf { it != SEARCH_ID }?.let { categoryBeforeSearch = it }
        _uiState.update { it.copy(searchQuery = query.trim(), selectedCategoryId = SEARCH_ID, channels = emptyList()) }
        selectCategoryFor(acc, SEARCH_ID, force = false, token = token)
    }

    /**
     * Ranked matches for the current query from the whole lineup, without the channels the viewer hid
     * or those in a hidden group (F01). Blank query = nothing yet. Null = the lineup failed to load.
     */
    private suspend fun searchResults(acc: XtreamAccount, query: String = _uiState.value.searchQuery): List<GuideChannel>? {
        if (query.isBlank()) return emptyList()
        val pool = lineupFor(acc) ?: return null
        return withContext(Dispatchers.Default) {
            val overlay = overlayRepository.uiState.value
            val hiddenIds = com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.hiddenCategoryIds(
                playlistId = acc.id,
                contentType = XtreamAccount.TYPE_LIVE,
                categories = categoriesCache[acc.id].orEmpty().map { com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.NamedCategory(it.id, it.name) },
                overlay = overlay.categories,
            )
            com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.visibleHits(
                com.nuvio.tv.core.iptv.IptvChannelSearchPolicy.search(pool, query) { it.name },
                hiddenIds, overlay.channels, categoryOf = { it.categoryId }, entityOf = { it.entityId },
            ).take(SEARCH_CAP)
        }
    }

    private val _searchChannelCount = MutableStateFlow<Int?>(null)
    /** F5: how many channels the search box's text matches (null while unknown) — the "Channels (n)" tab. */
    val searchChannelCount: StateFlow<Int?> = _searchChannelCount.asStateFlow()
    private var channelCountJob: Job? = null

    /**
     * F5: the guide's search box text changed. Counts the channel matches and runs the programme search, both
     * debounced; the channel list itself changes only when the viewer asks for it ([searchChannels]).
     */
    fun onSearchText(query: String) {
        showSearch.onQuery(query)
        channelCountJob?.cancel()
        if (query.isBlank()) { _searchChannelCount.value = null; return }
        channelCountJob = viewModelScope.launch {
            delay(GuideShowSearchController.DEBOUNCE_MS)
            val acc = account ?: return@launch
            _searchChannelCount.value = runCatchingCancellable { searchResults(acc, query.trim())?.size }.getOrNull()
        }
    }

    /** F5: the search box closed. */
    fun onSearchClosed() {
        channelCountJob?.cancel()
        _searchChannelCount.value = null
        showSearch.clear()
    }

    /** F5: the guide channels the last programme search mapped airings to, by content id (Replay / Record need them). */
    @Volatile private var showSearchChannels: Map<String, GuideChannel> = emptyMap()

    /**
     * F5 "Shows in the guide": the search box also searches the stored guide for programmes. Debounced, bounded
     * (BoundedLoad GUIDE_SEARCH), and run only on a typed query or Retry — never on a timer.
     */
    val showSearch = GuideShowSearchController(viewModelScope, { q -> searchGuideProgrammes(q) })

    /** F5: the airing's channel as a guide row (the whole lineup, not only the shown category); null if it left. */
    fun showSearchChannel(contentId: String): GuideChannel? = showSearchChannels[contentId]

    /**
     * Every stored airing whose title matches [query] on this playlist's lineup (hidden channels and hidden groups
     * left out, as the channel search does), grouped by show — see [com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy].
     * Local reads only, with the guide's own key ladder: the channel's catch-up table (`sid:<id>`), the XMLTV lane
     * ([com.nuvio.tv.core.iptv.epg.XmltvClient.guideKeysBySid]) and a Stalker portal's bulk guide (keyed by its
     * channel id). Throws when the store or the lineup cannot be read: the screen shows Failed with Retry, never
     * "nothing in the guide".
     */
    private suspend fun searchGuideProgrammes(query: String): List<com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.Group> {
        val acc = account ?: return emptyList()
        val tokens = com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.queryTokens(query)
        if (tokens.isEmpty()) return emptyList()
        val pool = lineupFor(acc) ?: error("lineup unavailable")
        val catchUpSupported = _uiState.value.catchUpSupported
        return withContext(Dispatchers.Default) {
            val overlay = overlayRepository.uiState.value
            val hiddenIds = com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.hiddenCategoryIds(
                playlistId = acc.id,
                contentType = XtreamAccount.TYPE_LIVE,
                categories = categoriesCache[acc.id].orEmpty().map { com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.NamedCategory(it.id, it.name) },
                overlay = overlay.categories,
            )
            val channels = com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy.visibleHits(
                pool, hiddenIds, overlay.channels, categoryOf = { it.categoryId }, entityOf = { it.entityId },
            )
            showSearchChannels = channels.associateBy { it.contentId }
            val mainPartition = acc.id
            val xmltvPartition = xmltv.partitionOf(acc)
            val guideKeys = xmltv.guideKeysBySid(acc)
            // Keys are "<partition>|<channel_id>" so a numeric XMLTV id can never collide with a Stalker sid row.
            fun k(partition: String, channelId: String) = "$partition|$channelId"
            val byKey = HashMap<String, MutableList<com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.Channel>>()
            for (ch in channels) {
                if (ch.streamId <= 0) continue
                val c = com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.Channel(
                    contentId = ch.contentId,
                    name = ch.name,
                    logo = ch.logo,
                    // A playlist that cannot build a catch-up link never offers Replay (the guide cell's own rule).
                    hasArchive = ch.hasArchive && catchUpSupported,
                    catchUpDays = ch.catchUpDays,
                    replayNeedsProgrammeId = ch.replayNeedsProgrammeId,
                )
                byKey.getOrPut(k(mainPartition, epgChannelKey(ch.streamId))) { ArrayList() }.add(c)
                guideKeys[ch.streamId]?.let { byKey.getOrPut(k(xmltvPartition, it)) { ArrayList() }.add(c) }
                if (acc.sourceType == XtreamAccount.SOURCE_STALKER) {
                    byKey.getOrPut(k(mainPartition, ch.streamId.toString())) { ArrayList() }.add(c)
                }
            }
            val window = com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.searchWindow(
                System.currentTimeMillis(), channels.maxOfOrNull { it.catchUpDays } ?: 0,
            )
            val hits = listOf(mainPartition, xmltvPartition).distinct().flatMap { partition ->
                contentDb.epgTitleSearch(partition, tokens, window.first, window.last, com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.STORE_LIMIT)
                    .map { com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.Hit(k(partition, it.channelId), it.title, it.startMs, it.endMs, it.hasArchive && catchUpSupported, it.programmeId) }
            }
            com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy.search(
                query, hits, byKey, System.currentTimeMillis(),
                canRecord = recordsLive, canRemind = true,
            )
        }
    }

    /** F5: whether a future airing can be recorded on this device (Android TV records live: always true here). */
    @Volatile var recordsLive: Boolean = true

    /**
     * F02: hide a provider category from the TV (MENU on the category column, confirmed first). Keyed on
     * the provider's own name from the raw cache, never a renamed label; synced like a website hide.
     * If it was the selected category the guide falls back to "All channels".
     */
    fun hideCategory(category: GuideCategory) {
        if (category.special != null) return
        val acc = account ?: return
        val raw = categoriesCache[acc.id]?.firstOrNull { it.id == category.id } ?: return
        val target = GuideHideUndoPolicy.Target.Group(
            playlistId = acc.id,
            contentType = XtreamAccount.TYPE_LIVE,
            categoryKey = com.nuvio.tv.core.iptv.identity.IptvIdentity.categoryKey(acc.id, XtreamAccount.TYPE_LIVE, raw.name),
        )
        // UX73: confirmed with a notice naming where to unhide it, with Undo. The label is the one the
        // viewer saw (a renamed group keeps its new name), the key the provider's own name.
        val notice = GuideHideUndoPolicy.onGroupHidden(target, name = category.name, playlistName = acc.name.takeIf { it.isNotBlank() })
        applyHideWrite(GuideHideUndoPolicy.hideWrite(notice))
        _uiState.update { it.copy(hideNotice = notice) }
        if (_uiState.value.selectedCategoryId == category.id) selectCategory(ALL_ID)
    }

    /**
     * UX36/UX73: MENU on the fullscreen channel hides it — an explicit hide (it used to toggle, so a
     * second press or an already-hidden channel silently un-hid it) confirmed with a notice + Undo.
     * Writes the overlay (local + synced to the web/other devices). No-op on a row with no identity.
     */
    fun hideChannel(channel: GuideChannel) {
        val playlistId = com.nuvio.tv.core.iptv.XtreamItemRegistry.parseId(channel.contentId)?.accountId ?: lastOverlayAccountId
        val notice = GuideHideUndoPolicy.onChannelMenu(
            entityId = channel.entityId,
            playlistId = playlistId,
            alreadyHidden = overlayRepository.uiState.value.channels[channel.entityId]?.hidden == true,
            name = channel.name,
            playlistName = GuideHideUndoPolicy.playlistName(playlistId, account?.id, account?.name),
        ) ?: return
        applyHideWrite(GuideHideUndoPolicy.hideWrite(notice))
        _uiState.update { it.copy(hideNotice = notice) }
    }

    /** Undo on the hide notice: the same channel or group back to shown, through the same store. */
    fun undoHide() {
        val notice = _uiState.value.hideNotice ?: return
        applyHideWrite(GuideHideUndoPolicy.undoWrite(notice))
        _uiState.update { it.copy(hideNotice = null) }
    }

    /** The notice timed out or the viewer moved on; the hide stands. */
    fun dismissHideNotice(notice: GuideHideUndoPolicy.Notice) {
        _uiState.update { if (it.hideNotice == notice) it.copy(hideNotice = null) else it }
    }

    private fun applyHideWrite(write: GuideHideUndoPolicy.Write) {
        when (val t = write.target) {
            is GuideHideUndoPolicy.Target.Channel ->
                overlayRepository.setChannelHidden(t.entityId, t.playlistId, hidden = write.hidden)
            is GuideHideUndoPolicy.Target.Group ->
                overlayRepository.setCategoryHidden(t.playlistId, t.contentType, t.categoryKey, hidden = write.hidden)
        }
    }

    /** Called by the screen when the hub's selected account changes (or its options change —
     *  category selections filter the guide's category column at display time). */
    fun setAccount(acc: XtreamAccount) {
        val expired = com.nuvio.tv.core.iptv.IptvCatalogFreshness.stale(cacheCheckedAt[acc.id], acc.autoRefreshHours, System.currentTimeMillis())
        if (acc == account && !expired) return
        if (expired) {
            categoriesCache.remove(acc.id)
            channelsCache.keys.removeAll { it.startsWith("${acc.id}|") }
            cacheCheckedAt[acc.id] = System.currentTimeMillis()
        }
        val sameAccount = acc.id == account?.id && !expired
        val accountToken = accountCommitFence.activate(acc.id)
        if (!sameAccount) {
            // Provider work is allowed to ignore coroutine cancellation at an HTTP/storage
            // boundary. Cancel eagerly for the cheap path, then fence every later commit with the
            // captured account generation so an old provider can never repaint or republish the
            // new provider's guide.
            categoriesJob?.cancel()
            categoriesJob = null
            channelsJob?.cancel()
            channelsJob = null
            epgFocusJob?.cancel()
            epgFocusJob = null
            historyJob?.cancel()
            historyJob = null
            historyJobChannelId = null
            categorySettler.cancel()
        }
        account = acc
        // Warm this account's OWN whole guide (xmltv.php), so the store rung has something to serve
        // and the per-channel asks stop. On the ingest's own scope — never this ViewModel's, which
        // is the mistake that cost the mirror 76 seconds of work per visit.
        xmltv.warm(acc)
        // Stalker warms its lineup + the ONE bulk get_epg_info here (Xtream/M3U guide warming is the
        // xmltv line above). Runs on the client's OWN scope, so now/next is ready as the user scrolls
        // instead of only after they settle on a channel — see StalkerClient.warm.
        clientFactory.clientFor(acc).warm(acc)
        if (sameAccount) {
            // Option-only change: re-filter the cached category column, keep everything else.
            categoriesCache[acc.id]?.let { rawCats ->
                val full = withCategoryOverlay(acc.id, rawCats)
                val visible = filteredCategories(acc, full)
                _uiState.update { it.copy(categories = visible) }
                // "All channels" was fetched+filtered under the OLD selections — rebuild it.
                channelsCache.remove("${acc.id}|$ALL_ID")
                val selectedId = _uiState.value.selectedCategoryId
                if (visible.none { it.id == selectedId }) {
                    // The selected category just got deselected: fall back to "All channels".
                    selectCategoryFor(
                        acc = acc,
                        categoryId = visible.firstOrNull { c -> c.special == GuideSpecial.ALL }?.id
                            ?: visible.firstOrNull()?.id,
                        force = false,
                        token = accountToken,
                    )
                } else if (selectedId == ALL_ID) {
                    // Still on "All channels": refresh the displayed list under the new selections.
                    selectCategoryFor(acc, selectedId, force = true, token = accountToken)
                }
            }
            return
        }
        epgRequested.clear()
        clearTravel()
        _uiState.update {
            it.copy(
                accountId = acc.id,
                categories = emptyList(),
                selectedCategoryId = null,
                channels = emptyList(),
                epg = emptyMap(),
                epgEmpty = emptySet(),
                historyLoad = LoadStatus.Idle,
                historyChannelId = null,
                focusedChannelId = null,
                categoriesLoad = LoadStatus.Idle,
                channelsLoad = LoadStatus.Idle,
                error = null,
                actionError = null,
                catchUpSupported = catchUp.supports(acc) || acc.isM3uPlaylist() || catchUp.supportsStalkerArchive(acc),
                windowStartMs = GuideTimeTravel.liveWindowStartMs(System.currentTimeMillis()),
            )
        }
        // Cache hit: show the category column immediately without re-fetching. The cache keeps the RAW
        // provider list; the overlay + category selections apply at display time.
        categoriesCache[acc.id]?.let { rawCats ->
            val full = withCategoryOverlay(acc.id, rawCats)
            val visible = filteredCategories(acc, full)
            _uiState.update { it.copy(categories = visible, categoriesLoad = LoadStatus.Loaded) }
            selectCategoryFor(
                acc = acc,
                categoryId = defaultCategoryId(visible),
                force = false,
                token = accountToken,
            )
            return
        }
        loadGuideCoverage(acc)
        loadCategoryColumn(acc, accountToken)
    }

    // ---- F32 / F3: sort modes + quick filters -------------------------------------------------------

    /** Content ids with stored listings that have not ended; null = no stored guide (Has guide not offered). */
    @Volatile private var guideCovered: Set<String>? = null

    private fun loadGuideCoverage(acc: XtreamAccount) {
        guideCovered = null
        _uiState.update { it.copy(guideKnown = false) }
        viewModelScope.launch {
            val covered = try {
                val listed = contentDb.epgKeysWithListings(xmltv.partitionOf(acc), System.currentTimeMillis())
                if (listed.isEmpty()) null
                else xmltv.guideKeysBySid(acc).filterValues { it in listed }.keys.mapTo(HashSet()) { XtreamItemRegistry.liveId(acc.id, it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null // unreadable = unknown: the filter is simply not offered, the list is never emptied
            }
            if (account?.id != acc.id) return@launch
            guideCovered = covered
            _uiState.update { it.copy(guideKnown = covered != null) }
            if (com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter.HAS_GUIDE in _uiState.value.listPrefs.filters) reloadSelected()
        }
    }

    /** The active quick filters applied to a provider/All list. Favourites are the library's live items. */
    private suspend fun quickFiltered(channels: List<GuideChannel>): List<GuideChannel> {
        val prefs = overlayRepository.uiState.value.listPrefs
        if (prefs.filters.isEmpty()) return channels
        val covered = guideCovered
        val favourites = if (com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter.FAVOURITES in prefs.filters) {
            libraryRepository.libraryItems.first().filter { XtreamItemRegistry.isLiveContentId(it.id) }.mapTo(HashSet()) { it.id }
        } else emptySet()
        return com.nuvio.tv.core.iptv.overlay.ChannelOrderPolicy.filter(
            channels, prefs.filters,
            isFavourite = { it.contentId in favourites },
            hasGuide = { covered?.contains(it.contentId) == true },
            hasCatchUp = { it.hasArchive },
            guideKnown = covered != null,
        )
    }

    /** The filters the Sort & filter panel offers for this playlist. */
    fun offeredFilters(): List<com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter> =
        com.nuvio.tv.core.iptv.overlay.ChannelOrderPolicy.offeredFilters(_uiState.value.guideKnown, anyCatchUp = _uiState.value.catchUpSupported)

    /** The filters actually narrowing the list now (their tags show above it). */
    fun activeFilters(): List<com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter> =
        com.nuvio.tv.core.iptv.overlay.ChannelOrderPolicy.activeFilters(_uiState.value.listPrefs.filters, _uiState.value.guideKnown)

    fun setChannelSort(mode: com.nuvio.tv.core.iptv.overlay.ChannelSortMode) = overlayRepository.setChannelSort(mode)
    fun setCategorySort(mode: com.nuvio.tv.core.iptv.overlay.ChannelSortMode) = overlayRepository.setCategorySort(mode)
    fun toggleQuickFilter(filter: com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter) = overlayRepository.toggleQuickFilter(filter)
    fun clearQuickFilters() = overlayRepository.clearQuickFilters()

    /** F32: with the Custom sort, an unpinned channel in All channels or a provider category moves one step. */
    private fun customMoveWrites(channel: GuideChannel, delta: Int): Map<String, Int> {
        val state = _uiState.value
        if (state.listPrefs.channelSort != com.nuvio.tv.core.iptv.overlay.ChannelSortMode.CUSTOM) return emptyMap()
        val special = state.categories.firstOrNull { it.id == state.selectedCategoryId }?.special
        if (special != null && special != GuideSpecial.ALL) return emptyMap()
        val overlay = overlayRepository.uiState.value.channels
        val slots = state.channels.map { ch ->
            com.nuvio.tv.core.iptv.overlay.ChannelOrderPolicy.Slot(ch.entityId, overlay[ch.entityId]?.position ?: ch.orderKey, pinned = ch.pinned)
        }
        return com.nuvio.tv.core.iptv.overlay.ChannelOrderPolicy.customMove(slots, channel.entityId, delta)
    }

    /**
     * The category column. Bounded (BoundedLoad): a provider that never answers ends as the error card with
     * Retry, and a failure is never read as "this playlist has no groups" (it used to be getOrDefault(empty):
     * the column showed only Favorites/Recent/All and the grid said "No channels"). For M3U/Stalker this is
     * the import itself — progress keeps it open, and if the page still gives up the import keeps going and
     * [IptvImportProgress.completed] brings the column back when it lands.
     */
    private fun loadCategoryColumn(acc: XtreamAccount, accountToken: LiveGuideAccountCommitToken) {
        categoriesJob?.cancel()
        _uiState.update { it.copy(categoriesLoad = BoundedLoad.begin(LoadSurface.HUB_CATEGORIES), error = null) }
        categoriesJob = viewModelScope.launch {
            val outcome = BoundedLoad.run(
                surface = LoadSurface.HUB_CATEGORIES,
                progress = IptvImportProgress.of(acc.id),
                onProgress = { loading -> if (isCurrentAccount(accountToken)) _uiState.update { it.copy(categoriesLoad = loading) } },
                isEmpty = { it.isEmpty() },
                cancelOnTimeout = acc.sourceType == XtreamAccount.SOURCE_XTREAM,
                report = mapOf("source_type" to acc.sourceType, "section" to "live"),
            ) { clientFactory.clientFor(acc).liveCategories(acc).getOrThrow() }
            if (!isCurrentAccount(accountToken)) return@launch
            val cats = outcome.valueOrNull()
            if (cats == null) {
                // Favorites / Recent still work offline, so the synthetic rows stay; the grid says why the
                // provider's groups are missing and offers Retry.
                val visible = filteredCategories(acc, withCategoryOverlay(acc.id, emptyList()))
                _uiState.update {
                    it.copy(
                        categories = visible,
                        categoriesLoad = outcome.status,
                        error = failureText(acc, (outcome as? LoadOutcome.Failed)?.error),
                        errorBlocked = IptvLoadFailurePolicy.classify(
                            (outcome as? LoadOutcome.Failed)?.error, IptvPanelGuard.panelOriginUrlOf(acc),
                        ).kind == IptvLoadFailurePolicy.Kind.BLOCKED_BY_PROVIDER,
                    )
                }
                return@launch
            }
            // Cache the RAW provider categories; the overlay (reorder/hide/rename) + synthetic rows are
            // applied on every display, so a later website edit is reflected without a re-fetch.
            val rawCats = cats.map { GuideCategory(it.id, it.name) }
            categoriesCache[acc.id] = rawCats
            val full = withCategoryOverlay(acc.id, rawCats)
            val visible = filteredCategories(acc, full)
            _uiState.update { it.copy(categories = visible, categoriesLoad = outcome.status) }
            // Default to "All channels" so the guide isn't empty for a fresh account.
            selectCategoryFor(
                acc = acc,
                categoryId = defaultCategoryId(visible),
                force = false,
                token = accountToken,
            )
        }
    }

    /**
     * All favorites while a cross-playlist favourite waits to be tuned (F03); else B4: the group this playlist was
     * left on, else Favorites when it has any, else All channels.
     */
    private fun defaultCategoryId(visible: List<GuideCategory>): String? {
        if (_uiState.value.pendingTune != null) {
            visible.firstOrNull { it.special == GuideSpecial.ALL_FAVORITES }?.let { return it.id }
        }
        val accountId = account?.id
        val prefix = accountId?.let(XtreamItemRegistry::accountPrefix)
        return GuideGroupMemoryPolicy.initialCategory(
            visible = visible,
            remembered = accountId?.let(GuideGroupMemory::lastGroup),
            hasFavorites = prefix != null && favoriteLiveIds.value.any { it.startsWith(prefix) },
        )
    }

    /**
     * B4: the viewer opened [category] (OK / RIGHT on its row). It joins the recent groups under the pinned rows;
     * the column is republished only when that list actually changed.
     */
    fun onGroupEntered(category: GuideCategory) {
        val acc = account ?: return
        val id = GuideGroupMemoryPolicy.resolve(category)
        val real = _uiState.value.categories.firstOrNull { it.id == id } ?: return
        if (!GuideGroupMemory.onGroupEntered(acc.id, id, real.special)) return
        _uiState.update { st ->
            st.copy(
                categories = GuideGroupMemoryPolicy.withRecentGroups(
                    st.categories.filter { it.aliasOf == null }, GuideGroupMemory.recentGroups(acc.id),
                ),
            )
        }
    }

    /** The classified, photograph-friendly failure line (same wording as the hub's error card). */
    private fun failureText(acc: XtreamAccount, error: Throwable?): String {
        val failure = IptvLoadFailurePolicy.classify(error, IptvPanelGuard.panelOriginUrlOf(acc))
        val text = when (failure.kind) {
            IptvLoadFailurePolicy.Kind.BLOCKED_BY_PROVIDER ->
                "This provider is blocking us (HTTP ${failure.status ?: 0}). This usually clears by itself."
            IptvLoadFailurePolicy.Kind.REFUSED -> failure.portalText ?: "Couldn't reach this playlist."
            IptvLoadFailurePolicy.Kind.UNREACHABLE -> "Couldn’t reach this playlist. Check the portal is up, then retry."
            IptvLoadFailurePolicy.Kind.SECTION_UNAVAILABLE -> "Couldn't reach this playlist."   // never produced here: only the Series list opts in
        }
        return if (IptvLoadFailurePolicy.showsBreadcrumb(failure.kind)) "$text\n\n${failure.detail}" else text
    }

    /** The error card's Retry: the category column if that is what failed, else the selected category. */
    fun retry() {
        val acc = account ?: return
        val token = accountCommitFence.capture(acc.id) ?: return
        IptvPanelGuard.resetForAccount(acc)
        if (_uiState.value.categoriesLoad is LoadStatus.Failed) {
            loadCategoryColumn(acc, token)
        } else {
            selectCategoryFor(acc, _uiState.value.selectedCategoryId, force = true, token = token)
        }
    }

    /** [accountId]'s catalog is local now: a column or channel list that ended Failed is asked once more. */
    private fun onCatalogLanded(accountId: String) {
        categoriesCache.remove(accountId)
        channelsCache.keys.removeAll { it.startsWith("$accountId|") }
        val acc = account?.takeIf { it.id == accountId } ?: return
        channelsJob?.cancel()
        val token = accountCommitFence.activate(acc.id)
        loadCategoryColumn(acc, token)
    }

    /** Category selections hide deselected provider categories; the synthetic ones
     *  (Favorites/Recent/All channels) are always shown. */
    private fun filteredCategories(acc: XtreamAccount, full: List<GuideCategory>): List<GuideCategory> =
        GuideGroupMemoryPolicy.withRecentGroups(
            full.filter { it.special != null || acc.allowsCategory(XtreamAccount.TYPE_LIVE, it.id) },
            // B4: the last groups opened sit right under the pinned rows.
            GuideGroupMemory.recentGroups(acc.id),
        )

    /** A category row took D-pad focus. See [GuideCategorySettlePolicy]. */
    fun onCategoryFocused(categoryId: String?) =
        categorySettler.focus(categoryId, _uiState.value.selectedCategoryId, _uiState.value.searchQuery)

    /**
     * B254: focus left the category column (UP to the tabs, or into the channels). A switch still
     * pending would land after the viewer has gone. RIGHT/OK already committed theirs in the key
     * handler, before focus moved, so this only drops a category merely passed over.
     */
    fun onCategoryColumnFocusLost() = categorySettler.cancel()

    /** The viewer is entering the focused category (RIGHT / OK): show it without the settle wait. */
    fun commitFocusedCategory() = categorySettler.commitNow()

    fun selectCategory(categoryId: String?, force: Boolean = false) {
        val acc = account ?: return
        if (com.nuvio.tv.core.iptv.IptvCatalogFreshness.stale(cacheCheckedAt[acc.id], acc.autoRefreshHours, System.currentTimeMillis())) {
            setAccount(acc)
            return
        }
        val token = accountCommitFence.capture(acc.id) ?: return
        selectCategoryFor(acc, categoryId, force, token)
    }

    private fun selectCategoryFor(
        acc: XtreamAccount,
        categoryId: String?,
        force: Boolean,
        token: LiveGuideAccountCommitToken,
    ) {
        if (!isCurrentAccount(token)) return
        val found = _uiState.value.categories.firstOrNull { it.id == categoryId } ?: return
        // B4: a "recent groups" copy shows the group it stands for.
        found.aliasOf?.let { real -> selectCategoryFor(acc, real, force, token); return }
        val category = found
        GuideGroupMemory.onGroupShown(acc.id, category.id, category.special)
        if (!force && categoryId == _uiState.value.selectedCategoryId && _uiState.value.channels.isNotEmpty()) return
        // The lineup pool (Search, custom groups) is the whole lineup; hold it only while one is open.
        if (category.special != GuideSpecial.SEARCH && category.special != GuideSpecial.GROUP) lineupPool = null
        // force=true is only ever user-driven (the error row's Retry, a category-selection edit):
        // clear the panel breaker FIRST (WP6) so the refresh is never met with a fast-fail. The
        // automatic single retryOnce below deliberately does NOT reset.
        if (force) IptvPanelGuard.resetForAccount(acc)
        channelsJob?.cancel()
        // Cache hit for a network-backed category: swap channels in directly, skipping the empty-list
        // + loadingChannels spinner flash on revisit. (FAVORITES/RECENT stay dynamic — not cached here.)
        if (category.special == null || category.special == GuideSpecial.ALL) {
            channelsCache["${acc.id}|${categoryId}"]?.let { cached ->
                channelsJob = viewModelScope.launch {
                    val shown = quickFiltered(displayChannels(acc.id, cached, isAllView = category.special == GuideSpecial.ALL))
                    if (!publishPlaybackLineup(acc.id, token, shown)) {
                        // Never strand a cancelled load's spinner: this path does not load, so nothing is waiting.
                        _uiState.update { it.copy(channelsLoad = LoadStatus.Idle) }
                        return@launch
                    }
                    _uiState.update { it.copy(selectedCategoryId = categoryId, channels = shown, channelsLoad = LoadStatus.Loaded, error = null, focusedChannelId = shown.firstOrNull()?.contentId) }
                    if (isCurrentAccount(token)) primeEpgFor(shown)
                }
                return
            }
        }
        _uiState.update { it.copy(selectedCategoryId = categoryId, channels = emptyList(), focusedChannelId = null, channelsLoad = BoundedLoad.begin(LoadSurface.GUIDE_CHANNELS), error = null) }
        channelsJob = viewModelScope.launch {
            // null = the panel request FAILED (these panels throw transient 403/500s and
            // rate-limit bursts) — retry once, then surface an error instead of faking "empty".
            // Bounded (BoundedLoad): a provider that never answers ends the spinner as that same error.
            val outcome = BoundedLoad.run(
                surface = LoadSurface.GUIDE_CHANNELS,
                report = mapOf("source_type" to acc.sourceType, "view" to (category.special?.name?.lowercase() ?: "category")),
            ) { loadRawChannels(acc, category) }
            val rawChannels: List<GuideChannel>? = outcome.valueOrNull()
            if (!isCurrentAccount(token)) return@launch
            if (rawChannels == null) {
                _uiState.update {
                    it.copy(
                        channelsLoad = (outcome as? LoadOutcome.Failed)?.status ?: LoadStatus.Failed(timedOut = false),
                        error = failureText(acc, (outcome as? LoadOutcome.Failed)?.error),
                    )
                }
                return@launch
            }
            publishChannels(acc, category, rawChannels, token)
        }
    }

    /** The selected view's raw channels. Throws on a failed panel request — a failure is never "empty". */
    private suspend fun loadRawChannels(acc: XtreamAccount, category: GuideCategory): List<GuideChannel> {
        val raw: List<GuideChannel>? = when (category.special) {
            // P6: saved rows carry their stored name — cleaned like the playlist's own rows.
            GuideSpecial.FAVORITES -> withCatalogIdentity(acc, favoriteChannels(acc)).withSavedDisplayNames(listOf(acc))
            // F03 spans every playlist; B120's catalog identity only resolves this playlist's rows.
            // P6: each row is cleaned with ITS playlist's setting.
            GuideSpecial.ALL_FAVORITES -> withOwnCatalogIdentity(acc, favoriteChannels(null))
                .withSavedDisplayNames(accountStore.accounts.first())
            // Scoped to THIS account: the store keeps one flat profile-wide list (favorites
            // and recents across every playlist), and these rails live inside a provider's
            // guide — the auto-resume above already filters the same way.
            GuideSpecial.RECENT -> withCatalogIdentity(
                acc,
                liveStore.recents.first()
                    .filter { it.id.startsWith(XtreamItemRegistry.accountPrefix(acc.id)) }
                    .map { GuideChannel(it.id, it.name, it.logo, it.streamUrl, streamIdOf(it.id)) },
            ).withSavedDisplayNames(listOf(acc))
            // "All channels" honors the category selections too. NOTE: no cap here — the cap is
            // applied by displayChannels(isAllView = true) AFTER the overlay floats pins, so a
            // channel pinned past ALL_CAP survives (the "web pin never shows on TV" bug). rawChannels
            // is therefore the FULL category-filtered catalog. Favorites/Recent stay unfiltered.
            GuideSpecial.ALL -> retryOnce { fetchChannels(acc, null) }
                ?.filter { acc.allowsCategory(XtreamAccount.TYPE_LIVE, it.categoryId) }
            null -> retryOnce { fetchChannels(acc, category.id) }
            GuideSpecial.SEARCH -> searchResults(acc)
            GuideSpecial.GROUP -> groupChannels(acc, category.id)
        }
        return raw ?: throw java.io.IOException("channel list unavailable")
    }

    private suspend fun publishChannels(
        acc: XtreamAccount,
        category: GuideCategory,
        rawChannels: List<GuideChannel>,
        token: LiveGuideAccountCommitToken,
        preserveFocus: Boolean = false,
    ) {
        // Apply the personalization overlay (hide/pin/reorder) — and, for "All channels", the
        // ALL_CAP after the pins float — BEFORE publishing, so the playback lineup and the guide
        // agree and EPG is primed only for what's shown.
        val isAllView = category.special == GuideSpecial.ALL
        // F03: the favourites views keep the favourites order (the overlay's pin/reorder would
        // scramble it), like Search and a custom group.
        val keepsOwnOrder = category.special == GuideSpecial.SEARCH || category.special == GuideSpecial.GROUP ||
            category.special == GuideSpecial.FAVORITES || category.special == GuideSpecial.ALL_FAVORITES
        val channels = if (keepsOwnOrder) {
            // Search results keep their ranking and a group its own order (the overlay's pin/reorder
            // would scramble either); hidden
            // rows were already dropped. Custom groups also apply channel renames before stamping pins. Clearing lastRawChannels
            // stops an overlay change from swapping the previous category back in.
            lastRawChannels = emptyList()
            val overlay = overlayRepository.uiState.value.channels
            val displayed = if (category.special == GuideSpecial.GROUP) {
                GuideCustomGroupDisplayPolicy.displayed(rawChannels, overlay)
            } else rawChannels
            com.nuvio.tv.core.iptv.overlay.IptvChannelOverlayPolicy.withPinned(
                displayed, overlay,
                entityId = { it.entityId }, setPinned = { row, pinned -> row.copy(pinned = pinned) },
            )
        } else {
            displayChannels(acc.id, rawChannels, isAllView = isAllView)
        }
        // F3: the quick filters narrow "All channels" and the provider categories (the cache below keeps the
        // unfiltered list, so turning a filter off never needs a re-fetch).
        val shownChannels = if (keepsOwnOrder) channels else quickFiltered(channels)
        // Cache network-backed lists so revisiting the category is instant. Never cache an empty
        // list: a transient panel failure must not pin a category empty all session. "All channels"
        // caches the CAPPED display list (not the full catalog) to bound memory on weak TV boxes;
        // a single category is already small so it caches its raw list. The FULL pre-cap list stays
        // alive in lastRawChannels only while this ALL view is on screen (for live overlay re-apply).
        if ((category.special == null || isAllView) && rawChannels.isNotEmpty()) {
            channelsCache["${acc.id}|${category.id}"] = if (isAllView) channels else rawChannels
        }
        if (!publishPlaybackLineup(acc.id, token, shownChannels)) {
            if (isCurrentAccount(token)) _uiState.update { it.copy(channelsLoad = LoadStatus.Failed(timedOut = false)) }
            return
        }
        _uiState.update {
            it.copy(
                channels = shownChannels,
                channelsLoad = if (shownChannels.isEmpty()) LoadStatus.Empty else LoadStatus.Loaded,
                focusedChannelId = if (preserveFocus) GuideCustomGroupDisplayPolicy.focusAfterRefresh(it.focusedChannelId, shownChannels, previous = it.channels)
                    else shownChannels.firstOrNull()?.contentId,
            )
        }
        if (isCurrentAccount(token)) primeEpgFor(shownChannels)
    }

    /** Publishes a profile-fenced URL-free lineup before the clean guide can select or zap. */
    private fun publishPlaybackLineup(
        accountId: String,
        token: LiveGuideAccountCommitToken,
        channels: List<GuideChannel>,
    ): Boolean {
        if (!isCurrentAccount(token) || token.accountId != accountId) return false
        val accountPrefix = XtreamItemRegistry.accountPrefix(accountId)
        // The zapping lineup is ONE playlist's. F03's All favorites lists other playlists' favourites
        // too: those are left out of the lineup (choosing one switches the guide to its own playlist
        // first — requestCrossTune), so the published lineup stays this playlist's alone.
        val ownChannels = channels.filter { it.contentId.startsWith(accountPrefix) }
        val profileId = profileManager.activeProfileId.value.takeIf { it > 0 } ?: return false
        livePlaylist.set(
            profileId = PlaybackProfileId(profileId.toString()),
            channels = ownChannels.mapNotNull { channel ->
                XtreamLiveChannelIdentity.from(channel.contentId, channel.name, channel.logo)
            },
        )
        return true
    }

    private fun isCurrentAccount(token: LiveGuideAccountCommitToken): Boolean =
        accountCommitFence.accepts(token) &&
            account?.id == token.accountId &&
            _uiState.value.accountId == token.accountId

    /**
     * Prime now/next for a category that has just been shown. The first channel is marked focused
     * as the list lands, so [onChannelFocused] treats the UI's own focus event for it as a no-op
     * and its window never runs — without this the whole group reads "No information" until the
     * viewer moves off row one.
     */
    private fun primeEpgFor(channels: List<GuideChannel>) {
        GuideEpgPrefetchPolicy.onChannelsLoaded(channels.size).forEach { index ->
            channels.getOrNull(index)?.let { ensureEpg(it.streamId) }
        }
        // And for the focused channel's catch-up history (get_simple_data_table): its focus event is
        // the same no-op, so without this the past cells stay blank until focus moves off and back.
        GuideHistoryPrimePolicy.primeTarget(
            channels, _uiState.value.focusedChannelId, _uiState.value.catchUpSupported,
        )?.let { ensureHistory(it) }
        // The same goes for the stored window: an M3U playlist's cells either side of now/next live
        // only on disk, and the UI's focus event for row one is the no-op described above, so without
        // this the first paint stays at now + next until the viewer moves. Disk only; no request.
        if (readsStoredWindow(_uiState.value.windowStartMs)) publishVisibleWindows()
    }

    /** One quiet retry for flaky IPTV panels; second failure bubbles up as null. */
    private suspend fun <T> retryOnce(block: suspend () -> T?): T? =
        block() ?: run { delay(RETRY_DELAY_MS); block() }

    /**
     * Channel got D-pad focus: fetch its now/next EPG. Debounced ~250ms and
     * prefetches a window around the focused channel (see [GuideEpgPrefetchPolicy]) so now/next is
     * present when focus settles, instead of one get_short_epg per composed row, which made fast
     * scrolling feel laggy.
     */
    fun onChannelFocused(channel: GuideChannel, index: Int = -1) {
        noteGuideActivity()
        // B4: the row each group was left on, so reopening the group lands there.
        val shown = _uiState.value
        if (shown.accountId != null && shown.selectedCategoryId != null) {
            GuideGroupMemory.onRowFocused(shown.accountId, shown.selectedCategoryId, channel.entityId)
        }
        if (channel.contentId == _uiState.value.focusedChannelId) return
        // Moving to a different channel clears the previous channel's playback notice.
        _uiState.update { GuidePlaybackInteractionPolicy.focus(it, channel.contentId) }
        epgFocusJob?.cancel()
        epgFocusJob = viewModelScope.launch {
            delay(EPG_FOCUS_DEBOUNCE_MS)
            val channels = _uiState.value.channels
            val center = GuideEpgPrefetchPolicy.centerIndex(channels, index) { it.contentId == channel.contentId }
            if (center < 0) { ensureEpg(channel.streamId); return@launch }
            // Focused first, then neighbours by proximity, so the visible row resolves soonest.
            GuideEpgPrefetchPolicy.onFocusChanged(center, channels.size).forEach { index ->
                channels.getOrNull(index)?.let { ensureEpg(it.streamId) }
            }
            // History for the FOCUSED channel alone. GuideEpgPrefetchPolicy prefetches now/next
            // around it because that is one cheap call each; a week of programmes per channel is
            // not, so this one deliberately does not follow the window.
            ensureHistory(channel)
            // In a travelled window the rows scrolling into view follow it from disk as well
            // (UX54); the live window keeps its now/next first paint untouched.
            if (readsStoredWindow(_uiState.value.windowStartMs)) publishVisibleWindows()
        }
    }

    /** Moves the authoritative highlight synchronously and returns its exact stable identity. */
    fun moveChannelFocus(
        direction: com.nuvio.tv.playback.live.LiveZapDirection,
        playingContentId: String? = null,
    ): ProviderSelectionId? {
        val state = _uiState.value
        // T4: walk the playing playlist's own channels — All favorites lists other playlists' too.
        val lineup = zapLineup()
        if (lineup.isEmpty()) return null
        val nextIndex = GuideRapidZapPolicy.target(
            lineupIds = lineup.map { it.contentId },
            focusedId = state.focusedChannelId,
            playingId = playingContentId,
            direction = direction,
        )
        val next = lineup[nextIndex]
        onChannelFocused(next, state.channels.indexOfFirst { it.contentId == next.contentId })
        return ProviderSelectionId(next.contentId)
    }

    /** T4: the shown channels a zap may land on — this guide's playlist only ([GuideZapLineupPolicy]). */
    fun zapLineup(): List<GuideChannel> =
        GuideZapLineupPolicy.zappable(_uiState.value.channels, account?.id) { it.contentId }

    /**
     * F08: aim the guide at one channel of the current lineup (the channel list's pick, the zap-back
     * jump) and return its exact identity for the playback owner. Null when it is not in the lineup —
     * playback refuses channels outside the published lineup anyway.
     */
    fun focusChannel(contentId: String): ProviderSelectionId? {
        val channels = _uiState.value.channels
        // F1: a copy folded into another row (the sources panel's pick) aims that row and tunes the copy itself.
        val index = channels.indexOfFirst { row -> row.contentId == contentId || row.alternates.any { it.contentId == contentId } }
        if (index < 0) return null
        onChannelFocused(channels[index], index)
        return ProviderSelectionId(contentId)
    }

    // ---- F1/F2: copies of a channel and the automatic backup failover ----------------------------------------------

    private val channelCopies = com.nuvio.tv.core.iptv.ChannelCopies { acc ->
        if (acc.sourceType == XtreamAccount.SOURCE_XTREAM) {
            matchIndex.liveLineup(acc.id).map { com.nuvio.tv.core.iptv.ChannelCopies.LineupEntry(it.sid, it.name, it.epgId) }
        } else {
            contentDb.liveLineup(acc.id).map { (sid, name, tvg) -> com.nuvio.tv.core.iptv.ChannelCopies.LineupEntry(sid, name, tvg) }
        }
    }
    private val failover = com.nuvio.tv.core.iptv.SourceFailoverSession()
    private var copiesJob: Job? = null

    /** Every copy of [channel] across enabled playlists (the sources panel); the channel itself first. */
    suspend fun copiesOf(channel: GuideChannel): List<com.nuvio.tv.core.iptv.ChannelCopies.Copy> =
        channelCopies.copiesOf(channel.contentId, channel.name, channel.guideId, accountStore.accounts.first())

    /**
     * F2: the playback owner's target changed to [contentId]. A change the viewer made (a tune, a zap, a sources pick)
     * starts a new backup walk for that channel; the copy an automatic switch asked for continues the current one.
     */
    fun onPlaybackTarget(contentId: String?) {
        if (contentId == null) return
        if (failover.onTargetChanged(contentId)) return
        failover.start(contentId, emptyList())
        _uiState.update { if (it.playingBackup == null) it else it.copy(playingBackup = null, backupFor = null) }
        val row = _uiState.value.channels.firstOrNull { r -> r.contentId == contentId || r.alternates.any { it.contentId == contentId } }
            ?.let { r -> if (r.contentId == contentId) r else r.alternates.first { it.contentId == contentId } }
        copiesJob?.cancel()
        copiesJob = viewModelScope.launch {
            val copies = if (row != null) copiesOf(row) else emptyList()
            if (failover.pickedContentId == contentId) failover.addSources(copies.map { it.asFailoverSource() })
        }
    }

    /**
     * F2: the playback owner reported a TERMINAL failure of [contentId] (its own recovery is spent). Returns the backup
     * copy to tune, or null to leave the error and Retry up (nothing left, or the failure is not one a copy can fix).
     */
    fun onTerminalFailure(contentId: String, code: com.nuvio.tv.playback.core.FailureCode?): ProviderSelectionId? {
        val backup = failover.onTerminalFailure(
            failedContentId = contentId,
            offline = false,
            replay = false,
            playlistWide = com.nuvio.tv.core.iptv.SourceFailoverPolicy.isPlaylistWide(code),
        ) ?: return null
        _uiState.update { it.copy(playingBackup = backup, backupFor = failover.pickedContentId) }
        return ProviderSelectionId(backup.contentId)
    }

    /**
     * F2: the player refused to tune [contentId] (it could not select it). When that was the backup switch, the next copy
     * is returned to tune; with none left the backup notice goes and the error with Retry stays (bounded-load rule).
     */
    fun onTuneRefused(contentId: String): ProviderSelectionId? =
        when (val refusal = failover.onSwitchRefused(contentId)) {
            com.nuvio.tv.core.iptv.SourceFailoverSession.Refusal.NotASwitch -> null
            is com.nuvio.tv.core.iptv.SourceFailoverSession.Refusal.SwitchTo -> {
                _uiState.update { it.copy(playingBackup = refusal.source, backupFor = failover.pickedContentId) }
                ProviderSelectionId(refusal.source.contentId)
            }
            com.nuvio.tv.core.iptv.SourceFailoverSession.Refusal.Exhausted -> {
                _uiState.update { it.copy(playingBackup = null, backupFor = null) }
                null
            }
        }

    /**
     * Actions for the focused channel. Opening the menu never modifies personalization.
     */
    fun channelMenu(channel: GuideChannel): List<GuideChannelMenuPolicy.Action> {
        val state = _uiState.value
        val special = state.categories.firstOrNull { it.id == state.selectedCategoryId }?.special
        val favouritesView = special == GuideSpecial.FAVORITES || special == GuideSpecial.ALL_FAVORITES
        val list = if (favouritesView) state.channels else state.channels.filter { it.pinned }
        return GuideChannelMenuPolicy.menu(
            special, channel.pinned, list.indexOfFirst { it.contentId == channel.contentId }, list.size,
            customUp = customMoveWrites(channel, -1).isNotEmpty(),
            customDown = customMoveWrites(channel, +1).isNotEmpty(),
        )
    }

    /** F03: move a favourite (favourites order) or a pinned channel (pin positions) one step. */
    fun moveChannel(channel: GuideChannel, delta: Int) {
        val state = _uiState.value
        val special = state.categories.firstOrNull { it.id == state.selectedCategoryId }?.special
        if (special == GuideSpecial.FAVORITES || special == GuideSpecial.ALL_FAVORITES) {
            viewModelScope.launch {
                val addedAt = libraryRepository.libraryItems.first().associate { it.id to it.listedAt }
                val ordered = com.nuvio.tv.core.iptv.LiveFavouritesOrder.ordered(
                    state.channels.mapNotNull { ch -> addedAt[ch.contentId]?.let { com.nuvio.tv.core.iptv.LiveFavouritesOrder.Fav(ch.contentId, it) } },
                )
                val changes = com.nuvio.tv.core.iptv.LiveFavouritesOrder.nudge(ordered, channel.contentId, delta)
                if (libraryRepository.setFavoritesOrder(changes) > 0) reloadSelected()
            }
            return
        }
        val playlistIdOf = { XtreamItemRegistry.parseId(channel.contentId)?.accountId ?: lastOverlayAccountId }
        if (!channel.pinned) {
            // F32: Custom sort — swap with the neighbour (two synced writes, never a renumber of the list).
            val writes = customMoveWrites(channel, delta)
            if (writes.isNotEmpty()) overlayRepository.setChannelPositions(playlistIdOf(), writes.toList())
            return
        }
        val pinned = state.channels.filter { it.pinned && it.entityId.isNotBlank() }.map { it.entityId }
        val from = pinned.indexOf(channel.entityId)
        if (from < 0) return
        val writes = com.nuvio.tv.core.iptv.PinnedChannelOrder.move(pinned, channel.entityId, from + delta)
        val playlistId = XtreamItemRegistry.parseId(channel.contentId)?.accountId ?: lastOverlayAccountId
        overlayRepository.setChannelPositions(playlistId, writes)
    }

    /** Re-read the selected (dynamic) category — the favourites views are not cached. */
    private fun reloadSelected() {
        val acc = account ?: return
        val token = accountCommitFence.capture(acc.id) ?: return
        selectCategoryFor(acc, _uiState.value.selectedCategoryId, force = true, token = token)
    }

    /** Undo restores membership and the original synced favourites order. */
    fun undoFavorite() {
        val notice = _uiState.value.favoriteNotice ?: return
        _uiState.update { it.copy(favoriteNotice = null) }
        viewModelScope.launch {
            favoriteMutationMutex.withLock {
                if (favoriteMutations.undo(notice)) reloadFavoriteCategory()
            }
        }
    }

    fun dismissFavoriteNotice(notice: FavoriteNotice) {
        _uiState.update { if (it.favoriteNotice == notice) it.copy(favoriteNotice = null) else it }
    }

    /**
     * F03: OK on an All-favorites channel of ANOTHER playlist: the guide (and its zapping lineup) is one
     * playlist's, so ask the host to switch to that playlist, then tune the channel once it is listed.
     * Returns false for a channel of this playlist (the caller tunes it as usual).
     */
    fun requestCrossTune(channel: GuideChannel): Boolean {
        val acc = account ?: return false
        val owner = XtreamItemRegistry.parseId(channel.contentId)?.accountId ?: return false
        if (owner == acc.id) return false
        _uiState.update { it.copy(switchAccountRequest = owner, pendingTune = channel.contentId) }
        return true
    }

    fun consumeSwitchAccountRequest() = _uiState.update { it.copy(switchAccountRequest = null) }

    fun consumePendingTune() = _uiState.update { it.copy(pendingTune = null) }

    /** Add/remove a channel from the platform Library (same store as movies). */
    private val favoriteMutationMutex = kotlinx.coroutines.sync.Mutex()

    private val favoriteMutations = GuideFavoriteMutations(libraryRepository) { profileManager.activeProfileId.value }

    /** Sets the channel aside for Multiview (keys only, never a stream link) and reports how that went. */
    fun addToMultiview(channel: GuideChannel) {
        _uiState.update { it.copy(multiviewNotice = multiviewQueue.add(channel.contentId)) }
    }

    fun dismissMultiviewNotice() = _uiState.update { it.copy(multiviewNotice = null) }

    /** F61: contentId -> learned quality badge (fresh entries only). */
    val qualityBadges: kotlinx.coroutines.flow.StateFlow<Map<String, com.nuvio.tv.core.iptv.quality.StreamQuality>> =
        qualityStore?.badges ?: MutableStateFlow(emptyMap())

    /**
     * F61 / S3a: the user's "Recheck quality" for one channel. One request at most, and only for an M3U's own .m3u8
     * master playlist (StreamQualityProbePolicy: never Stalker, Xtream, a panel-shaped URL or the channel playing);
     * the outcome is a passive notice. Runs in the view model's scope, so closing the panel does not cancel it.
     */
    fun recheckQuality(channel: GuideChannel, playingContentId: String?) {
        val store = qualityStore ?: return
        viewModelScope.launch {
            val outcome = store.recheck(channel.contentId, playingContentId)
            _uiState.update {
                it.copy(qualityNotice = com.nuvio.tv.core.iptv.quality.StreamQualityBadgeStore.recheckMessage(outcome, channel.name))
            }
        }
    }

    fun dismissQualityNotice() = _uiState.update { it.copy(qualityNotice = null) }

    fun toggleFavorite(channel: GuideChannel) {
        viewModelScope.launch {
            favoriteMutationMutex.withLock {
                val notice = favoriteMutations.toggle(channel)
                if (notice.profileId != profileManager.activeProfileId.value) return@withLock
                if (notice.added) liveStore.remember(LiveChannelRef(channel.contentId, channel.name, channel.logo, channel.streamUrl))
                // Publish Undo only after commit, so its inverse cannot overtake the write.
                _uiState.update { it.copy(favoriteNotice = notice) }
                reloadFavoriteCategory()
            }
        }
    }

    private fun reloadFavoriteCategory() {
        val special = _uiState.value.categories.firstOrNull { it.id == _uiState.value.selectedCategoryId }?.special
        if (special == GuideSpecial.FAVORITES || special == GuideSpecial.ALL_FAVORITES) reloadSelected()
    }

    /** Record the live channel associated with a catch-up launch. */
    fun recordPlayed(channel: GuideChannel) {
        viewModelScope.launch {
            liveStore.recordPlayed(
                LiveChannelRef(channel.contentId, channel.name, channel.logo, channel.streamUrl)
            )
        }
    }

    fun ensureEpg(streamId: Int) {
        val acc = account ?: return
        if (streamId <= 0 || !epgRequested.add(streamId)) return
        // A cooled-down channel is not asked again yet: the panel having no guide for it is the
        // common case (Starshare fills 6% of epg_channel_id), and without this every settle that
        // brings it back into the prefetch window spends another request that cannot succeed.
        // Release the once-only mark so the retry after the cooldown still happens.
        if (!epgAdmission.admits(streamId.toString(), System.currentTimeMillis())) {
            epgRequested.remove(streamId)
            return
        }
        viewModelScope.launch {
            // One gate to the panel's EPG endpoint, matching the mobile/desktop TileEpgQueue's two
            // workers. GuideEpgPrefetchPolicy already bounds a settle to a window of ~17 channels,
            // but it launched all of them at once: 17 concurrent requests at a host that commonly
            // sells max_connections=1 is the same shape (smaller) as the guide fan-out measured at
            // 390 concurrent on mobile.
            epgFetchGate.withPermit {
                val nowMs = System.currentTimeMillis()
            // Per-channel source ladder (replacing the old provider-first `.ifEmpty { mirror }`):
            // (future) manual mapping → the playlist's own short EPG if its rows pass the sanity
            // gate → the mirror's programme window (the timeline needs more than now/next, and the
            // windowed query is a superset of nowNext anyway) → nothing. Present-but-garbage panel
            // rows (the wa12 shape — Starshare fills 6%, and what IS filled can be skew the epoch
            // detector could not prove) no longer suppress the mirror. The answering rung is
            // remembered per (account, channel) for the session, so a mirror-fed channel doesn't
            // re-ask the panel on every guide re-entry.
            val resolution = com.nuvio.tv.core.iptv.EpgSourceLadder.resolveAndRemember(
                memory = com.nuvio.tv.core.iptv.EpgSourceLadder.sessionMemory,
                accountId = acc.id,
                streamId = streamId,
                nowMs = nowMs,
                // F14: the user's own pick of guide channel for this channel, if any.
                manual = com.nuvio.tv.core.iptv.EpgSourceLadder.ManualResolver { _, sid, _ ->
                    runCatching { xmltv.manualNowNext(acc, sid, nowMs) }.getOrNull()?.map {
                        XtreamProgram(it.title, it.desc.orEmpty(), it.startMs, it.endMs, nowPlaying = nowMs in it.startMs until it.endMs)
                    }
                },
                // The account's own guide, ingested once into SQLite. Zero network per channel —
                // this is the rung that makes a guide fling cost nothing. An account with no stored
                // guide answers empty and the ladder falls through exactly as before. B10: joined by
                // the ingest's channel map (provider id, then cleaned name), not the raw id alone.
                store = {
                    runCatching {
                        // Legit fallback (DS lane T1 triage): store rung of the EPG ladder; empty falls through to the provider rung.
                        xmltv.storedNowNext(acc, streamId, nowMs).map {
                            XtreamProgram(
                                title = it.title,
                                description = it.desc.orEmpty(),
                                startMs = it.startMs,
                                endMs = it.endMs,
                                nowPlaying = nowMs in it.startMs until it.endMs,
                            )
                        }
                    }.getOrDefault(emptyList())
                },
                // null = the ask FAILED. Collapsing that into emptyList() told the ladder "this
                // panel has no EPG for this channel", which is a coverage claim a timeout cannot
                // support — see EpgSourceLadder.Source.UNAVAILABLE.
                provider = { runCatching { clientFactory.clientFor(acc).shortEpg(acc, streamId).getOrNull() }.getOrNull() },
                mirror = {
                    // Legit fallback (DS lane T1 triage): last EPG rung for one cell; the channel list itself is BoundedLoad (GUIDE_CHANNELS) with Retry.
                    runCatching { epgMirror.programmesWindow(acc.id, streamId, nowMs, nowMs + GUIDE_EPG_WINDOW_MS) }
                        .getOrDefault(emptyList())
                        .map { XtreamProgram(it.title, it.desc.orEmpty(), it.startMs, it.endMs, nowPlaying = nowMs in it.startMs until it.endMs) }
                },
            )
                val programs = resolution.programmes
                // No rung answered: cool the channel down rather than re-asking on every settle.
                if (programs.isEmpty()) {
                    epgAdmission.recordEmpty(streamId.toString(), nowMs)
                    epgRequested.remove(streamId)
                    _uiState.update { if (streamId in it.epgEmpty) it else it.copy(epgEmpty = it.epgEmpty + streamId) }
                    return@withPermit
                }
                epgAdmission.recordAnswered(streamId.toString())
                val nowIdx = programs.indexOfFirst { it.nowPlaying || (nowMs in it.startMs until it.endMs) }
                    .takeIf { it >= 0 } ?: 0
                val now = programs.getOrNull(nowIdx)
                val next = programs.getOrNull(nowIdx + 1)
                // Merge, never replace: a row already drawn from stored rows keeps its cells (the
                // past lives only there) and takes just the fresh now/next — B11.
                _uiState.update {
                    it.copy(
                        epg = it.epg + (streamId to GuideWindowRows.mergeNowNext(it.epg[streamId], now, next, programs)),
                        epgEmpty = it.epgEmpty - streamId,
                    )
                }
                // A Stalker portal's now/next is answered FROM its bulk guide, so the stored window is on
                // disk exactly now: a window read made before the first ingest landed found nothing, and
                // nothing else republishes it at the live edge (the aired cells stayed blank).
                if (acc.sourceType == XtreamAccount.SOURCE_STALKER) {
                    _uiState.value.channels.firstOrNull { c -> c.streamId == streamId }?.let { publishWindows(listOf(it)) }
                }
            }
        }
    }

    /** null = request failed (as opposed to a genuinely empty category). */
    private suspend fun fetchChannels(acc: XtreamAccount, categoryId: String?): List<GuideChannel>? {
        val raw = clientFactory.clientFor(acc).liveChannels(acc, categoryId).getOrNull() ?: return null
        // Map + registry.register the whole result OFF the main thread. "All channels" hands back the
        // entire live catalog (tens of thousands of rows on real panels), and running this pass on the
        // ViewModel's Main dispatcher is a measured cold-load stall + GC churn on weak TV boxes (Onn
        // 4K). registry is a ConcurrentHashMap, so register() is safe on Dispatchers.Default.
        return withContext(Dispatchers.Default) {
            raw.map { ch ->
                val id = XtreamItemRegistry.liveId(acc.id, ch.streamId)
                registry.register(
                    XtreamResolvedItem(
                        id = id, type = ContentType.TV, name = ch.name, poster = ch.logo,
                        streamUrl = ch.streamUrl, kind = XtreamKind.LIVE, accountId = acc.id, streamId = ch.streamId
                    )
                )
                GuideChannel(
                    contentId = id, name = ch.name, logo = ch.logo, streamUrl = ch.streamUrl,
                    streamId = ch.streamId, categoryId = ch.categoryId,
                    hasArchive = ch.hasArchive, catchUpDays = ch.catchUpDays, m3uCatchUp = ch.m3uCatchUp,
                    replayNeedsProgrammeId = acc.sourceType == XtreamAccount.SOURCE_STALKER,
                    entityId = com.nuvio.tv.core.iptv.identity.IptvIdentity.entityId(acc.id, ch.name, ch.epgChannelId),
                    guideId = ch.epgChannelId,
                )
            }
        }
    }

    /**
     * Live favorites belonging to [acc] — see the RECENT rail for why this is account-scoped.
     *
     * Thin adapter over [com.nuvio.tv.core.iptv.LiveFavoritesRowPolicy]: a favourite is a synced
     * Library ★ item, but the device-local [liveStore] ref is never synced — so a favourite made on
     * mobile has no ref on TV. The policy builds a row for EVERY live favourite from the library
     * entry's own name/logo (the ref is only an optional fast-path), fixing the empty Favorites row.
     */
    /** P6 / F10: Favorites / Recent rows show the same cleaned names as the playlist's rows. */
    private fun List<GuideChannel>?.withSavedDisplayNames(accounts: List<XtreamAccount>): List<GuideChannel>? =
        this?.map { it.copy(name = com.nuvio.tv.core.iptv.PlaylistDisplayPolicy.savedChannelDisplayName(it.name, it.contentId, accounts)) }

    private suspend fun favoriteChannels(acc: XtreamAccount?): List<GuideChannel> {
        // F03: in the synced favourites order (newest first; reordering rewrites the synced added-at).
        val library = libraryRepository.libraryItems.first()
        val order = com.nuvio.tv.core.iptv.LiveFavouritesOrder.ordered(
            library.map { com.nuvio.tv.core.iptv.LiveFavouritesOrder.Fav(it.id, it.listedAt) },
        ).map { it.id }
        val byId = library.associateBy { it.id }
        val entries = order.mapNotNull { byId[it] }.map {
            com.nuvio.tv.core.iptv.LiveFavoritesRowPolicy.FavoriteEntry(it.id, it.name, it.logo)
        }
        return com.nuvio.tv.core.iptv.LiveFavoritesRowPolicy.rows(
            entries = entries,
            // null = All favorites: every playlist's.
            accountPrefix = acc?.let { XtreamItemRegistry.accountPrefix(it.id) } ?: XtreamItemRegistry.PREFIX,
            localRef = { id ->
                liveStore.refFor(id)?.let {
                    com.nuvio.tv.core.iptv.LiveFavoritesRowPolicy.LocalRef(it.name, it.logo, it.streamUrl)
                }
            },
            streamIdOf = ::streamIdOf,
        ).map { GuideChannel(it.contentId, it.name, it.logo, it.streamUrl, it.streamId) }
    }

    /**
     * B120 / UX148: Favourites/Recent rows take the real channel's archive flag, archive window and
     * overlay identity, so catch-up, time travel and MENU-hide work there as they do in the channel
     * list. Looked up first in what this screen already holds (the twins found before, the last
     * channel list — the full catalog when "All channels" was open — and the cached categories);
     * only if a row is still unknown is the lineup fetched, once per account per guide session, and
     * then dropped: only the handful of twins is kept.
     */
    /** [withCatalogIdentity] for this playlist's rows of a cross-playlist list; foreign rows pass through. */
    private suspend fun withOwnCatalogIdentity(acc: XtreamAccount, rows: List<GuideChannel>): List<GuideChannel> {
        val own = rows.filter { XtreamItemRegistry.parseId(it.contentId)?.accountId == acc.id }
        if (own.isEmpty()) return rows
        val resolved = withCatalogIdentity(acc, own).associateBy { it.contentId }
        return rows.map { resolved[it.contentId] ?: it }
    }

    private suspend fun withCatalogIdentity(acc: XtreamAccount, rows: List<GuideChannel>): List<GuideChannel> {
        if (rows.isEmpty()) return rows
        val wanted = rows.mapTo(HashSet()) { it.contentId }
        val cachePrefix = "${acc.id}|"
        val inMemory = sequence {
            yield(syntheticTwins.values.toList())
            if (lastOverlayAccountId == acc.id) yield(lastRawChannels)
            lineupPool?.takeIf { it.first == acc.id }?.let { yield(it.second) }
            channelsCache.forEach { (key, list) -> if (key.startsWith(cachePrefix)) yield(list) }
        }
        syntheticTwins.putAll(GuideSyntheticRows.catalogMatches(wanted, inMemory))
        var resolved = GuideSyntheticRows.withCatalogIdentity(rows) { syntheticTwins[it] }
        if (GuideSyntheticRows.shouldFetchLineup(GuideSyntheticRows.unresolved(resolved), acc.id in syntheticLineupTried)) {
            syntheticLineupTried += acc.id
            val lineup = retryOnce { fetchChannels(acc, null) }
            if (lineup != null) {
                syntheticTwins.putAll(GuideSyntheticRows.catalogMatches(wanted, sequenceOf(lineup)))
                resolved = GuideSyntheticRows.withCatalogIdentity(rows) { syntheticTwins[it] }
            }
        }
        return resolved
    }

    /** Best-effort streamId from a live content id ("xtream:acc:live:<streamId>"). */
    private fun streamIdOf(contentId: String): Int = contentId.substringAfterLast(":live:").toIntOrNull() ?: 0


    // --- Catch-up: history, time travel, and launching a replay -------------------------------

    /**
     * Makes sure the focused channel's stored guide covers the catch-up window, then republishes
     * its cells from the database.
     *
     * Everything about this call is bounded on purpose: one channel, gated on the stored copy's
     * age, single-flighted, parsed straight from the socket into SQLite, and read back one visible
     * window at a time. The XMLTV out-of-memory crash is what all of that is avoiding.
     */
    private fun ensureHistory(channel: GuideChannel, userRetry: Boolean = false) {
        val acc = account ?: return
        if (!_uiState.value.catchUpSupported || channel.streamId <= 0) return
        // The per-channel history table is the Xtream panel's (get_simple_data_table). An M3U playlist's
        // past programmes come from its XMLTV, already on disk.
        if (acc.sourceType != XtreamAccount.SOURCE_XTREAM) return
        // At most one history fetch in flight per playlist: a burst once had three 20 s timeouts running at
        // once. The same channel asking again joins the running fetch; a different channel cancels it. A
        // cancelled fetch reports nothing and records nothing: BoundedLoad.run rethrows the caller's
        // cancellation before it reports, so neither the iptv_load event nor the refusal count below is reached.
        val running = historyJob
        if (running != null && running.isActive) {
            if (historyJobChannelId == channel.contentId && !userRetry) return
            running.cancel()
        }
        historyJobChannelId = channel.contentId
        val channelKey = epgChannelKey(channel.streamId)
        if (!historyRefusal.mayRequest(acc.id, userRetry)) {
            // The panel refused its last few asks: no request and no iptv_load report. A fresh stored copy still
            // serves (there was nothing to ask); otherwise the past window says Failed with its Retry — never an
            // empty past. Idle only for the disk read, so the previous channel's Loading is not shown here.
            _uiState.update { it.copy(historyChannelId = channel.contentId, historyLoad = LoadStatus.Idle) }
            historyJob = viewModelScope.launch {
                val stale = historyFetcher.needsFetch(acc.id, channelKey, System.currentTimeMillis())
                val status = if (stale) LoadStatus.Failed(timedOut = false) else LoadStatus.Loaded
                _uiState.update { if (it.historyChannelId == channel.contentId) it.copy(historyLoad = status) else it }
                publishWindows(listOf(channel))
            }
            return
        }
        // UX275: the fetch is a bounded load, so a past window can say Loading or Failed (with Retry) instead of
        // reading as "no guide data for this time". Failure used to be swallowed by runCatching.
        _uiState.update { it.copy(historyChannelId = channel.contentId, historyLoad = BoundedLoad.begin(LoadSurface.GUIDE_HISTORY)) }
        historyJob = viewModelScope.launch {
            val outcome = BoundedLoad.run(
                surface = LoadSurface.GUIDE_HISTORY,
                report = mapOf("source_type" to acc.sourceType),
            ) {
                historyFetcher.ensure(
                    playlistId = acc.id,
                    channelId = channelKey,
                    catchUpDays = channel.catchUpDays,
                    nowMs = System.currentTimeMillis(),
                )
            }
            // Only a real request speaks for the panel: a fresh stored copy, or no request possible (false), leaves
            // the count alone.
            when (outcome) {
                is LoadOutcome.Failed -> historyRefusal.onFailure(acc.id)
                else -> if (outcome.valueOrNull() == true) historyRefusal.onSuccess(acc.id)
            }
            // A newer focus owns the status now; this answer is for a channel the viewer already left.
            _uiState.update { if (it.historyChannelId == channel.contentId) it.copy(historyLoad = outcome.status) else it }
            publishWindows(listOf(channel))
        }
    }

    /**
     * UX275: Retry on a failed past-window load. Asked by the viewer only, never by a loop. Asks the panel even
     * while [com.nuvio.tv.core.iptv.GuideHistoryRefusalPolicy] is cooling it down — once per press.
     */
    fun retryHistory() {
        val channel = _uiState.value.focusedChannel ?: return
        if (_uiState.value.historyLoad !is LoadStatus.Failed) return
        ensureHistory(channel, userRetry = true)
    }

    /** UX389: this playlist's most recently watched channels, newest first (entry focus; never tunes). */
    suspend fun recentContentIds(): List<String> {
        val acc = account ?: return emptyList()
        val prefix = XtreamItemRegistry.accountPrefix(acc.id)
        return liveStore.recents.first().map { it.id }.filter { it.startsWith(prefix) }
    }

    /**
     * Streams get_simple_data_table into the EPG table, atomically per channel, pruning as it goes. Returns false
     * when no request could be made (no account, a bad stream id, not an Xtream panel): that is not the panel
     * answering, so the refusal policy must not read it as a success.
     */
    private suspend fun refillHistory(playlistId: String, channelId: String, catchUpDays: Int, nowMs: Long): Boolean {
        val acc = account ?: return false
        val streamId = channelId.removePrefix(EPG_CHANNEL_PREFIX).toIntOrNull() ?: return false
        val client = clientFactory.clientFor(acc)
        if (client !is com.nuvio.tv.core.iptv.XtreamClient) return false
        val rows = ArrayList<com.nuvio.tv.core.iptv.content.EpgProgramme>(PROGRAMME_CAP)
        val parsed = client.historicalEpgInto(acc, streamId, channelId, nowMs, catchUpDays) { row ->
            // A corrupt feed must not be able to materialize thousands of rows on a TV stick.
            if (rows.size < PROGRAMME_CAP) rows.add(row)
        }
        // A failed fetch stamps nothing, so the next open tries again rather than reading as
        // "this channel has no history" for the life of the install. It is thrown, not returned: the bounded
        // load around it turns it into Failed (UX275), where it used to read as an empty past.
        parsed.exceptionOrNull()?.let { throw it }
        contentDb.refillChannelEpg(playlistId, channelId, rows, nowMs)
        contentDb.pruneEpg(playlistId, com.nuvio.tv.core.iptv.CatchUpEpgWindow.pruneCutoffMs(nowMs, catchUpDays))
        return true
    }

    /**
     * Republishes the cells of [channels] for the CURRENT visible window from the database — a
     * windowed read with the description truncated in SQL, so a travelling guide costs one
     * screenful of rows rather than the whole archive. Disk only: no row here costs a request.
     *
     * Each row takes the channel's own catch-up table when it has one (it carries the panel's
     * archive marks), else the playlist's whole-guide store (6 h back, 48 h ahead), so rows that
     * were never focused follow the window too (UX54). A row with nothing stored keeps what it has
     * — the panel's now/next stays the first paint. One state update per batch, and none at all if
     * the window has moved past what was read: a stale read must never repaint the new window.
     */
    private suspend fun publishWindows(channels: List<GuideChannel>) {
        val acc = account ?: return
        val windowStart = _uiState.value.windowStartMs
        val fromMs = GuideWindowRows.readFromMs(windowStart)
        val toMs = GuideWindowRows.readToMs(windowStart)
        val nowMs = System.currentTimeMillis()
        val published = LinkedHashMap<Int, List<XtreamProgram>>()
        for (channel in channels) {
            if (channel.streamId <= 0 || channel.streamId in published) continue
            // Legit fallback (DS lane T1 triage): local stored-guide reads for one window; a miss leaves the cell blank, never the list.
            val table = runCatchingCancellable {
                contentDb.epgWindow(acc.id, epgChannelKey(channel.streamId), fromMs, toMs)
            }.getOrDefault(emptyList())
            val store = if (table.isNotEmpty()) emptyList() else runCatchingCancellable {
                // B10/F14: the user's pick, else the ingest's match (provider id, then cleaned name).
                xmltv.storedWindow(acc, channel.streamId, fromMs, toMs)
            }.getOrDefault(emptyList()).ifEmpty {
                // A Stalker portal's own bulk guide (keyed by its channel id) is the only place its
                // programme ids live - and what a replay of an aired programme is addressed by.
                if (acc.sourceType != XtreamAccount.SOURCE_STALKER) emptyList() else runCatchingCancellable {
                    contentDb.epgWindow(acc.id, channel.streamId.toString(), fromMs, toMs)
                }.getOrDefault(emptyList())
            }
            val rows = GuideWindowRows.pick(table, store) ?: continue
            published[channel.streamId] = rows.map {
                XtreamProgram(
                    title = it.title,
                    description = it.desc.orEmpty(),
                    startMs = it.startMs,
                    endMs = it.endMs,
                    nowPlaying = nowMs in it.startMs until it.endMs,
                    hasArchive = it.hasArchive.takeIf { marked -> marked },
                    programmeId = it.programmeId,
                )
            }
        }
        if (published.isEmpty()) return
        _uiState.update { state ->
            // Identity at write time: if the window moved past what was read (a travel step, not
            // the minute tick's slot roll, which the read's margin covers) or the playlist
            // changed, these rows belong to a window no longer on screen.
            if (!GuideWindowRows.readCovers(fromMs, toMs, state.windowStartMs) || account?.id != acc.id) {
                return@update state
            }
            state.copy(epg = state.epg + published.mapValues { (streamId, programmes) ->
                GuideWindowRows.mergeStoredWindow(state.epg[streamId], programmes)
            })
        }
    }

    /** The focused row and the screenful around it follow the window (see [GuideWindowRows]). */
    private fun publishVisibleWindows() {
        val state = _uiState.value
        val center = state.channels.indexOfFirst { it.contentId == state.focusedChannelId }
            .takeIf { it >= 0 } ?: 0
        val rows = GuideWindowRows.rowsFollowingWindow(center, state.channels.size)
            .mapNotNull { state.channels.getOrNull(it) }
        if (rows.isEmpty()) return
        windowPublishJob?.cancel()
        windowPublishJob = viewModelScope.launch { publishWindows(rows) }
    }

    /**
     * Moves the visible window [slots] half-hours (negative = back into the archive), clamped to the
     * provider's window, and reloads the cells of every row on screen for where it landed.
     */
    fun travelWindow(slots: Int): Boolean {
        val channel = _uiState.value.focusedChannel
        val next = GuideTimeTravel.shift(
            currentStartMs = _uiState.value.windowStartMs,
            slots = slots,
            nowMs = System.currentTimeMillis(),
            catchUpDays = channel?.catchUpDays ?: 0,
        )
        if (next == _uiState.value.windowStartMs) return false
        val now = System.currentTimeMillis()
        // Travel is an explicit fact: landing back on live clears it, anywhere else stamps it.
        if (GuideTimeTravel.isAtLiveEdge(next, now)) clearTravel() else { travelled = true; lastActivityMs = now }
        _uiState.update { it.copy(windowStartMs = next) }
        publishVisibleWindows()
        return true
    }

    /** True once the viewer moved the window off live; see [GuideTimeTravel.onClockTick]. */
    private var travelled = false
    private var lastActivityMs: Long? = null

    /** The viewer is active in a travelled guide (focus moved): restarts the idle clock. No state update. */
    fun noteGuideActivity() {
        if (travelled) lastActivityMs = System.currentTimeMillis()
    }

    private fun clearTravel() {
        travelled = false
        lastActivityMs = null
    }

    /** BACK out of the timeline, or a channel change: return the guide to now. */
    fun resetWindowToLive() {
        val live = GuideTimeTravel.liveWindowStartMs(System.currentTimeMillis())
        clearTravel()
        if (live == _uiState.value.windowStartMs) return
        _uiState.update { it.copy(windowStartMs = live) }
        // Every row on screen comes back with it — they were showing the travelled window.
        publishVisibleWindows()
    }

    /**
     * The minute tick. Only rolls the window forward while it is still anchored at live — a viewer
     * reading yesterday's schedule must not have it pulled back to now under them.
     */
    fun onMinuteTick(nowMs: Long) {
        val current = _uiState.value.windowStartMs
        val next = GuideTimeTravel.onClockTick(current, travelled, lastActivityMs, nowMs)
        if (next == current) return
        clearTravel()
        _uiState.update { it.copy(windowStartMs = next) }
    }

    /**
     * Builds the replay for one programme and hands it to the screen to launch. Start-over and a
     * finished replay take the same path — the difference is only whether the programme's end is
     * still in the future, which the player uses for its clamped seek ceiling.
     */
    private var replayOpenJob: kotlinx.coroutines.Job? = null

    fun startReplay(channel: GuideChannel, programme: XtreamProgram) {
        val acc = account ?: return
        // A second press while the first is still opening is the same press (a Stalker open mints a
        // single-use link, and a second launch would navigate twice).
        if (replayOpenJob?.isActive == true) return
        // Suspends only for the panel's clock pair (B117), memoized per session — usually free.
        _uiState.update { it.copy(replayOpen = BoundedLoad.begin(LoadSurface.LIVE_RESOLVE)) }
        replayOpenJob = viewModelScope.launch {
            try {
                startReplayFor(acc, channel, programme)
            } finally {
                // Cancelled before an outcome: never leave a Loading status behind.
                _uiState.update { if (it.replayOpen is LoadStatus.Loading) it.copy(replayOpen = LoadStatus.Idle) else it }
            }
        }
    }

    private suspend fun startReplayFor(acc: XtreamAccount, channel: GuideChannel, programme: XtreamProgram) {
        val nowMs = System.currentTimeMillis()
        // Bounded (20 s): an open that never answers ends as Failed with the programme still pressable,
        // never a press that does nothing for as long as the viewer waits.
        val outcome = catchUp.open(
            account = acc,
            channelContentId = channel.contentId,
            channelName = channel.name,
            streamId = channel.streamId,
            programme = com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator.Programme(
                title = programme.title,
                startMs = programme.startMs,
                endMs = programme.endMs,
            ),
            nowMs = nowMs,
            // The live URL is what a continuing replay rejoins at the live edge (M3U and Xtream alike).
            liveUrl = channel.streamUrl,
            m3uCatchUp = channel.m3uCatchUp,
            stalkerProgrammeId = programme.programmeId,
        )
        val session = when (outcome) {
            is com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator.OpenOutcome.Opened -> {
                _uiState.update { it.copy(replayOpen = LoadStatus.Loaded) }
                outcome.session
            }
            com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator.OpenOutcome.Unavailable -> {
                _uiState.update {
                    GuideReplayNoticePolicy.show(it, GuideReplayMessage.NoRecording(programme.title), channel, programme)
                        .copy(replayOpen = LoadStatus.Empty)
                }
                return
            }
            is com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator.OpenOutcome.Failed -> {
                _uiState.update {
                    GuideReplayNoticePolicy.show(it, GuideReplayMessage.Failed(programme.title), channel, programme)
                        .copy(replayOpen = LoadStatus.Failed(timedOut = outcome.timedOut))
                }
                return
            }
            // The portal said something specific (session cap, no recording, link fault): say exactly
            // that, with Retry: a fresh create_link for the same programme.
            is com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator.OpenOutcome.Refused -> {
                _uiState.update {
                    GuideReplayNoticePolicy.show(it, GuideReplayMessage.from(outcome.failure, programme.title), channel, programme)
                        .copy(replayOpen = LoadStatus.Failed(timedOut = false))
                }
                return
            }
        }
        // Publish the channel list first so BACK from the player returns to a populated guide.
        recordPlayed(channel)
        _uiState.update {
            it.copy(
                replayLaunch = ReplayLaunch(
                    url = session.url,
                    contentId = session.contentId,
                    title = "${channel.name} · ${programme.title}",
                    programmeStartMs = programme.startMs,
                    programmeEndMs = programme.endMs,
                    windowEndMs = session.windowEndMs,
                )
            )
        }
    }

    /** OK on an aired programme the channel kept no recording of: say so instead of doing nothing. */
    fun explainNoRecording(programme: XtreamProgram) {
        _uiState.update {
            // No Retry on this one, so the channel/programme are not kept.
            it.copy(actionError = GuideReplayMessage.NoRecording(programme.title).english(), replayRetry = null,
                replayMessage = GuideReplayMessage.NoRecording(programme.title))
        }
    }

    /** UX281: the no-recording line clears when the inspected programme changes or focus leaves the lane. */
    fun clearNoRecordingNotice() {
        if (_uiState.value.replayMessage is GuideReplayMessage.NoRecording) _uiState.update { GuideReplayNoticePolicy.clearNoRecording(it) }
    }

    /** Retry on the replay notice: the same programme again, which mints a fresh link. */
    fun retryReplay() {
        val retry = _uiState.value.replayRetry ?: return
        _uiState.update { GuideReplayNoticePolicy.dismiss(it) }
        startReplay(retry.channel, retry.programme)
    }

    /** The screen navigated; drop the one-shot so a recomposition cannot launch it twice. */
    fun consumeReplayLaunch() {
        if (_uiState.value.replayLaunch != null) _uiState.update { it.copy(replayLaunch = null) }
    }

    fun dismissError() {
        if (_uiState.value.error != null || _uiState.value.actionError != null) {
            _uiState.update { GuideReplayNoticePolicy.dismiss(it).copy(error = null) }
        }
    }

    /**
     * What one channel's programmes are stored under. Prefixed so the stream-id namespace can never
     * collide with the tvg-ids the XMLTV ingest writes into the same table.
     */
    private fun epgChannelKey(streamId: Int): String = "$EPG_CHANNEL_PREFIX$streamId"

    companion object {
        private const val ALL_ID = "__all"
        private const val ALL_FAVORITES_ID = "__allfav"
        const val SEARCH_ID = "__search"
        /** Enough to scan by eye with a D-pad; a longer list means the query should be narrower. */
        private const val SEARCH_CAP = 300
        private const val ALL_CAP = 600   // ponytail: don't render 26k rows; categories are the real browse path
        private const val EPG_FOCUS_DEBOUNCE_MS = 250L   // wait for focus to settle before fetching EPG

        /** Concurrent EPG requests allowed at the panel — the same ceiling TileEpgQueue uses, and
         *  the same one iptvnator settled on for the identical reason (providers rate-limit). */
        private const val EPG_FETCH_PERMITS = 2
        private const val GUIDE_EPG_WINDOW_MS = 3 * 60 * 60 * 1000L  // mirror-fallback fetch span for the timeline
        private const val RETRY_DELAY_MS = 1000L         // pause before the single panel-flake retry
        private const val EPG_CHANNEL_PREFIX = "sid:"    // keeps stream ids out of the tvg-id namespace
        private const val PROGRAMME_CAP = 2_000          // a corrupt feed must not materialize a catalog
    }
}

/** F1: copies of one channel in [rows] collapse into the first copy's row ([preferredContentId] leads its group). */
internal fun groupDuplicateRows(rows: List<GuideChannel>, preferredContentId: String?): List<GuideChannel> =
    com.nuvio.tv.core.iptv.DuplicateChannelGrouping.group(rows, preferredContentId) {
        com.nuvio.tv.core.iptv.DuplicateChannelGrouping.Candidate(it.contentId, it.name, it.guideId)
    }.map { g -> if (g.alternates.isEmpty()) g.primary else g.primary.copy(alternates = g.alternates) }
