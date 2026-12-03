package com.nuvio.tv.core.iptv

/**
 * F5 "Shows in the guide": a viewer types a show name in the guide's search and sees every airing of it on their
 * channels, grouped by show, each airing offering what it can do right now.
 *
 * TV twin of NuvioMobile's `features/livetv/GuideProgrammeSearchPolicy` — same rules, same constants, hand-ported.
 * Pure: the caller reads the stored guide (title matches inside [searchWindow]) and supplies which guide channels each
 * stored guide key feeds; this decides matching, grouping, order and the actions.
 *
 * Rules:
 *  - **Matching.** Case, punctuation and spacing are ignored; every word typed must appear in the title
 *    ("news 10" finds "10 O'Clock News"). Fewer than [MIN_QUERY_CHARS] letters is no programme search at all (the
 *    channel search still runs), so a single keystroke never scans the whole guide.
 *  - **Grouping.** One group per show: titles equal after normalising are one show, whatever the channel.
 *  - **Airings.** Airing now, then later (soonest first), then past (most recent first). A past airing is listed only
 *    when it can be replayed (channel archive + inside its window, [XtreamCatchUp.actionFor]); a past show that cannot
 *    be watched is noise.
 *  - **Actions.** Now: Watch. Past: Replay. Later: Record (where this build records) and Remind (where reminders
 *    exist). Nothing else, so a row never offers a button that cannot work.
 *  - **Order of shows.** Exact title first, then title starting with the query, then every word starting a word in the
 *    title, then any match; inside a tier, a show on now first, then the soonest upcoming, then A–Z.
 *
 * TV-only addition (mirrors the guide cell's own rule in `guideActionFor`): a Stalker channel's archive is addressed by
 * the portal's programme id, so a channel with [Channel.replayNeedsProgrammeId] offers Replay only for a programme
 * that carries one. The caller also passes `hasArchive = false` for a playlist that cannot build catch-up links at all.
 */
object GuideProgrammeSearchPolicy {
    const val MIN_QUERY_CHARS = 2
    const val MAX_GROUPS = 40
    const val MAX_AIRINGS_PER_GROUP = 25

    /** Rows the store may return for one search: bounds the read on a huge guide. */
    const val STORE_LIMIT = 800

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** How far back a search looks when no channel declares a window (the stored guide keeps about a week). */
    const val DEFAULT_PAST_DAYS = 7
    private const val MAX_PAST_DAYS = 14
    const val FUTURE_DAYS = 7

    enum class Timing { NOW, LATER, PAST }

    enum class Action { WATCH, REPLAY, RECORD, REMIND }

    /** One stored programme whose title matched; [guideKey] is the stored guide channel it belongs to. */
    data class Hit(
        val guideKey: String,
        val title: String,
        val startMs: Long,
        val endMs: Long,
        val hasArchive: Boolean = false,
        /** A Stalker portal's own programme id (its archive address); null elsewhere. */
        val programmeId: String? = null,
    )

    /** A guide channel a stored guide key feeds. */
    data class Channel(
        val contentId: String,
        val name: String,
        val logo: String?,
        val hasArchive: Boolean,
        val catchUpDays: Int,
        val replayNeedsProgrammeId: Boolean = false,
    )

    data class Airing(
        val channel: Channel,
        val title: String,
        val startMs: Long,
        val endMs: Long,
        val timing: Timing,
        val actions: List<Action>,
        val hasArchive: Boolean = false,
        val programmeId: String? = null,
    )

    data class Group(val key: String, val title: String, val airings: List<Airing>)

    /** The store's time window for a search at [nowMs]: back as far as the deepest catch-up window, a week ahead. */
    fun searchWindow(nowMs: Long, deepestCatchUpDays: Int): LongRange {
        val back = if (deepestCatchUpDays <= 0) DEFAULT_PAST_DAYS else deepestCatchUpDays.coerceAtMost(MAX_PAST_DAYS)
        return (nowMs - back * DAY_MS)..(nowMs + FUTURE_DAYS * DAY_MS)
    }

    /** Lower case, letters and digits only, single spaces. Accented letters stay letters (they are letters). */
    fun normalize(text: String): String {
        val sb = StringBuilder(text.length)
        var space = true
        for (c in text) {
            if (c.isLetterOrDigit()) {
                sb.append(c.lowercaseChar()); space = false
            } else if (!space) {
                sb.append(' '); space = true
            }
        }
        return sb.toString().trimEnd()
    }

    /** The words to match, or empty when the query is too short to be a programme search. */
    fun queryTokens(query: String): List<String> {
        val n = normalize(query)
        if (n.replace(" ", "").length < MIN_QUERY_CHARS) return emptyList()
        return n.split(' ').filter { it.isNotEmpty() }.distinct()
    }

