package com.nuvio.tv.core.assistant.internal.device

/** Which TMDB list a title lives in. */
enum class Media(val path: String) { MOVIE("movie"), TV("tv") }

/**
 * Title ids the device hands out (PATTERN §3.3: an id is valid only when a device tool returned it in this request).
 * Short on purpose — every id is input tokens on the next request: `m603` is TMDB movie 603, `tv1396` TMDB series 1396.
 */
object TitleIds {
    fun of(media: Media, tmdbId: Int): String = if (media == Media.MOVIE) "m$tmdbId" else "tv$tmdbId"

    fun parse(id: String): Pair<Media, Int>? = when {
        id.startsWith("tv") -> id.drop(2).toIntOrNull()?.takeIf { it > 0 }?.let { Media.TV to it }
        id.startsWith("m") -> id.drop(1).toIntOrNull()?.takeIf { it > 0 }?.let { Media.MOVIE to it }
        else -> null
    }

    /** The app's own meta id (`tmdb:603` + type) as a device id, when it is a title-database id. */
    fun fromAppId(appId: String, type: String): String? {
        val n = appId.removePrefix("tmdb:").takeIf { appId.startsWith("tmdb:") }?.toIntOrNull() ?: return null
        return when (type.lowercase()) {
            "movie" -> of(Media.MOVIE, n)
            "series", "tv", "show" -> of(Media.TV, n)
            else -> null
        }
    }
}

/** Title normalisation for matching names (case, accents of common Latin letters, punctuation, leading article). */
object TitleNames {
    private val ACCENTS = mapOf(
        'á' to 'a', 'à' to 'a', 'â' to 'a', 'ä' to 'a', 'ã' to 'a', 'å' to 'a', 'é' to 'e', 'è' to 'e', 'ê' to 'e',
        'ë' to 'e', 'í' to 'i', 'ì' to 'i', 'î' to 'i', 'ï' to 'i', 'ó' to 'o', 'ò' to 'o', 'ô' to 'o', 'ö' to 'o',
        'õ' to 'o', 'ø' to 'o', 'ú' to 'u', 'ù' to 'u', 'û' to 'u', 'ü' to 'u', 'ñ' to 'n', 'ç' to 'c', 'ý' to 'y',
    )

    fun normalise(name: String): String {
        val folded = name.lowercase().map { ACCENTS[it] ?: it }.joinToString("")
            .replace('&', ' ').replace(" and ", " ")
        val words = folded.map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("")
            .split(' ').filter { it.isNotEmpty() }
        val trimmed = if (words.size > 1 && words.first() in setOf("the", "a", "an")) words.drop(1) else words
        return trimmed.joinToString(" ")
    }
}

/**
 * Builds TMDB v3 requests for the device tools. Pure: path + query (values URL-encoded here, because the app's URL
 * builder appends them as given). Never adult titles.
 */
object TmdbQueries {
    data class Request(val path: String, val query: Map<String, String>)

    /** Our genre word → TMDB movie genre id. */
    val MOVIE_GENRES: Map<String, Int> = mapOf(
        "action" to 28, "adventure" to 12, "animation" to 16, "comedy" to 35, "crime" to 80, "documentary" to 99,
        "drama" to 18, "family" to 10751, "fantasy" to 14, "history" to 36, "horror" to 27, "music" to 10402,
        "mystery" to 9648, "romance" to 10749, "science_fiction" to 878, "thriller" to 53, "war" to 10752, "western" to 37,
    )

    /** Our genre word → TMDB TV genre id (TV joins action+adventure, sci-fi+fantasy, war+politics). */
    val TV_GENRES: Map<String, Int> = mapOf(
        "action" to 10759, "adventure" to 10759, "animation" to 16, "comedy" to 35, "crime" to 80, "documentary" to 99,
        "drama" to 18, "family" to 10751, "fantasy" to 10765, "kids" to 10762, "mystery" to 9648, "reality" to 10764,
        "science_fiction" to 10765, "war" to 10768, "western" to 37,
    )

    /** Votes a title needs to be ranked by rating, so a 10/10 from three people does not lead. */
    const val RATING_MIN_VOTES = 200
    const val DEFAULT_MIN_VOTES = 20

    data class Discover(val request: Request, val notApplied: List<String>)

    /** Which lists to ask, and what that leaves out. */
    data class Plan(val medias: List<Media>, val notApplied: List<String>)

