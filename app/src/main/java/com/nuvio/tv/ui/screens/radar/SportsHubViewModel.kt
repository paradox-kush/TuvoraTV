package com.nuvio.tv.ui.screens.radar

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.iptv.XtreamLiveChannelIdentity
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.radar.RadarChannelMatcher
import com.nuvio.tv.core.radar.RadarFixture
import com.nuvio.tv.core.radar.RadarLeague
import com.nuvio.tv.core.radar.RadarRepository
import com.nuvio.tv.core.radar.RadarTeam
import com.nuvio.tv.core.radar.RadarUiState
import com.nuvio.tv.data.local.XtreamAccountStore
import com.nuvio.tv.playback.core.PlaybackProfileId
import com.posthog.PostHog
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The channel-matching overlay's state for one fixture. */
data class MatchSheetState(
    val fixture: RadarFixture,
    val matches: List<RadarChannelMatcher.ChannelMatch> = emptyList(),
    /** Provider VOD recordings of this fixture (started/finished matches). */
    val recordings: List<RadarChannelMatcher.RecordingHit> = emptyList(),
    /** channel contentId -> the replayable programme, for archived channels. The catch-up walk
     *  begins only when one is actually played — see [SportsHubViewModel.playReplay]. */
    val replays: Map<String, RadarChannelMatcher.SportsReplay> = emptyMap(),
    val matching: Boolean = true,
    /** True when matching stopped because a provider or local index failed unexpectedly. */
    val matchingFailed: Boolean = false,
    val hasPlaylists: Boolean = true,
    /** F61: channel contentId -> learned quality badge (`FHD 50`), for the channels in [matches] that have played. */
    val quality: Map<String, String> = emptyMap(),
)

/**
 * Whether a matched channel's stream may be health-probed before playback, from the URL its
 * source listed it with. Xtream and M3U list a reusable URL — probing it costs nothing. Stalker
 * lists a blank one and mints a single-use link per play, so probing would consume the link the
 * player is about to use.
 */
/**
 * Results state for the "add a league" picker, from either route into it: the
 * sport -> country browse, or a free-text [query]. [isOpen] is what the screen shows the
 * results dialog on, since a text search has no sport/country to key off.
 */
data class LeagueSearchState(
    val sport: String = "",
    val country: String = "",
    val query: String = "",
    val loading: Boolean = false,
    val results: List<RadarLeague> = emptyList(),
) {
    val isOpen: Boolean get() = query.isNotBlank() || (sport.isNotBlank() && country.isNotBlank())
    val title: String get() = if (query.isNotBlank()) "\"$query\"" else "$sport · $country"
    val emptyText: String
        get() = if (query.isNotBlank()) "No leagues match \"$query\"."
        else "No leagues found for $sport in $country."
}

/** Free-text club search state for the "follow a team" picker. */
data class TeamSearchState(
    val query: String = "",
    val loading: Boolean = false,
    val results: List<RadarTeam> = emptyList(),
) {
    val emptyText: String
        get() = if (query.isBlank()) "Type a club's name to find it." else "No teams match \"$query\"."
}

/**
 * Sports to offer, in TheSportsDB's own spelling — the discovery endpoint filters on these
 * strings, so they can't be prettified here. Ordered by how many people actually want them.
 */
val RADAR_LEAGUE_SPORTS: List<String> = listOf(
    "Soccer", "Basketball", "American Football", "Baseball", "Ice Hockey",
    "Cricket", "Rugby", "Motorsport", "Fighting", "Tennis", "Golf",
    "Cycling", "Australian Football", "Handball", "Volleyball", "Netball",
    "Darts", "Snooker", "Esports",
)

/** Shortest query worth a round trip — one or two letters match half the database. */
internal const val MIN_LEAGUE_QUERY = 3

/**
 * Countries worth offering on a remote. Deliberately a short, ordered list rather than every
 * country TheSportsDB knows — this is browsed with a d-pad, and the long tail is what the
 * phone's free-text search is for.
 */
