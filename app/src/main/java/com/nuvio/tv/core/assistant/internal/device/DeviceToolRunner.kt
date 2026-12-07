package com.nuvio.tv.core.assistant.internal.device

import com.nuvio.tv.core.assistant.api.AssistantDeviceDataPort
import com.nuvio.tv.core.assistant.api.GuideEmptyCause
import com.nuvio.tv.core.assistant.api.GuideRead
import com.nuvio.tv.core.assistant.api.HandedOutKind
import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.LoadOutcome
import com.nuvio.tv.core.iptv.LoadSurface
import com.nuvio.tv.core.assistant.internal.device.TmdbQueries.label
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Art for a handed-out title id: device-only, never sent to the model. */
data class DeviceTitleArt(val name: String, val posterUrl: String?, val year: Int?, val type: String? = null)

/**
 * Whether the watch-data tools may read this profile's history (decided by [WatchSharingPolicy]). [NO_NOTICE] only
 * happens before the one-time banner of a connection older than the notice has shown; it is refused like [OFF].
 */
enum class WatchSharing { SHARED, OFF, NO_NOTICE }

/** What one device tool call produced. */
sealed interface DeviceToolOutcome {
    data class Done(
        /** Exactly what goes back to the model as `function_call_output`. */
        val modelOutput: String,
        /** The structured result behind the answer's facts (`r1`, …); null for an error result. */
        val facts: JsonObject?,
        val handedOut: Map<HandedOutKind, Set<String>> = emptyMap(),
        val titles: Map<String, DeviceTitleArt> = emptyMap(),
        val programmes: Map<String, GuideSlot> = emptyMap(),
        val progress: Map<String, ProgressAnswer> = emptyMap(),
    ) : DeviceToolOutcome

    /** The title database could not be reached and nothing was resolved (T8: the turn ends with Retry). */
    data object TitleDatabaseDown : DeviceToolOutcome
}

/**
 * Runs the device tools (PATTERN §3.1, §11.1) against [data]. Decisions are the pure policies in this package; this
 * class only does the I/O they ask for. Every call is a bounded load (15 s, [LoadSurface.ASSISTANT_DEVICE_TOOL]); a
 * title lookup that runs out returns what it resolved ("partial"). At most [MAX_IN_FLIGHT] title-database calls at
 * once; answers are cached for 24 hours ([DeviceToolCache]).
 *
 * Watch data never leaves the device except as the compact titles in a tool's output, and only from watch_history
 * once the person said yes, or from watch_progress for the one title they asked about.
 */