    fun matches(title: String, tokens: List<String>): Boolean {
        if (tokens.isEmpty()) return false
        val n = normalize(title)
        return tokens.all { n.contains(it) }
    }

    /** 0 exact, 1 starts with the query, 2 every word starts a word, 3 contains. Lower is better. */
    fun rank(title: String, tokens: List<String>): Int {
        val n = normalize(title)
        val q = tokens.joinToString(" ")
        if (n == q) return 0
        if (n.startsWith(q)) return 1
        val words = n.split(' ')
        if (tokens.all { t -> words.any { it.startsWith(t) } }) return 2
        return 3
    }

    fun timingOf(startMs: Long, endMs: Long, nowMs: Long): Timing = when {
        startMs > nowMs -> Timing.LATER
        endMs <= nowMs -> Timing.PAST
        else -> Timing.NOW
    }

    fun actionsFor(
        channel: Channel,
        startMs: Long,
        endMs: Long,
        nowMs: Long,
        canRecord: Boolean,
        canRemind: Boolean,
        programmeHasArchive: Boolean = false,
        programmeId: String? = null,
    ): List<Action> = when (timingOf(startMs, endMs, nowMs)) {
        Timing.NOW -> listOf(Action.WATCH)
        Timing.PAST -> {
            val action = XtreamCatchUp.actionFor(
                startMs, endMs, nowMs, channel.hasArchive, channel.catchUpDays,
                programmeHasArchive = programmeHasArchive.takeIf { it },
            )
            val addressable = !(channel.replayNeedsProgrammeId && programmeId == null)
            if (action == XtreamCatchUp.ProgrammeAction.REPLAY && addressable) listOf(Action.REPLAY) else emptyList()
        }
        Timing.LATER -> buildList {
            if (canRecord) add(Action.RECORD)
            if (canRemind) add(Action.REMIND)
        }
    }

    fun search(
        query: String,
        hits: List<Hit>,
        channelsByKey: Map<String, List<Channel>>,
        nowMs: Long,
        canRecord: Boolean,
        canRemind: Boolean,
    ): List<Group> {
        val tokens = queryTokens(query)
        if (tokens.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val byShow = LinkedHashMap<String, MutableList<Airing>>()
        val titles = HashMap<String, String>()
        for (hit in hits) {
            if (hit.endMs <= hit.startMs || hit.startMs <= 0) continue
            if (!matches(hit.title, tokens)) continue
            val channels = channelsByKey[hit.guideKey] ?: continue
            val showKey = normalize(hit.title)
            for (ch in channels) {
                if (!seen.add(ch.contentId + "@" + hit.startMs)) continue
                val actions = actionsFor(ch, hit.startMs, hit.endMs, nowMs, canRecord, canRemind, hit.hasArchive, hit.programmeId)
                val timing = timingOf(hit.startMs, hit.endMs, nowMs)
                if (timing == Timing.PAST && actions.isEmpty()) continue
                titles.getOrPut(showKey) { hit.title.trim() }
                byShow.getOrPut(showKey) { ArrayList() }
                    .add(Airing(ch, hit.title.trim(), hit.startMs, hit.endMs, timing, actions, hit.hasArchive, hit.programmeId))
            }
        }
        val groups = byShow.map { (key, airings) ->
            Group(key = key, title = titles.getValue(key), airings = sortAirings(airings).take(MAX_AIRINGS_PER_GROUP))
        }
        return groups.sortedWith(
            compareBy<Group> { rank(it.title, tokens) }
                .thenBy { g -> if (g.airings.any { it.timing == Timing.NOW }) 0 else 1 }
                .thenBy { g -> g.airings.filter { it.timing == Timing.LATER }.minOfOrNull { it.startMs } ?: Long.MAX_VALUE }
                .thenBy { it.key },
        ).take(MAX_GROUPS)
    }

    fun sortAirings(airings: List<Airing>): List<Airing> =
        airings.sortedWith(
            compareBy<Airing> { it.timing.ordinal }
                .thenBy { if (it.timing == Timing.PAST) -it.startMs else it.startMs }
                .thenBy { it.channel.name.lowercase() },
        )
}

/** Which list the guide's search box is showing while text is typed (F5). */
enum class GuideSearchTab { CHANNELS, SHOWS }

/**
 * The tab shown while the viewer has not picked one: Channels when a channel name matches (the search box's old
 * behaviour), otherwise Shows. Same choice on the phone, desktop and TV.
 */
fun defaultGuideSearchTab(channelMatches: Int): GuideSearchTab =
    if (channelMatches > 0) GuideSearchTab.CHANNELS else GuideSearchTab.SHOWS
