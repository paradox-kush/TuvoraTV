package com.nuvio.tv.core.iptv.match

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.nuvio.tv.core.diagnostics.LogRedaction
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.XtreamClient
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.domain.model.Stream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Turns a TMDB movie/episode into playable Xtream [Stream]s for one account — the bridge
 * that lets IPTV VOD show up next to addon/debrid streams on TMDB-driven detail screens.
 * Returns empty when the account doesn't carry the title. A lookup that FAILED is not "doesn't carry": a series'
 * failed get_series_info throws [XtreamSeriesInfoException] (B134).
 */
@Singleton
class XtreamStreamSource @Inject constructor(
    private val client: XtreamClient,
    private val stalkerClient: com.nuvio.tv.core.iptv.stalker.StalkerClient,
    private val resolver: XtreamTmdbResolver,
    private val index: XtreamMatchIndex,
    private val tmdbService: TmdbService,
) {
    /**
     * The sid a saved live id's channel carries in the CURRENT catalog, or null when the index
     * cannot say. Xtream only: M3U sids are URL hashes and Stalker ids are the portal's own, neither
     * renumbers the way an Xtream panel does (see XtreamMatchIndex.resolveLiveSid).
     */
    suspend fun currentLiveSid(acc: XtreamAccount, savedSid: Int): Int? =
        if (acc.sourceType == XtreamAccount.SOURCE_XTREAM) index.resolveLiveSid(acc.id, savedSid) else null

    suspend fun streamsFor(acc: XtreamAccount, type: String, videoId: String, season: Int?, episode: Int?): List<Stream> =
        streamsWithoutHeaders(acc, type, videoId, season, episode).map { com.nuvio.tv.core.iptv.StreamUserAgentPolicy.applyTo(it, acc) }

    private suspend fun streamsWithoutHeaders(acc: XtreamAccount, type: String, videoId: String, season: Int?, episode: Int?): List<Stream> {
        val kind = when (type) {
            "movie" -> MatchKind.MOVIE
            "series", "tv" -> MatchKind.SERIES
            else -> return emptyList()
        }
        // B19: a content type switched off (or set to "no categories") in this playlist's settings
        // offers no sources at all, so skip the TMDB and provider work outright.
        if (!IptvSourceCategoryPolicy.offers(acc, IptvSourceCategoryPolicy.typeOf(kind))) return emptyList()
        val tmdbId = tmdbService.ensureTmdbId(videoId, type)?.toIntOrNull() ?: run {
            android.util.Log.w("XtreamStreamSource", LogRedaction.text("skip $videoId: no TMDB id (missing API key or unknown id)"))
            return emptyList()
        }
        val titles = tmdbService.titleBundle(tmdbId, type) ?: run {
            android.util.Log.w("XtreamStreamSource", "skip tmdb=$tmdbId: title bundle unavailable (API key/network)")
            return emptyList()
        }
        // Stalker has no match index — the resolver builds one from player_api bulk lists a portal
        // doesn't have, and paging its 63k-movie catalog is what got a portal to ban us. Instead ask
        // the PORTAL to find the title (get_ordered_list&search=, 1-2 requests).
        if (acc.sourceType == XtreamAccount.SOURCE_STALKER) return stalkerStreams(acc, kind, titles, season, episode)

        val streams = xtreamStreams(acc, kind, tmdbId, titles, season, episode)
        // P3: nothing found AND nothing local to search yet is "this playlist is still loading", not "not on
        // this playlist". The stream repository reports it as such instead of folding it into "No streams found".
        if (streams.isEmpty() && resolver.catalogPending(acc.id, kind)) {
            // B336: a failed download held off by its backoff won't land by itself: failed (Retry), not "loading".
            if (resolver.catalogFailed(acc.id, kind)) throw IptvCatalogFailedException(acc.name)
            throw IptvCatalogPendingException(acc.name)
        }
        return streams
    }

    /**
     * B336: the viewer's own Retry (never a loop). A playlist whose catalog download failed and is held off
     * lifts its backoff and downloads now; the caller's lane budget bounds the wait, and a download that
     * outlasts it reads as "still loading", which it then is.
     */
    suspend fun retryFailedCatalog(acc: XtreamAccount, type: String) {
        if (acc.sourceType == XtreamAccount.SOURCE_STALKER) return
        val kind = when (type) {
            "movie" -> MatchKind.MOVIE
            "series", "tv" -> MatchKind.SERIES
            else -> return
        }
        if (!resolver.catalogFailed(acc.id, kind)) return
        resolver.clearFailureBackoff(acc.id)
        resolver.ensureIndexed(acc, kind, waitIfMissing = true)
    }

    /** True while [accountId]'s catalog is downloading; turns false once it lands or fails (B336 follow-up). */
    fun catalogBusy(accountId: String): kotlinx.coroutines.flow.Flow<Boolean> =
        resolver.indexing.map { accountId in it }.distinctUntilChanged()

    /** True when [acc] is an Xtream playlist with no local catalog for [type] yet (see [IptvCatalogPendingException]). */
    suspend fun catalogPending(acc: XtreamAccount, type: String): Boolean {
        if (acc.sourceType == XtreamAccount.SOURCE_STALKER) return false
        val kind = when (type) {
            "movie" -> MatchKind.MOVIE
            "series", "tv" -> MatchKind.SERIES
            else -> return false
        }
        return resolver.catalogPending(acc.id, kind)
    }

    private suspend fun xtreamStreams(
        acc: XtreamAccount,
        kind: MatchKind,
        tmdbId: Int,
        titles: com.nuvio.tv.core.tmdb.TmdbTitleBundle,
        season: Int?,
        episode: Int?,
    ): List<Stream> {
        // Series need season-aware gathering across entries (split-season panels give each season
        // its own id), so they don't go through the single-match movie path.
        if (kind == MatchKind.SERIES) return seriesStreams(acc, tmdbId, titles, season, episode)

        val match = resolver.resolve(acc, kind, tmdbId, titles) ?: return emptyList()

        return when (kind) {
            MatchKind.LIVE -> emptyList()   // live never TMDB-resolves; the guide plays directly
            MatchKind.MOVIE -> {
                // catalogs carry several editions (4K/HD/language) of the same film —
                // surface them all: by shared tmdb id where the panel provides ids, else
                // by shared normalized name (year-guarded; the verified match stays first)
                // B19: only editions in categories the playlist's settings allow. Filtering runs after
                // resolve() (whose synced tmdb->sid map must stay selection-neutral); a hidden resolved
                // match still lets its allowed same-name siblings through.
                fun allowed(items: List<IndexedItem>) =
                    IptvSourceCategoryPolicy.keep(acc, XtreamAccount.TYPE_MOVIES, items) { it.categoryId }
                val editions = allowed(index.byTmdb(acc.id, kind, tmdbId))
                    .ifEmpty { allowed(sameNameEditions(acc.id, kind, match.item, titles.year)) }
                // A match replayed from the synced mapping ("cache-synced") has no catalog row, so no container
                // extension: ask the panel (bounded) instead of guessing "mp4", which 404s on a strict .mkv panel.
                val exts = XtreamMovieExtensionPolicy.extensions(editions.map { it.sid to it.ext }) { sid ->
                    client.vodContainerExtension(acc, sid).getOrNull()
                }
                editions.mapIndexed { i, item ->
                    // label with the panel's own catalog name — carries 4K/NF/language tags
                    xtreamStream(
                        acc = acc,
                        label = item.name,
                        url = client.buildStreamUrl(acc, "movie", item.sid, exts[i]),
                    )
                }
            }
            MatchKind.SERIES -> emptyList()   // handled by seriesStreams (returned above)
        }
    }

    /**
     * Series episodes for a TMDB (show, season, episode) over an Xtream panel. Unlike the movie
     * path this can't rely on one id per show: split-season panels (e.g. xsc.loruhon.com) publish
     * each season as its OWN series_id named "<Show> S<n> <lang>", with episodes flattened to an
     * internal season 1. So we gather every entry for the show by its base name key (plus any
     * tmdb-id and the verified match), then let [XtreamSeriesEpisodePolicy] read the real season
     * from each entry's name and pick episodes accordingly. Whole-series panels fall through the
     * same policy unchanged (no name-season -> real internal-season match).
     *
     * Year is deliberately NOT gated here: a split entry carries its SEASON's air year, not the
     * show's first-air year, so year-guarding would drop later seasons (same reasoning as the
     * Stalker series path).
     */
    /**
     * B340: every episode [acc] carries of the TMDB series [metaId] at or after [fromSeason], at its real season
     * ([ProviderEpisodeTailPolicy.realEpisodes]); the caller keeps the part past the metadata's last episode. The
     * editions are gathered exactly as [seriesStreams] / [stalkerStreams] gather them for playback, so a listed
     * episode is one the stream lookup then finds. An edition whose get_series_info fails is skipped: these rows
     * are additive, and the metadata's own list is already on screen.
     */
    suspend fun episodesFrom(acc: XtreamAccount, metaId: String, type: String, fromSeason: Int): List<ProviderEpisodeTailPolicy.Ep> {
        if (!IptvSourceCategoryPolicy.offers(acc, IptvSourceCategoryPolicy.typeOf(MatchKind.SERIES))) return emptyList()
        val tmdbId = tmdbService.ensureTmdbId(metaId, type)?.toIntOrNull() ?: return emptyList()
        val titles = tmdbService.titleBundle(tmdbId, type) ?: return emptyList()
        val stalker = acc.sourceType == XtreamAccount.SOURCE_STALKER
        // (name, series id) per edition, then that edition's episode list.
        val editions: List<Pair<String, Int>> = if (stalker) {
            val query = titles.primary?.takeIf { it.isNotBlank() } ?: return emptyList()
            val wantKeys = StalkerTitleMatchPolicy.wantKeys(listOf(titles.primary, titles.original))
            if (wantKeys.isEmpty()) return emptyList()
            IptvSourceCategoryPolicy.keepCapped(
                acc, XtreamAccount.TYPE_SERIES,
                stalkerClient.searchSeries(acc, query).filter { StalkerTitleMatchPolicy.seriesMatches(it.name, wantKeys, fromSeason) },
                cap = MAX_STALKER_EDITIONS,
            ) { it.categoryId }.map { it.name to it.seriesId }
        } else {
            val allowed = IptvSourceCategoryPolicy.keep(acc, XtreamAccount.TYPE_SERIES, seriesEntries(acc, tmdbId, titles)) { it.categoryId }
            XtreamSeriesEpisodePolicy.editionsForSeason(allowed, fromSeason).take(MAX_SERIES_EDITIONS).map { it.name to it.sid }
        }
        val seriesClient: com.nuvio.tv.core.iptv.IptvClient = if (stalker) stalkerClient else client
        return editions.flatMap { (name, sid) ->
            val outcome = com.nuvio.tv.core.iptv.BoundedLoad.run(
                surface = com.nuvio.tv.core.iptv.LoadSurface.SERIES_INFO,
                report = mapOf("path" to "episode_tail", "source_type" to acc.sourceType),
            ) { seriesClient.seriesInfo(acc, sid).getOrThrow() }
            val episodes = outcome.valueOrNull()?.episodes ?: return@flatMap emptyList()   // failed: no rows to add
            ProviderEpisodeTailPolicy.realEpisodes(name, episodes)
        }
    }

    /** Every catalog entry for a TMDB show on an Xtream panel: the verified match, tmdb-id entries, and name probes. */
    private suspend fun seriesEntries(
        acc: XtreamAccount,
        tmdbId: Int,
        titles: com.nuvio.tv.core.tmdb.TmdbTitleBundle,
    ): List<IndexedItem> {
        val entries = LinkedHashSet<IndexedItem>()
        resolver.resolve(acc, MatchKind.SERIES, tmdbId, titles)?.let { entries.add(it.item) }
        entries.addAll(index.byTmdb(acc.id, MatchKind.SERIES, tmdbId))
        for (key in listOfNotNull(titles.primary, titles.original)
            .map { TitleNormalizer.normKey(it) }.filter { it.isNotEmpty() }.toSet()
        ) {
            entries.addAll(index.probe(acc.id, MatchKind.SERIES, key))
        }
        return entries.toList()
    }

    private suspend fun seriesStreams(
        acc: XtreamAccount,
        tmdbId: Int,
        titles: com.nuvio.tv.core.tmdb.TmdbTitleBundle,
        season: Int?,
        episode: Int?,
    ): List<Stream> {
        val s = season ?: return emptyList()
        val e = episode ?: return emptyList()
        // resolve() contributes the verified/synced entry (and keeps the cross-device cache warm);
        // it may be null on split panels where the earliest season's year misses the show's first-
        // air year — that's fine, the name probe is the real source of truth for series.
        // B19: drop editions in categories the playlist's settings hide BEFORE the cap, so hidden
        // editions can't crowd allowed ones out of it.
        val allowed = IptvSourceCategoryPolicy.keep(acc, XtreamAccount.TYPE_SERIES, seriesEntries(acc, tmdbId, titles)) { it.categoryId }
        val editions = XtreamSeriesEpisodePolicy.editionsForSeason(allowed, s)
            .take(MAX_SERIES_EDITIONS) // one get_series_info per edition — bound it
        // B134: a failed get_series_info is its own outcome, never an empty list. It throws, and the stream
        // repository's existing per-playlist catch shows it as a failed source; only the other three read as "nothing".
        val outcome = SeriesSourcePolicy.resolve(editions, s, e) { ed ->
            com.nuvio.tv.core.iptv.BoundedLoad.run(
                surface = com.nuvio.tv.core.iptv.LoadSurface.SERIES_INFO,
                report = mapOf("path" to "streams", "source_type" to acc.sourceType),
            ) { client.seriesInfo(acc, ed.sid).getOrThrow() }.toResult()
        }
        return when (outcome) {
            is SeriesSourceOutcome.InfoFailed -> throw XtreamSeriesInfoException(outcome.kind)
            SeriesSourceOutcome.NoMatch, SeriesSourceOutcome.NoEpisodeForSE -> emptyList()
            is SeriesSourceOutcome.Found -> outcome.picks.map { (ed, ep) ->
                // edition catalog name as title so language/season variants are tellable apart
                xtreamStream(acc = acc, label = "S${s}E${e} · ${ep.title}", url = ep.streamUrl, title = ed.name)
            }
        }
    }

    /**
     * Stalker VOD for a TMDB title, via the portal's own search. Panels ship no tmdb ids, so the match
     * is name-key equality + a year guard — the same rule [sameNameEditions] uses for id-less panels.
     *
     * Series resolve the real season/episode: a portal models a series as a two-level tree and
     * StalkerClient.seriesInfo walks it, so a TMDB S/E maps exactly.
     */
    private suspend fun stalkerStreams(
        acc: XtreamAccount,
        kind: MatchKind,
        titles: com.nuvio.tv.core.tmdb.TmdbTitleBundle,
        season: Int?,
        episode: Int?,
    ): List<Stream> {
        val query = titles.primary?.takeIf { it.isNotBlank() } ?: return emptyList()
        // B122: matched under the SAME keys the Xtream index uses (StalkerTitleMatchPolicy), so
        // "EN - The Matrix (1999)" is the TMDB "The Matrix" here exactly as it is for Xtream.
        val wantKeys = StalkerTitleMatchPolicy.wantKeys(listOf(titles.primary, titles.original))
        if (wantKeys.isEmpty()) return emptyList()

        return when (kind) {
            MatchKind.LIVE -> emptyList()   // live never TMDB-resolves; the guide plays directly
            MatchKind.MOVIE -> IptvSourceCategoryPolicy.keepCapped(
                acc, XtreamAccount.TYPE_MOVIES,
                stalkerClient.searchMovies(acc, query)
                    .filter { StalkerTitleMatchPolicy.movieMatches(it.name, wantKeys, titles.year) },
                cap = MAX_STALKER_EDITIONS,   // a catalog carries 4K/HD/language cuts of one film
            ) { it.categoryId }
                .map { movie ->
                    // DEFERRED — see [deferredMovie]: create_link runs when the viewer picks this
                    // edition, not while the list is merely being built.
                    xtreamStream(acc = acc, label = movie.name, url = deferredMovie(acc, movie.streamId, movie.name))
                }

            MatchKind.SERIES -> {
                val s = season ?: return emptyList()
                val e = episode ?: return emptyList()
                // Year is NOT guarded here: a panel names a series "Breaking Bad", rarely with a year,
                // and TMDB's year is the FIRST-air year — guarding would drop later-season matches.
                IptvSourceCategoryPolicy.keepCapped(
                    acc, XtreamAccount.TYPE_SERIES,
                    stalkerClient.searchSeries(acc, query).filter { StalkerTitleMatchPolicy.seriesMatches(it.name, wantKeys, s) },
                    cap = MAX_STALKER_EDITIONS,   // language cuts ("Breaking Bad (Hindi)") are separate
                ) { it.categoryId }
                    .map { series ->
                        val url = deferredEpisode(acc, series.seriesId, s, e)
                        // The label IS what's shown (name wins; title is only a fallback), so the
                        // portal's own name has to live there, exactly like the movie branch. Stalker
                        // episode titles are generic ("Episode 7"), so the series name is what
                        // distinguishes editions ("Breaking Bad (Hindi)").
                        xtreamStream(acc = acc, label = "${series.name} · S${s}E${e}", url = url, title = series.name)
                    }
            }
        }
    }

    /**
     * Scheme for a Stalker source whose play link has NOT been minted yet.
     *
     * A MAG box calls create_link once, when the viewer presses play. We used to call it while
     * merely BUILDING the source list — up to [MAX_STALKER_EDITIONS] per account, so one movie with
     * three portals fired a dozen. Panels register a session/connection per created link and lines
     * are commonly sold with max_connections=1, so the eager calls could occupy the very slot the
     * real playback then needed and the stream came back 401. Listing is now free;
     * [resolveDeferredUrl] mints exactly one link, for the edition actually chosen.
     */
    private fun deferredMovie(acc: XtreamAccount, streamId: Int, name: String): String =
        "$DEFERRED_PREFIX${acc.id}|movie|$streamId|${name.replace('|', ' ')}"

    private fun deferredEpisode(acc: XtreamAccount, seriesId: Int, season: Int, episode: Int): String =
        "$DEFERRED_PREFIX${acc.id}|episode|$seriesId|$season|$episode"

    /** Mints the real play link for a [isDeferred] URL, or null when it can't be issued.
     *  [forceFresh] — the 401-refresh path only: bypass a static-cmd verdict (the static URL just
     *  died); the normal pick-time resolve keeps the policy's static shortcut. */
    suspend fun resolveDeferredUrl(url: String, accounts: List<XtreamAccount>, forceFresh: Boolean = false): String? {
        if (!isDeferred(url)) return url
        val parts = url.removePrefix(DEFERRED_PREFIX).split("|")
        // accountId itself contains '|' ("stalker|http://host|MAC"), so anchor on the kind marker.
        val kindIdx = parts.indexOfFirst { it == "movie" || it == "episode" }
        if (kindIdx <= 0) return null
        val accountId = parts.subList(0, kindIdx).joinToString("|")
        val acc = accounts.firstOrNull { it.id == accountId } ?: return null
        return when (parts[kindIdx]) {
            "movie" -> parts.getOrNull(kindIdx + 1)?.toIntOrNull()
                ?.let { stalkerClient.resolveStreamUrl(acc, "movie", it, forceFresh) }
            "episode" -> {
                val seriesId = parts.getOrNull(kindIdx + 1)?.toIntOrNull() ?: return null
                val season = parts.getOrNull(kindIdx + 2)?.toIntOrNull() ?: return null
                val ep = parts.getOrNull(kindIdx + 3)?.toIntOrNull() ?: return null
                stalkerClient.resolveEpisodeUrl(acc, seriesId, season, ep)
            }
            else -> null
        }
    }

    /**
     * Editions of the same title on panels that ship no tmdb ids: items sharing the matched
     * item's normalized name key, year-compatible with the target. The verified match leads.
     */
    private suspend fun sameNameEditions(provider: String, kind: MatchKind, matched: IndexedItem, targetYear: Int?): List<IndexedItem> {
        val key = TitleNormalizer.normKey(matched.name)
        if (key.isEmpty()) return listOf(matched)
        val siblings = index.probe(provider, kind, key).filter {
            it.year == null || targetYear == null || (if (it.year > targetYear) it.year - targetYear else targetYear - it.year) <= 1
        }
        return (listOf(matched) + siblings).distinctBy { it.sid }
    }

    private fun xtreamStream(acc: XtreamAccount, label: String, url: String, title: String? = null) = Stream(
        name = label,
        title = title,
        description = null,
        url = url,
        ytId = null,
        infoHash = null,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = null,
        addonName = acc.name,
        deviceSourceKind = "iptv", deviceSourceRef = acc.id,
        addonLogo = null,
    )

    companion object {
        private const val MAX_SERIES_EDITIONS = 5
        private const val MAX_STALKER_EDITIONS = 5
        private const val DEFERRED_PREFIX = "stalker-deferred:"

        /** True for a matched Stalker source that still needs its create_link minted. */
        fun isDeferred(url: String?): Boolean = url != null && url.startsWith(DEFERRED_PREFIX)
    }
}
