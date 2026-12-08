package com.nuvio.tv.core.assistant.internal.device

import com.nuvio.tv.core.assistant.api.GuideProgrammeFact
import com.nuvio.tv.core.assistant.api.WatchProgressFact
import com.nuvio.tv.core.assistant.api.WatchedFact
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** A title this profile watched or is watching, as the model may see it: name, type, year, state. Nothing else. */
data class HistoryTitle(
    val id: String,
    val name: String,
    val type: String,
    val year: Int?,
    val watching: Boolean,
    /** Device-only. */
    val posterUrl: String?,
    /** Device-only, for ordering. */
    val lastMs: Long,
)

/**
 * PATTERN §4.6 / §3.1: what the watch-history tool may share. Titles only — no dates, devices, channels, sources or
 * positions; only title-database titles (an IPTV channel or a raw file name never leaves); this profile only (the port
 * already reads the active profile). Newest first, one row per title (episodes collapse into their series).
 */
object WatchHistoryPolicy {
    fun isTitleDatabaseId(id: String): Boolean = id.startsWith("tt") || id.startsWith("tmdb:")

    private fun isTitleType(type: String) = type == "movie" || type == "series"

    fun recent(progress: List<WatchProgressFact>, watched: List<WatchedFact>, limit: Int): List<HistoryTitle> {
        data class Acc(var name: String, val type: String, var year: Int?, var watching: Boolean, var poster: String?, var last: Long)
        val byId = LinkedHashMap<String, Acc>()
        progress.filter { isTitleDatabaseId(it.id) && isTitleType(it.type) && it.name.isNotBlank() }.forEach { p ->
            val acc = byId.getOrPut(p.id) { Acc(p.name, p.type, null, false, p.posterUrl, 0L) }
            if (p.updatedAtMs >= acc.last) {
                acc.last = p.updatedAtMs
                // The newest row decides: a series is "watching" until its newest episode row is finished.
                acc.watching = if (p.type == "series") true else !p.finished
            }
            if (acc.poster == null) acc.poster = p.posterUrl
        }
        watched.filter { isTitleDatabaseId(it.id) && isTitleType(it.type) && it.name.isNotBlank() }.forEach { w ->
            val acc = byId.getOrPut(w.id) { Acc(w.name, w.type, w.year, w.type == "series", w.posterUrl, 0L) }
            if (acc.year == null) acc.year = w.year
            if (acc.poster == null) acc.poster = w.posterUrl
            if (w.markedAtMs > acc.last) {
                acc.last = w.markedAtMs
                if (w.type == "movie") acc.watching = false
            }
        }
        return byId.entries
            .sortedByDescending { it.value.last }
            .take(limit)
            .map { (id, a) -> HistoryTitle(id, a.name, a.type, a.year, a.watching, a.poster, a.last) }
    }

    /**
     * Names (normalised) of what this profile has already seen, for "Not watched yet": films finished or marked, and
     * any series it has started (suggesting a series they are in the middle of helps nobody).
     */
    fun seenNames(progress: List<WatchProgressFact>, watched: List<WatchedFact>): Set<String> = buildSet {
        progress.filter { it.type == "series" || it.finished }.forEach { add(TitleNames.normalise(it.name)) }
        watched.forEach { add(TitleNames.normalise(it.name)) }
        remove("")
    }

    /** Device ids (`m603`, `tv1396`) of seen titles whose app id is a TMDB id. */
    fun seenIds(progress: List<WatchProgressFact>, watched: List<WatchedFact>): Set<String> = buildSet {
        progress.filter { it.type == "series" || it.finished }.forEach { p -> TitleIds.fromAppId(p.id, p.type)?.let(::add) }
        watched.forEach { w -> TitleIds.fromAppId(w.id, w.type)?.let(::add) }
    }
}

/** How far this profile is through one title (PATTERN §3.3 `Progress`). */
data class ProgressAnswer(
    val id: String,
    val name: String,
    val type: String,
    val season: Int?,
    val episode: Int?,
    /** Of the movie, or of the episode reached. */
    val percent: Int,
    val finished: Boolean,
    val episodesInSeason: Int?,
    /** Device-only. */
    val posterUrl: String?,
) {
    val episodesLeft: Int? get() = if (episode != null && episodesInSeason != null) (episodesInSeason - episode).coerceAtLeast(0) else null
}

object WatchProgressPolicy {
    sealed interface Match {
        data class Found(val fact: WatchProgressFact) : Match
        data object NotFound : Match
        /** Several titles fit the words; the reply names them so the person can say which. */
        data class Several(val names: List<String>) : Match
    }

    /** By id, else by the same name, else by a unique partial name. The newest row of a title wins (latest episode). */
    fun find(query: String, progress: List<WatchProgressFact>): Match {
        val rows = progress.filter { it.name.isNotBlank() }
        val newest = rows.groupBy { it.id }.mapValues { (_, r) -> r.maxBy { it.updatedAtMs } }.values
        newest.firstOrNull { it.id == query }?.let { return Match.Found(it) }
        val want = TitleNames.normalise(query)
        if (want.isEmpty()) return Match.NotFound
        val same = newest.filter { TitleNames.normalise(it.name) == want }
        if (same.size == 1) return Match.Found(same.single())
        if (same.size > 1) return Match.Found(same.maxBy { it.updatedAtMs })
        val partial = newest.filter { TitleNames.normalise(it.name).contains(want) }
        return when (partial.size) {
            0 -> Match.NotFound
            1 -> Match.Found(partial.single())
            else -> Match.Several(partial.sortedByDescending { it.updatedAtMs }.map { it.name }.distinct().take(5))
        }
    }

