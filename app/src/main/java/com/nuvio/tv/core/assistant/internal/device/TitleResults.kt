package com.nuvio.tv.core.assistant.internal.device

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.roundToInt

/** One title the title database returned. [posterPath] is device-only: it never goes into the model's input. */
data class TitleHit(
    val media: Media,
    val tmdbId: Int,
    val name: String,
    val originalName: String?,
    val year: Int?,
    val rating: Double?,
    val votes: Int,
    val popularity: Double,
    val posterPath: String?,
) {
    val id: String get() = TitleIds.of(media, tmdbId)
    val posterUrl: String? get() = posterPath?.takeIf { it.startsWith("/") }?.let { "$POSTER_BASE$it" }

    companion object {
        const val POSTER_BASE = "https://image.tmdb.org/t/p/w342"
    }
}

/** Parsing TMDB responses. Pure; a body that does not parse is `null` (a failure), never an empty list. */
object TmdbParse {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun results(body: String, media: Media): List<TitleHit>? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val list = root["results"] as? JsonArray ?: return null
        return list.mapNotNull { (it as? JsonObject)?.let { o -> hit(o, media) } }
    }

    fun hit(o: JsonObject, media: Media): TitleHit? {
        val id = o.int("id") ?: return null
        val name = o.str(if (media == Media.MOVIE) "title" else "name") ?: o.str("name") ?: o.str("title") ?: return null
        val date = o.str(if (media == Media.MOVIE) "release_date" else "first_air_date")
        return TitleHit(
            media = media,
            tmdbId = id,
            name = name,
            originalName = o.str(if (media == Media.MOVIE) "original_title" else "original_name"),
            year = date?.take(4)?.toIntOrNull(),
            rating = o.num("vote_average")?.takeIf { it > 0 },
            votes = o.int("vote_count") ?: 0,
            popularity = o.num("popularity") ?: 0.0,
            posterPath = o.str("poster_path"),
        )
    }

    /** `{results: {GB: {flatrate: [{provider_name}]}}}` → the subscription services in [region] (null = bad body). */
    fun subscriptionServices(body: String, region: String): List<String>? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val results = root["results"] as? JsonObject ?: return null
        val here = results[region.uppercase()] as? JsonObject ?: return emptyList()
        val names = (here["flatrate"] as? JsonArray).orEmpty() + (here["free"] as? JsonArray).orEmpty() +
            (here["ads"] as? JsonArray).orEmpty()
        return names.mapNotNull { (it as? JsonObject)?.str("provider_name") }.distinct()
    }

    /** `tv/{id}/season/{n}` → how many episodes the season has (null = bad body). */
    fun seasonEpisodeCount(body: String): Int? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        return (root["episodes"] as? JsonArray)?.size
    }

    /** `find/tt…` → the TMDB id of the series (or movie) with that IMDb id. */
    fun findId(body: String, media: Media): Int? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val key = if (media == Media.MOVIE) "movie_results" else "tv_results"
        return ((root[key] as? JsonArray)?.firstOrNull() as? JsonObject)?.int("id")
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
}

/**
 * PATTERN §3.1 step 2: a title the model named is kept only when it is the same title — same normalised name (or the
 * original name), year within one when a year was given, same type when given. Several equal matches with nothing to
 * tell them apart are ambiguous and dropped, unless one is clearly the famous one (5× the next one's popularity).
 */
object TitleResolvePolicy {
    const val DOMINANT_FACTOR = 5.0

    sealed interface Resolution {
        data class Found(val hit: TitleHit) : Resolution
        data object NotFound : Resolution
        data object Ambiguous : Resolution
    }

    fun resolve(wish: LookupWish, candidates: List<TitleHit>): Resolution {
        val want = TitleNames.normalise(wish.name)
        if (want.isEmpty()) return Resolution.NotFound
        val same = candidates.filter { hit ->
            (TitleNames.normalise(hit.name) == want || hit.originalName?.let(TitleNames::normalise) == want) &&
                (wish.type == TitleType.ANY || wish.type.media == hit.media) &&
                (wish.year == null || (hit.year != null && kotlin.math.abs(hit.year - wish.year) <= 1))
        }.distinctBy { it.id }
        return when {
            same.isEmpty() -> Resolution.NotFound
            same.size == 1 -> Resolution.Found(same.single())
            else -> {
                // With a year: the closest year wins outright when only one sits on it.
                val exactYear = wish.year?.let { y -> same.filter { it.year == y } }.orEmpty()
                if (exactYear.size == 1) return Resolution.Found(exactYear.single())
                val ranked = same.sortedByDescending { it.popularity }
                val top = ranked[0]
                val next = ranked[1]
                if (top.popularity > 0 && top.popularity >= next.popularity * DOMINANT_FACTOR) Resolution.Found(top)
                else Resolution.Ambiguous
            }
        }
    }

