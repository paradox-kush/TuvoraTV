package com.nuvio.tv.core.iptv

import android.util.Log
import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.identity.IptvIdentity
import com.nuvio.tv.core.iptv.overlay.CategoryOverlay
import com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy
import com.nuvio.tv.core.iptv.overlay.IptvOverlayRepository
import com.nuvio.tv.core.iptv.overlay.OverlaySnapshot
import com.nuvio.tv.core.iptv.match.IptvSourceCategoryPolicy
import com.nuvio.tv.core.iptv.match.MatchKind
import com.nuvio.tv.core.iptv.match.XtreamMatchIndex
import com.nuvio.tv.core.iptv.match.XtreamTmdbResolver
import com.nuvio.tv.data.local.XtreamAccountStore
import com.nuvio.tv.domain.model.ContentType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import com.nuvio.tv.core.memory.AppMemory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lets Xtream content show up in the platform search. Xtream panels have NO search
 * endpoint. Movies + series are served from the persistent SQLite match index (the same
 * one TMDB->stream matching builds: FULL catalog — no 40k RAM cap — 24h TTL, survives
 * restarts). Live channels are read the same way, a few matching rows at a time: Xtream from the
 * match index's LIVE rows, M3U and Stalker from IptvContentDb (IptvLiveSearchSourcePolicy). No
 * playlist's whole lineup is ever held in RAM by search.
 */
