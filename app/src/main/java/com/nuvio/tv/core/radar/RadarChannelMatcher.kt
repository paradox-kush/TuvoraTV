package com.nuvio.tv.core.radar

import com.nuvio.tv.core.epg.EpgLang
import com.nuvio.tv.core.epg.EpgMirrorRepository
import com.nuvio.tv.core.epg.EpgNorm
import com.nuvio.tv.core.iptv.IptvClientFactory
import com.nuvio.tv.core.iptv.XtreamChannel
import com.nuvio.tv.core.iptv.XtreamClient
import com.nuvio.tv.core.iptv.XtreamItemRegistry
import com.nuvio.tv.core.iptv.XtreamKind
import com.nuvio.tv.core.iptv.XtreamProgram
import com.nuvio.tv.core.iptv.XtreamResolvedItem
import com.nuvio.tv.core.iptv.isXtream
import com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy
import com.nuvio.tv.core.iptv.overlay.IptvOverlayRepository
import com.nuvio.tv.core.iptv.overlay.OverlaySnapshot
import com.nuvio.tv.data.local.XtreamAccountStore
import com.nuvio.tv.domain.model.ContentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Which of MY channels is showing this match?" — TV twin of NuvioMobile's matcher.
 * Three signals, strongest first (see research/epg-matching in the project workspace):
 *
 *  1. Canonical-EPG programme search — the mirror's programme window is searched for the
 *     event (team/event tokens) and hits join back to provider channels through the
 *     persisted channel mappings. This is what finds "BBC One" for a World Cup match:
 *     the event study resolved 50-64 channels/event vs ≤10 for name matching alone.
 *  2. TheSportsDB broadcaster listings (via the edge function's tv action, premium key:
 *     61 stations for a WC quarter-final) — matched to channel names, carries the country.
 *  3. Channel-NAME matching (the original path) — still the only signal for panels whose
 *     channels map onto nothing and for league-branded 24/7 channels.
 *
 * Core scoring is source-agnostic over [CandidateChannel]s, and so is assembly: every enabled
 * playlist contributes its live lineup through [IptvClientFactory], so Xtream panels, M3U
 * playlists and Stalker portals all get matched (see radar-feature-requirements.md §5). The two
 * paths that stay Xtream-only are [replayFor] (timeshift has no Stalker/M3U equivalent) and
 * [findRecordings] (the TMDB match index only ever indexes Xtream catalogs).
 */