class DeviceToolRunner(
    private val data: AssistantDeviceDataPort,
    private val nowMs: () -> Long,
    private val zone: () -> ZoneId,
    private val currentYear: () -> Int,
    private val today: () -> String,
    private val region: () -> String?,
    private val cache: DeviceToolCache = DeviceToolCache(),
) {
    private val gate = Semaphore(MAX_IN_FLIGHT)

    suspend fun run(name: String, argumentsJson: String, sharing: WatchSharing): DeviceToolOutcome = when (name) {
        DeviceToolCatalog.TITLES_DISCOVER -> discover(argumentsJson, sharing)
        DeviceToolCatalog.TITLES_LOOKUP -> lookup(argumentsJson)
        DeviceToolCatalog.TITLES_AVAILABILITY -> availability(argumentsJson)
        DeviceToolCatalog.WATCH_HISTORY -> history(argumentsJson, sharing)
        DeviceToolCatalog.WATCH_PROGRESS -> if (sharing == WatchSharing.SHARED) progress(argumentsJson) else sharingOff()
        DeviceToolCatalog.GUIDE_LOOKUP -> guide(argumentsJson)
        else -> error("invalid_arguments", "No device tool has that name.")
    }

    // ------------------------------------------------------------------ titles_discover

    private suspend fun discover(raw: String, sharing: WatchSharing): DeviceToolOutcome {
        val parsed = TitlesDiscoverArgs.parse(raw, currentYear())
        val (args, ignored) = when (parsed) {
            is ArgsResult.Invalid -> return error("invalid_arguments", parsed.message)
            is ArgsResult.Ok -> parsed.args to parsed.ignored
        }
        val plan = TmdbQueries.plan(args)
        val medias = plan.medias
        val language = data.titleLanguage()
        val requests = medias.map { TmdbQueries.discover(args, it, language, today()) }
        val outcome = BoundedLoad.run(LoadSurface.ASSISTANT_DEVICE_TOOL) {
            coroutineScope {
                val pages = requests.mapIndexed { i, d ->
                    async { fetch(d.request)?.let { TmdbParse.results(it, medias[i]) } }
                }.awaitAll()
                // Leaving out what this profile watched reads its history: only while sharing is on.
                val seen = if (args.includeWatched || sharing != WatchSharing.SHARED) null else watchSeen()
                pages to seen
            }
        }
        val (pages, seen) = (outcome as? LoadOutcome.Loaded)?.value ?: return DeviceToolOutcome.TitleDatabaseDown
        if (pages.all { it == null }) return DeviceToolOutcome.TitleDatabaseDown
        val unapplied = (plan.notApplied + requests.flatMap { it.notApplied }).toMutableList()
        val filtersWatched = !args.includeWatched && seen != null
        if (!args.includeWatched && sharing != WatchSharing.SHARED) unapplied += NOT_WATCHED_OFF
        pages.forEachIndexed { i, p -> if (p == null) unapplied += "${medias[i].label} (could not be checked)" }
        val merged = TitleShaping.merge(pages.filterNotNull(), args.sort)
        val filtered = TitleShaping.filter(
            merged, args.excludeIds, seen?.ids.orEmpty(), seen?.names.orEmpty(), args.includeWatched, args.limit,
        )
        val shownArgs = if (filtersWatched) args else args.copy(includeWatched = true)
        val facts = obj(
            "titles" to JsonArray(filtered.kept.map(TitleShaping::titleJson)),
            "criteria" to JsonPrimitive(TitleShaping.criteria(shownArgs, unapplied).joinToString(" · ")),
            "not_applied" to unapplied.takeIf { it.isNotEmpty() }?.let { strings(it) },
            "left_out_watched" to filtered.leftOutWatched.takeIf { it > 0 }?.let(::JsonPrimitive),
            "ignored" to ignored.takeIf { it.isNotEmpty() }?.let { strings(it) },
        )
        return titlesDone(facts, filtered.kept)
    }

    // ------------------------------------------------------------------ titles_lookup

    private suspend fun lookup(raw: String): DeviceToolOutcome {
        val parsed = TitlesLookupArgs.parse(raw)
        val (args, ignored) = when (parsed) {
            is ArgsResult.Invalid -> return error("invalid_arguments", parsed.message)
            is ArgsResult.Ok -> parsed.args to parsed.ignored
        }
        val language = data.titleLanguage()
        // Filled as answers land, so a lookup that runs out of time still returns what it resolved.
        val found = arrayOfNulls<TitleResolvePolicy.Resolution>(args.titles.size)
        var reached = false
        val outcome = BoundedLoad.run(LoadSurface.ASSISTANT_DEVICE_TOOL) {
            coroutineScope {
                args.titles.mapIndexed { i, wish ->
                    async {
                        val medias = when (wish.type) {
                            TitleType.MOVIE -> listOf(Media.MOVIE)
                            TitleType.SERIES -> listOf(Media.TV)
                            TitleType.ANY -> listOf(Media.MOVIE, Media.TV)
                        }
                        val candidates = medias.map { m -> fetch(TmdbQueries.search(wish, m, language))?.let { TmdbParse.results(it, m) } }
                        if (candidates.any { it != null }) reached = true
                        found[i] = if (candidates.all { it == null }) null
                        else TitleResolvePolicy.resolve(wish, candidates.filterNotNull().flatten())
                    }
                }.awaitAll()
            }
        }
        val partial = outcome is LoadOutcome.Failed
        val hits = found.mapNotNull { (it as? TitleResolvePolicy.Resolution.Found)?.hit }.distinctBy { it.id }
        if (hits.isEmpty() && !reached) return DeviceToolOutcome.TitleDatabaseDown
        val unresolved = args.titles.filterIndexed { i, _ -> found[i] !is TitleResolvePolicy.Resolution.Found }
            .map { w -> w.year?.let { "${w.name} ($it)" } ?: w.name }
        val ambiguous = args.titles.indices.count { found[it] is TitleResolvePolicy.Resolution.Ambiguous }
        val facts = obj(
            "titles" to JsonArray(hits.map(TitleShaping::titleJson)),
            "unresolved" to unresolved.takeIf { it.isNotEmpty() }?.let { strings(it) },
            "ambiguous" to ambiguous.takeIf { it > 0 }?.let(::JsonPrimitive),
            "partial" to if (partial) JsonPrimitive(true) else null,
            "ignored" to ignored.takeIf { it.isNotEmpty() }?.let { strings(it) },
        )
        return titlesDone(facts, hits)
    }

    // ------------------------------------------------------------------ titles_availability

    private suspend fun availability(raw: String): DeviceToolOutcome {
        val parsed = TitlesAvailabilityArgs.parse(raw)
        val args = when (parsed) {
            is ArgsResult.Invalid -> return error("invalid_arguments", parsed.message)
            is ArgsResult.Ok -> parsed.args
        }
        val country = region() ?: return error("no_country", "This device has no country set, so services can't be checked.")
        val answers = arrayOfNulls<List<String>>(args.ids.size)
        val outcome = BoundedLoad.run(LoadSurface.ASSISTANT_DEVICE_TOOL) {
            coroutineScope {
                args.ids.mapIndexed { i, id ->
                    async {
                        val (media, tmdbId) = TitleIds.parse(id) ?: return@async
                        answers[i] = fetch(TmdbQueries.watchProviders(media, tmdbId))?.let { TmdbParse.subscriptionServices(it, country) }
                    }
                }.awaitAll()
            }
        }
        if (answers.all { it == null }) return DeviceToolOutcome.TitleDatabaseDown
        val rows = args.ids.mapIndexedNotNull { i, id ->
            val services = answers[i] ?: return@mapIndexedNotNull null
            obj("id" to JsonPrimitive(id), "services" to strings(services.take(MAX_SERVICES)))
        }
        val facts = obj(
            "country" to JsonPrimitive(country),
            "titles" to JsonArray(rows),
            "partial" to if (outcome is LoadOutcome.Failed || rows.size < args.ids.size) JsonPrimitive(true) else null,
        )
        return DeviceToolOutcome.Done(facts.toString(), facts)
    }

    // ------------------------------------------------------------------ watch_history

    private suspend fun history(raw: String, sharing: WatchSharing): DeviceToolOutcome {
        if (sharing != WatchSharing.SHARED) return sharingOff()
        val limit = (WatchHistoryArgs.parse(raw) as? ArgsResult.Ok)?.args?.limit ?: WatchHistoryArgs.MAX
        val outcome = BoundedLoad.run(LoadSurface.ASSISTANT_DEVICE_TOOL) { data.watchProgress() to data.watched() }
        val (progress, watched) = (outcome as? LoadOutcome.Loaded)?.value
            ?: return error("unavailable", "This profile's watch history could not be read just now.")
        val titles = WatchHistoryPolicy.recent(progress, watched, limit)
        val facts = obj(
            "titles" to JsonArray(titles.map { t ->
                obj(
                    "id" to JsonPrimitive(t.id),
                    "name" to JsonPrimitive(t.name),
                    "type" to JsonPrimitive(t.type),
                    "year" to t.year?.let(::JsonPrimitive),
                    "state" to JsonPrimitive(if (t.watching) "watching" else "watched"),
                )
            }),
        )
        return DeviceToolOutcome.Done(
            modelOutput = facts.toString(),
            facts = facts,
            handedOut = mapOf(HandedOutKind.TITLE to titles.mapTo(LinkedHashSet()) { it.id }),
            titles = titles.associate { it.id to DeviceTitleArt(it.name, it.posterUrl, it.year, it.type) },
        )
    }

    // ------------------------------------------------------------------ watch_progress

    private suspend fun progress(raw: String): DeviceToolOutcome {
        val parsed = WatchProgressArgs.parse(raw)
        val args = when (parsed) {
            is ArgsResult.Invalid -> return error("invalid_arguments", parsed.message)
            is ArgsResult.Ok -> parsed.args
        }
        val language = data.titleLanguage()
        val outcome = BoundedLoad.run(LoadSurface.ASSISTANT_DEVICE_TOOL) {
            when (val match = WatchProgressPolicy.find(args.title, data.watchProgress())) {
                is WatchProgressPolicy.Match.Found -> {
                    val f = match.fact
                    val count = if (f.type == "series" && f.season != null) seasonEpisodes(f.id, f.season, language) else null
                    WatchProgressPolicy.answer(f, count)
                }
                is WatchProgressPolicy.Match.Several -> match
                WatchProgressPolicy.Match.NotFound -> null
            }
        }
        val value = when (outcome) {
            is LoadOutcome.Loaded -> outcome.value
            is LoadOutcome.Empty -> outcome.value
            is LoadOutcome.Failed -> return error("unavailable", "This profile's progress could not be read just now.")
        }
        return when (value) {
            is ProgressAnswer -> {
                val facts = obj(
                    "id" to JsonPrimitive(value.id),
                    "name" to JsonPrimitive(value.name),
                    "type" to JsonPrimitive(value.type),
                    "season" to value.season?.let(::JsonPrimitive),
                    "episode" to value.episode?.let(::JsonPrimitive),
                    "episodes_in_season" to value.episodesInSeason?.let(::JsonPrimitive),
                    "episodes_left" to value.episodesLeft?.let(::JsonPrimitive),
                    (if (value.episode != null) "episode_percent" else "percent") to JsonPrimitive(value.percent),
                    "finished" to JsonPrimitive(value.finished),
                )
                DeviceToolOutcome.Done(
                    modelOutput = facts.toString(),
                    facts = facts,
                    handedOut = mapOf(HandedOutKind.PROGRESS to setOf(value.id)),
                    progress = mapOf(value.id to value),
                )
            }
            is WatchProgressPolicy.Match.Several -> {
                val facts = obj("found" to JsonPrimitive(false), "several" to strings(value.names))
                DeviceToolOutcome.Done(facts.toString(), facts)
            }
            else -> {
                val facts = obj("found" to JsonPrimitive(false))
                DeviceToolOutcome.Done(facts.toString(), facts)
            }
        }
    }

    /** Episodes in a season, from the title database (cached); null when it cannot be known — never a guess. */
    private suspend fun seasonEpisodes(appId: String, season: Int, language: String): Int? {
        val tmdbId = appId.removePrefix("tmdb:").takeIf { appId.startsWith("tmdb:") }?.toIntOrNull()
            ?: appId.takeIf { it.startsWith("tt") }?.let { imdb -> fetch(TmdbQueries.findByImdb(imdb))?.let { TmdbParse.findId(it, Media.TV) } }
            ?: return null
        return fetch(TmdbQueries.tvSeason(tmdbId, season, language))?.let(TmdbParse::seasonEpisodeCount)
    }

    // ------------------------------------------------------------------ guide_lookup

    private suspend fun guide(raw: String): DeviceToolOutcome {
        val args = (GuideLookupArgs.parse(raw) as? ArgsResult.Ok)?.args ?: GuideLookupArgs()
        val now = nowMs()
        val tz = zone()
        val window = GuideLookupPolicy.window(args, now, tz)
        val outcome = BoundedLoad.run(LoadSurface.ASSISTANT_DEVICE_TOOL) {
            data.guide(args.query, window.first, window.last, GuideLookupPolicy.MAX_SLOTS * 4)
        }
        val read = (outcome as? LoadOutcome.Loaded)?.value ?: GuideRead.Failed
        return when (read) {
            GuideRead.Failed -> error("unavailable", "The TV guide on this device could not be read just now.")
            is GuideRead.Nothing -> {
                val facts = obj("programmes" to JsonArray(emptyList()), "cause" to JsonPrimitive(read.cause.word))
                DeviceToolOutcome.Done(facts.toString(), facts)
            }
            is GuideRead.Ok -> {
                val slots = GuideLookupPolicy.shape(read.programmes, args, now, tz)
                val facts = obj(
                    "programmes" to JsonArray(slots.map { s ->
                        obj(
                            "id" to JsonPrimitive(s.id),
                            "channel" to JsonPrimitive(s.channel),
                            "title" to JsonPrimitive(s.title),
                            "start" to JsonPrimitive(s.start),
                            "end" to JsonPrimitive(s.end),
                            "now" to if (s.now) JsonPrimitive(true) else null,
                        )
                    }),
                    "cause" to if (slots.isEmpty()) JsonPrimitive(GuideEmptyCause.NO_MATCH.word) else null,
                )
                DeviceToolOutcome.Done(
                    modelOutput = facts.toString(),
                    facts = facts,
                    handedOut = mapOf(HandedOutKind.PROGRAMME to slots.mapTo(LinkedHashSet()) { it.id }),
                    programmes = slots.associateBy { it.id },
                )
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private class Seen(val ids: Set<String>, val names: Set<String>)

    private suspend fun watchSeen(): Seen? = runCatching {
        val progress = data.watchProgress()
        val watched = data.watched()
        Seen(WatchHistoryPolicy.seenIds(progress, watched), WatchHistoryPolicy.seenNames(progress, watched))
    }.getOrNull()

    /** One title-database GET through the cache; null on failure (counted by the caller, never "nothing found"). */
    private suspend fun fetch(request: TmdbQueries.Request): String? {
        val key = DeviceToolCache.keyOf(request.path, request.query)
        cache.get(key, nowMs())?.let { return it }
        val body = gate.withPermit { runCatching { data.titleDatabase(request.path, request.query) }.getOrNull() } ?: return null
        cache.put(key, body, nowMs())
        return body
    }

    private fun titlesDone(facts: JsonObject, hits: List<TitleHit>) = DeviceToolOutcome.Done(
        modelOutput = facts.toString(),
        facts = facts,
        handedOut = mapOf(HandedOutKind.TITLE to hits.mapTo(LinkedHashSet()) { it.id }),
        titles = hits.associate { it.id to DeviceTitleArt(it.name, it.posterUrl, it.year, if (it.media == Media.MOVIE) "movie" else "series") },
    )

    /** History sharing is off (Assistant settings): no watch data is read, and the reply says where to turn it on. */
    private fun sharingOff(): DeviceToolOutcome.Done {
        val o = obj(
            "error" to JsonPrimitive(SHARING_OFF),
            "message" to JsonPrimitive(SHARING_OFF_MESSAGE),
        )
        return DeviceToolOutcome.Done(o.toString(), null)
    }

    private fun error(code: String, message: String): DeviceToolOutcome.Done {
        val o = obj("error" to JsonPrimitive(code), "message" to JsonPrimitive(message))
        return DeviceToolOutcome.Done(o.toString(), null)
    }

    private val GuideEmptyCause.word: String get() = when (this) {
        GuideEmptyCause.NO_GUIDE -> "no_guide"
        GuideEmptyCause.NO_FAVOURITE_CHANNELS -> "no_favourite_channels"
        GuideEmptyCause.NO_MATCH -> "no_match"
    }

    companion object {
        const val MAX_IN_FLIGHT = 6
        const val MAX_SERVICES = 3
        const val SHARING_OFF = "history_sharing_off"
        const val SHARING_OFF_MESSAGE =
            "History sharing is off for the assistant, so this profile's watch history and progress can't be used. " +
                "Tell the person they can turn it on in Assistant settings (the gear in the assistant panel), and help without it."
        const val NOT_WATCHED_OFF = "not watched yet (history sharing is off)"

        /** A JSON object without the null fields (absent costs no tokens). */
        fun obj(vararg fields: Pair<String, JsonElement?>): JsonObject =
            JsonObject(fields.mapNotNull { (k, v) -> v?.let { k to it } }.toMap())

        fun strings(values: List<String>): JsonArray = JsonArray(values.map(::JsonPrimitive))
    }
}