val RADAR_LEAGUE_COUNTRIES: List<String> = listOf(
    "England", "Spain", "Italy", "Germany", "France", "Portugal", "Netherlands",
    "Mexico", "Argentina", "Brazil", "Colombia", "Chile", "United States", "Canada",
    "Scotland", "Turkey", "Greece", "Belgium", "Denmark", "Sweden", "Norway",
    "Saudi Arabia", "Egypt", "Morocco", "Japan", "South Korea", "China", "Australia",
    "India", "Pakistan", "South Africa", "Nigeria",
)

@HiltViewModel
class SportsHubViewModel @Inject constructor(
    val repository: RadarRepository,
    private val matcher: RadarChannelMatcher,
    private val catalogClient: com.nuvio.tv.core.radar.RadarCatalogClient,
    private val epgMirror: com.nuvio.tv.core.epg.EpgMirrorRepository,
    private val livePlaylist: com.nuvio.tv.core.iptv.XtreamLivePlaylist,
    private val profileManager: ProfileManager,
    accountStore: XtreamAccountStore,
    private val pendingMatch: com.nuvio.tv.core.radar.RadarPendingMatch,
    private val sportsDetail: com.nuvio.tv.core.sports.detail.SportsDetailService,
    /** F61: learned channel quality badges; null in tests that do not care. */
    private val qualityStore: com.nuvio.tv.core.iptv.quality.StreamQualityBadgeStore? = null,
) : ViewModel() {

    /** The calendar game id when this fixture opens the game-detail screen, else null (match sheet as before). */
    fun detailGameIdFor(fixture: RadarFixture): String? =
        if (com.nuvio.tv.core.sports.detail.screen.GameDetailEntry.shouldOpenDetail(fixture, sportsDetail.currentMapping())) {
            com.nuvio.tv.core.radar.RadarCalendarGames.gameId(fixture)
        } else null


    /** A game the Calendar's "Watch now" asked for; opened here once its fixture is in the held state. */
    val pendingMatchId: StateFlow<String?> = pendingMatch.pending

    fun openPendingMatch() {
        val id = pendingMatch.pending.value ?: return
        val state = repository.uiState.value
        val fixture = (state.fixturesByLeague.values.asSequence() + state.fixturesByTeam.values.asSequence())
            .flatten()
            .firstOrNull { com.nuvio.tv.core.radar.RadarCalendarGames.gameId(it) == id } ?: return
        pendingMatch.consume(id)
        openMatch(fixture)
    }

    val uiState: StateFlow<RadarUiState> = repository.uiState

    val hasPlaylists: StateFlow<Boolean> = accountStore.accounts
        .map { list -> list.any { it.enabled } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    private val _sheet = MutableStateFlow<MatchSheetState?>(null)
    val sheet: StateFlow<MatchSheetState?> = _sheet.asStateFlow()

    private var matchJob: Job? = null
    @Volatile private var matchGeneration: Long = 0

    init {
        // Kill switches and mapping fixes reach TV through the remote mapping (ETag: a 304 when unchanged).
        viewModelScope.launch { runCatching { sportsDetail.syncMapping() } }
        // Pay the one-time channel-lineup load now (not inside the first game's bounded channel lookup).
        viewModelScope.launch(Dispatchers.IO) { runCatching { matcher.warm() } }
        // The match sheet reads the mirror; refresh it (12h TTL, no-op when fresh) so the
        // EPG tier is warm by the time a fixture is opened.
        //
        // NOT on viewModelScope: the sync is minutes long and would be cancelled the moment the
        // viewer leaves the Sports tab — the same way the live guide's copy was, which the Onn
        // telemetry caught downloading nothing at all (2026-08-18).
        epgMirror.warm()
        viewModelScope.launch {
            profileManager.activeProfileId.drop(1).collect {
                closeMatch()
                matcher.resetForProfile()
            }
        }
    }

    fun ensureLoaded() = repository.ensureLoaded()

    // --- add a league ---------------------------------------------------------
    // Leagues we didn't curate. The user adds them to their OWN account, which is why the
    // published catalog can stay small instead of growing into everyone's Browse list.

    private val _leagueSearch = MutableStateFlow(LeagueSearchState())
    val leagueSearch: StateFlow<LeagueSearchState> = _leagueSearch.asStateFlow()

    private var searchJob: Job? = null

    fun searchLeaguesIn(sport: String, country: String) {
        searchJob?.cancel()
        _leagueSearch.value = LeagueSearchState(sport = sport, country = country, loading = true)
        searchJob = viewModelScope.launch {
            val results = catalogClient.searchLeagues(country = country, sport = sport)
            _leagueSearch.update { it.copy(loading = false, results = results) }
        }
    }

    /**
     * Free-text league search, for when the user knows the name but not which country
     * TheSportsDB files it under (Primeira Liga sits under Portugal, the Champions League
     * under no country at all).
     */
    fun searchLeaguesByName(query: String) {
        val text = query.trim()
        searchJob?.cancel()
        if (text.length < MIN_LEAGUE_QUERY) {
            _leagueSearch.value = LeagueSearchState()
            return
        }
        _leagueSearch.value = LeagueSearchState(query = text, loading = true)
        searchJob = viewModelScope.launch {
            val results = catalogClient.searchLeagues(text = text)
            _leagueSearch.update { if (it.query == text) it.copy(loading = false, results = results) else it }
        }
    }

    // --- follow a team --------------------------------------------------------

    private val _teamSearch = MutableStateFlow(TeamSearchState())
    val teamSearch: StateFlow<TeamSearchState> = _teamSearch.asStateFlow()

    private var teamSearchJob: Job? = null

    fun searchTeams(query: String) {
        val text = query.trim()
        teamSearchJob?.cancel()
        if (text.length < MIN_LEAGUE_QUERY) {
            _teamSearch.value = TeamSearchState()
            return
        }
        _teamSearch.value = TeamSearchState(query = text, loading = true)
        teamSearchJob = viewModelScope.launch {
            val results = catalogClient.searchTeams(text)
            _teamSearch.update { if (it.query == text) it.copy(loading = false, results = results) else it }
        }
    }

    fun clearTeamSearch() {
        teamSearchJob?.cancel()
        _teamSearch.value = TeamSearchState()
    }

    fun toggleFollowTeam(team: RadarTeam) = repository.toggleFollowTeam(team)

    fun clearLeagueSearch() {
        searchJob?.cancel()
        _leagueSearch.value = LeagueSearchState()
    }

    fun toggleFollow(league: RadarLeague) = repository.toggleFollow(league)

    fun openMatch(fixture: RadarFixture) {
        val generation = ++matchGeneration
        matchJob?.cancel()
        _sheet.value = MatchSheetState(fixture = fixture, hasPlaylists = hasPlaylists.value)
        if (!hasPlaylists.value) {
            _sheet.update { it?.copy(matching = false) }
            return
        }
        matchJob = viewModelScope.launch {
            runCatching {
                PostHog.addExceptionStep(
                    message = "sports_channel_matching_started",
                    properties = mapOf(
                        "feature" to "sports_channel_matching",
                        "source" to "match_sheet",
                    ),
                )
            }
            try {
                val league = fixture.leagueId?.let { repository.uiState.value.leagueById(it) }
                launch(Dispatchers.IO) {
                    val recordings = try {
                        matcher.findRecordings(fixture)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "Recording lookup failed", error)
                        emptyList()
                    }
                    updateMatchSheet(fixture, generation) { it.copy(recordings = recordings) }
                }
                val result = matcher.match(fixture, league,
                    stationLookup = { repository.tvStations(fixture.id) },
                    onPartial = { partial -> updateMatchSheet(fixture, generation) { it.copy(matches = partial) } },
                )
                val replays = buildMap {
                    result.forEach { match ->
                        val replay = try {
                            matcher.replayFor(match, fixture)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Log.w(TAG, "Replay lookup failed", error)
                            null
                        }
                        replay?.let { put(match.channel.contentId, it) }
                    }
                }
                updateMatchSheet(fixture, generation) {
                    it.copy(matches = result, replays = replays)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Channel matching failed", error)
                runCatching {
                    PostHog.captureException(
                        throwable = error,
                        properties = mapOf(
                            "feature" to "sports_channel_matching",
                            "source" to "match_sheet",
                            "phase" to "channel_match",
                        ),
                    )
                }
                updateMatchSheet(fixture, generation) { it.copy(matchingFailed = true) }
            } finally {
                updateMatchSheet(fixture, generation) { it.copy(matching = false) }
            }
        }
    }

    fun closeMatch() {
        ++matchGeneration
        matchJob?.cancel()
        _sheet.value = null
    }

    /** Ignores late partial/final results from a canceled request, including the same fixture. */
    private inline fun updateMatchSheet(
        fixture: RadarFixture,
        generation: Long,
        transform: (MatchSheetState) -> MatchSheetState,
    ) {
        _sheet.update { state ->
            if (generation == matchGeneration && state?.fixture === fixture) withQuality(transform(state)) else state
        }
    }

    /** F61: which matched channel is the sharp, smooth one — learned when each last played on this TV. */
    private fun withQuality(state: MatchSheetState): MatchSheetState {
        val store = qualityStore ?: return state
        val quality = state.matches.mapNotNull { m -> store.qualityOf(m.channel.contentId)?.let { m.channel.contentId to it.label } }.toMap()
        return if (quality == state.quality) state else state.copy(quality = quality)
    }

    /**
     * Starts a replay's catch-up session and hands the launch to the screen. The session begins
     * HERE, not at sheet-open time, because the walk single-flights per account: a sheet building
     * ten channels' sessions eagerly would leave only the last one alive. Mirrors the live guide's
     * startReplay — same coordinator, same flag, same gates, same dialect walk.
     */
    fun playReplay(
        replay: RadarChannelMatcher.SportsReplay,
        onPlay: (url: String, title: String, contentId: String, startMs: Long, endMs: Long) -> Unit,
    ) {
        viewModelScope.launch {
            val session = runCatching { matcher.beginReplay(replay) }.getOrNull()
            if (session == null) {
                // The account vanished or lost its credentials between sheet and press — the same
                // shape the guide surfaces for an unbuildable replay.
                Log.w(TAG, "Replay session could not be started for ${replay.channelName}")
                return@launch
            }
            closeMatch()
            onPlay(session.url, replay.title, session.contentId, replay.programmeStartMs, replay.programmeEndMs)
        }
    }

    /** Publishes one URL-free Sports lineup, closes the sheet, then emits stable identity only. */
    fun playMatch(
        match: RadarChannelMatcher.ChannelMatch,
        onPlay: (contentId: String) -> Unit,
    ) {
        val current = _sheet.value ?: return
        if (current.matches.none { it.channel.contentId == match.channel.contentId }) return
        val lineup = current.matches
            .distinctBy { it.channel.contentId }
            .mapNotNull { item ->
                XtreamLiveChannelIdentity.from(
                    contentId = item.channel.contentId,
                    title = item.channel.name,
                    logo = item.channel.logo,
                )
            }
        if (lineup.none { it.contentId.value == match.channel.contentId }) return
        livePlaylist.set(
            profileId = PlaybackProfileId(profileManager.activeProfileId.value.toString()),
            channels = lineup,
        )
        closeMatch()
        onPlay(match.channel.contentId)
    }

    private companion object {
        const val TAG = "SportsHubViewModel"
    }
}