    /**
     * "Any" asks both lists — but a list without one of the wanted genres is left out rather than asked without it
     * (TV has no thriller genre: asking it anyway would return non-thrillers). If neither list has every genre, the
     * film list is asked and the missing genre is named as not applied.
     */
    fun plan(args: TitlesDiscoverArgs): Plan {
        fun supports(m: Media) = args.genres.all { g -> (if (m == Media.MOVIE) MOVIE_GENRES else TV_GENRES).containsKey(g) }
        return when (args.type) {
            TitleType.MOVIE -> Plan(listOf(Media.MOVIE), emptyList())
            TitleType.SERIES -> Plan(listOf(Media.TV), emptyList())
            TitleType.ANY -> {
                val ok = Media.entries.filter(::supports)
                when {
                    ok.size == 2 -> Plan(ok, emptyList())
                    ok.size == 1 -> Plan(ok, listOf("${Media.entries.first { it !in ok }.label} (no such genre there)"))
                    else -> Plan(listOf(Media.MOVIE), emptyList())
                }
            }
        }
    }

    /** [today] is `YYYY-MM-DD` on this device: titles not yet released are never suggested. */
    fun discover(args: TitlesDiscoverArgs, media: Media, language: String, today: String, page: Int = 1): Discover {
        val genres = if (media == Media.MOVIE) MOVIE_GENRES else TV_GENRES
        val notApplied = mutableListOf<String>()
        val with = args.genres.mapNotNull { g -> genres[g] ?: run { notApplied += "$g for ${media.label}"; null } }.distinct()
        val without = args.excludeGenres.mapNotNull { genres[it] }.distinct()
        val q = linkedMapOf(
            "language" to language,
            "include_adult" to "false",
            "page" to page.toString(),
            "sort_by" to when (args.sort) {
                TitleSort.POPULAR -> "popularity.desc"
                TitleSort.RATING -> "vote_average.desc"
                TitleSort.NEWEST -> if (media == Media.MOVIE) "primary_release_date.desc" else "first_air_date.desc"
            },
            "vote_count.gte" to (if (args.sort == TitleSort.RATING) RATING_MIN_VOTES else DEFAULT_MIN_VOTES).toString(),
        )
        if (with.isNotEmpty()) q["with_genres"] = with.joinToString(",")
        if (without.isNotEmpty()) q["without_genres"] = without.joinToString(",")
        val dateKey = if (media == Media.MOVIE) "primary_release_date" else "first_air_date"
        args.yearFrom?.let { q["$dateKey.gte"] = "$it-01-01" }
        val upper = args.yearTo?.let { "$it-12-31" }
        q["$dateKey.lte"] = if (upper == null || upper > today) today else upper
        args.maxRuntimeMin?.let { q["with_runtime.lte"] = it.toString(); q["with_runtime.gte"] = "1" }
        args.language?.let { q["with_original_language"] = it }
        args.country?.let { q["with_origin_country"] = it }
        args.minRating?.let { q["vote_average.gte"] = trimNumber(it) }
        return Discover(Request("discover/${media.path}", q), notApplied)
    }

    fun search(wish: LookupWish, media: Media, language: String): Request {
        val q = linkedMapOf("query" to encode(wish.name), "language" to language, "include_adult" to "false", "page" to "1")
        // A year narrows the search, but TMDB's year filter is exact; the ±1 rule is TitleResolvePolicy's, so no year here.
        return Request("search/${media.path}", q)
    }

    fun watchProviders(media: Media, tmdbId: Int): Request = Request("${media.path}/$tmdbId/watch/providers", emptyMap())

    fun tvSeason(tmdbId: Int, season: Int, language: String): Request =
        Request("tv/$tmdbId/season/$season", mapOf("language" to language))

    fun findByImdb(imdbId: String): Request = Request("find/$imdbId", mapOf("external_source" to "imdb_id"))

    /** RFC 3986 unreserved characters pass; everything else is percent-encoded as UTF-8. */
    fun encode(value: String): String = buildString {
        value.encodeToByteArray().forEach { b ->
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch.isLetterOrDigit() && c < 128 || ch == '-' || ch == '_' || ch == '.' || ch == '~') append(ch)
            else { append('%'); append(HEX[c shr 4]); append(HEX[c and 0xF]) }
        }
    }

    private const val HEX = "0123456789ABCDEF"

    private fun trimNumber(d: Double): String = if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()

    val Media.label: String get() = if (this == Media.MOVIE) "films" else "series"
}
