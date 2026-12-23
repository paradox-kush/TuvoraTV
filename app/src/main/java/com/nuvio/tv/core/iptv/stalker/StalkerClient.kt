package com.nuvio.tv.core.iptv.stalker

import android.util.Log
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.nuvio.tv.core.iptv.IptvClient
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.XtreamAccountInfo
import com.nuvio.tv.core.iptv.IptvCatalogFreshness
import com.nuvio.tv.core.iptv.XtreamCategory
import com.nuvio.tv.core.iptv.XtreamChannel
import com.nuvio.tv.core.iptv.XtreamEpisode
import com.nuvio.tv.core.iptv.XtreamMovie
import com.nuvio.tv.core.iptv.XtreamProgram
import com.nuvio.tv.core.iptv.XtreamSeriesDetail
import com.nuvio.tv.core.iptv.XtreamSeriesItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * An [IptvClient] backed by a Stalker portal (MAG/Ministra). Browses via the stateful
 * [StalkerSession] (handshake + get_profile + itv/vod/series get_ordered_list) and maps the raw
 * `{"js": …}` responses to the SAME domain models Xtream emits, so the whole hybrid lane (registry
 * ids, native detail, direct-stream playback) is identical downstream.
 *
 * PLAYBACK: [resolveStreamUrl] calls `create_link` FRESH at play time and strips the launcher
 * prefix. The returned URL carries a single-use / time-limited `play_token`, so it is NEVER cached —
 * the registry item's stream URL is a placeholder, and every play resolves anew (see the stream
 * short-circuit + the live guide's resolve-before-tune).
 */
