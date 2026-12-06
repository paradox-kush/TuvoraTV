package com.nuvio.tv.core.assistant.internal.device

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The device tools the model is offered next to the server's `tuvora_*` tools (PATTERN §11.1). One shared definition
 * for every platform (the "fixed device list that must stay identical on every platform", checked by
 * `DeviceToolCatalogTest`). Names never start with `tuvora_`, so they can never reach the server endpoint.
 *
 * Descriptions are short on purpose: they ride on every request as input tokens.
 */
object DeviceToolCatalog {
    const val TITLES_DISCOVER = "titles_discover"
    const val TITLES_LOOKUP = "titles_lookup"
    const val TITLES_AVAILABILITY = "titles_availability"
    const val WATCH_HISTORY = "watch_history"
    const val WATCH_PROGRESS = "watch_progress"
    const val GUIDE_LOOKUP = "guide_lookup"

    /** A neutral tool definition (the connection layer turns it into a Responses function). */
    data class Spec(val name: String, val description: String, val parameters: JsonObject)

    /** Our genre words. Each maps to TMDB's movie and/or TV genre ids in [TmdbQueries]. */
    val GENRES: List<String> = listOf(
        "action", "adventure", "animation", "comedy", "crime", "documentary", "drama", "family", "fantasy", "history",
        "horror", "music", "mystery", "romance", "science_fiction", "thriller", "war", "western", "kids", "reality",
    )

    val SORTS: List<String> = listOf("popular", "rating", "newest")

    val names: Set<String> get() = specs.mapTo(LinkedHashSet()) { it.name }

    fun isDeviceTool(name: String): Boolean = name in names

    val specs: List<Spec> by lazy {
        listOf(
            Spec(
                TITLES_DISCOVER,
                "Find real films or series by filters (title database). Returns title ids for Posters. Leaves out what " +
                    "this profile already finished unless include_watched.",
                obj {
                    str("type", "movie, series or any (default any)", listOf("movie", "series", "any"))
                    strArray("genres", "All of these genres", GENRES, max = 3)
                    strArray("exclude_genres", "None of these genres", GENRES, max = 3)
                    int("year_from", "Released in or after this year")
                    int("year_to", "Released in or before this year")
                    int("max_runtime_min", "Longest length in minutes (an episode for series)")
                    str("language", "Original language, ISO 639-1 code like ko or hi")
                    str("country", "Country of origin, ISO 3166 code like KR or IN")
                    num("min_rating", "Lowest audience rating, 0 to 10")
                    str("sort", "popular (default), rating or newest", SORTS)
                    strArray("exclude_ids", "Title ids already shown, for more like these", null, max = 60)
                    bool("include_watched", "Also return titles this profile finished")
                    int("limit", "How many, 1 to 20 (default 12)")
                },
            ),
            Spec(
                TITLES_LOOKUP,
                "Turn titles you have in mind into real title ids (for Posters). Give a year when you know it. " +
                    "Titles that are not found or are ambiguous come back in unresolved.",
                obj {
                    putJsonObject("titles") {
                        put("type", "array")
                        put("maxItems", TitlesLookupArgs.MAX)
                        put("description", "Up to 40 titles")
                        putJsonObject("items") {
                            put("type", "object")
                            putJsonObject("properties") {
                                putJsonObject("name") { put("type", "string") }
                                putJsonObject("year") { put("type", "integer") }
                                putJsonObject("type") {
                                    put("type", "string")
                                    putJsonArray("enum") { add("movie"); add("series") }
                                }
                            }
                            putJsonArray("required") { add("name") }
                        }
                    }
                    required("titles")
                },
            ),
            Spec(
                TITLES_AVAILABILITY,
                "Where titles stream in the person's country (subscription services, from the title database; can be " +
                    "days behind). Use only for title ids from this request.",
                obj {
                    strArray("ids", "Title ids from titles_discover or titles_lookup", null, max = TitlesAvailabilityArgs.MAX)
                    required("ids")
                },
            ),
            Spec(
                WATCH_HISTORY,
                "Up to 20 titles this profile watched or is watching lately, newest first (names only, no dates). " +
                    "Use it for picks based on what they watch.",
                obj { int("limit", "1 to 20 (default 20)") },
            ),
            Spec(
                WATCH_PROGRESS,
                "How far this profile is through one title they named: season and episode reached, episodes left, " +
                    "percent. Returns a title id for Progress.",
                obj {
                    str("title", "The title's name, or an id from watch_history")
                    required("title")
                },
            ),
            Spec(
                GUIDE_LOOKUP,
                "What is on TV on the person's own channels, from the guide stored on this device. Only when they ask " +
                    "what's on. Returns programme ids for Guide.",
                obj {
                    str("when", "now (default), tonight, or next_hours", listOf("now", "tonight", "next_hours"))
                    int("hours", "For next_hours: 1 to 12")
                    str("query", "A programme or channel name to look for; without it, their favourite channels")
                },
            ),
        )
    }

    // ------------------------------------------------------------------ schema builders

    private class Props {
        val properties = linkedMapOf<String, JsonObject>()
        val required = mutableListOf<String>()

        fun str(name: String, description: String, enum: List<String>? = null) {
            properties[name] = buildJsonObject {
                put("type", "string")
                put("description", description)
                if (enum != null) put("enum", buildJsonArray { enum.forEach { add(it) } })
            }
        }

        fun int(name: String, description: String) {
            properties[name] = buildJsonObject { put("type", "integer"); put("description", description) }
        }

        fun num(name: String, description: String) {
            properties[name] = buildJsonObject { put("type", "number"); put("description", description) }
        }

        fun bool(name: String, description: String) {
            properties[name] = buildJsonObject { put("type", "boolean"); put("description", description) }
        }

        fun strArray(name: String, description: String, enum: List<String>?, max: Int) {
            properties[name] = buildJsonObject {
                put("type", "array")
                put("description", description)
                put("maxItems", max)
                putJsonObject("items") {
                    put("type", "string")
                    if (enum != null) put("enum", buildJsonArray { enum.forEach { add(it) } })
                }
            }
        }

        fun putJsonObject(name: String, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
            properties[name] = buildJsonObject(build)
        }

        fun required(vararg names: String) { required += names }
    }

    private fun obj(build: Props.() -> Unit): JsonObject {
        val p = Props().apply(build)
        return buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(p.properties))
            if (p.required.isNotEmpty()) put("required", buildJsonArray { p.required.forEach { add(it) } })
            put("additionalProperties", false)
        }
    }
}
