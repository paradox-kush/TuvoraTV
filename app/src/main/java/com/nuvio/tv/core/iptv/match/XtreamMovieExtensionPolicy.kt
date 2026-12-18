package com.nuvio.tv.core.iptv.match

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The container extension an Xtream movie URL (`/movie/u/p/<sid>.<ext>`) is built with.
 *
 * A match replayed from the synced tmdb->sid mapping (P1, [CatalogResiliencePolicy.Remembered.USE_SID]) carries
 * only the sid — `iptv_tmdb_map` has no extension — so the URL used to fall back to "mp4". A panel serving the
 * file as .mkv that is strict about the extension answers 404, which the player reads as "link expired" (found
 * in the 2026-12-19 device pass, QA-lab format_server case S1). So an unknown extension is asked of the panel
 * once, through get_vod_info `movie_data.container_extension` — a metadata call, never a probe of the stream
 * link itself. The lookup is bounded: at most [MAX_LOOKUPS] distinct sids per stream list, each under
 * [LOOKUP_TIMEOUT_MS], in parallel; any failure falls back to [FALLBACK] (the old behaviour), never to no source.
 */
object XtreamMovieExtensionPolicy {
    const val FALLBACK = "mp4"
    const val MAX_LOOKUPS = 3
    const val LOOKUP_TIMEOUT_MS = 8_000L
    private const val MAX_EXT_LENGTH = 8

    /**
     * [raw] as a usable extension, or null when it is missing or not an extension at all. A leading dot is
     * dropped; anything that is not a short alphanumeric token (a path, a query, a blank) is rejected so it can
     * never reshape the URL. Case is kept: the panel's own spelling is the one its file has.
     */
    fun usable(raw: String?): String? {
        val ext = raw?.trim()?.removePrefix(".") ?: return null
        if (ext.isEmpty() || ext.length > MAX_EXT_LENGTH || !ext.all { it.isLetterOrDigit() }) return null
        return ext
    }

    /** The sids whose extension must be asked of the panel: unknown ones, distinct, the first [MAX_LOOKUPS]. */
    fun lookupsFor(items: List<Pair<Int, String?>>): List<Int> =
        items.filter { usable(it.second) == null }.map { it.first }.distinct().take(MAX_LOOKUPS)

    /** The extension for one item: the catalog's, else the panel's answer, else [FALLBACK]. */
    fun choose(catalogExt: String?, lookedUp: String?): String = usable(catalogExt) ?: usable(lookedUp) ?: FALLBACK

    /**
     * The extension for each of [items] (sid, catalog extension), in order. [lookup] asks the panel for one sid
     * and returns null when it can't say; it is called only for [lookupsFor]'s sids, each at most once.
     */
    suspend fun extensions(items: List<Pair<Int, String?>>, lookup: suspend (sid: Int) -> String?): List<String> {
        val asked = lookupsFor(items)
        val answers: Map<Int, String?> = if (asked.isEmpty()) emptyMap() else coroutineScope {
            asked.map { sid -> async { sid to askOnce(sid, lookup) } }.awaitAll().toMap()
        }
        return items.map { (sid, ext) -> choose(ext, answers[sid]) }
    }

    /** One bounded lookup: a deadline, and a failure is "the panel didn't say" — only cancellation propagates. */
    private suspend fun askOnce(sid: Int, lookup: suspend (Int) -> String?): String? = try {
        withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { lookup(sid) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