    private val TitleType.media: Media? get() = when (this) {
        TitleType.MOVIE -> Media.MOVIE
        TitleType.SERIES -> Media.TV
        TitleType.ANY -> null
    }
}

/**
 * Shapes title results for the model: compact (id, name, year, type, rating) — the model's input costs the person's
 * plan. Leaves out what this profile finished (unless asked), ids already shown, and duplicates.
 */
object TitleShaping {
    /** Merge movie and series pages by popularity (or rating / date when that is the sort). */
    fun merge(lists: List<List<TitleHit>>, sort: TitleSort): List<TitleHit> {
        val all = lists.flatten().distinctBy { it.id }
        return when (sort) {
            TitleSort.POPULAR -> all.sortedByDescending { it.popularity }
            TitleSort.RATING -> all.sortedByDescending { it.rating ?: 0.0 }
            TitleSort.NEWEST -> all.sortedByDescending { it.year ?: 0 }
        }
    }

    data class Filtered(val kept: List<TitleHit>, val leftOutWatched: Int)

    /**
     * [finishedNames] are normalised names of titles this profile finished (from watch progress and watched marks;
     * matched by name because the app's own ids are a mix of IMDb and TMDB). [finishedIds] are device ids known exactly.
     */
    fun filter(
        hits: List<TitleHit>,
        excludeIds: Set<String>,
        finishedIds: Set<String>,
        finishedNames: Set<String>,
        includeWatched: Boolean,
        limit: Int,
    ): Filtered {
        var watched = 0
        val kept = hits.asSequence()
            .filter { it.id !in excludeIds }
            .filter { hit ->
                val seen = hit.id in finishedIds || TitleNames.normalise(hit.name) in finishedNames
                if (seen && !includeWatched) { watched++; false } else true
            }
            .take(limit)
            .toList()
        return Filtered(kept, watched)
    }

    fun titleJson(hit: TitleHit): JsonObject = JsonObject(buildMap {
        put("id", JsonPrimitive(hit.id))
        put("name", JsonPrimitive(hit.name))
        hit.year?.let { put("year", JsonPrimitive(it)) }
        put("type", JsonPrimitive(if (hit.media == Media.MOVIE) "movie" else "series"))
        hit.rating?.let { put("rating", JsonPrimitive((it * 10).roundToInt() / 10.0)) }
    })

    /** The read-only criteria line (PATTERN §3.1 "Criteria tags"), from what the device actually applied. */
    fun criteria(args: TitlesDiscoverArgs, notApplied: List<String>): List<String> = buildList {
        val unapplied = notApplied.map { it.substringBefore(" for ") }.toSet()
        args.genres.filter { g -> g !in unapplied }.forEach { add(genreLabel(it)) }
        when (args.type) {
            TitleType.MOVIE -> add("Films")
            TitleType.SERIES -> add("Series")
            TitleType.ANY -> Unit
        }
        val from = args.yearFrom
        val to = args.yearTo
        when {
            from != null && to != null && from % 10 == 0 && to == from + 9 -> add("${from}s")
            from != null && to != null && from == to -> add("$from")
            from != null && to != null -> add("$from to $to")
            from != null -> add("$from and later")
            to != null -> add("Before ${to + 1}")
        }
        args.maxRuntimeMin?.let { add("Under ${duration(it)}") }
        args.language?.let { add("Language: $it") }
        args.country?.let { add("From $it") }
        if ((args.minRating ?: 0.0) >= 7.0 || args.sort == TitleSort.RATING) add("Highly rated")
        if (!args.includeWatched) add("Not watched yet")
    }

    fun genreLabel(g: String): String = when (g) {
        "science_fiction" -> "Science fiction"
        else -> g.replaceFirstChar { it.uppercase() }
    }

    fun duration(minutes: Int): String {
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h == 0 -> "${m}m"
            m == 0 -> "${h}h"
            else -> "${h}h ${m}m"
        }
    }
}