    fun answer(fact: WatchProgressFact, episodesInSeason: Int?): ProgressAnswer = ProgressAnswer(
        id = fact.id,
        name = fact.name,
        type = fact.type,
        season = fact.season,
        episode = fact.episode,
        percent = fact.percent.coerceIn(0, 100),
        finished = fact.finished,
        episodesInSeason = episodesInSeason?.takeIf { fact.episode == null || it >= fact.episode },
        posterUrl = fact.posterUrl,
    )
}

/** One programme as handed out: [id] is what `Guide` takes (PATTERN §3.3). */
data class GuideSlot(
    val id: String,
    val channel: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val start: String,
    val end: String,
    val now: Boolean,
)

/**
 * `guide_lookup`: the window a request means and the programmes the model gets. Pure; times are this device's local
 * time ([zone]). TV hand-port: `java.time` (desugared below API 26) in place of kotlinx-datetime, which NuvioTV
 * does not ship; the arithmetic is the same. "Now" is what is on plus what follows on each channel; "tonight" is 18:00 (or now, if later) to 01:00.
 */
object GuideLookupPolicy {
    const val MAX_SLOTS = 12
    const val NOW_AHEAD_MS = 90 * 60_000L
    const val TONIGHT_FROM_HOUR = 18
    const val TONIGHT_UNTIL_HOUR = 1

    fun window(args: GuideLookupArgs, nowMs: Long, zone: ZoneId): LongRange = when (args.whenWanted) {
        GuideWhen.NOW -> nowMs..(nowMs + NOW_AHEAD_MS)
        GuideWhen.NEXT_HOURS -> nowMs..(nowMs + args.hours * 3_600_000L)
        GuideWhen.TONIGHT -> {
            val local = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone)
            val midnight = local.toLocalDate().atStartOfDay()
            // Between midnight and 01:00 "tonight" is still the night that is running.
            val evening = if (local.hour < TONIGHT_UNTIL_HOUR) midnight else midnight.withHour(TONIGHT_FROM_HOUR)
            val from = maxOf(nowMs, evening.atZone(zone).toInstant().toEpochMilli())
            val endOfNight = midnight.atZone(zone).toInstant().toEpochMilli() +
                if (local.hour < TONIGHT_UNTIL_HOUR) TONIGHT_UNTIL_HOUR * 3_600_000L else (24 + TONIGHT_UNTIL_HOUR) * 3_600_000L
            from..maxOf(from, endOfNight)
        }
    }

    fun shape(programmes: List<GuideProgrammeFact>, args: GuideLookupArgs, nowMs: Long, zone: ZoneId): List<GuideSlot> {
        val range = window(args, nowMs, zone)
        val inWindow = programmes
            .filter { it.endMs > range.first && it.startMs < range.last && it.endMs > it.startMs && it.title.isNotBlank() }
            .distinctBy { Triple(it.channel, it.title, it.startMs) }
            .sortedWith(compareBy({ it.startMs }, { it.channel }))
        val picked = if (args.whenWanted == GuideWhen.NOW) {
            // On now and the one after it, per channel.
            inWindow.groupBy { it.channel }.values.flatMap { it.take(2) }.sortedWith(compareBy({ it.startMs }, { it.channel }))
        } else inWindow
        return picked.take(MAX_SLOTS).map { p ->
            GuideSlot(
                id = idOf(p),
                channel = p.channel,
                title = p.title,
                startMs = p.startMs,
                endMs = p.endMs,
                start = clock(p.startMs, zone),
                end = clock(p.endMs, zone),
                now = p.startMs <= nowMs && nowMs < p.endMs,
            )
        }
    }

    /** Stable for the same programme, short, and never a channel or programme name. */
    fun idOf(p: GuideProgrammeFact): String {
        var h = 1125899906842597L
        "${p.channel}\u0000${p.title}\u0000${p.startMs}".forEach { h = 31 * h + it.code }
        return "p" + (h and Long.MAX_VALUE).toString(36).take(8)
    }

    fun clock(ms: Long, zone: ZoneId): String {
        val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), zone)
        return "${t.hour.toString().padStart(2, '0')}:${t.minute.toString().padStart(2, '0')}"
    }
}

/**
 * The device's 24-hour cache for title-database answers (PATTERN §3.1 "Budgets"): in memory, per process, keyed by
 * the request. Bounded; the oldest entry goes first. Never caches a failure.
 */
class DeviceToolCache(private val ttlMs: Long = TTL_MS, private val maxEntries: Int = MAX_ENTRIES) {
    private class Entry(val body: String, val atMs: Long)

    private val entries = LinkedHashMap<String, Entry>()

    fun get(key: String, nowMs: Long): String? {
        val e = entries[key] ?: return null
        if (nowMs - e.atMs >= ttlMs || nowMs < e.atMs) { entries.remove(key); return null }
        return e.body
    }

    fun put(key: String, body: String, nowMs: Long) {
        entries.remove(key)
        entries[key] = Entry(body, nowMs)
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
    }

    val size: Int get() = entries.size

    companion object {
        const val TTL_MS = 24 * 60 * 60_000L
        const val MAX_ENTRIES = 500

        fun keyOf(path: String, query: Map<String, String>): String =
            path + "?" + query.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
    }
}