@Singleton
class XtreamSearchIndex @Inject constructor(
    private val store: XtreamAccountStore,
    private val clientFactory: IptvClientFactory,
    private val xtreamClient: XtreamClient,   // for the Xtream-only match-index stream URLs
    private val registry: XtreamItemRegistry,
    private val matchIndex: XtreamMatchIndex,
    private val resolver: XtreamTmdbResolver,
    private val contentDb: IptvContentDb,
    private val overlayRepository: IptvOverlayRepository,
) {
    /** A search match, ready to become a MetaPreview + click target. */
    data class Hit(
        val contentId: String,
        val name: String,
        val poster: String?,
        val isLive: Boolean,
        val streamUrl: String?,
        val detailType: String
    )

    data class Results(val channels: List<Hit>, val movies: List<Hit>, val series: List<Hit>)

    /** "accountId|type" -> category names, read only when the overlay hides some category (F01). */
    private val categoryNameCache = ConcurrentHashMap<String, List<IptvHiddenItemsPolicy.NamedCategory>>()

    /** Drop one account's session cache (account removed or its credentials replaced). */
    fun evict(accountId: String) {
        categoryNameCache.keys.removeAll { it.startsWith("$accountId|") }
    }

    init {
        AppMemory.registry.register("xtream_search_category_names", APPROX_CATEGORY_NAMES_BYTES, priority = 1) {
            categoryNameCache.clear()
        }
    }

    /** Category ids of [type] the overlay hides for [acc]; names are fetched once per session. */
    private suspend fun hiddenCategoryIds(acc: XtreamAccount, type: String, overlay: Map<String, CategoryOverlay>): Set<String> {
        if (overlay.values.none { it.hidden }) return emptySet()
        val key = "${acc.id}|$type"
        val names = categoryNameCache[key] ?: run {
            val client = clientFactory.clientFor(acc)
            when (type) {
                XtreamAccount.TYPE_LIVE -> client.liveCategories(acc)
                XtreamAccount.TYPE_MOVIES -> client.vodCategories(acc)
                else -> client.seriesCategories(acc)
            // Legit fallback: names only drive hidden-group filtering; an empty result is not cached, so it is re-asked.
            }.getOrDefault(emptyList())
                .map { IptvHiddenItemsPolicy.NamedCategory(it.id, it.name) }
                .also { if (it.isNotEmpty()) categoryNameCache[key] = it }
        }
        return IptvHiddenItemsPolicy.hiddenCategoryIds(acc.id, type, names, overlay)
    }

    /** F01: hits whose group the viewer hid are left out of search. */
    private suspend fun <T> withoutHiddenGroups(
        acc: XtreamAccount, type: String, overlay: OverlaySnapshot, hits: List<T>, categoryOf: (T) -> String?,
    ): List<T> {
        if (hits.isEmpty()) return hits
        val hidden = hiddenCategoryIds(acc, type, overlay.categories)
        if (hidden.isEmpty()) return hits
        return hits.filter { val c = categoryOf(it); c == null || c !in hidden }
    }

    /** F01: live hits ranked by [IptvChannelSearchPolicy], without hidden channels or channels of hidden groups. */
    private suspend fun visibleLiveHits(
        acc: XtreamAccount, q: String, overlay: OverlaySnapshot, candidates: List<XtreamChannel>,
    ): List<XtreamChannel> = IptvHiddenItemsPolicy.visibleHits(
        IptvChannelSearchPolicy.search(candidates, q) { it.name },
        hiddenCategoryIds(acc, XtreamAccount.TYPE_LIVE, overlay.categories),
        overlay.channels,
        categoryOf = { it.categoryId },
        entityOf = { IptvIdentity.entityId(acc.id, it.name, it.epgChannelId) },
    )

    /**
     * The live channels of one Xtream or Stalker playlist whose name contains the query's probe word, read from
     * SQLite ([IptvLiveSearchSourcePolicy]) — at most [scan] rows, never the whole lineup. Empty while an Xtream
     * live index is still building (the warm-up in [ensureLoaded] started it) and, outside [strict], when a
     * Stalker portal's lineup is unavailable (logged; the next search asks again — nothing is cached).
     */
    private suspend fun liveCandidates(acc: XtreamAccount, q: String, scan: Int, strict: Boolean): List<XtreamChannel> {
        val probe = IptvLiveSearchSourcePolicy.probe(q)
        val builtAt = if (acc.isXtream()) matchIndex.builtAt(acc.id, MatchKind.LIVE) else null
        return when (IptvLiveSearchSourcePolicy.decide(acc.sourceType, acc.isM3UBacked(), builtAt)) {
            IptvLiveSearchSourcePolicy.Source.XTREAM_INDEX ->
                matchIndex.searchByName(acc.id, MatchKind.LIVE, probe, scan).map { r ->
                    XtreamChannel(
                        streamId = r.sid, name = r.name, logo = r.poster, epgChannelId = r.epgId,
                        categoryId = r.categoryId, hasArchive = r.hasArchive,
                        streamUrl = xtreamClient.buildStreamUrl(acc, "live", r.sid, "ts"),
                    )
                }
            IptvLiveSearchSourcePolicy.Source.STALKER_CONTENT_DB ->
                if (strict) clientFactory.stalker().searchLiveChannels(acc, probe, scan)
                else runCatching { clientFactory.stalker().searchLiveChannels(acc, probe, scan) }
                    .onFailure { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.w(TAG, "live lineup for ${acc.name} unavailable; no live hits this search", e)
                    }
                    .getOrDefault(emptyList())   // Legit fallback: global search skips the playlist and says nothing is cached.
            IptvLiveSearchSourcePolicy.Source.XTREAM_INDEX_PENDING -> emptyList()
            // M3U is searched by searchM3U; never reached from here.
            IptvLiveSearchSourcePolicy.Source.M3U_CONTENT_DB -> emptyList()
        }.let { rows -> ChannelSeparatorPolicy.withoutSeparators(rows, { it.name }, { it.epgChannelId }, { it.hasArchive }) }
    }

    private suspend fun ensureLoaded() = coroutineScope {
        val accounts = store.accounts.first().filter { it.availableOnDevice }
        accounts.map { acc ->
            async {
                // M3U (url or file): the whole catalog (live/vod/series) is in IptvContentDb once
                // ingested — no per-type RAM cache or match index. Just ensure the ingest exists
                // (bounded so a cold 192MB parse doesn't stall a keystroke; it fills in on a later
                // search). A file playlist with no local copy skips cleanly inside ensureIngested.
                if (acc.isM3UBacked()) {
                    withTimeoutOrNull(INDEX_WAIT_MS) { clientFactory.m3u().ensureIngested(acc) }
                    return@async
                }
                // Disabled content types and explicit-empty selections are skipped entirely
                // (not fetched, not indexed). Live channels are never fetched whole for search: Xtream's
                // live index is streamed into SQLite (a built one returns at once; a building one fills in
                // on a later search), Stalker's lineup is ensured inside its own query.
                if (acc.isXtream() && acc.searchIncludesType(XtreamAccount.TYPE_LIVE)) {
                    withTimeoutOrNull(INDEX_WAIT_MS) { resolver.ensureIndexed(acc, MatchKind.LIVE) }
                }
                // a cold index build (huge catalogs) shouldn't stall a keystroke forever;
                // a built index responds instantly, a building one fills in on a later search.
                // Match-index builds need player_api, so only real Xtream panels — a Stalker
                // account searching movies/series would just fire a doomed build into backoff.
                if (acc.isXtream() && acc.searchIncludesType(XtreamAccount.TYPE_MOVIES)) {
                    withTimeoutOrNull(INDEX_WAIT_MS) { resolver.ensureIndexed(acc, MatchKind.MOVIE) }
                }
                if (acc.isXtream() && acc.searchIncludesType(XtreamAccount.TYPE_SERIES)) {
                    withTimeoutOrNull(INDEX_WAIT_MS) { resolver.ensureIndexed(acc, MatchKind.SERIES) }
                }
            }
        }.awaitAll()
    }

    suspend fun search(
        query: String,
        onlyAccountId: String? = null,
        cap: Int = PER_ACCOUNT,
        display: Int = DISPLAY,
        includeLive: Boolean = true,
        strict: Boolean = false,
    ): Results {
        val q = query.trim()
        if (q.length < 2) return Results(emptyList(), emptyList(), emptyList())
        // The live lineup of every playlist is only needed when live hits are wanted (the IPTV hub's VOD search skips it).
        if (includeLive) ensureLoaded()
        val accounts = store.accounts.first().filter { it.availableOnDevice && (onlyAccountId == null || it.id == onlyAccountId) }
        // F01: what the viewer hid (a channel, or a whole group, on any device or the website) stays out.
        // Legit fallback: the overlay only hides things; without it search shows the unfiltered results.
        val overlay = runCatching { overlayRepository.freshSnapshot() }.getOrDefault(OverlaySnapshot())
        val channels = ArrayList<Hit>()
        val movies = ArrayList<Hit>()
        val series = ArrayList<Hit>()
        for (acc in accounts) {
            if (acc.isM3UBacked()) { searchM3U(acc, q, overlay, channels, movies, series, cap, includeLive); continue }
            // Live hits carry a categoryId -> category selections filter them per item; a
            // disabled content type (or an explicit "Deselect All") contributes nothing.
            if (includeLive && acc.searchIncludesType(XtreamAccount.TYPE_LIVE)) visibleLiveHits(
                acc, q, overlay,
                liveCandidates(acc, q, maxOf(scanLimit(acc, XtreamAccount.TYPE_LIVE, cap), IptvSourceCategoryPolicy.FILTERED_SCAN_LIMIT), strict)
                    .filter { acc.allowsCategory(XtreamAccount.TYPE_LIVE, it.categoryId) },
            ).take(cap).forEach { ch ->
                    val id = XtreamItemRegistry.liveId(acc.id, ch.streamId)
                    registry.register(
                        XtreamResolvedItem(
                            id = id, type = ContentType.TV, name = ch.name, poster = ch.logo,
                            streamUrl = ch.streamUrl, kind = XtreamKind.LIVE, accountId = acc.id, streamId = ch.streamId
                        )
                    )
                    channels += Hit(id, ch.name, ch.logo, isLive = true, streamUrl = ch.streamUrl, detailType = "tv")
                }
            // Movies/series (B19): the playlist's in-app content-type toggles and category selections
            // filter every hit BEFORE the per-account cap; F01: so do hidden groups.
            if (acc.searchIncludesType(XtreamAccount.TYPE_MOVIES)) when {
                acc.isXtream() -> keepCapped(
                    acc, XtreamAccount.TYPE_MOVIES, cap,
                    withoutHiddenGroups(acc, XtreamAccount.TYPE_MOVIES, overlay,
                        matchIndex.searchByName(acc.id, MatchKind.MOVIE, q, scanLimit(acc, XtreamAccount.TYPE_MOVIES, cap))) { it.categoryId },
                ) { it.categoryId }.forEach { m ->
                    val id = XtreamItemRegistry.vodId(acc.id, m.sid)
                    val streamUrl = xtreamClient.buildStreamUrl(acc, "movie", m.sid, m.ext ?: "mp4")
                    registry.register(
                        XtreamResolvedItem(
                            id = id, type = ContentType.MOVIE, name = m.name, poster = m.poster,
                            streamUrl = streamUrl, accountId = acc.id, streamId = m.sid
                        )
                    )
                    movies += Hit(id, m.name, m.poster, isLive = false, streamUrl = null, detailType = "movie")
                }
                // Stalker never enters the match index (its player_api builds fail into backoff), so
                // ask the portal itself (get_ordered_list&search=), as the source lane and Mobile do.
                // The play link is minted at play time (streamUrl "" = create_link on play).
                acc.sourceType == XtreamAccount.SOURCE_STALKER -> keepCapped(
                    acc, XtreamAccount.TYPE_MOVIES, cap,
                    withoutHiddenGroups(acc, XtreamAccount.TYPE_MOVIES, overlay, (if (strict) clientFactory.stalker().searchMoviesOrThrow(acc, q) else clientFactory.stalker().searchMovies(acc, q))) { it.categoryId },
                ) { it.categoryId }.forEach { m ->
                    val id = XtreamItemRegistry.vodId(acc.id, m.streamId)
                    registry.register(
                        XtreamResolvedItem(
                            id = id, type = ContentType.MOVIE, name = m.name, poster = m.poster,
                            imdbRating = m.rating?.toFloatOrNull(), streamUrl = m.streamUrl,
                            accountId = acc.id, streamId = m.streamId
                        )
                    )
                    movies += Hit(id, m.name, m.poster, isLive = false, streamUrl = null, detailType = "movie")
                }
            }
            if (acc.searchIncludesType(XtreamAccount.TYPE_SERIES)) when {
                acc.isXtream() -> keepCapped(
                    acc, XtreamAccount.TYPE_SERIES, cap,
                    withoutHiddenGroups(acc, XtreamAccount.TYPE_SERIES, overlay,
                        matchIndex.searchByName(acc.id, MatchKind.SERIES, q, scanLimit(acc, XtreamAccount.TYPE_SERIES, cap))) { it.categoryId },
                ) { it.categoryId }.forEach { s ->
                    registerSeries(acc, s.sid, s.name, s.poster, series)
                }
                acc.sourceType == XtreamAccount.SOURCE_STALKER -> keepCapped(
                    acc, XtreamAccount.TYPE_SERIES, cap,
                    withoutHiddenGroups(acc, XtreamAccount.TYPE_SERIES, overlay, (if (strict) clientFactory.stalker().searchSeriesOrThrow(acc, q) else clientFactory.stalker().searchSeries(acc, q))) { it.categoryId },
                ) { it.categoryId }.forEach { s ->
                    registerSeries(acc, s.seriesId, s.name, s.poster, series, description = s.plot, rating = s.rating)
                }
            }
        }
        return Results(channels.take(display), movies.take(display), series.take(display))
    }

    private fun registerSeries(
        acc: XtreamAccount, sid: Int, name: String, poster: String?, into: MutableList<Hit>,
        description: String? = null, rating: String? = null,
    ) {
        val id = XtreamItemRegistry.seriesId(acc.id, sid)
        registry.register(
            XtreamResolvedItem(
                id = id, type = ContentType.SERIES, name = name, poster = poster,
                description = description, imdbRating = rating?.toFloatOrNull(),
                streamUrl = "", kind = XtreamKind.SERIES, accountId = acc.id, streamId = sid
            )
        )
        into += Hit(id, name, poster, isLive = false, streamUrl = null, detailType = "series")
    }

    /**
     * F48: movies or series ([type]) of ONE playlist matching [query], for the IPTV hub's search box. Same filters as
     * global search (content toggles, category selections, hidden groups), a wider cap ([HUB_RESULT_CAP]) because the
     * viewer is browsing a single playlist, and no live-lineup fetch. A failed fetch throws so the caller shows Retry.
     */
    suspend fun searchPlaylist(accountId: String, type: String, query: String): List<Hit> {
        if (query.trim().length < 2) return emptyList()
        // The scoped search skips the all-playlists warm-up, so make sure THIS playlist's catalog exists — and say so
        // when it does not: an unreachable playlist has no index, and an empty index must never read as "no matches".
        val acc = store.accounts.first().firstOrNull { it.id == accountId && it.availableOnDevice } ?: return emptyList()
        when {
            acc.isM3UBacked() -> {
                val ingested = withTimeoutOrNull(INDEX_WAIT_MS) { clientFactory.m3u().ensureIngested(acc); true } == true
                IptvSearchReadiness.require(if (ingested) 1L else null, "Catalog of ${acc.name}")
            }
            acc.isXtream() -> {
                val kind = if (type == XtreamAccount.TYPE_SERIES) MatchKind.SERIES else MatchKind.MOVIE
                withTimeoutOrNull(INDEX_WAIT_MS) { resolver.ensureIndexed(acc, kind) }
                IptvSearchReadiness.require(matchIndex.builtAt(acc.id, kind), "${kind.slug} index of ${acc.name}")
            }
            // Stalker asks the portal itself; a failed request throws and the search ends Failed.
        }
        val r = search(query, onlyAccountId = accountId, cap = HUB_RESULT_CAP, display = HUB_RESULT_CAP, includeLive = false, strict = true)
        return when (type) {
            XtreamAccount.TYPE_MOVIES -> r.movies
            XtreamAccount.TYPE_SERIES -> r.series
            else -> emptyList()
        }
    }

    private fun scanLimit(acc: XtreamAccount, type: String, cap: Int = PER_ACCOUNT) = IptvSourceCategoryPolicy.scanLimit(acc, type, cap)

    private fun <T> keepCapped(acc: XtreamAccount, type: String, cap: Int, items: List<T>, categoryOf: (T) -> String?): List<T> =
        IptvSourceCategoryPolicy.keepCapped(acc, type, items, cap, categoryOf)

    /**
     * M3U search reads the ingested catalog from [IptvContentDb] (substring name match per type),
     * registering each hit like the Xtream path so it plays via the same short-circuit. Respects the
     * content-type toggles and per-category selections for every type (all rows carry a categoryId),
     * filtered before the per-account cap.
     */
    private suspend fun searchM3U(acc: XtreamAccount, q: String, overlay: OverlaySnapshot, channels: MutableList<Hit>, movies: MutableList<Hit>, series: MutableList<Hit>, cap: Int, includeLive: Boolean) {
        if (includeLive && acc.searchIncludesType(XtreamAccount.TYPE_LIVE)) {
            // F01: the DB narrows on the query's longest word; every word must then match (any order),
            // ranked, without hidden channels or groups.
            val probe = IptvLiveSearchSourcePolicy.probe(q)
            val rows = contentDb.searchChannels(acc.id, probe, maxOf(scanLimit(acc, XtreamAccount.TYPE_LIVE, cap), IptvSourceCategoryPolicy.FILTERED_SCAN_LIMIT))
            val shown = IptvHiddenItemsPolicy.visibleHits(
                IptvChannelSearchPolicy.search(rows, q) { it.name },
                hiddenCategoryIds(acc, XtreamAccount.TYPE_LIVE, overlay.categories),
                overlay.channels,
                categoryOf = { it.categoryId },
                entityOf = { IptvIdentity.entityId(acc.id, it.name, it.tvgId) },
            )
            keepCapped(acc, XtreamAccount.TYPE_LIVE, cap, shown) { it.categoryId }
                .forEach { ch ->
                    val id = XtreamItemRegistry.liveId(acc.id, ch.sid)
                    registry.register(
                        XtreamResolvedItem(
                            id = id, type = ContentType.TV, name = ch.name, poster = ch.logo,
                            streamUrl = ch.url, kind = XtreamKind.LIVE, accountId = acc.id, streamId = ch.sid
                        )
                    )
                    channels += Hit(id, ch.name, ch.logo, isLive = true, streamUrl = ch.url, detailType = "tv")
                }
        }
        if (acc.searchIncludesType(XtreamAccount.TYPE_MOVIES)) keepCapped(
            acc, XtreamAccount.TYPE_MOVIES, cap,
            withoutHiddenGroups(acc, XtreamAccount.TYPE_MOVIES, overlay, contentDb.searchVod(acc.id, q, scanLimit(acc, XtreamAccount.TYPE_MOVIES, cap))) { it.categoryId },
        ) { it.categoryId }.forEach { m ->
            val id = XtreamItemRegistry.vodId(acc.id, m.sid)
            registry.register(
                XtreamResolvedItem(
                    id = id, type = ContentType.MOVIE, name = m.name, poster = m.logo,
                    streamUrl = m.url, accountId = acc.id, streamId = m.sid
                )
            )
            movies += Hit(id, m.name, m.logo, isLive = false, streamUrl = null, detailType = "movie")
        }
        if (acc.searchIncludesType(XtreamAccount.TYPE_SERIES)) keepCapped(
            acc, XtreamAccount.TYPE_SERIES, cap,
            withoutHiddenGroups(acc, XtreamAccount.TYPE_SERIES, overlay, contentDb.searchSeries(acc.id, q, scanLimit(acc, XtreamAccount.TYPE_SERIES, cap))) { it.categoryId },
        ) { it.categoryId }.forEach { s ->
            val id = XtreamItemRegistry.seriesId(acc.id, s.sid)
            registry.register(
                XtreamResolvedItem(
                    id = id, type = ContentType.SERIES, name = s.name, poster = s.logo,
                    streamUrl = "", kind = XtreamKind.SERIES, accountId = acc.id, streamId = s.sid
                )
            )
            series += Hit(id, s.name, s.logo, isLive = false, streamUrl = null, detailType = "series")
        }
    }

    companion object {
        /** Category names kept for hidden-group filtering: a few hundred short strings per playlist. */
        private const val APPROX_CATEGORY_NAMES_BYTES = 64L * 1024
        private const val TAG = "XtreamSearchIndex"
        private const val PER_ACCOUNT = 60
        private const val DISPLAY = 60
        const val HUB_RESULT_CAP = 120
        private const val INDEX_WAIT_MS = 12_000L
    }
}

/**
 * Whether search should index/return [type] for this account at all: the type is switched on and its
 * category selection is not the explicit empty "none" ([IptvSourceCategoryPolicy.offers]). Per-item
 * category filtering happens at search time — every row (live, match-index movie/series, Stalker,
 * M3U) carries its categoryId.
 */
internal fun XtreamAccount.searchIncludesType(type: String): Boolean = IptvSourceCategoryPolicy.offers(this, type)
