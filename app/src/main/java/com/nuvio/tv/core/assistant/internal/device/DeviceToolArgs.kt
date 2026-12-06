package com.nuvio.tv.core.assistant.internal.device

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Argument checking for the device tools. Pure. The model's arguments are untrusted input: anything out of range is
 * clamped, anything of the wrong type or unknown is ignored (and named in `ignored`, so the reply can be honest), and
 * only a missing required argument is an error. Never throws.
 */
sealed interface ArgsResult<out T> {
    data class Ok<T>(val args: T, val ignored: List<String> = emptyList()) : ArgsResult<T>
    data class Invalid(val message: String) : ArgsResult<Nothing>
}

enum class TitleType { MOVIE, SERIES, ANY }

enum class TitleSort { POPULAR, RATING, NEWEST }

data class TitlesDiscoverArgs(
    val type: TitleType = TitleType.ANY,
    val genres: List<String> = emptyList(),
    val excludeGenres: List<String> = emptyList(),
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    val maxRuntimeMin: Int? = null,
    val language: String? = null,
    val country: String? = null,
    val minRating: Double? = null,
    val sort: TitleSort = TitleSort.POPULAR,
    val excludeIds: Set<String> = emptySet(),
    val includeWatched: Boolean = false,
    val limit: Int = DEFAULT_LIMIT,
) {
    companion object {
        const val DEFAULT_LIMIT = 12
        const val MAX_LIMIT = 20
        const val MIN_YEAR = 1900
        const val MAX_RUNTIME = 400

        fun parse(raw: String, currentYear: Int): ArgsResult<TitlesDiscoverArgs> {
            val o = DeviceArgs.objectOf(raw) ?: return ArgsResult.Invalid("Arguments must be a JSON object.")
            val ignored = mutableListOf<String>()
            val r = DeviceArgs.Reader(o, ignored, known = setOf(
                "type", "genres", "exclude_genres", "year_from", "year_to", "max_runtime_min", "language", "country",
                "min_rating", "sort", "exclude_ids", "include_watched", "limit",
            ))
            val maxYear = currentYear + 1
            var from = r.int("year_from")?.coerceIn(MIN_YEAR, maxYear)
            var to = r.int("year_to")?.coerceIn(MIN_YEAR, maxYear)
            if (from != null && to != null && from > to) { val t = from; from = to; to = t }
            val args = TitlesDiscoverArgs(
                type = when (r.string("type")?.lowercase()) {
                    "movie", "film", "films", "movies" -> TitleType.MOVIE
                    "series", "tv", "show", "shows" -> TitleType.SERIES
                    null, "any", "both" -> TitleType.ANY
                    else -> { ignored += "type"; TitleType.ANY }
                },
                genres = r.enumList("genres", DeviceToolCatalog.GENRES, max = 3),
                excludeGenres = r.enumList("exclude_genres", DeviceToolCatalog.GENRES, max = 3),
                yearFrom = from,
                yearTo = to,
                maxRuntimeMin = r.int("max_runtime_min")?.coerceIn(1, MAX_RUNTIME),
                language = r.string("language")?.lowercase()?.takeIf { DeviceArgs.isCode(it, 2) }.also {
                    if (it == null && o["language"] != null) ignored += "language"
                },
                country = r.string("country")?.uppercase()?.takeIf { DeviceArgs.isCode(it, 2) }.also {
                    if (it == null && o["country"] != null) ignored += "country"
                },
                minRating = r.number("min_rating")?.coerceIn(0.0, 10.0),
                sort = when (r.string("sort")?.lowercase()) {
                    null, "popular" -> TitleSort.POPULAR
                    "rating", "rated", "top" -> TitleSort.RATING
                    "newest", "new", "recent" -> TitleSort.NEWEST
                    else -> { ignored += "sort"; TitleSort.POPULAR }
                },
                excludeIds = r.stringList("exclude_ids", max = 60).toSet(),
                includeWatched = r.bool("include_watched") ?: false,
                limit = (r.int("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT),
            )
            return ArgsResult.Ok(args, ignored.distinct())
        }
    }
}

data class LookupWish(val name: String, val year: Int?, val type: TitleType)

data class TitlesLookupArgs(val titles: List<LookupWish>) {
    companion object {
        const val MAX = 40
        const val LOOKUP_TITLE_MAX = 120

        fun parse(raw: String): ArgsResult<TitlesLookupArgs> {
            val o = DeviceArgs.objectOf(raw) ?: return ArgsResult.Invalid("Arguments must be a JSON object.")
            val list = o["titles"] as? JsonArray ?: return ArgsResult.Invalid("Give titles: a list of {name, year?, type?}.")
            val ignored = mutableListOf<String>()
            val wishes = list.mapNotNull { element ->
                val item = element as? JsonObject
                // A bare string is accepted as a name: the model sometimes flattens the list.
                val name = (item?.get("name") ?: element).let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    ?.trim()?.take(LOOKUP_TITLE_MAX)
                if (name.isNullOrEmpty()) { ignored += "titles item"; return@mapNotNull null }
                val year = (item?.get("year") as? JsonPrimitive)?.let { it.intOrNull ?: it.content.trim().toIntOrNull() }
                val type = when ((item?.get("type") as? JsonPrimitive)?.content?.lowercase()) {
                    "movie", "film" -> TitleType.MOVIE
                    "series", "tv", "show" -> TitleType.SERIES
                    else -> TitleType.ANY
                }
                LookupWish(name, year?.takeIf { it in 1870..2100 }, type)
            }.distinctBy { Triple(TitleNames.normalise(it.name), it.year, it.type) }
            if (wishes.isEmpty()) return ArgsResult.Invalid("Give at least one title name.")
            if (wishes.size > MAX) ignored += "titles beyond $MAX"
            return ArgsResult.Ok(TitlesLookupArgs(wishes.take(MAX)), ignored.distinct())
        }
    }
}

data class TitlesAvailabilityArgs(val ids: List<String>) {
    companion object {
        const val MAX = 20

        fun parse(raw: String): ArgsResult<TitlesAvailabilityArgs> {
            val o = DeviceArgs.objectOf(raw) ?: return ArgsResult.Invalid("Arguments must be a JSON object.")
            val ignored = mutableListOf<String>()
            val ids = DeviceArgs.Reader(o, ignored, setOf("ids")).stringList("ids", max = 200)
                .filter { TitleIds.parse(it) != null }.distinct()
            if (ids.isEmpty()) return ArgsResult.Invalid("Give ids: title ids from titles_discover or titles_lookup.")
            if (ids.size > MAX) ignored += "ids beyond $MAX"
            return ArgsResult.Ok(TitlesAvailabilityArgs(ids.take(MAX)), ignored.distinct())
        }
    }
}

data class WatchHistoryArgs(val limit: Int = MAX) {
    companion object {
        const val MAX = 20

        fun parse(raw: String): ArgsResult<WatchHistoryArgs> {
            val o = DeviceArgs.objectOf(raw) ?: JsonObject(emptyMap())
            val ignored = mutableListOf<String>()
            val limit = DeviceArgs.Reader(o, ignored, setOf("limit")).int("limit")?.coerceIn(1, MAX) ?: MAX
            return ArgsResult.Ok(WatchHistoryArgs(limit), ignored)
        }
    }
}

data class WatchProgressArgs(val title: String) {
    companion object {
        fun parse(raw: String): ArgsResult<WatchProgressArgs> {
            val o = DeviceArgs.objectOf(raw) ?: return ArgsResult.Invalid("Arguments must be a JSON object.")
            val ignored = mutableListOf<String>()
            val title = DeviceArgs.Reader(o, ignored, setOf("title")).string("title")?.trim()?.take(TitlesLookupArgs.LOOKUP_TITLE_MAX)
            if (title.isNullOrEmpty()) return ArgsResult.Invalid("Give title: the name the person used.")
            return ArgsResult.Ok(WatchProgressArgs(title), ignored)
        }
    }
}

enum class GuideWhen { NOW, TONIGHT, NEXT_HOURS }

data class GuideLookupArgs(val whenWanted: GuideWhen = GuideWhen.NOW, val hours: Int = 3, val query: String? = null) {
    companion object {
        const val MAX_HOURS = 12

        fun parse(raw: String): ArgsResult<GuideLookupArgs> {
            val o = DeviceArgs.objectOf(raw) ?: JsonObject(emptyMap())
            val ignored = mutableListOf<String>()
            val r = DeviceArgs.Reader(o, ignored, setOf("when", "hours", "query"))
            val whenWanted = when (r.string("when")?.lowercase()) {
                null, "now" -> GuideWhen.NOW
                "tonight" -> GuideWhen.TONIGHT
                "next_hours", "later", "soon" -> GuideWhen.NEXT_HOURS
                else -> { ignored += "when"; GuideWhen.NOW }
            }
            val query = r.string("query")?.trim()?.take(60)?.takeIf { it.length >= 2 }
            return ArgsResult.Ok(GuideLookupArgs(whenWanted, (r.int("hours") ?: 3).coerceIn(1, MAX_HOURS), query), ignored)
        }
    }
}

/** Shared readers. */
internal object DeviceArgs {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun objectOf(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw.ifBlank { "{}" }) as? JsonObject }.getOrNull()

    fun isCode(s: String, length: Int): Boolean = s.length == length && s.all { it.isLetter() && it.code < 128 }

    class Reader(private val o: JsonObject, private val ignored: MutableList<String>, known: Set<String>) {
        init {
            o.keys.filter { it !in known }.forEach { ignored += it }
        }

        private fun prim(key: String): JsonPrimitive? {
            val e: JsonElement = o[key] ?: return null
            if (e is JsonPrimitive && e.content == "null" && !e.isString) return null
            return (e as? JsonPrimitive) ?: run { ignored += key; null }
        }

        fun string(key: String): String? = prim(key)?.content?.takeIf { it.isNotBlank() }

        fun int(key: String): Int? = prim(key)?.let { p ->
            p.intOrNull ?: p.doubleOrNull?.toInt() ?: p.content.trim().toIntOrNull() ?: run { ignored += key; null }
        }

        fun number(key: String): Double? = prim(key)?.let { p ->
            p.doubleOrNull ?: p.content.trim().toDoubleOrNull() ?: run { ignored += key; null }
        }

        fun bool(key: String): Boolean? = prim(key)?.let { p ->
            p.booleanOrNull ?: when (p.content.lowercase()) { "yes" -> true; "no" -> false; else -> { ignored += key; null } }
        }

        fun stringList(key: String, max: Int): List<String> {
            val e = o[key] ?: return emptyList()
            val arr = e as? JsonArray ?: (e as? JsonPrimitive)?.takeIf { it.isString }?.let { JsonArray(listOf(it)) }
                ?: run { ignored += key; return emptyList() }
            return arr.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf(String::isNotEmpty) }
                .take(max)
        }

        fun enumList(key: String, allowed: List<String>, max: Int): List<String> {
            val words = stringList(key, max = 10).map { it.lowercase().replace(' ', '_').replace('-', '_') }
                .map { if (it == "sci_fi" || it == "scifi") "science_fiction" else it }
            val (ok, bad) = words.partition { it in allowed }
            if (bad.isNotEmpty()) ignored += bad.map { "$key:$it" }
            return ok.distinct().take(max)
        }
    }
}