@Singleton
class RadarChannelMatcher @Inject constructor(
    private val xtreamClient: XtreamClient,
    private val accountStore: XtreamAccountStore,
    private val registry: XtreamItemRegistry,
    private val matchIndex: com.nuvio.tv.core.iptv.match.XtreamMatchIndex,
    private val resolver: com.nuvio.tv.core.iptv.match.XtreamTmdbResolver,
    private val epgMirror: EpgMirrorRepository,
    private val contentDb: com.nuvio.tv.core.iptv.content.IptvContentDb,
    private val clientFactory: IptvClientFactory,
    private val catchUp: com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator,
    private val refreshStore: com.nuvio.tv.core.iptv.refresh.IptvRefreshStore,
    private val overlayRepository: IptvOverlayRepository,
) {
    data class CandidateChannel(
        val playlistId: String,
        val playlistName: String,
        val contentId: String,
        val name: String,
        val logo: String?,
        val streamId: Int,
        val streamUrl: String,
        /** The provider's own guide id for this channel — joins provider-EPG hits back. */
        val epgChannelId: String? = null,
        /** Channel offers catch-up (Xtream tv_archive) — enables Replay for past fixtures. */
        val hasArchive: Boolean = false,
        /** An M3U playlist's own catch-up settings for this channel (null on Xtream/Stalker, or none). */
        val m3uCatchUp: com.nuvio.tv.core.iptv.M3uCatchUpInfo? = null,
        val catalogRevision: String = "",
    )

    /** A provider VOD entry that looks like a recording of the fixture. */
    data class RecordingHit(
        val contentId: String,
        val name: String,
        val poster: String?,
        val playlistName: String,
    )

    /** How a channel earned its place in the sheet (drives the "via EPG"/country chips). */
    enum class MatchVia { NAME, EPG, LISTING }

    data class ChannelMatch(
        val channel: CandidateChannel,
        val programme: XtreamProgram?,
        val score: Int,
        val via: MatchVia = MatchVia.NAME,
        /** Short language/region tag ("FR", "AR") or the broadcaster country ("France"). */
        val language: String? = null,
        /** Evidence tier: time-aligned guide/listing, possible event identity, or competition only. */
        val confidence: MatchConfidence = MatchConfidence.LEAGUE,
        val evidence: SportsMatchEvidence? = null,
    )

    // Live lists once per account per session (26k channels on real panels).
    private val channelCache = ConcurrentHashMap<String, List<XtreamChannel>>()
    private val cacheMutex = Mutex()
    private val loadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val lineupLoads = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<List<XtreamChannel>>>()
    private val categoryNameCache = ConcurrentHashMap<String, List<IptvHiddenItemsPolicy.NamedCategory>>()
    private val categoryNameMutex = Mutex()
    private val matcherGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Loads and caches every playlist's live lineup (up to ~26k channels per panel, once per process). The first
     * [match] after a cold start pays this whole cost, which is what made the game screen's bounded channel lookup
     * time out on the first open after an install/restart. Calling this early (Sports hub open) moves that cost out of
     * the lookup; it is idempotent and shares the cache and its mutex with [match], so concurrent calls fetch once.
     */
    suspend fun warm() {
        assembleCandidates()
    }

    /** The visible lineup (selection and hidden groups applied) and the hidden-channel test for matched channels. */
    private data class Assembled(
        val candidates: List<CandidateChannel>,
        val hiddenChannels: ((playlistId: String, name: String, epgChannelId: String?) -> Boolean)?,
    )

    suspend fun match(
        fixture: RadarFixture,
        league: RadarLeague?,
        stations: List<RadarTvStation> = emptyList(),
        stationLookup: (suspend () -> List<RadarTvStation>)? = null,
        onPartial: (List<ChannelMatch>) -> Unit = {},
    ): List<ChannelMatch> = withContext(Dispatchers.Default) {
        // Legit fallback: broadcaster listings only add matches; without them name/guide matching still runs.
        val stationTask = stationLookup?.let { lookup -> async {
            try { withTimeoutOrNull(4_000L) { lookup() }.orEmpty() }
            catch (error: CancellationException) { throw error } catch (_: Exception) { emptyList() }
        } }
        val generation = matcherGeneration.get()
        val keywords = league?.keywords.orEmpty()
        val prepared = SportsEventMatchEngine.prepare(fixture, keywords)
        val homeRegion = SportsBroadcastRegionPolicy.regionOfCountry(fixture.country)
        val (candidates, hiddenChannels) = assembleCandidates()
        // What the viewer hid is decided per MATCHED channel (one identity hash each, memoised for this lookup), never
        // for the whole lineup: see SportsChannelVisibilityPolicy.
        val hiddenMemo = HashMap<String, Boolean>()
        fun visible(c: CandidateChannel) = hiddenChannels == null ||
            !hiddenMemo.getOrPut(c.contentId) { hiddenChannels(c.playlistId, c.name, c.epgChannelId) }
        fun merge(matches: List<ChannelMatch>) = mergeMatches(matches.filter { visible(it.channel) })
        val named = ArrayList<ChannelMatch>()
        candidates.forEachIndexed { i, c ->
            // Cooperative: a 55k-channel lineup must not hold a cancelled (timed-out) lookup on the CPU.
            if (i % 4096 == 0) ensureActive()
            if (!SportsEventMatchEngine.nameMayMatch(prepared, c.name)) return@forEachIndexed
            val evidence = SportsEventMatchEngine.name(prepared, c.name)
            if (evidence.strength == 0) return@forEachIndexed
            named += ChannelMatch(c, programme = null,
                score = evidence.strength + SportsBroadcastRegionPolicy.homeRegionBoost(c.name, homeRegion),
                confidence = evidence.confidence, evidence = evidence)
        }
        val namedPool = named.sortedWith(matchOrder).asSequence().filter { visible(it.channel) }.take(NAME_POOL_CAP).toList()
        if (generation != matcherGeneration.get()) return@withContext emptyList()
        onPartial(merge(namedPool))

        // Read the local guides before any provider probes. These queries never fetch a catalog.
        val cached = coroutineScope {
            val mirror = async { mirrorMatches(candidates, prepared) }
            val provider = async { providerEpgMatches(candidates, prepared) }
            mirror.await() + provider.await() + stationMatches(candidates, stations, homeRegion)
        }
        if (generation != matcherGeneration.get()) return@withContext emptyList()
        onPartial(merge(namedPool + cached))
        val local = cached + stationMatches(candidates, stationTask?.await().orEmpty(), homeRegion)
        if (generation != matcherGeneration.get()) return@withContext emptyList()
        onPartial(merge(namedPool + local))
        val resolved = local.filter { it.via == MatchVia.EPG && it.confidence == MatchConfidence.CONFIRMED }
            .map { it.channel.contentId }.toSet()
        // Generic sports channels are probe candidates only. They never pad displayed results.
        // B141: one normalisation per channel (was one per marker, per channel, per fixture open).
        // Lazy: the generic-channel scan stops at the first few visible candidates instead of normalising the lineup.
        val probed = if (fixture.startEpochMs == null || resolved.isNotEmpty()) emptyList() else coroutineScope {
            val probeCandidates = (namedPool.asSequence().map { it.channel } +
                candidates.asSequence().filter { SportsGenericChannelPolicy.isGenericSportName(it.name) }
            ).distinctBy { it.contentId }.filterNot { it.contentId in resolved }.filter(::visible).take(EPG_PROBE_CAP).toList()
            val semaphore = Semaphore(EPG_CONCURRENCY)
            probeCandidates.map { c -> async {
                semaphore.withPermit {
                    val programmes = withTimeoutOrNull(3_000L) { cachedProbe(c) }.orEmpty()
                    bestProgramme(programmes, prepared)?.let { hit ->
                        ChannelMatch(c, programme = hit.first,
                            score = MIRROR_BASE_SCORE + hit.second.strength / 10,
                            via = MatchVia.EPG, confidence = hit.second.confidence, evidence = hit.second)
                    }
                }
            } }.awaitAll().filterNotNull()
        }
        if (generation != matcherGeneration.get()) emptyList() else merge(namedPool + local + probed)
    }

    private val matchOrder = compareByDescending<ChannelMatch> { SportsEventMatchEngine.rank(it.confidence) }
        .thenByDescending { it.evidence?.strength ?: it.score }
        .thenByDescending { it.score }
        .thenBy { it.channel.contentId }

    /** Keep source, confidence and programme together; preferences are only a tie-breaker. */
    internal fun mergeMatches(matches: List<ChannelMatch>): List<ChannelMatch> = matches
        .filter { it.evidence?.strength != 0 }
        .sortedWith(matchOrder).distinctBy { it.channel.contentId }.take(RESULT_CAP)

    private val probeMutex = Mutex()
    private val probeCache = mutableMapOf<String, Pair<Long, List<XtreamProgram>>>()
    private val probeLocks = List(16) { Mutex() }

    private suspend fun cachedProbe(channel: CandidateChannel): List<XtreamProgram> {
        val key = matcherGeneration.get().toString() + ":" + channel.playlistId + ":" + channel.streamId + ":" + channel.name + ":" + channel.epgChannelId + ":" + channel.catalogRevision
        val lock = probeLocks[(key.hashCode() and Int.MAX_VALUE) % probeLocks.size]
        return lock.withLock probe@{
            val now = RadarTime.nowMs()
            val cached = probeMutex.withLock { probeCache[key] }
            if (cached != null && now >= cached.first && now - cached.first < 5 * 60_000L) return@probe cached.second
            // Legit fallback: one channel's short EPG is a probe that only adds evidence (cached 5 min, then re-asked).
            val programmes = try { epgFor(channel) }
                catch (error: CancellationException) { throw error } catch (_: Exception) { emptyList() }
            probeMutex.withLock {
                if (probeCache.size >= 128) {
                    val oldest = probeCache.minByOrNull { it.value.first }?.key
                    if (oldest != null) probeCache.remove(oldest)
                }
                probeCache[key] = now to programmes
            }
            programmes
        }
    }

    /**
     * Tier-1b: the provider's own ingested XMLTV, searched in bulk for the fixture and joined
     * back by the channel's own guide id.
     *
     * Costs one local query per playlist and no network, so unlike the get_short_epg probe it
     * doesn't need a channel-name filter in front of it. That filter is what made a Liga MX
     * fixture unmatchable: a Mexican channel scored 0 on name, was dropped before any guide
     * was consulted, and the sheet fell through to generic "has the word sport in it" hits.
     */
    private suspend fun providerEpgMatches(
        candidates: List<CandidateChannel>,
        prepared: SportsEventMatchEngine.Prepared,
    ): List<ChannelMatch> {
        val startMs = prepared.fixture.startEpochMs ?: return emptyList()
        val tokens = prepared.searchTokens
        if (tokens.isEmpty()) return emptyList()
        return buildList {
            for ((playlistId, chans) in candidates.groupBy { it.playlistId }) {
                val byEpgId = chans.filter { !it.epgChannelId.isNullOrBlank() }.groupBy { it.epgChannelId }
                if (byEpgId.isEmpty()) continue
                // Legit fallback: a local guide read only adds matches; the lineup itself already failed loudly if it failed.
                val hits = try { contentDb.epgSearch(playlistId, tokens,
                    startMs - PROGRAMME_WINDOW_BACK_MS, startMs + PROGRAMME_WINDOW_AHEAD_MS)
                } catch (error: CancellationException) { throw error } catch (_: Exception) { emptyList() }
                for (p in hits) {
                    val scored = SportsEventMatchEngine.programme(prepared, p.title, p.desc.orEmpty(), p.startMs, p.endMs)
                    if (scored.strength == 0) continue
                    for (channel in byEpgId[p.channelId].orEmpty()) add(ChannelMatch(
                        channel, programme = XtreamProgram(p.title, p.desc.orEmpty(), p.startMs, p.endMs, false),
                        score = MIRROR_BASE_SCORE + scored.strength / 10,
                        via = MatchVia.EPG, confidence = scored.confidence, evidence = scored))
                }
            }
        }
    }

    private suspend fun mirrorMatches(
        candidates: List<CandidateChannel>,
        prepared: SportsEventMatchEngine.Prepared,
    ): List<ChannelMatch> {
        val startMs = prepared.fixture.startEpochMs ?: return emptyList()
        if (prepared.searchTokens.isEmpty()) return emptyList()
        // Legit fallback: the guide mirror is an extra match tier, never the lineup.
        val hits = try { epgMirror.programmesInWindow(prepared.searchTokens,
            startMs - PROGRAMME_WINDOW_BACK_MS, startMs + PROGRAMME_WINDOW_AHEAD_MS)
        } catch (error: CancellationException) { throw error } catch (_: Exception) { emptyList() }
        val byGuide = hits.mapNotNull { p ->
            val scored = SportsEventMatchEngine.programme(prepared, p.title, p.desc.orEmpty(), p.startMs, p.endMs)
            if (scored.strength > 0) Triple(p.channelId, p, scored) else null
        }.groupBy { it.first }.mapValues { (_, rows) -> rows.maxBy { SportsEventMatchEngine.rank(it.third.confidence) * 1000 + it.third.strength } }
        if (byGuide.isEmpty()) return emptyList()
        return buildList {
            for ((playlistId, chans) in candidates.groupBy { it.playlistId }) {
                // Legit fallback: no mirror mapping just means no mirror-tier matches for this playlist.
                val mapping = try { epgMirror.mappingFor(playlistId) }
                    catch (error: CancellationException) { throw error } catch (_: Exception) { emptyMap() }
                for (c in chans) {
                    val epgId = mapping[c.streamId] ?: continue
                    val (_, p, scored) = byGuide[epgId] ?: continue
                    add(ChannelMatch(c, programme = XtreamProgram(p.title, p.desc.orEmpty(), p.startMs, p.endMs, false),
                        score = MIRROR_BASE_SCORE + scored.strength / 10, via = MatchVia.EPG,
                        language = EpgLang.of(epgId, c.name, p.title), confidence = scored.confidence, evidence = scored))
                }
            }
        }
    }

    private fun stationMatches(
        candidates: List<CandidateChannel>,
        stations: List<RadarTvStation>,
        homeRegion: String?,
    ): List<ChannelMatch> {
        if (stations.isEmpty()) return emptyList()
        // coreNorm costs ~130 us a name on a 4-core Onn box (7.3 s for a 55k lineup, per lookup). A channel can equal a
        // station (whole core, squashed core, or brand) only if its core's first token and the station core's first
        // token are prefixes of one another, so only those channels pay for coreNorm.
        val stationLeads = stations.mapNotNull { st -> st.channel?.let { EpgNorm.coreNorm(it).substringBefore(' ') } }
            .filter { it.isNotEmpty() }.toSet()
        if (stationLeads.isEmpty()) return emptyList()
        val byCore = HashMap<String, MutableList<CandidateChannel>>()
        val bySquash = HashMap<String, MutableList<CandidateChannel>>()
        for (c in candidates) {
            if (EpgNorm.coreLeadCandidates(c.name).none { lead -> stationLeads.any { lead.startsWith(it) || it.startsWith(lead) } }) continue
            val core = EpgNorm.coreNorm(c.name)
            if (core.isEmpty()) continue
            byCore.getOrPut(core) { mutableListOf() }.add(c)
            bySquash.getOrPut(EpgNorm.squash(core)) { mutableListOf() }.add(c)
        }
        return buildList {
            for (st in stations) {
                val raw = st.channel ?: continue
                val core = EpgNorm.coreNorm(raw)
                if (core.isEmpty()) continue
                // Exact whole-name first, then the country-tail-dropped brand ("NFL Network US" -> "nfl network").
                val brand = dropStationCountryTail(core)
                val found = byCore[core] ?: bySquash[EpgNorm.squash(core)]
                    ?: (if (brand != core) byCore[brand] ?: bySquash[EpgNorm.squash(brand)] else null)
                    ?: continue
                // The station broadcasts to one region; coreNorm strips a channel's country PREFIX, so
                // "USA: ESPN 2" and "NL: ESPN 2" both look like "espn 2" and one country's feed would
                // otherwise confirm every same-brand channel the user owns. Gate on region alignment.
                val stationRegion = SportsBroadcastRegionPolicy.regionOfCountry(st.country)
                    ?: SportsBroadcastRegionPolicy.regionOfChannel(raw)
                val score = LISTING_SCORE + SportsBroadcastRegionPolicy.listingScoreDelta(stationRegion, homeRegion)
                for (c in found) {
                    if (!SportsBroadcastRegionPolicy.listingAccepts(stationRegion, c.name)) continue
                    if (!SportsEventMatchEngine.compatibleStation(c.name, raw)) continue
                    val confidence = SportsBroadcastRegionPolicy.listingConfidence(stationRegion, SportsBroadcastRegionPolicy.regionOfChannel(c.name))
                    // A fixture-specific listing keeps its evidence across regions; unknown feed territory remains possible.
                    add(ChannelMatch(c, programme = null, score = score, via = MatchVia.LISTING, language = st.country, confidence = confidence, evidence = SportsMatchEvidence(SportsEvidenceSource.LISTING, confidence, LISTING_SCORE, listOf("fixture_broadcaster_listing"))))
                }
            }
        }
    }

    /** "bein sports 1 france" -> "bein sports 1" (listing names often carry the country). */
    private fun dropStationCountryTail(core: String): String {
        val toks = core.split(" ")
        return if (toks.size > 1 && toks.last() in STATION_COUNTRY_TAILS) toks.dropLast(1).joinToString(" ") else core
    }

    /**
     * A replayable programme on a matched channel — everything the play step needs to start the
     * catch-up walk. Built at sheet time; the walk itself begins only in [beginReplay], because
     * [CatchUpPlaybackCoordinator][com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator] single-flights
     * one walk per account, and a sheet full of archived channels beginning eagerly would each
     * supersede the last.
     */
    data class SportsReplay(
        val playlistId: String,
        val channelContentId: String,
        val channelName: String,
        val logo: String?,
        val streamId: Int,
        /** The player-facing title ("ESPN · Replay"). */
        val title: String,
        val programmeTitle: String,
        val programmeStartMs: Long,
        val programmeEndMs: Long,
        /** An M3U channel's own live URL and catch-up settings: selects the playlist's walk over the Xtream dialects. */
        val liveUrl: String? = null,
        val m3uCatchUp: com.nuvio.tv.core.iptv.M3uCatchUpInfo? = null,
    )

    /**
     * Catch-up Replay for a started/finished fixture on an archived channel: the programme bounds
     * the walk will replay, from the matched EPG programme when there is one, else a default
     * window opening 15 minutes before kickoff. Null when no archive/not started/not replayable.
     */
    suspend fun replayFor(match: ChannelMatch, fixture: RadarFixture): SportsReplay? {
        val start = fixture.startEpochMs ?: return null
        if (!match.channel.hasArchive || start > RadarTime.nowMs()) return null
        val account = accountStore.accounts.first().firstOrNull { it.id == match.channel.playlistId }
            ?: return null
        // The same rule the guide's replays play by, and the coordinator is the one place that knows
        // it: an Xtream panel with credentials, or an M3U channel whose playlist carries its own
        // catch-up settings. A Stalker portal builds archive links from its own programme ids, which
        // a Sports fixture does not have.
        if (!catchUp.supports(account) && !catchUp.supports(account, match.channel.m3uCatchUp)) return null
        val programme = match.programme
        val replayStart = programme?.startMs?.takeIf { it > 0 } ?: (start - 15 * 60 * 1000L)
        val durationMin = (((programme?.endMs ?: 0L) - (programme?.startMs ?: 0L)) / 60_000L)
            .toInt().takeIf { it in 30..360 } ?: 165
        return SportsReplay(
            playlistId = account.id,
            channelContentId = match.channel.contentId,
            channelName = match.channel.name,
            logo = match.channel.logo,
            streamId = match.channel.streamId,
            title = "${match.channel.name} · Replay",
            programmeTitle = programme?.title ?: "Replay",
            programmeStartMs = replayStart,
            programmeEndMs = replayStart + durationMin * 60_000L,
            liveUrl = match.channel.streamUrl.takeIf { it.isNotBlank() },
            m3uCatchUp = match.channel.m3uCatchUp,
        )
    }

    /**
     * Starts the replay's catch-up session — the same coordinator the guide's replays go through
     * (WP5), so the player inherits the flag, the gates and the dialect walk with the account's
     * container preference and winner memory. The session id is registered like every other Sports
     * play so the live route resolves it; the URL it carries is the walk's FIRST attempt, and the
     * player advances the walk in place on transport failure.
     */
    suspend fun beginReplay(replay: SportsReplay): com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator.Session? {
        val account = accountStore.accounts.first().firstOrNull { it.id == replay.playlistId }
            ?: return null
        val session = catchUp.begin(
            account = account,
            channelContentId = replay.channelContentId,
            channelName = replay.channelName,
            streamId = replay.streamId,
            programme = com.nuvio.tv.core.iptv.CatchUpPlaybackCoordinator.Programme(
                title = replay.programmeTitle,
                startMs = replay.programmeStartMs,
                endMs = replay.programmeEndMs,
            ),
            nowMs = RadarTime.nowMs(),
            // An M3U channel takes the playlist's own walk, exactly like the guide's replay.
            liveUrl = replay.liveUrl,
            m3uCatchUp = replay.m3uCatchUp,
        ) ?: return null
        registry.register(
            XtreamResolvedItem(
                id = session.contentId, type = ContentType.TV, name = replay.title, poster = replay.logo,
                streamUrl = session.url, kind = XtreamKind.LIVE, accountId = account.id, streamId = replay.streamId,
            )
        )
        return session
    }

    /**
     * Provider VOD entries that look like recordings of this fixture, from the SAME SQLite
     * catalog index the TMDB matcher builds. Registered so OK opens the native detail.
     */
    suspend fun findRecordings(fixture: RadarFixture): List<RecordingHit> {
        val start = fixture.startEpochMs ?: return emptyList()
        if (start > RadarTime.nowMs()) return emptyList()
        val homeTokens = teamTokens(fixture.home)
        val awayTokens = teamTokens(fixture.away)
        val eventTokens = teamTokens(fixture.event)
        val queries = buildList {
            homeTokens.firstOrNull()?.let(::add)
            awayTokens.firstOrNull()?.let(::add)
            if (isEmpty()) eventTokens.take(2).forEach(::add)
        }.distinct()
        if (queries.isEmpty()) return emptyList()

        // Only real Xtream panels: the match index + player_api VOD URLs don't exist for M3U/Stalker.
        val accounts = accountStore.accounts.first().filter { it.availableOnDevice && it.isXtream() }
        val hits = LinkedHashMap<String, RecordingHit>()
        for (account in accounts) {
            kotlinx.coroutines.withTimeoutOrNull(INDEX_WAIT_MS) {
                resolver.ensureIndexed(account, com.nuvio.tv.core.iptv.match.MatchKind.MOVIE)
            }
            for (q in queries) {
                matchIndex.searchByName(account.id, com.nuvio.tv.core.iptv.match.MatchKind.MOVIE, q, 30).forEach { item ->
                    val text = normalize(item.name)
                    if (!SportsRecordingMatchPolicy.accepts(homeTokens, awayTokens, eventTokens) { hits(text, it) }) {
                        return@forEach
                    }
                    val contentId = XtreamItemRegistry.vodId(account.id, item.sid)
                    registry.register(
                        XtreamResolvedItem(
                            id = contentId, type = ContentType.MOVIE, name = item.name, poster = item.poster,
                            streamUrl = xtreamClient.buildStreamUrl(account, "movie", item.sid, item.ext ?: "mp4"),
                            accountId = account.id, streamId = item.sid,
                        )
                    )
                    hits.getOrPut(contentId) { RecordingHit(contentId, item.name, item.poster, account.name) }
                }
            }
            if (hits.size >= RECORDING_CAP) break
        }
        return hits.values.take(RECORDING_CAP)
    }

    fun resetForProfile() {
        matcherGeneration.incrementAndGet()
        channelCache.clear()
        categoryNameCache.clear()
        // Profile switch / sign-out: an in-flight download belongs to the old profile's playlists.
        lineupLoads.values.forEach { it.cancel() }
        lineupLoads.clear()
    }

    /** Downloads still running (tests and diagnostics). */
    internal fun inFlightLineupLoads(): Int = lineupLoads.size

    /** Overall budget for one playlist download: a hung panel ends as a surfaced failure, never an endless background job. */
    internal var lineupDeadlineMs: Long = 120_000L

    /** How long a lookup waits for ONE playlist's lineup before moving on without it. */
    internal var accountWaitMs: Long = 4_000L

    // --- source assembly ------------------------------------------------------

    private suspend fun assembleCandidates(): Assembled {
        // Every enabled playlist, whatever its source: the factory hands back the Xtream
        // player_api client, the M3U catalog client, or the Stalker portal session as needed.
        val overlay = try { overlayRepository.freshSnapshot() }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { OverlaySnapshot.EMPTY }
        val accounts = withContext(Dispatchers.IO) {
            accountStore.accounts.first().filter {
                it.availableOnDevice && it.typeEnabled(com.nuvio.tv.core.iptv.XtreamAccount.TYPE_LIVE) &&
                    it.categorySelections.live?.isEmpty() != true
            }
        }
        // Start (or join) EVERY playlist's download before waiting on any: started one after another, each behind the
        // previous playlist's wait, three cold panels took up to 3 x accountWaitMs inside a 6 s lookup.
        val loads = withContext(Dispatchers.IO) { accounts.map { account -> account to lineupFor(account) } }
        // One shared wait: a playlist not ready by then is matched without; its download keeps running in the
        // background and its channels join the next lookup (Retry / next open).
        val waitUntil = System.nanoTime() + accountWaitMs * 1_000_000L
        val candidates = buildList {
            for ((account, load) in loads) {
                val (catalogKey, lineup) = load
                val channels = lineup?.let { deferred ->
                    val remainingMs = ((waitUntil - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
                    if (deferred.isCompleted) deferred.await() else withTimeoutOrNull(remainingMs) { deferred.await() }
                } ?: channelCache[catalogKey] ?: emptyList()
                val categoryNames = if (SportsChannelVisibilityPolicy.needsCategoryNames(account, overlay)) {
                    withContext(Dispatchers.IO) {
                        categoryNameMutex.withLock {
                            categoryNameCache[catalogKey] ?: run {
                                val result = clientFactory.clientFor(account).liveCategories(account)
                                (result.exceptionOrNull() as? CancellationException)?.let { throw it }
                                // Legit fallback: category names only drive hidden-group filtering; a failure is not cached and is re-asked.
                                val names = result.getOrDefault(emptyList()).map { IptvHiddenItemsPolicy.NamedCategory(it.id, it.name) }
                                if (result.isSuccess) {
                                    categoryNameCache.keys.removeAll { it.startsWith(account.id + ":") && it != catalogKey }
                                    categoryNameCache[catalogKey] = names
                                }
                                names
                            }
                        }
                    }
                } else emptyList()
                for (ch in SportsChannelVisibilityPolicy.groupVisible(account, channels, categoryNames, overlay)) {
                    add(
                        CandidateChannel(
                            playlistId = account.id,
                            playlistName = account.name,
                            contentId = XtreamItemRegistry.liveId(account.id, ch.streamId),
                            name = ch.name,
                            logo = ch.logo,
                            streamId = ch.streamId,
                            streamUrl = ch.streamUrl,
                            epgChannelId = ch.epgChannelId,
                            hasArchive = ch.hasArchive,
                            m3uCatchUp = ch.m3uCatchUp,
                            catalogRevision = catalogKey,
                        )
                    )
                }
            }
        }
        return Assembled(candidates, SportsChannelVisibilityPolicy.hiddenChannels(overlay))
    }

    /**
     * The playlist's catalog key and its lineup download: null when the lineup is already cached (read it from
     * [channelCache]), else the shared in-flight load, started here when none is running.
     */
    private suspend fun lineupFor(account: com.nuvio.tv.core.iptv.XtreamAccount): Pair<String, kotlinx.coroutines.Deferred<List<XtreamChannel>>?> {
        // A panel can return hundreds of thousands of rows. Keep transport and portal
        // work off the computation pool; conversion resumes on Default with match().
        val catalogKey = account.id + ":" + account.hashCode() + ":" + contentDb.builtAt(account.id) + ":" + refreshStore.lastCheckedMs(account.id) + ":" + matcherGeneration.get()
        // A playlist edit changes the catalog key: its older in-flight download is now stale.
        lineupLoads.keys.filter { it.startsWith(account.id + ":") && it != catalogKey }
            .forEach { stale -> lineupLoads.remove(stale)?.cancel() }
        if (channelCache[catalogKey] != null) return catalogKey to null
        val load = lineupLoads.computeIfAbsent(catalogKey) {
            // Re-checked under the map's per-key lock: a load that finished between the check above and here has
            // already cached its lineup (cache write happens before its finally-remove), so start no second download.
            if (channelCache[catalogKey] != null) return@computeIfAbsent alreadyCached
            // The load runs in the matcher's OWN scope: a caller that gives up (the game screen's bounded
            // lookup) cancels only its wait, never the load, so the next attempt finds it finished or
            // still running instead of restarting a multi-second panel download from zero.
            loadScope.async {
                try {
                    // A hung panel ends as a failure the caller sees (the game screen shows "couldn't check", with Retry).
                    kotlinx.coroutines.withTimeoutOrNull(lineupDeadlineMs) {
                        val t0 = android.os.SystemClock.elapsedRealtime()
                        // A failed download fails the load, exactly like a hung one: read as an empty lineup it
                        // told the game screen "no channel shows this" instead of "couldn't check" (Retry).
                        clientFactory.clientFor(account).liveChannels(account)
                            .getOrThrow()
                            .also { android.util.Log.i("RadarChannelMatcher", "lineup download ${it.size} rows in ${android.os.SystemClock.elapsedRealtime() - t0} ms") }
                            // Only cache success — this is an app-lifetime singleton, and caching a
                            // transient panel failure would leave matching dead until restart.
                            .also { channels ->
                                if (channels.isNotEmpty()) {
                                    channelCache.keys.removeAll { it.startsWith(account.id + ":") && it != catalogKey }
                                    channelCache[catalogKey] = channels
                                }
                            }
                    } ?: throw IllegalStateException("playlist lineup download timed out")
                } finally {
                    lineupLoads.remove(catalogKey)
                }
            }
        }
        if (load === alreadyCached) {
            lineupLoads.remove(catalogKey, alreadyCached)
            return catalogKey to null
        }
        return catalogKey to load
    }

    /** Marker for "the lineup landed in [channelCache] while we were starting a load": never awaited. */
    private val alreadyCached: kotlinx.coroutines.Deferred<List<XtreamChannel>> = kotlinx.coroutines.CompletableDeferred(emptyList())

    private suspend fun epgFor(channel: CandidateChannel): List<XtreamProgram> {
        val account = accountStore.accounts.first().firstOrNull { it.id == channel.playlistId }
            ?: return emptyList()
        // Source-correct: Stalker answers get_short_epg (or its bulk EPG), M3U has no per-channel
        // guide and returns empty — the mirror tier still covers M3U channels that map to an id.
        return clientFactory.clientFor(account).shortEpg(account, channel.streamId, limit = 8)
            .getOrDefault(emptyList())
    }

    // --- scoring (pure) --------------------------------------------------------

    private fun bestProgramme(
        programmes: List<XtreamProgram>,
        prepared: SportsEventMatchEngine.Prepared,
    ): Pair<XtreamProgram, SportsMatchEvidence>? = programmes.mapNotNull { p ->
        val evidence = SportsEventMatchEngine.programme(prepared, p.title, p.description, p.startMs, p.endMs)
        if (evidence.strength > 0) p to evidence else null
    }.maxByOrNull { SportsEventMatchEngine.rank(it.second.confidence) * 1000 + it.second.strength }

    private fun normalize(s: String?): String = SportsEventMatchEngine.normalize(s)

    /**
     * Short single tokens must match on WORD BOUNDARIES — plain substring makes "epl" hit
     * "replay" and "wc" hit anything — while longer/multi-word keywords keep substring
     * semantics ("premier league" should hit "premier league tv").
     */
    private fun hits(normalizedText: String, keyword: String): Boolean =
        if (keyword.length < 5 && ' ' !in keyword) " $normalizedText ".contains(" $keyword ")
        else normalizedText.contains(keyword)

    private fun teamTokens(team: String?): List<String> =
        normalize(team).split(" ").filter { it.length > 2 && it !in STOP_TOKENS }

    private companion object {
        const val NAME_POOL_CAP = 200
        const val EPG_PROBE_CAP = 6
        const val EPG_CONCURRENCY = 2
        /** Sheet capacity now that EPG/listing tiers surface worldwide airings (was 10). */
        const val RESULT_CAP = 40
        /** Mirror-EPG hits outrank every name tier; listing hits sit between. */
        const val MIRROR_BASE_SCORE = 100
        const val LISTING_SCORE = 80
        const val PROGRAMME_WINDOW_BACK_MS = 45 * 60 * 1000L
        const val PROGRAMME_WINDOW_AHEAD_MS = 4 * 60 * 60 * 1000L
        const val RECORDING_CAP = 6
        const val INDEX_WAIT_MS = 12_000L

        /** Trailing country words TheSportsDB appends to station names ("M4 Sport HU"). */
        val STATION_COUNTRY_TAILS = setOf(
            "uk", "us", "usa", "ca", "au", "nz", "fr", "france", "de", "germany", "it", "italy",
            "es", "spain", "pt", "portugal", "nl", "netherlands", "be", "mx", "mexico", "br",
            "brazil", "ar", "argentina", "rs", "serbia", "hu", "hr", "si", "sk", "cz", "pl",
            "ro", "bg", "gr", "tr", "il", "za", "ie", "ireland", "is", "iceland", "no", "norway",
            "se", "sweden", "fi", "finland", "dk", "denmark", "ch", "at", "hd",
        )
        val STOP_TOKENS = setOf("fc", "cf", "sc", "afc", "rc", "cd", "ac", "de", "the", "club", "los", "las")
    }
}