@Singleton
class StalkerClient @Inject constructor(
    private val sessions: StalkerSessionManager,
    private val contentDb: com.nuvio.tv.core.iptv.content.IptvContentDb,
    /** Step 0.3: browse walks the playlist's backup portals; create_link uses the ACTIVE one only. */
    private val failover: com.nuvio.tv.core.iptv.PlaylistServerFailover,
) : IptvClient {

    // Browse-time rows keyed accountId:type:id — see [row]. This is what keeps play/detail from
    // re-paging the whole catalog (the request storm that got a live portal to block us).
    private val rowCache = ConcurrentHashMap<String, JsonObject>()

    @Volatile private var lastResolveErrorInternal: String? = null

    /** Why the last create_link refused, when the portal said something specific. */
    override val lastResolveError: String? get() = lastResolveErrorInternal

    /** A row's use_http_tmp_link/use_load_balancing verdicts (null = key absent on the row). */
    private data class LinkFlags(val useHttpTmpLink: Boolean?, val useLoadBalancing: Boolean?)

    // Static-vs-mint evidence per row, keyed like [rowCache] — small enough to keep for the whole
    // lineup (the raw 13MB rows are NOT retained; get_all_channels items never enter rowCache).
    private val linkFlags = ConcurrentHashMap<String, LinkFlags>()

    // The live lineup per account (one get_all_channels request, filtered client-side) + each
    // channel's create_link `cmd`. Mapped to the domain model so the raw 13MB JSON isn't retained.
    // The live lineup lives in IptvContentDb (P6): one get_all_channels per LINEUP_TTL_MS,
    // replaced wholesale via replaceLiveLineup, every browse a local indexed read. That kills the
    // 13MB re-download every cold start AND makes a favorited channel playable offline — the cmd
    // (create_link's stable input) is persisted per row; only the single-use play URL never is.
    private val liveMutex = Mutex()

    // B275: whether each playlist's latest live resolve used the channel's static cmd (no create_link), for the failure
    // report's `stalker_link` category. In memory; read right after the resolve.
    private val liveLinkStatic = ConcurrentHashMap<String, Boolean>()

    /** True when the latest live resolve for [acc] returned the static cmd URL rather than a create_link. */
    fun lastLiveLinkWasStatic(acc: XtreamAccount): Boolean = liveLinkStatic[acc.id] == true

    // Bulk EPG lands in IptvContentDb.epg_programmes (streamed, chunk-inserted — see
    // [ensureBulkEpg]); nothing guide-sized is retained in memory anymore. This set only marks
    // portals whose get_epg_info genuinely has no data, so they use the per-channel fallback.
    private val epgUnsupported = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val epgMutex = Mutex()

    // Season rows per series (one movie_id=<id> request), keyed accountId:seriesId — see [seasonsOf].
    private val seasonCache = ConcurrentHashMap<String, List<StalkerSeason>>()
    private val seasonMutex = Mutex()

    // B02: the series dialect each portal answered with this session (StalkerSeriesDialect), and the
    // genuine-Ministra series tree: seasons keyed accountId:seriesId, episodes accountId:seasonId.
    private val seriesDialects = ConcurrentHashMap<String, StalkerSeriesDialect.Dialect>()
    private val ministraSeasons = ConcurrentHashMap<String, List<StalkerSeriesDialect.Node>>()
    private val ministraEpisodes = ConcurrentHashMap<String, List<MinistraEpisode>>()
    // UX147/UX164: playlists whose series probe ended with positive evidence of "no series section".
    private val seriesAbsentIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // B294: the portal's page size per accountId:type, learned from a page-1 reply (row windows).
    private val pageSizes = ConcurrentHashMap<String, Int>()

    /** Drop an account's cached lineup/rows (portal or MAC edited, playlist removed). */
    fun evictCaches(accountId: String) {
        pageSizes.keys.removeAll { it.startsWith("$accountId:") }
        epgUnsupported.remove(accountId)
        seasonCache.keys.removeAll { it.startsWith("$accountId:") }
        seriesDialects.remove(accountId)
        seriesAbsentIds.remove(accountId)
        ministraSeasons.keys.removeAll { it.startsWith("$accountId:") }
        ministraEpisodes.keys.removeAll { it.startsWith("$accountId:") }
        rowCache.keys.removeAll { it.startsWith("$accountId:") }
        linkFlags.keys.removeAll { it.startsWith("$accountId:") }
    }

    /**
     * One fail-over-able portal call (Step 0.3): handshake / get_profile / browse, walked across the
     * playlist's portal URLs by [com.nuvio.tv.core.iptv.PlaylistServerFailover]. Each portal keeps its
     * own session ([StalkerSessionManager.sessionFor]), so walking between them never throws an
     * authenticated session away or re-handshakes it. create_link NEVER comes through here: it is a
     * playback request and goes to the active portal only ([playbackSession]).
     */
    private suspend fun browse(acc: XtreamAccount, params: Map<String, String>): JsonElement =
        failover.run(acc, probe = { a -> sessions.sessionFor(acc, a).probe() }) { a -> sessions.sessionFor(acc, a).request(params) }

    /** The session on the playlist's ACTIVE portal — for create_link, which never fails over. */
    private fun playbackSession(acc: XtreamAccount): StalkerSession =
        sessions.sessionFor(acc, failover.activeAccount(acc))

    /**
     * B259: the identity the ACTIVE portal's session presents, for the stream request of a link this
     * client just minted. Never a network call.
     */
    fun streamIdentity(acc: XtreamAccount): StalkerStreamIdentity = playbackSession(acc).streamIdentity()

    /** Verify = handshake succeeds (session authenticates) + account_info is reachable. */
    suspend fun verify(acc: XtreamAccount): Result<Unit> = runCatching {
        // A successful get_genres proves the full handshake+get_profile+authorised-browse chain.
        browse(acc, mapOf("type" to "itv", "action" to "get_genres"))
        Unit
    }

    /** Account status for the settings row. Stalker returns expiry as free text in `phone`. */
    override suspend fun accountInfo(acc: XtreamAccount): Result<XtreamAccountInfo> = runCatching {
        val js = browse(acc, mapOf("type" to "account_info", "action" to "get_main_info"))
        val obj = js as? JsonObject ?: JsonObject()
        // `phone` is free text like "February 20, 2027" — surface it verbatim as the status.
        val expiry = obj.str("phone")?.takeIf { it.isNotBlank() }
        XtreamAccountInfo(
            status = if (expiry != null) "Active" else null,
            expiresText = expiry,
            expiresAtEpochSec = null,
            activeConnections = null,
            maxConnections = null
        )
    }

    override suspend fun liveCategories(acc: XtreamAccount): Result<List<XtreamCategory>> = runCatching {
        if (ensureLineup(acc)) {
            return@runCatching contentDb.categoriesFor(acc.id, com.nuvio.tv.core.iptv.content.IptvContentDb.TYPE_LIVE)
                .map { XtreamCategory(it.id, it.name) }
        }
        // Mirror unavailable (portal down mid-refresh with no stored lineup): live portal call.
        categories(acc, "itv", "get_genres").getOrThrow()
    }

    override suspend fun vodCategories(acc: XtreamAccount): Result<List<XtreamCategory>> =
        categories(acc, "vod", "get_categories")

    /**
     * Series categories, and the moment the portal's series dialect is learned (B02): XC-family
     * portals answer `type=series`; genuine Ministra has no such module, so its series live in the
     * `vod` categories (rows flagged `is_series`). One extra `vod` call, once per session, and only
     * on a portal whose `type=series` didn't answer.
     */
    override suspend fun seriesCategories(acc: XtreamAccount): Result<List<XtreamCategory>> {
        if (seriesDialects[acc.id] == StalkerSeriesDialect.Dialect.MINISTRA) return categories(acc, "vod", "get_categories")
        val xc = categories(acc, "series", "get_categories")
        if (xc.getOrNull()?.isNotEmpty() == true) {
            seriesDialects[acc.id] = StalkerSeriesDialect.Dialect.XC
            seriesAbsentIds.remove(acc.id)
            return xc
        }
        val failure = xc.exceptionOrNull()
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        val emptySection = (failure as? StalkerSessionUnavailableException)?.emptySection == true
        // An unavailable series module is capability evidence; a network/auth failure is not.
        if (!StalkerSeriesDialect.allowsVodFallback(failure != null, emptySection)) return xc
        val vod = categories(acc, "vod", "get_categories")
        val ministra = StalkerSeriesDialect.decide(false, vod.getOrNull()?.isNotEmpty() == true) ==
            StalkerSeriesDialect.Dialect.MINISTRA
        // UX147: "no series" is only claimed on positive evidence (see StalkerCapabilities); a failed vod
        // probe proves nothing, and unknown keeps the Series tab.
        val absent = vod.isSuccess && StalkerCapabilities.seriesAbsent(
            modulesSeriesDisabled = runCatching { sessions.sessionFor(acc).seriesModuleDisabled }.getOrNull(),
            xcEmptySection = emptySection,
            xcAnsweredEmpty = failure == null,
            xcFailedOtherwise = false,
            vodFallbackHasSeries = ministra,
        )
        if (absent) seriesAbsentIds += acc.id else seriesAbsentIds -= acc.id
        return if (ministra) {
            Log.i(TAG, "stalker: no type=series module — using the Ministra vod series tree")
            seriesDialects[acc.id] = StalkerSeriesDialect.Dialect.MINISTRA
            vod
        } else {
            xc
        }
    }

    /** True once this session's series probe positively found the portal has no series section (UX147). */
    fun seriesAbsent(acc: XtreamAccount): Boolean = acc.id in seriesAbsentIds

    /** F9: a refreshed playlist re-asks — forget the verdict so the Series tab is judged again. */
    fun forgetSeriesVerdict(accountId: String) { seriesAbsentIds.remove(accountId) }

    /** The portal's series dialect, learned once per session through [seriesCategories]. */
    private suspend fun seriesDialect(acc: XtreamAccount): StalkerSeriesDialect.Dialect =
        seriesDialects[acc.id] ?: run {
            seriesCategories(acc)
            seriesDialects[acc.id] ?: StalkerSeriesDialect.Dialect.XC
        }

    override suspend fun liveChannels(acc: XtreamAccount, categoryId: String?): Result<List<XtreamChannel>> = runCatching {
        // No lineup = the portal could not be read (nothing stored, nothing fetched). That is a FAILURE the
        // page shows with Retry — it used to read as "this category has no channels" and the row vanished.
        if (!ensureLineup(acc)) throw StalkerLineupUnavailableException()
        // B179: divider rows stay stored (saved ids resolve) but are not listed.
        com.nuvio.tv.core.iptv.ChannelSeparatorPolicy.withoutSeparators(
            contentDb.channelsFor(acc.id, categoryId).map { r ->
            XtreamChannel(
                streamId = r.sid,
                name = r.name,
                logo = r.logo?.takeIf { it.isNotBlank() }?.let { absolutize(acc, it) },
                epgChannelId = r.tvgId,
                categoryId = r.categoryId,
                hasArchive = r.hasArchive,
                catchUpDays = r.archiveDays,
                streamUrl = ""   // create_link resolves the real single-use URL at play time
            )
        },
            { it.name }, { it.epgChannelId }, { it.hasArchive },
        )
    }

    /** Windowed lineup read for the hub (item 5). Ensures the mirror, then a paged indexed read. */
    suspend fun liveChannelsPage(acc: XtreamAccount, categoryId: String?, offset: Int, limit: Int): List<XtreamChannel> {
        if (!ensureLineup(acc)) throw StalkerLineupUnavailableException()   // a failure, never "empty"
        return contentDb.pageChannels(acc.id, categoryId, offset, limit).map { r ->
            XtreamChannel(
                streamId = r.sid,
                name = r.name,
                logo = r.logo?.takeIf { it.isNotBlank() }?.let { absolutize(acc, it) },
                epgChannelId = r.tvgId,
                categoryId = r.categoryId,
                hasArchive = r.hasArchive,
                catchUpDays = r.archiveDays,
                streamUrl = ""   // create_link resolves the real single-use URL at play time
            )
        }
    }

    /**
     * Live channels whose name contains [probe], at most [limit] rows, read from the stored lineup: search never
     * holds the whole lineup in RAM (IptvLiveSearchSourcePolicy). Throws when the portal's lineup is unavailable,
     * so a caller can tell a failure from "no matches".
     */
    suspend fun searchLiveChannels(acc: XtreamAccount, probe: String, limit: Int): List<XtreamChannel> {
        if (!ensureLineup(acc)) throw StalkerLineupUnavailableException()   // a failure, never "empty"
        return contentDb.searchChannels(acc.id, probe, limit).map { r ->
            XtreamChannel(
                streamId = r.sid,
                name = r.name,
                logo = r.logo?.takeIf { it.isNotBlank() }?.let { absolutize(acc, it) },
                epgChannelId = r.tvgId,
                categoryId = r.categoryId,
                hasArchive = r.hasArchive,
                catchUpDays = r.archiveDays,
                streamUrl = ""   // create_link resolves the real single-use URL at play time
            )
        }
    }

    /**
     * Ensures a fresh (<=[LINEUP_TTL_MS]) live lineup for [acc] is stored in [contentDb],
     * mirroring it when stale: genres + the WHOLE lineup in ONE `get_all_channels` (what every real
     * MAG client uses; TiviMate's playlist add does exactly this — research/iptv-catalog-loading.md).
     * Portals without get_all_channels fall back to the bounded paged fetch, persisted the same way.
     *
     * The lineup used to live in an in-memory map — 13 MB re-downloaded every cold start, and a
     * favorited channel unplayable from Library until the hub happened to be browsed. Now every
     * browse is an indexed read, and the refresh only ever runs from a FOREGROUND browse — never a
     * background worker, because a Stalker handshake evicts the other device on a shared MAC.
     *
     * A stored lineup that is merely due is SERVED and refreshed in the background ([StalkerLineupPolicy];
     * port of the phone fix, 2026-12-02): the refresh is started by this foreground browse but not awaited, so a
     * slow line never turns a complete stored lineup into an error, and leaving the screen no longer cancels it.
     */
    private suspend fun ensureLineup(acc: XtreamAccount, force: Boolean = false): Boolean {
        val builtAt = contentDb.builtAt(acc.id)
        val liveCount = if (builtAt != null) contentDb.liveCount(acc.id) else 0
        return when (StalkerLineupPolicy.decide(builtAt, liveCount, acc.autoRefreshHours, clock(), force)) {
            StalkerLineupPolicy.Action.SERVE_STORED -> liveCount > 0
            StalkerLineupPolicy.Action.SERVE_STORED_AND_REFRESH -> { refreshLineupInBackground(acc); true }
            StalkerLineupPolicy.Action.FETCH -> refreshLineup(acc, force) != LineupFetch.NONE
        }
    }

    /** Test seam: the clock lineup freshness is judged by. Production: the wall clock. */
    @Volatile internal var clock: () -> Long = { System.currentTimeMillis() }

    /** At most one background lineup refresh per account. */
    private val backgroundRefreshes = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** Test seam: the background refresh in flight for [accountId], if any. */
    internal fun backgroundRefreshFor(accountId: String): kotlinx.coroutines.Job? = backgroundRefreshes[accountId]

    private fun refreshLineupInBackground(acc: XtreamAccount) = synchronized(backgroundRefreshes) {
        if (backgroundRefreshes[acc.id]?.isActive == true) return@synchronized
        // warmScope outlives the screen: leaving Live TV no longer throws away a half-done download.
        backgroundRefreshes[acc.id] = warmScope.launch {
            try { refreshLineup(acc, force = false) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) {}
        }
    }

    /**
     * "Refresh now" on a Stalker playlist: re-reads the channel list whatever its age, because a link is minted from the
     * channel's stored cmd and a provider that renumbers its channels answers 404 to every old one. True only when a list
     * stored during this call is in place; false (or a throw) = nothing landed, and the stored list stays. The viewer
     * asked, so the panel's back-off is cleared first, as every other Retry does.
     */
    suspend fun refreshLineupNow(acc: XtreamAccount): Boolean {
        com.nuvio.tv.core.iptv.IptvPanelGuard.resetForAccount(acc)
        return refreshLineup(acc, force = true) == LineupFetch.FRESH
    }

    /** What one [refreshLineup] left stored: a fresh list, the previous one (nothing usable arrived), or none. */
    private enum class LineupFetch { FRESH, KEPT, NONE }

    /** Whether the last lineup fetch of each playlist in this process landed. For failure reports. */
    private val lineupFetchLanded = ConcurrentHashMap<String, Boolean>()

    /** How old the list [acc]'s links are minted from is, and how its last fetch ended ([StalkerFailureFactsPolicy]). */
    suspend fun lineupFacts(acc: XtreamAccount): Map<String, String> = StalkerFailureFactsPolicy.lineupFacts(
        // A report's detail must never fail the tune it describes: an unreadable store is "unknown".
        builtAtMs = try { contentDb.builtAt(acc.id) } catch (c: kotlinx.coroutines.CancellationException) { throw c } catch (_: Exception) { null },
        nowMs = clock(), lastFetchLanded = lineupFetchLanded[acc.id],
    )

    /** Fetches and stores the lineup (one refresh at a time; callers that queued re-check freshness first). */
    private suspend fun refreshLineup(acc: XtreamAccount, force: Boolean): LineupFetch {
        var landed = false
        var asked = false
        try {
            return fetchLineup(acc, force, onAsk = { asked = true }).also { landed = it == LineupFetch.FRESH }
        } finally {
            // A caller that left mid-download is not a verdict on the portal, but it is still "did not land".
            if (asked) lineupFetchLanded[acc.id] = landed
        }
    }

    private suspend fun fetchLineup(acc: XtreamAccount, force: Boolean, onAsk: () -> Unit): LineupFetch {
        val askedAt = if (force) contentDb.builtAt(acc.id) else null
        return liveMutex.withLock {
            // A press that waited behind a running download takes that list: it is as fresh as a second one would be.
            if (force && contentDb.builtAt(acc.id) != askedAt && contentDb.liveCount(acc.id) > 0) return@withLock LineupFetch.FRESH
            // The clock is read AFTER the wait: a caller queued behind a refresh used to judge that refresh's fresh
            // stamp against the time it STARTED waiting ("from the future" = stale) and download the lineup again.
            contentDb.builtAt(acc.id)?.takeIf { !force && !IptvCatalogFreshness.stale(it, acc.autoRefreshHours, clock(), fallbackHours = StalkerLineupPolicy.FALLBACK_REFRESH_HOURS) }?.let {
                return@withLock if (contentDb.liveCount(acc.id) > 0) LineupFetch.FRESH else LineupFetch.NONE
            }
            onAsk()
            val cats = runCatching { categories(acc, "itv", "get_genres").getOrThrow() }.getOrNull()
            // Each answered step is progress for the page waiting on this import (BoundedLoad's stall deadline).
            com.nuvio.tv.core.iptv.IptvImportProgress.tick(acc.id)
            // The whole lineup in ONE get_all_channels, STREAMED row by row (StalkerJsArrayStreamParser):
            // read through [browse] it was a 13 MB String plus a full Gson tree, which ran 192 MB Fire TV
            // heaps to zero and left Main waiting on the GC (Sentry TUVORA-ANDROID-TV-1B/1C/1D/1E/16/F/15/D).
            val streamed = runCatching { streamAllChannels(acc) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull().orEmpty()
            val mapped = streamed.ifEmpty {
                // A portal without get_all_channels: bounded paged fetch (rowCache keeps the raw rows).
                orderedList(acc, "itv", null, onPage = { com.nuvio.tv.core.iptv.IptvImportProgress.tick(acc.id) })
                    .mapNotNull { liveRowOf(it) }
            }
            // The raw rows are dropped after mapping, so the static-vs-mint flags were picked off per row;
            // recorded here, on this coroutine, not on the transport's reader thread.
            mapped.forEach { (row, flags) -> rememberLinkFlags(acc.id, "itv", row.sid, flags) }
            val rows = mapped.map { it.first }
            // Nothing usable fetched: keep whatever lineup is stored (stale beats empty), and do
            // not stamp freshness — the next browse retries.
            if (rows.isEmpty()) return@withLock if (contentDb.liveCount(acc.id) > 0) LineupFetch.KEPT else LineupFetch.NONE
            // The categories did not answer but the channels did: keep the stored ones, never a playlist with none.
            val categories = cats?.map { it.id to it.name }
                ?: contentDb.categoriesFor(acc.id, com.nuvio.tv.core.iptv.content.IptvContentDb.TYPE_LIVE).map { it.id to it.name }
            contentDb.replaceLiveLineup(acc.id, rows, categories)
            // The page that gave up waiting re-shows, and its failed rows ask once more (event, not poll).
            com.nuvio.tv.core.iptv.IptvImportProgress.finished(acc.id)
            LineupFetch.FRESH
        }
    }

    /** One get_all_channels row as a stored lineup row + its link flags; null for a row without an id. */
    private fun liveRowOf(item: JsonObject): Pair<com.nuvio.tv.core.iptv.content.ContentChannel, LinkFlags>? {
        val id = item.int("id")?.takeIf { it > 0 } ?: return null
        return com.nuvio.tv.core.iptv.content.ContentChannel(
            sid = id,
            name = item.str("name").orEmpty(),
            logo = item.str("logo")?.takeIf { it.isNotBlank() },
            tvgId = item.str("xmltv_id")?.takeIf { it.isNotBlank() },
            categoryId = item.str("tv_genre_id") ?: item.str("genre_id"),
            url = "",
            cmd = item.str("cmd"),
            hasArchive = (item.int("tv_archive") ?: 0) > 0,
            archiveDays = StalkerArchiveDepth.days(item.int("tv_archive"), item.int("tv_archive_duration")),
            // Stored as plain booleans (false = flag absent OR panel said false — the
            // column cannot tell them apart), so reads treat only TRUE as evidence.
            useHttpTmpLink = item.flag("use_http_tmp_link") ?: false,
            useLoadBalancing = item.flag("use_load_balancing") ?: false,
        ) to LinkFlags(item.flag("use_http_tmp_link"), item.flag("use_load_balancing"))
    }

    /**
     * `get_all_channels` through the session's STREAMING request, split row by row and mapped as each row
     * arrives — no body-sized String or JsonElement tree is ever held. Same retry discipline as
     * [ensureBulkEpg]: [StalkerSession.requestStreamOnce] is ONE attempt, a rejected/empty first attempt
     * earns one re-handshake and one retry, and it fails over (Step 0.3) only until the first chunk arrived.
     * Empty = the portal offers no such call (the caller pages instead). A body cut inside the row array
     * throws, so a truncated lineup never replaces a complete stored one.
     */
    private suspend fun streamAllChannels(acc: XtreamAccount): List<Pair<com.nuvio.tv.core.iptv.content.ContentChannel, LinkFlags>> {
        val params = mapOf("type" to "itv", "action" to "get_all_channels")
        for (attempt in 1..2) {
            val parser = StalkerJsArrayStreamParser { liveRowOf(it) }
            var delivered = false
            val result = runCatching {
                failover.run(acc, canRetry = { !delivered }, probe = { a -> sessions.sessionFor(acc, a).probe() }) { a ->
                    com.nuvio.tv.core.sources.DeviceSources.checkAccess("iptv", a.id)
                    sessions.sessionFor(acc, a).requestStreamOnce(params, deferForPlayback = true) {
                        delivered = true
                        parser.accept(it)
                        // Each streamed chunk is import progress (keeps the IPTV page's stall deadline open).
                        com.nuvio.tv.core.iptv.IptvImportProgress.tick(acc.id)
                    }
                }
            }
            val cause = result.exceptionOrNull()
            if (cause is kotlinx.coroutines.CancellationException) throw cause
            val gotBytes = result.getOrNull() == true
            if (gotBytes) return parser.finish()
            // A rejection ("Authorization failed." / 401 / 403) or an empty body is a stale token: one
            // re-handshake on the active portal, then one retry. Anything else is a transport failure.
            if (attempt == 1 && (cause == null || cause is StalkerAuthException)) {
                playbackSession(acc).invalidate()
                continue
            }
            if (cause != null) throw cause
            return emptyList()
        }
        return emptyList()
    }

    private fun channelOf(acc: XtreamAccount, item: JsonObject, id: Int) = XtreamChannel(
        streamId = id,
        name = item.str("name").orEmpty(),
        logo = item.str("logo")?.takeIf { it.isNotBlank() }?.let { absolutize(acc, it) },
        epgChannelId = item.str("xmltv_id")?.takeIf { it.isNotBlank() },
        categoryId = item.str("tv_genre_id") ?: item.str("genre_id"),
        hasArchive = (item.int("tv_archive") ?: 0) > 0,
        catchUpDays = StalkerArchiveDepth.days(item.int("tv_archive"), item.int("tv_archive_duration")),
        // Placeholder: create_link resolves the real single-use URL at play time.
        streamUrl = ""
    )

    override suspend fun vodMovies(acc: XtreamAccount, categoryId: String?): Result<List<XtreamMovie>> = runCatching {
        // Genuine Ministra lists its series among the vod rows (is_series): those are Series, never Movies.
        val items = orderedList(acc, "vod", categoryId, maxItems = CATEGORY_ITEMS).filterNot(StalkerSeriesDialect::isSeriesRow)
        writeThroughVod(acc, items)
        items.map { movieOf(acc, it) }.filter { it.streamId > 0 }
    }

    /**
     * Write-through cache (P6): every VOD/series page browsed is upserted into [contentDb] with its
     * `cmd`, so anything the user has EVER seen on this device stays playable after a cold start
     * (Library / Continue Watching) without re-finding it on the portal. Best-effort by design and
     * NEVER a reason for extra requests — a full Stalker VOD mirror is impossible (14 rows/page).
     */
    private suspend fun writeThroughVod(acc: XtreamAccount, items: List<JsonObject>) {
        if (items.isEmpty()) return
        val rows = items.mapNotNull { item ->
            val id = item.int("id")?.takeIf { it > 0 } ?: return@mapNotNull null
            com.nuvio.tv.core.iptv.content.ContentVod(
                sid = id,
                name = item.str("name").orEmpty(),
                logo = (item.str("screenshot_uri") ?: item.str("cover"))?.takeIf { it.isNotBlank() },
                categoryId = item.str("category_id"),
                url = "",
                ext = null,
                cmd = item.str("cmd"),
            )
        }
        runCatching { contentDb.upsertStalkerRows(acc.id, vod = rows) }
    }

    private suspend fun writeThroughSeries(acc: XtreamAccount, items: List<JsonObject>) {
        if (items.isEmpty()) return
        val rows = items.mapNotNull { item ->
            val id = item.int("id")?.takeIf { it > 0 } ?: return@mapNotNull null
            com.nuvio.tv.core.iptv.content.ContentSeries(
                sid = id,
                name = item.str("name").orEmpty(),
                logo = (item.str("screenshot_uri") ?: item.str("cover"))?.takeIf { it.isNotBlank() },
                categoryId = item.str("category_id"),
            )
        }
        runCatching { contentDb.upsertStalkerRows(acc.id, series = rows) }
    }

    /**
     * Portal-side VOD search via get_ordered_list's `search` param (what the MAG UI's own search
     * uses). Stalker content never enters the TMDB match index — those player_api builds just fail
     * into backoff, and paging a 63k-movie catalog at 14 rows/page is a DoS — so the TMDB->stream
     * bridge asks the portal directly. Never throws.
     */
    suspend fun searchMovies(acc: XtreamAccount, query: String): List<XtreamMovie> =
        // Legit fallback (DS lane T1 triage): cross-playlist search and stream matching, where one dead portal must not blank the others; scoped search uses searchMoviesOrThrow (Retry).
        runCatching { searchMoviesOrThrow(acc, query) }.getOrDefault(emptyList())

    /** F48: the same search, but a failed request throws — the IPTV hub's search ends Failed + Retry instead of "no matches". */
    suspend fun searchMoviesOrThrow(acc: XtreamAccount, query: String): List<XtreamMovie> = run {
        val items = orderedList(acc, "vod", null, search = query, maxItems = SEARCH_ITEMS, failFast = true, maxPages = SEARCH_PAGES)
            .filterNot(StalkerSeriesDialect::isSeriesRow)   // B02: a Ministra series is not a movie source
        writeThroughVod(acc, items)   // a searched-then-favorited movie must survive a cold start too
        items.map { movieOf(acc, it) }.filter { it.streamId > 0 }
    }

    private fun movieOf(acc: XtreamAccount, item: JsonObject) = XtreamMovie(
        streamId = item.int("id") ?: 0,
        name = item.str("name").orEmpty(),
        poster = (item.str("screenshot_uri") ?: item.str("cover"))?.takeIf { it.isNotBlank() }?.let { absolutize(acc, it) },
        categoryId = item.str("category_id"),
        rating = item.str("rating_imdb") ?: item.str("rating"),
        streamUrl = "",   // create_link at play time
        tmdb = null,
        containerExtension = null
    )

    override suspend fun series(acc: XtreamAccount, categoryId: String?): Result<List<XtreamSeriesItem>> = runCatching {
        val fetched = seriesRows(acc, categoryId, search = null, maxItems = CATEGORY_ITEMS)
        writeThroughSeries(acc, fetched)
        seriesItemsOf(acc, fetched)
    }

    private fun seriesItemsOf(acc: XtreamAccount, rows: List<JsonObject>): List<XtreamSeriesItem> =
        rows.map { item ->
            XtreamSeriesItem(
                seriesId = item.int("id") ?: 0,
                name = item.str("name").orEmpty(),
                poster = (item.str("screenshot_uri") ?: item.str("cover"))?.takeIf { it.isNotBlank() }?.let { absolutize(acc, it) },
                categoryId = item.str("category_id"),
                plot = item.str("description"),
                rating = item.str("rating_imdb") ?: item.str("rating"),
                tmdb = null,
                year = item.str("year")?.trim()?.take(4)?.toIntOrNull()
            )
        }.filter { it.seriesId > 0 }

    /**
     * B294: ONE portal page of a Movies category for a hub row, starting at raw [offset]. Throws on a
     * failed request / non-object reply / missing data array (never "empty"); an empty data array is a
     * genuine empty window. [StalkerRowWindow.consumed] is the RAW rows on the page.
     */
    suspend fun vodMoviesWindow(acc: XtreamAccount, categoryId: String?, offset: Int): StalkerRowWindow<XtreamMovie> {
        val (page, items) = shownPage(acc, "vod", categoryId, offset) { rows -> rows.filterNot(StalkerSeriesDialect::isSeriesRow) }
        writeThroughVod(acc, items)
        return StalkerRowWindow(items.map { movieOf(acc, it) }.filter { it.streamId > 0 }, page.hasMore, page.consumed)
    }

    /** Test seam: how long the series module gets before the vod variant is tried. */
    internal var sourceBudgetMs: Long = StalkerSeriesRowPolicy.SOURCE_BUDGET_MS

    /**
     * B294: the Series twin of [vodMoviesWindow]. The portal's dialect picks the source, but the FIRST window
     * of a row tries the documented variants in order ([StalkerSeriesRowPolicy]): a portal that lists
     * `type=series` categories yet fails or hangs on `type=series` rows is asked again under `type=vod`
     * (`is_series`). The first variant that shows series wins; if none does and any failed or hung, the
     * row FAILS (Retry) - never reads as empty.
     */
    suspend fun seriesWindow(acc: XtreamAccount, categoryId: String?, offset: Int): StalkerRowWindow<XtreamSeriesItem> {
        val sources = StalkerSeriesRowPolicy.sources(seriesDialect(acc))
        var failure: Throwable? = null
        var empty: OrderedPage? = null
        for ((index, source) in sources.withIndex()) {
            val hasNext = index < sources.lastIndex
            val read: suspend () -> Pair<OrderedPage, List<JsonObject>> = {
                shownPage(acc, source.type, categoryId, offset) { rows ->
                    if (source == StalkerSeriesRowPolicy.Source.VOD_FLAGGED) rows.filter(StalkerSeriesDialect::isSeriesRow) else rows
                }
            }
            val attempt: Result<Pair<OrderedPage, List<JsonObject>>?> = try {
                Result.success(if (hasNext && offset <= 0) kotlinx.coroutines.withTimeoutOrNull(sourceBudgetMs) { read() } else read())
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val window = attempt.getOrNull()
            val outcome = when {
                attempt.isFailure -> StalkerSeriesRowPolicy.Outcome.FAILED
                window == null -> StalkerSeriesRowPolicy.Outcome.TIMED_OUT
                window.second.isNotEmpty() -> StalkerSeriesRowPolicy.Outcome.SHOWED_SERIES
                else -> StalkerSeriesRowPolicy.Outcome.EMPTY
            }
            if (outcome == StalkerSeriesRowPolicy.Outcome.SHOWED_SERIES && window != null) {
                val (page, items) = window
                // The vod rows answered where the series module did not: this portal's series live under vod.
                if (index > 0 && source == StalkerSeriesRowPolicy.Source.VOD_FLAGGED) {
                    seriesDialects[acc.id] = StalkerSeriesDialect.Dialect.MINISTRA
                }
                writeThroughSeries(acc, items)
                return StalkerRowWindow(seriesItemsOf(acc, items), page.hasMore, page.consumed)
            }
            if (outcome == StalkerSeriesRowPolicy.Outcome.EMPTY) empty = empty ?: window?.first
            if (outcome == StalkerSeriesRowPolicy.Outcome.FAILED) failure = failure ?: attempt.exceptionOrNull()
            if (outcome == StalkerSeriesRowPolicy.Outcome.TIMED_OUT) {
                failure = failure ?: StalkerSessionUnavailableException("${acc.name} did not answer the ${source.type} series page in time")
            }
            if (!hasNext || !StalkerSeriesRowPolicy.tryNextSource(outcome, offset)) break
        }
        failure?.let { throw it }
        return StalkerRowWindow(emptyList(), empty?.hasMore ?: false, empty?.consumed ?: 0)
    }

    /**
     * One portal page per window - except when [keep] filters the whole page away (a Ministra portal shares
     * `vod` rows between Movies and Series) while the category goes on: then read on, up to
     * [StalkerSeriesRowPolicy.MAX_EMPTY_WINDOW_PAGES] more pages (and no longer than its time budget), so a row never comes back empty (loadMore fires only from a
     * non-empty row). The returned page's `consumed` sums the RAW rows of every page read; `hasMore` is the
     * last page's. A failed page throws.
     */
    private suspend fun shownPage(
        acc: XtreamAccount, type: String, categoryId: String?, offset: Int,
        keep: (List<JsonObject>) -> List<JsonObject>,
    ): Pair<OrderedPage, List<JsonObject>> {
        var consumed = 0
        var extraPages = 0
        val startedAt = System.currentTimeMillis()
        while (true) {
            val page = orderedPage(acc, type, categoryId, offset + consumed)
            consumed += page.consumed
            val shown = keep(page.rows)
            if (shown.isNotEmpty() || !page.hasMore || page.consumed <= 0 ||
                !StalkerSeriesRowPolicy.mayReadOnForSeries(extraPages, System.currentTimeMillis() - startedAt)
            ) {
                return OrderedPage(page.rows, page.hasMore, consumed) to shown
            }
            extraPages++
        }
    }

    private class OrderedPage(val rows: List<JsonObject>, val hasMore: Boolean, val consumed: Int)

    private suspend fun orderedPage(acc: XtreamAccount, type: String, categoryId: String?, offset: Int): OrderedPage {
        val sizeKey = "${acc.id}:$type"
        val knownSize = pageSizes[sizeKey]
        val page = StalkerRowPaging.pageFor(offset, knownSize ?: StalkerRowPaging.DEFAULT_PAGE_SIZE)
        val js = browse(acc, StalkerListParams.forPage(type, categoryId, null, page))
        val obj = js as? JsonObject
            ?: throw StalkerSessionUnavailableException("${acc.name} answered a $type page with something other than an object")
        val data = obj.get("data") as? com.google.gson.JsonArray
            ?: throw StalkerSessionUnavailableException("${acc.name} answered a $type page with no data list")
        val rows = data.mapNotNull { it as? JsonObject }
        val size = if (page == 1) {
            StalkerRowPaging.pageSizeOf(obj.int("max_page_items"), data.size()).also { pageSizes[sizeKey] = it }
        } else knownSize ?: StalkerRowPaging.DEFAULT_PAGE_SIZE
        cacheRows(acc.id, type, rows)
        return OrderedPage(rows, StalkerRowPaging.hasMore(page, size, data.size(), obj.int("total_items")), data.size())
    }

    /**
     * Episodes for a Stalker series. A series is a two-level tree: the top-level row is just a
     * container (its own `series` array is EMPTY) and the real episodes hang off SEASON rows fetched
     * with `movie_id=<seriesId>`. Each episode plays via create_link on the SEASON cmd with
     * `series={n}`; the stream URL here is a placeholder (resolved fresh at play via the episode
     * content id -> [resolveStreamUrl]).
     *
     * We used to read the episode list off the top-level row, which is always empty — so every Stalker
     * series showed zero episodes. Seasons ARE modelled (verified on a real portal: Breaking Bad
     * returns Season 2..5 rows, each carrying its own episode numbers + cmd).
     */
    override suspend fun seriesInfo(acc: XtreamAccount, seriesId: Int): Result<XtreamSeriesDetail> = runCatching {
        if (seriesDialect(acc) == StalkerSeriesDialect.Dialect.MINISTRA) return@runCatching ministraSeriesInfo(acc, seriesId)
        // Read the series row for its episode list + cmd (portals have no get_series_info).
        val row = row(acc, "series", seriesId)
        val plot = row?.str("description")
        val backdrop = (row?.str("screenshot_uri") ?: row?.str("cover"))?.takeIf { it.isNotBlank() }?.let { absolutize(acc, it) }
        val fromPortal = seasonsOf(acc, seriesId)
        // Cold start with the portal unreachable: the write-through rows still list the episodes.
        if (fromPortal.isEmpty()) {
            val stored = contentDb.episodesFor(acc.id, seriesId).map { ep ->
                XtreamEpisode(
                    episodeId = ep.episodeSid,
                    season = ep.season,
                    episodeNum = ep.episodeNum,
                    title = ep.title,
                    plot = null,
                    still = null,
                    streamUrl = ""
                )
            }
            if (stored.isNotEmpty()) {
                return@runCatching XtreamSeriesDetail(tmdbId = null, plot = plot, backdrop = backdrop, episodes = stored)
            }
        }
        val episodes = fromPortal.flatMap { season ->
            season.episodeNums.map { n ->
                XtreamEpisode(
                    // Encodes seriesId + season + episode so resolveStreamUrl can rebuild the cmd.
                    // A legacy 2-part id ("<seriesId>:<ep>") has no season and still parses.
                    episodeId = "$seriesId:${season.number}:$n",
                    season = season.number,
                    episodeNum = n,
                    title = "Episode $n",
                    plot = null,
                    still = null,
                    streamUrl = ""   // create_link at play time (season cmd + series={n})
                )
            }
        }
        XtreamSeriesDetail(tmdbId = null, plot = plot, backdrop = backdrop, episodes = episodes)
    }

    /**
     * The warm scope. A lineup + bulk-EPG pull must OUTLIVE the screen that triggered it, so it never
     * rides a ViewModel/focus job: scrolling cancels those, and before this the bulk `get_epg_info`
     * ran inside the guide's focus job — every scroll cancelled and restarted it, so it only ever
     * finished once the user stopped moving (the "Stalker EPG only shows after OK" symptom, 2026-08-20).
     */
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Pull this account's lineup + the ONE bulk `get_epg_info` into the local store up front, so the
     * guide serves now/next from SQLite as the user scrolls. Fire-and-forget on [warmScope]; both
     * steps single-flight + TTL-gate internally ([ensureLineup]/[ensureBulkEpg]), so calling it on
     * every account visit is cheap.
     */
    override fun warm(acc: XtreamAccount) {
        warmScope.launch {
            runCatching { ensureLineup(acc) }
            runCatching { ensureBulkEpg(acc) }
        }
    }

    /** Now/next EPG. Stalker's itv get_short_epg returns programmes with begin/end timestamps. */
    /**
     * Now/next for one channel — served from the ONE bulk [bulkEpg] fetch, not a request per channel.
     * The guide UI asks per channel as tiles come into view, so the old per-channel `get_short_epg`
     * meant a request for every tile (measured on mobile: 132 in a single browse).
     */
    override suspend fun shortEpg(acc: XtreamAccount, streamId: Int, limit: Int): Result<List<XtreamProgram>> = runCatching {
        if (ensureBulkEpg(acc)) {
            val now = System.currentTimeMillis()
            return@runCatching contentDb.epgNowNext(acc.id, streamId.toString(), now).map {
                XtreamProgram(
                    title = it.title,
                    description = it.desc.orEmpty(),
                    startMs = it.startMs,
                    endMs = it.endMs,
                    nowPlaying = now in it.startMs until it.endMs,
                    hasArchive = it.hasArchive.takeIf { marked -> marked },
                    programmeId = it.programmeId,
                )
            }
        }
        // Transient bulk failure (network/cooldown): return empty rather than fanning out a
        // per-channel request per visible tile — the next ensure retries. Only a portal that
        // GENUINELY lacks get_epg_info takes the per-channel path.
        if (acc.id !in epgUnsupported) return@runCatching emptyList()
        val js = browse(
            acc,
            mapOf("type" to "itv", "action" to "get_short_epg", "ch_id" to streamId.toString(), "size" to limit.toString()),
        )
        val list = js as? com.google.gson.JsonArray
            ?: (js as? JsonObject)?.get("data") as? com.google.gson.JsonArray
            ?: return@runCatching emptyList()
        val now = System.currentTimeMillis()
        list.mapNotNull { it as? JsonObject }.map { programOf(it, now) }
    }

    /**
     * Ensures a fresh (≤[EPG_TTL_MS]) bulk guide for [acc] is stored in [contentDb], fetching
     * `get_epg_info&period=3` when stale. The response is STREAMED through
     * [StalkerEpgStreamParser] into [com.nuvio.tv.core.iptv.content.IptvContentDb.replaceEpg]'s
     * batching writer — it used to be one String plus a full Gson tree plus a retained byChannel
     * map, which is the 174.5 MB failure mode a real client trace demonstrated
     * (research/iptv-catalog-loading.md §3). Peak memory is now one insert batch regardless of
     * guide size, and the rows double as [contentDb.epgSearch] input, so the sports matcher can
     * finally see a Stalker portal's own guide.
     *
     * Retry discipline: [StalkerSession.requestStreamOnce] is a SINGLE attempt; the one re-auth
     * retry lives here because each attempt owns a fresh [replaceEpg] transaction. Marks
     * [epgUnsupported] ONLY when a healthy body genuinely carries no `data` object — a transport
     * failure stays retryable (the old code marked unsupported on any failure, putting the guide
     * on the per-channel fan-out path for the whole session after one network blip).
     */
    private suspend fun ensureBulkEpg(acc: XtreamAccount): Boolean {
        if (acc.id in epgUnsupported) return false
        val now = System.currentTimeMillis()
        contentDb.epgBuiltAt(acc.id)?.takeIf { now - it < EPG_TTL_MS }?.let { return true }
        return epgMutex.withLock {
            contentDb.epgBuiltAt(acc.id)?.takeIf { now - it < EPG_TTL_MS }?.let { return@withLock true }
            val params = mapOf("type" to "itv", "action" to "get_epg_info", "period" to EPG_PERIOD_HOURS)
            var sawData = false
            var count = 0
            var streamed = false
            for (attempt in 1..2) {
                val result = runCatching {
                    contentDb.replaceEpg(acc.id, now) { writer ->
                        val parser = StalkerEpgStreamParser { row ->
                            writer.add(
                                com.nuvio.tv.core.iptv.content.EpgProgramme(
                                    channelId = row.channelId.toString(),
                                    startMs = row.startMs,
                                    endMs = row.endMs,
                                    title = row.title,
                                    desc = row.descr.takeIf { it.isNotBlank() },
                                    hasArchive = row.hasArchive,
                                    programmeId = row.programmeId,
                                )
                            )
                        }
                        // Fails over (Step 0.3) only until the first chunk reached the parser.
                        var delivered = false
                        val gotBytes = failover.run(acc, canRetry = { !delivered }, probe = { a -> sessions.sessionFor(acc, a).probe() }) { a ->
                            sessions.sessionFor(acc, a).requestStreamOnce(params) {
                                delivered = true
                                parser.feed(it)
                            }
                        }
                        if (!gotBytes) throw StalkerAuthException("empty bulk-EPG body for ${acc.name}")
                        sawData = parser.sawData
                        count = parser.programmeCount
                    }
                }
                if (result.isSuccess) { streamed = true; break }
                val cause = result.exceptionOrNull()
                if (cause is StalkerAuthException && attempt == 1) {
                    playbackSession(acc).invalidate()   // one re-handshake (active portal), then one retry
                    continue
                }
                Log.w(TAG, "bulk EPG ingest failed for ${acc.name}", cause)
                return@withLock false                        // retryable — built_at stays stale
            }
            if (!streamed) return@withLock false
            if (!sawData) {
                epgUnsupported += acc.id                     // healthy body, genuinely no guide
                return@withLock false
            }
            Log.i(TAG, "bulk EPG ingested for ${acc.name}: $count programmes")
            count > 0
        }
    }

    private fun programOf(p: JsonObject, nowMs: Long): XtreamProgram {
        val startMs = (p.long("start_timestamp") ?: 0L) * 1000
        val endMs = (p.long("stop_timestamp") ?: 0L) * 1000
        return XtreamProgram(
            title = p.str("name").orEmpty(),
            description = p.str("descr").orEmpty(),
            startMs = startMs,
            endMs = endMs,
            nowPlaying = nowMs in startMs until endMs
        )
    }

    /**
     * Resolve a playable URL: the row's STATIC cmd when [StalkerPlaybackLinkPolicy] rules
     * create_link unnecessary, else a FRESH create_link (single-use play_token). [kind] is
     * "movie" / "live" (episodes reuse the series cmd with series={n} via [resolveEpisodeUrl]).
     * Returns null if the item is no longer in the portal.
     *
     * [forceFresh] is the one-shot 401/403/410 refresh ladder's entry: it bypasses the static
     * verdict so a static play that died still gets exactly one fresh create_link.
     */
    override suspend fun resolveStreamUrl(acc: XtreamAccount, kind: String, streamId: Int, forceFresh: Boolean): String? =
        kotlinx.coroutines.withTimeoutOrNull(30_000) { resolveStreamWithinDeadline(acc, kind, streamId, forceFresh) }

    private suspend fun resolveStreamWithinDeadline(acc: XtreamAccount, kind: String, streamId: Int, forceFresh: Boolean): String? {
        // A refusal belongs to the resolve that saw it: an earlier one must not name this one's failure.
        lastResolveErrorInternal = null
        // Playback: the ACTIVE portal only — a create_link failure never walks to a backup (Step 0.3).
        val session = playbackSession(acc)
        return when {
            kind == "live" -> {
                val cmd = liveCmd(acc, streamId) ?: return null
                staticUrlOrNull(acc, "itv", streamId, cmd, forceFresh)?.let { liveLinkStatic[acc.id] = true; return it }
                liveLinkStatic[acc.id] = false
                // An XC-style panel can mint `play/live.php?..&stream=&..`: the stream id comes from the channel's cmd.
                createLink(session, "itv", cmd)?.let { StalkerLiveLinkRepair.repair(it, cmd) }
            }
            kind == "movie" -> {
                val row = vodRowFields(acc, streamId)
                // B02: ids for proven Ministra custom rows; an unproven raw cmd goes unchanged first (StalkerVodCommandPolicy).
                val plan = row?.let(StalkerVodCommandPolicy::decide) ?: StalkerVodCommandPolicy.Decision.ResolveFiles(null)
                if (!forceFresh && row?.cmd != null) {
                    staticUrlOrNull(acc, "vod", streamId, row.cmd, false)?.let { return it }
                }
                when (plan) {
                    is StalkerVodCommandPolicy.Decision.Cmd -> {
                        var refusal: com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError? = null
                        createLink(session, "vod", plan.cmd, onRefusal = { refusal = it })?.let { return it }
                        // A session cap cannot change on a second ask; anything else gets one fallback.
                        if (refusal == com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError.SESSION_LIMIT) return null
                        val fileCmd = movieFileCmd(acc, streamId)?.takeIf { it != plan.cmd }
                        (fileCmd ?: plan.fallback)?.let { createLink(session, "vod", it) }
                    }
                    is StalkerVodCommandPolicy.Decision.ResolveFiles -> {
                        movieFileCmd(acc, streamId)?.let { createLink(session, "vod", it)?.let { u -> return u } }
                        plan.fallback?.let { createLink(session, "vod", it) }
                    }
                }
            }
            else -> null
        }
    }

    /**
     * The static play URL when [StalkerPlaybackLinkPolicy] rules create_link unnecessary for this
     * row, else null (mint as always).
     *
     * Evidence arrives two ways: live rows via [rememberLinkFlags] (can prove true OR false),
     * and stored lineup rows via [noteStoredFlags] (true only — see its note on why the boolean
     * columns cannot prove false). A row with no evidence mints; cold-start static playback for
     * known-false rows waits on a tri-state column.
     */
    private fun staticUrlOrNull(acc: XtreamAccount, type: String, id: Int, cmd: String, forceMint: Boolean): String? {
        if (forceMint) return null
        val flags = linkFlags[rowKey(acc.id, type, id)]
        val decision = StalkerPlaybackLinkPolicy.decide(
            useHttpTmpLink = flags?.useHttpTmpLink,
            useLoadBalancing = flags?.useLoadBalancing,
            cmd = cmd,
        )
        return (decision as? StalkerPlaybackLinkPolicy.Decision.Static)?.url
    }

    /** Keep a row's flag evidence — only when the row actually carries a flag key. */
    private fun rememberLinkFlags(accId: String, type: String, item: JsonObject, id: Int) =
        rememberLinkFlags(accId, type, id, LinkFlags(item.flag("use_http_tmp_link"), item.flag("use_load_balancing")))

    private fun rememberLinkFlags(accId: String, type: String, id: Int, flags: LinkFlags) {
        if (flags.useHttpTmpLink == null && flags.useLoadBalancing == null) return
        if (linkFlags.size > MAX_CACHED_ROWS) linkFlags.clear()   // same crude cap as rowCache
        linkFlags[rowKey(accId, type, id)] = flags
    }

    /**
     * Episode play. The create_link cmd belongs to the SEASON row (it decodes to
     * `{"type":"series","series_id":536,"season_num":2}`), and the episode rides as `series={n}` — NOT
     * the top-level series row, whose cmd is empty. [season] null = a legacy 2-part episode id from
     * before seasons were modelled; fall back to the first season we find.
     *
     * Episodes ALWAYS mint: the `series={n}` parameter is create_link's argument — the season cmd
     * is a container reference, not a playable address, so the static-cmd policy never applies.
     */
    suspend fun resolveEpisodeUrl(acc: XtreamAccount, seriesId: Int, season: Int?, episodeNum: Int): String? =
        kotlinx.coroutines.withTimeoutOrNull(30_000) { resolveEpisodeWithinDeadline(acc, seriesId, season, episodeNum) }

    private suspend fun resolveEpisodeWithinDeadline(acc: XtreamAccount, seriesId: Int, season: Int?, episodeNum: Int): String? {
        // Season cmd resolution, cheapest first: this session's cache -> the write-through rows
        // (cold-start Continue Watching plays with ZERO portal requests before create_link) ->
        // the portal's season fetch.
        // XC caches first — only the XC tree ever fills them, so a hit is XC with zero extra requests.
        val cached = seasonCache["${acc.id}:$seriesId"]
            ?.let { se -> (season?.let { n -> se.firstOrNull { it.number == n } } ?: se.firstOrNull())?.cmd }
            ?: contentDb.episodesFor(acc.id, seriesId)
                .let { rows -> (season?.let { n -> rows.firstOrNull { it.season == n } } ?: rows.firstOrNull())?.cmd }
        if (cached == null && seriesDialect(acc) == StalkerSeriesDialect.Dialect.MINISTRA) {
            return ministraEpisodeUrl(acc, seriesId, season, episodeNum)
        }
        val cmd = cached
            ?: seasonsOf(acc, seriesId)
                .let { se -> (season?.let { n -> se.firstOrNull { it.number == n } } ?: se.firstOrNull())?.cmd }
            ?: return null
        return createLink(playbackSession(acc), "vod", cmd, extraParams = mapOf("series" to episodeNum.toString()))
    }

    // --- genuine Ministra series (B02) ------------------------------------------------------

    private class MinistraEpisode(val node: StalkerSeriesDialect.Node, val title: String)

    /**
     * Series rows for a category or a search: `type=series` on XC-family portals; on genuine Ministra
     * the `vod` rows flagged `is_series` (the cap counts every row walked, so a category heavy on
     * movies shows fewer series — the same bound the Movies tab has).
     */
    private suspend fun seriesRows(acc: XtreamAccount, categoryId: String?, search: String?, maxItems: Int, failFast: Boolean = false, maxPages: Int = MAX_PAGES): List<JsonObject> =
        if (seriesDialect(acc) == StalkerSeriesDialect.Dialect.MINISTRA) {
            orderedList(acc, "vod", categoryId, search = search, maxItems = maxItems, failFast = failFast, maxPages = maxPages).filter(StalkerSeriesDialect::isSeriesRow)
        } else {
            orderedList(acc, "series", categoryId, search = search, maxItems = maxItems, failFast = failFast, maxPages = maxPages)
        }

    /** Every episode of a Ministra series: seasons (`movie_id`), then each season's pages (`season_id`). */
    private suspend fun ministraSeriesInfo(acc: XtreamAccount, seriesId: Int): XtreamSeriesDetail {
        val row = rowCache[rowKey(acc.id, "vod", seriesId)] ?: row(acc, "vod", seriesId)
        val legacyNumbers = row?.let(StalkerSeriesDialect::legacyEpisodeNumbers).orEmpty()
        val legacyCmd = row?.str("cmd")?.takeIf { it.isNotBlank() }
        if (legacyNumbers.isNotEmpty() && legacyCmd != null) {
            seasonCache["${acc.id}:$seriesId"] = listOf(StalkerSeason(1, legacyCmd, legacyNumbers))
            return XtreamSeriesDetail(tmdbId = null, plot = row?.str("description"), backdrop = null,
                episodes = legacyNumbers.map { n -> XtreamEpisode("$seriesId:1:$n", 1, n, "Episode $n", null, null, "") })
        }
        val plot = row?.str("description")
        val backdrop = (row?.str("screenshot_uri") ?: row?.str("cover"))?.takeIf { it.isNotBlank() }?.let { absolutize(acc, it) }
        val episodes = ministraSeasonsOf(acc, seriesId).flatMap { season ->
            ministraEpisodesOf(acc, seriesId, season.id).map { ep ->
                XtreamEpisode(
                    // Same "seriesId:season:episode" shape as XC — play re-walks the tree by NUMBER.
                    episodeId = "$seriesId:${season.number}:${ep.node.number}",
                    season = season.number,
                    episodeNum = ep.node.number,
                    title = ep.title,
                    plot = null,
                    still = null,
                    streamUrl = "",   // create_link at play time on the episode's file cmd
                )
            }
        }
        return XtreamSeriesDetail(tmdbId = null, plot = plot, backdrop = backdrop, episodes = episodes)
    }

    /**
     * Ministra episode play: season by number -> episode by number -> its file rows; the first FILE
     * cmd (`/media/file_<id>.mpg`, or a custom URL) is create_link's input. No `series=` argument —
     * that is the XC season-container convention. Always mints, like XC episodes.
     */
    private suspend fun ministraEpisodeUrl(acc: XtreamAccount, seriesId: Int, season: Int?, episodeNum: Int): String? {
        val parent = rowCache[rowKey(acc.id, "vod", seriesId)] ?: row(acc, "vod", seriesId)
        val legacy = parent?.let(StalkerSeriesDialect::legacyEpisodeNumbers).orEmpty()
        if (episodeNum in legacy && (season == null || season == 1)) {
            val cmd = parent?.str("cmd") ?: return null
            return createLink(playbackSession(acc), "vod", cmd, extraParams = mapOf("series" to episodeNum.toString()))
        }
        val seasons = ministraSeasonsOf(acc, seriesId)
        val s = (season?.let { n -> seasons.firstOrNull { it.number == n } } ?: seasons.firstOrNull()) ?: return null
        val ep = ministraEpisodesOf(acc, seriesId, s.id).firstOrNull { it.node.number == episodeNum } ?: return null
        val files = runCatching { browse(acc, StalkerSeriesDialect.filesParams(seriesId, s.id, ep.node.id)) }.getOrNull()
        val cmd = ((files as? JsonObject)?.get("data") as? com.google.gson.JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstNotNullOfOrNull { f -> StalkerVodCommandPolicy.fileRowCmd(f.int("id"), f.str("cmd")) }
            ?: return null
        return createLink(playbackSession(acc), "vod", cmd)
    }

    private suspend fun ministraSeasonsOf(acc: XtreamAccount, seriesId: Int): List<StalkerSeriesDialect.Node> {
        val key = "${acc.id}:$seriesId"
        ministraSeasons[key]?.let { return it }
        val seasons = ministraPages(acc) { page -> StalkerSeriesDialect.seasonsParams(seriesId, page) }
            .mapNotNull(StalkerSeriesDialect::season).distinctBy { it.number }.sortedBy { it.number }
        if (seasons.isNotEmpty()) ministraSeasons[key] = seasons
        return seasons
    }

    private suspend fun ministraEpisodesOf(acc: XtreamAccount, seriesId: Int, seasonId: Int): List<MinistraEpisode> {
        val key = "${acc.id}:$seasonId"
        ministraEpisodes[key]?.let { return it }
        val episodes = ministraPages(acc) { page -> StalkerSeriesDialect.episodesParams(seriesId, seasonId, page) }
            .mapNotNull { row ->
                StalkerSeriesDialect.episode(row)?.let { node ->
                    MinistraEpisode(node, row.str("name")?.takeIf { it.isNotBlank() } ?: "Episode ${node.number}")
                }
            }
            .distinctBy { it.node.number }.sortedBy { it.node.number }
        if (episodes.isNotEmpty()) ministraEpisodes[key] = episodes
        return episodes
    }

    /** One tree level, every page (`total_items` bounds it; [MINISTRA_TREE_PAGES] caps a runaway). */
    private suspend fun ministraPages(acc: XtreamAccount, params: (Int) -> Map<String, String>): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        var page = 1
        var total = Int.MAX_VALUE
        while (out.size < total && page <= MINISTRA_TREE_PAGES) {
            val obj = runCatching { browse(acc, params(page)) }.getOrNull() as? JsonObject ?: break
            total = obj.int("total_items") ?: out.size
            val data = (obj.get("data") as? com.google.gson.JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            if (data.isEmpty()) break
            out += data
            page++
        }
        return out
    }

    private class StalkerSeason(val number: Int, val cmd: String, val episodeNums: List<Int>)

    /**
     * The season rows for a series (`movie_id=<seriesId>`), each with its own create_link cmd and
     * episode numbers. One request, cached for the session — seasons don't change mid-browse.
     */
    private suspend fun seasonsOf(acc: XtreamAccount, seriesId: Int): List<StalkerSeason> =
        seasonMutex.withLock {
            seasonCache["${acc.id}:$seriesId"]?.let { return@withLock it }
            val js = runCatching {
                browse(
                    acc,
                    mapOf("type" to "series", "action" to "get_ordered_list",
                        "movie_id" to seriesId.toString(), "p" to "1"),
                )
            }.getOrNull()
            val rows = ((js as? JsonObject)?.get("data") as? com.google.gson.JsonArray)
                ?.mapNotNull { it as? JsonObject }.orEmpty()
            val seasons = rows.mapNotNull { r ->
                val cmd = r.str("cmd")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                // id is "<seriesId>:<season>"; the name ("Season 2") is the fallback.
                val num = r.str("id")?.substringAfter(':', "")?.trim()?.toIntOrNull()
                    ?: SEASON_NAME.find(r.str("name").orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                val eps = r.get("series")?.let { el ->
                    // Legit fallback (DS lane T1 triage): parse of one season row's optional episode list.
                    runCatching { el.asJsonArray.mapNotNull { it.asString.trim().toIntOrNull() } }
                        .getOrDefault(emptyList())
                }.orEmpty().sorted()
                StalkerSeason(num, cmd, eps)
            }.sortedBy { it.number }
            if (seasons.isNotEmpty()) {
                seasonCache["${acc.id}:$seriesId"] = seasons
                // Write-through (P6): each episode row carries its SEASON's cmd, so an episode in
                // Continue Watching resumes after a cold start with zero portal requests before
                // the create_link itself.
                val epRows = seasons.flatMap { se ->
                    se.episodeNums.map { n ->
                        com.nuvio.tv.core.iptv.content.ContentEpisode(
                            seriesSid = seriesId,
                            episodeSid = "$seriesId:${se.number}:$n",
                            season = se.number,
                            episodeNum = n,
                            title = "Episode $n",
                            logo = null,
                            url = "",
                            ext = null,
                            cmd = se.cmd,
                        )
                    }
                }
                runCatching { contentDb.upsertStalkerRows(acc.id, episodes = epRows) }
            }
            seasons
        }

    /** Portal-side series search — same rationale as [searchMovies]. */
    suspend fun searchSeries(acc: XtreamAccount, query: String): List<XtreamSeriesItem> =
        // Legit fallback (DS lane T1 triage): as searchMovies; scoped search uses searchSeriesOrThrow (Retry).
        runCatching { searchSeriesOrThrow(acc, query) }.getOrDefault(emptyList())

    /** F48: the same search, but a failed request throws — the IPTV hub's search ends Failed + Retry instead of "no matches". */
    suspend fun searchSeriesOrThrow(acc: XtreamAccount, query: String): List<XtreamSeriesItem> {
        // B294: the variants in order, like the hub row. A Ministra series search shares the `vod` result list with
        // Movies, so it reads a few more pages (until enough series) instead of the 28 rows that were all movies.
        val sources = StalkerSeriesRowPolicy.sources(seriesDialect(acc))
        var failure: Throwable? = null
        var fetched: List<JsonObject> = emptyList()
        for ((index, source) in sources.withIndex()) {
            val attempt: Result<List<JsonObject>> = try {
                Result.success(searchSource(acc, source, query))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                Result.failure(t)
            }
            val found = attempt.getOrNull().orEmpty()
            if (found.isNotEmpty()) { fetched = found; break }
            attempt.exceptionOrNull()?.let { failure = failure ?: it }
            if (!StalkerSeriesRowPolicy.searchTryNextOnEmpty(index, sources.size)) break
        }
        if (fetched.isEmpty()) {
            // A portal failure ends Failed + Retry; only a portal that ANSWERED with nothing falls back to what this
            // device has already browsed from it (the write-through store), so a broken `search` param still finds those.
            failure?.let { throw it }
            return storedSeriesMatches(acc, query)
        }
        writeThroughSeries(acc, fetched)
        return seriesItemsOf(acc, fetched)
    }

    /** One variant of the series search: `series` module rows as they come, or the series among the shared `vod` hits. */
    private suspend fun searchSource(acc: XtreamAccount, source: StalkerSeriesRowPolicy.Source, query: String): List<JsonObject> {
        val vod = source == StalkerSeriesRowPolicy.Source.VOD_FLAGGED
        val rows = orderedList(
            acc, source.type, null, search = query,
            maxItems = StalkerSeriesRowPolicy.searchPages(source) * StalkerRowPaging.DEFAULT_PAGE_SIZE,
            failFast = true,
            maxPages = StalkerSeriesRowPolicy.searchPages(source),
            enough = if (vod) ({ read: List<JsonObject> -> StalkerSeriesRowPolicy.searchHasEnough(read.count(StalkerSeriesDialect::isSeriesRow)) }) else null,
        )
        return if (vod) rows.filter(StalkerSeriesDialect::isSeriesRow) else rows
    }

    /** Series this device already browsed from the portal that match [query] (a local read; a miss is simply no match). */
    private suspend fun storedSeriesMatches(acc: XtreamAccount, query: String): List<XtreamSeriesItem> {
        val stored = try {
            contentDb.searchSeries(acc.id, query, StalkerRowPaging.DEFAULT_PAGE_SIZE * SEARCH_PAGES)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        return stored.map { row ->
            XtreamSeriesItem(
                seriesId = row.sid, name = row.name, poster = row.logo?.let { absolutize(acc, it) },
                categoryId = row.categoryId, plot = null, rating = null, tmdb = null, year = null,
            )
        }.filter { it.seriesId > 0 }
    }

    // --- create_link ----------------------------------------------------------

    private suspend fun movieFileCmd(acc: XtreamAccount, movieId: Int): String? {
        val reply = try { browse(acc, StalkerSeriesDialect.movieFilesParams(movieId)) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { return null }
        val rows = (reply as? JsonObject)?.get("data") as? com.google.gson.JsonArray ?: return null
        return rows.mapNotNull { it as? JsonObject }.firstNotNullOfOrNull { file ->
            val flag = file.str("is_file")?.trim()
            val cmd = file.str("cmd").orEmpty()
            val isFile = flag == "1" || flag.equals("true", true) || cmd.contains("/media/file_")
            if (isFile) StalkerVodCommandPolicy.fileRowCmd(file.int("id"), cmd) else null
        }
    }

    private suspend fun createLink(
        session: StalkerSession,
        type: String,
        cmd: String,
        extraParams: Map<String, String> = emptyMap(),
        /** Told the portal's refusal when it gave one (session cap, nothing to play, link fault). */
        onRefusal: ((com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError) -> Unit)? = null,
    ): String? {
        val params = StalkerArchiveLink.createLinkParams(type, cmd, extraParams)
        val js = try { session.request(params) } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled } catch (error: Exception) {
            val status = (error as? com.nuvio.tv.core.iptv.HttpStatusException)?.status
            Log.w(TAG, "create_link failed: ${error::class.simpleName}, HTTP=$status")
            // UX340: the portal never answered (refused, unreachable, DNS, timeout) — say so, by type only.
            // UX345: so did the breaker's fast-fail, which only happens while the portal is not answering.
            if (com.nuvio.tv.core.iptv.isProviderUnreachable(error)) {
                lastResolveErrorInternal = UNREACHABLE_MESSAGE
            }
            return null
        }
        val obj = js as? JsonObject ?: run { Log.w(TAG, "create_link failed: invalid response shape"); return null }
        // The portal's two documented refusals. `{error:'limit'}` is the account's session cap —
        // surfaced as its own message because "couldn't open this channel" sends the viewer to
        // Discord blaming the app when the fix is to close the other device.
        val refusal = com.nuvio.tv.core.iptv.CatchUpFailure.stalkerLinkErrorOf(obj.toString())
        if (refusal != com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError.NONE) onRefusal?.invoke(refusal)
        when (refusal) {
            com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError.SESSION_LIMIT -> {
                lastResolveErrorInternal = SESSION_LIMIT_MESSAGE
                return null
            }
            com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError.LINK_FAULT -> {
                lastResolveErrorInternal =
                    if (type == "tv_archive") StalkerArchiveLink.ARCHIVE_LINK_FAULT_MESSAGE else LINK_FAULT_MESSAGE
                return null
            }
            com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError.NOTHING_TO_PLAY -> {
                lastResolveErrorInternal = StalkerArchiveLink.NOTHING_TO_PLAY_MESSAGE
                return null
            }
            com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError.NONE -> lastResolveErrorInternal = null
        }
        val url = StalkerVodCommandPolicy.resolveReply(obj.str("cmd"), session.portalOrigin, cmd)
        if (url == null) {
            // Never a silent null: the portal's own reason, by text only (never the cmd or a host).
            val reason = obj.str("error")?.trim()?.takeIf { it.isNotEmpty() }
            if (reason != null) {
                lastResolveErrorInternal =
                    if (type == "tv_archive") "The portal refused the link: $reason" else "The portal has nothing to play for this title ($reason)"
            }
        }
        return url
    }

    /**
     * The playback link of one archived programme, minted from the portal's own EPG [programmeId]
     * (`type=tv_archive`). Null on any refusal, with [lastResolveError] naming it: the session cap,
     * "nothing to play" (the portal has no recording) and a link fault read differently to the viewer.
     * Like every create_link the result is single-use: never probe it.
     */
    suspend fun createArchiveLink(acc: XtreamAccount, programmeId: String): String? {
        lastResolveErrorInternal = null
        return createLink(
            playbackSession(acc), "tv_archive", StalkerArchiveLink.cmd(programmeId),
            extraParams = StalkerArchiveLink.ARCHIVE_EXTRA,
        )
    }

    /**
     * [createArchiveLink] with the portal's refusal kept as a TYPE instead of a message to be matched
     * back: a fresh single-use mint for one archived programme. Never cached, never probed.
     */
    suspend fun mintArchiveLink(acc: XtreamAccount, programmeId: String): StalkerArchiveSource.Minted {
        lastResolveErrorInternal = null
        var refusal = com.nuvio.tv.core.iptv.CatchUpFailure.StalkerLinkError.NONE
        val url = createLink(
            playbackSession(acc), "tv_archive", StalkerArchiveLink.cmd(programmeId),
            extraParams = StalkerArchiveLink.ARCHIVE_EXTRA,
            onRefusal = { refusal = it },
        )
        return if (url != null) StalkerArchiveSource.Minted.Link(url) else StalkerArchiveSource.Minted.Refused(refusal)
    }

    // --- cmd lookup (browse-time cmd needed for create_link) ------------------

    private suspend fun liveCmd(acc: XtreamAccount, streamId: Int): String? {
        // The mirrored lineup carries every channel's cmd — playing a channel costs nothing but
        // the create_link itself, even on a cold start with the portal briefly unreachable.
        ensureLineup(acc)
        val stored = contentDb.channelRow(acc.id, streamId)
        if (stored != null) noteStoredFlags(acc.id, "itv", streamId, stored.useHttpTmpLink, stored.useLoadBalancing)
        return stored?.cmd ?: row(acc, "itv", streamId)?.str("cmd")
    }

    /**
     * Cold-start evidence off a stored lineup row. The columns are plain booleans, so only TRUE
     * is evidence ("this panel flagged the row" — mint, protecting masked rows before any live
     * catalog fetch); false/false stays "no evidence" and mints anyway, because the store cannot
     * distinguish a panel that said false from a row written before the flags existed. Live
     * in-session evidence (rememberLinkFlags) is never overwritten — it can also prove false.
     */
    private fun noteStoredFlags(accId: String, type: String, id: Int, tmpLink: Boolean, loadBalancing: Boolean) {
        if (!tmpLink && !loadBalancing) return
        val key = rowKey(accId, type, id)
        if (linkFlags.containsKey(key)) return
        if (linkFlags.size > MAX_CACHED_ROWS) linkFlags.clear()
        linkFlags[key] = LinkFlags(tmpLink, loadBalancing)
    }

    /**
     * The movie row's create_link evidence. Hot browse rows first (they carry rtsp_url / has_files /
     * is_file), then the write-through store (cmd only — anything EVER browsed on this device; the
     * policy resolves a URL-only cold row through the file list), then the portal's own scan.
     */
    private suspend fun vodRowFields(acc: XtreamAccount, streamId: Int): StalkerVodCommandPolicy.Row? {
        fun fromJson(r: JsonObject) = StalkerVodCommandPolicy.Row(
            id = streamId,
            cmd = r.str("cmd"),
            rtspUrl = r.str("rtsp_url"),
            hasFiles = r.int("has_files"),
            isFile = r.flag("is_file") == true,
        )
        rowCache[rowKey(acc.id, "vod", streamId)]?.let { return fromJson(it) }
        contentDb.vodRow(acc.id, streamId)?.cmd?.let { return StalkerVodCommandPolicy.Row(streamId, it) }
        return row(acc, "vod", streamId)?.let(::fromJson)
    }

    private suspend fun seriesCmd(acc: XtreamAccount, seriesId: Int): String? =
        row(acc, "series", seriesId)?.str("cmd")

    /**
     * The browse row for ONE item. `get_ordered_list` already returns each item's `cmd` (the
     * create_link input), so [orderedList] caches every row it sees and playing anything you browsed
     * costs ZERO extra requests.
     *
     * This used to re-page the ENTIRE catalog (genre=*, up to [MAX_PAGES] requests) per lookup — one
     * tap = ~200 requests — which is what got a real portal's Cloudflare to block the whole IP. The
     * cold-start miss (play straight from the library) still scans, but stops at the match.
     */
    private suspend fun row(acc: XtreamAccount, type: String, id: Int): JsonObject? =
        rowCache[rowKey(acc.id, type, id)]
            ?: orderedList(acc, type, null, stopWhen = { it.int("id") == id })
                .firstOrNull { it.int("id") == id }

    private fun rowKey(accId: String, type: String, id: Int) = "$accId:$type:$id"

    private fun cacheRows(accId: String, type: String, rows: List<JsonObject>) {
        // ponytail: crude cap, not an LRU — swap one in only if this shows up in a memory profile.
        if (rowCache.size > MAX_CACHED_ROWS) rowCache.clear()
        rows.forEach { r ->
            r.int("id")?.let {
                rowCache[rowKey(accId, type, it)] = r
                rememberLinkFlags(accId, type, r, it)
            }
        }
    }

    // --- request helpers ------------------------------------------------------

    private suspend fun categories(acc: XtreamAccount, type: String, action: String): Result<List<XtreamCategory>> = runCatching {
        val js = browse(acc, mapOf("type" to type, "action" to action))
        // A reply that is not a list is a broken reply, not an empty portal: fail so the hub shows Retry.
        // type=series is a capability probe (seriesCategories): its non-array answer is evidence the module is absent, so it stays empty.
        val arr = js as? com.google.gson.JsonArray
            ?: if (type == "series") return@runCatching emptyList() else throw StalkerSessionUnavailableException("${acc.name} answered $action with something other than a list")
        arr.mapNotNull { it as? JsonObject }
            .mapNotNull { obj ->
                val id = obj.str("id") ?: return@mapNotNull null
                if (id == "*") return@mapNotNull null   // "*" = All, skip (the guide adds its own "All")
                XtreamCategory(id, obj.str("title") ?: obj.str("name").orEmpty())
            }
    }

    /**
     * Paginated get_ordered_list across all pages (js.total_items bounds the loop). Returns the flat
     * list of item objects. Capped so a 26k-channel "All" fetch can't run away — categories are the
     * real browse path (matches the Xtream/M3U "All channels" cap).
     */
    private suspend fun orderedList(
        acc: XtreamAccount,
        type: String,
        categoryId: String?,
        search: String? = null,
        maxItems: Int = MAX_ITEMS,
        stopWhen: ((JsonObject) -> Boolean)? = null,
        onPage: (() -> Unit)? = null,
        /** F48: a failed FIRST page throws (the hub search shows Failed + Retry) instead of reading as an empty list. */
        failFast: Boolean = false,
        maxPages: Int = MAX_PAGES,
        /** B294: stop paging once the rows read so far are enough (a series search that already has its hits). */
        enough: ((List<JsonObject>) -> Boolean)? = null,
    ): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        var page = 1
        var total = Int.MAX_VALUE
        while (out.size < total && out.size < maxItems && page <= maxPages) {
            val params = StalkerListParams.forPage(type, categoryId, search, page)
            val browsed = runCatching { browse(acc, params) }
            if (failFast && page == 1) browsed.exceptionOrNull()?.let { throw it }
            val js = browsed.getOrNull() ?: break
            val obj = js as? JsonObject ?: break
            total = obj.int("total_items") ?: obj.int("max_page_items")?.let { it * MAX_PAGES } ?: out.size
            val data = obj.get("data") as? com.google.gson.JsonArray ?: break
            if (data.size() == 0) break
            val rows = data.mapNotNull { it as? JsonObject }
            // Every row carries its `cmd` — keep them so play/detail never re-pages to find one.
            cacheRows(acc.id, type, rows)
            out += rows
            onPage?.invoke()
            if (stopWhen != null && rows.any(stopWhen)) break   // found the target — stop paging
            if (enough != null && enough(out)) break
            page++
        }
        return out
    }

    /** Portal logos/screenshots may be relative — resolve against the portal base. */
    private fun absolutize(acc: XtreamAccount, path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = failover.activeAccount(acc).portalUrl.trimEnd('/')
        return if (path.startsWith("/")) "$base$path" else "$base/$path"
    }

    // --- Gson field accessors (portals type fields inconsistently — read leniently) ----

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { !it.isJsonNull }?.let { runCatching { it.asString }.getOrNull() }

    private fun JsonObject.int(key: String): Int? =
        get(key)?.takeIf { !it.isJsonNull }?.let { el ->
            runCatching { el.asInt }.getOrNull() ?: runCatching { el.asString.trim().toInt() }.getOrNull()
        }

    private fun JsonObject.long(key: String): Long? =
        get(key)?.takeIf { !it.isJsonNull }?.let { el ->
            runCatching { el.asLong }.getOrNull() ?: runCatching { el.asString.trim().toLong() }.getOrNull()
        }

    /** Portal flags arrive as booleans, numbers or quoted strings — like the tv_archive parse.
     *  Null = the key is absent (or unreadable), which callers treat as "no evidence". */
    private fun JsonObject.flag(key: String): Boolean? {
        val el = get(key)?.takeIf { !it.isJsonNull } ?: return null
        val s = runCatching { el.asString }.getOrNull()?.trim()?.lowercase() ?: return null
        return when {
            s.isEmpty() -> null
            s == "true" -> true
            s == "false" -> false
            else -> s.toIntOrNull()?.let { it != 0 }
        }
    }

    companion object {
        private const val TAG = "StalkerClient"

        /** The portal's session cap — a different problem from a dead channel, so it says so. */
        internal const val SESSION_LIMIT_MESSAGE =
            "This portal is already streaming on another device — close it and try again"
        internal const val LINK_FAULT_MESSAGE =
            "The portal couldn't build a playback link for this channel"
        /** UX340: create_link never reached the portal. A tag for the resolver, never shown or reported. */
        internal const val UNREACHABLE_MESSAGE = "The portal could not be reached"
        private const val MAX_ITEMS = 8000    // ponytail: categories are the browse path; don't slurp 26k
        private const val MAX_PAGES = 200
        /** Pages per Ministra season/episode level: 14 rows a page, so 20 = 280 episodes in a season. */
        private const val MINISTRA_TREE_PAGES = 20
        private const val MAX_CACHED_ROWS = 10_000

        // A hub category is ONE poster row (no see-all), and a real portal serves get_ordered_list 14
        // rows a page — so paging a 5,000-movie category cost ~200 requests to fill a row nobody
        // scrolls to the end of. 70 items = 5 requests.
        // ponytail: fixed cap, not incremental paging. If a row ever needs to go deeper, page it on
        // demand as the row scrolls rather than raising this.
        private const val CATEGORY_ITEMS = 70

        // Live lineup freshness follows the playlist interval, from foreground browsing only.
        private const val SEARCH_ITEMS = 100  // search results: a page or two is plenty

        // B294: a search pages SEQUENTIALLY (14 rows a page) under the hub's 20 s HUB_SEARCH deadline, on a
        // session that allows only a couple of concurrent requests; 8 pages never made it. 2 pages = 28 rows,
        // the same cap for the TMDB->stream name lookup (a title match is in the first rows).
        private const val SEARCH_PAGES = 2

        // get_epg_info window + snapshot freshness. 3h covers now/next; re-fetched every 30 min so
        // "now" keeps up.
        private const val EPG_PERIOD_HOURS = "3"
        private const val EPG_TTL_MS = 30 * 60 * 1000L
        private val SEASON_NAME = Regex("""season\s*(\d+)""", RegexOption.IGNORE_CASE)
    }
}

/** URL-encode a Stalker cmd for the create_link query (kept as a helper for testability parity). */
internal fun encodeStalkerCmd(cmd: String): String = URLEncoder.encode(cmd, "UTF-8")

/** The portal's live lineup could not be read and none is stored: a failure, shown with Retry — never "empty". */
class StalkerLineupUnavailableException : java.io.IOException("Stalker live lineup unavailable")
