package com.nuvio.tv.core.radar

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.put

/**
 * Sports Centre (Radar) domain models. The catalog comes from [RadarCatalogData]; fixtures
 * come from our radar-fixtures Supabase edge function (TheSportsDB proxy + cache). KMP twin
 * of NuvioTV's core/radar models.
 */

// --- Catalog (bundled, curated) ----------------------------------------------

@Serializable
data class RadarCatalog(
    val version: Int = 1,
    val categories: List<RadarCategory> = emptyList(),
    val featured: List<RadarFeaturedEvent> = emptyList(),
)

/** What the league-discovery mode returns. Same league shape as the catalog, plus a country. */
@Serializable
data class RadarLeagueSearchResponse(
    val leagues: List<RadarLeague> = emptyList(),
)

/** What the team-discovery mode returns. */
@Serializable
data class RadarTeamSearchResponse(
    val teams: List<RadarTeam> = emptyList(),
)

/**
 * A club, from the team-search endpoint. There is no published team catalog to look one up
 * in, so unlike [RadarLeague] every field a followed team needs travels with it here.
 */
@Serializable
data class RadarTeam(
    val id: String,
    val name: String,
    val sport: String? = null,
    val country: String? = null,
    val badge: String? = null,
    /** The club's own league — display context, and how lookalike names are told apart. */
    val leagueId: String? = null,
    val league: String? = null,
    /** Channel-matching keywords ("arsenal", "afc") — data, not code. */
    val keywords: List<String> = emptyList(),
)

/** What `radar-fixtures?catalog=1` returns. [payload] is null before the first publish. */
@Serializable
data class RadarCatalogEnvelope(
    val version: Int = 0,
    val payload: RadarCatalog? = null,
    val updatedAt: String? = null,
)

/** Last good remote catalog, kept so a cold start doesn't wait on the network. */
@Serializable
data class RadarCachedCatalog(
    val version: Int,
    val catalog: RadarCatalog,
    val fetchedAtMs: Long,
)

/**
 * Whether a catalog is worth adopting over the one already in hand.
 *
 * The bundled copy is always a valid fallback, so the bar for replacing it is that the
 * remote document actually looks like a catalog. Mirrors the gate in
 * nuvio-backend/tools/radar-catalog/publish_catalog.py — an empty or truncated publish
 * degrades to the bundled leagues instead of emptying the Sports tab.
 */
internal fun RadarCatalog.isUsable(): Boolean =
    categories.size >= MIN_CATALOG_CATEGORIES &&
        categories.sumOf { it.leagues.size } >= MIN_CATALOG_LEAGUES

private const val MIN_CATALOG_CATEGORIES = 3
private const val MIN_CATALOG_LEAGUES = 10

@Serializable
data class RadarCategory(
    val name: String,
    val icon: String = "",
    val leagues: List<RadarLeague> = emptyList(),
)

@Serializable
data class RadarLeague(
    val id: String,
    val name: String,
    val sport: String? = null,
    val badge: String? = null,
    val banner: String? = null,
    /** Channel-matching keywords ("premier league", "epl", …) — data, not code. */
    val keywords: List<String> = emptyList(),
)

@Serializable
data class RadarFeaturedEvent(
    val id: String,
    val title: String,
    val leagueId: String,
    /** Inclusive date window, "YYYY-MM-DD" (UTC days). */
    val from: String,
    val to: String,
    val banner: String? = null,
    val badge: String? = null,
    val sport: String? = null,
) {
    fun isActive(nowMs: Long): Boolean {
        val fromMs = radarDateToEpochMs(from) ?: return false
        val toMs = radarDateToEpochMs(to)?.plus(DAY_MS) ?: return false
        return nowMs in fromMs until toMs
    }
}

// --- Fixtures (from the radar-fixtures edge function) -------------------------

@Serializable
data class RadarFixture(
    val id: String? = null,
    val leagueId: String? = null,
    val league: String? = null,
    val sport: String? = null,
    val home: String? = null,
    val away: String? = null,
    /** Optional stable identities/aliases; old cached fixtures remain readable. */
    val homeId: String? = null,
    val awayId: String? = null,
    val homeAliases: List<String> = emptyList(),
    val awayAliases: List<String> = emptyList(),
    /** Full event name — the display fallback when home/away are absent (motorsport, golf…). */
    val event: String? = null,
    val homeBadge: String? = null,
    val awayBadge: String? = null,
    val leagueBadge: String? = null,
    /** "2026-07-02T14:00:00" (UTC, TheSportsDB strTimestamp). */
    val ts: String? = null,
    val round: String? = null,
    val venue: String? = null,
    val status: String? = null,
    val postponed: String? = null,
    val homeScore: String? = null,
    val awayScore: String? = null,
    /** Wide event artwork (TheSportsDB strBanner) for the spotlight hero backdrop; strThumb fallback. */
    val banner: String? = null,
    val thumb: String? = null,
    /** The competition's home country (TheSportsDB strCountry) — ranks the home broadcaster on top. */
    val country: String? = null,
) {
    val startEpochMs: Long? get() = radarTimestampToEpochMs(ts)

    /**
     * Tennis / golf / cycling rows carry a DATE only: TheSportsDB's strTime is "00:00:00" and
     * there are no home/away teams, so `ts` is midnight UTC of the match day, not a start time
     * (B142). Such a fixture is relevant for the whole local day, not for 4 h after midnight UTC.
     */
    val isDateOnly: Boolean
        get() {
            if (sport?.lowercase() !in DAY_LONG_SPORTS) return false
            val time = ts?.trim()?.replace(' ', 'T')?.substringAfter('T', "")?.removeSuffix("Z").orEmpty()
            return time.isEmpty() || time.all { it == '0' || it == ':' || it == '.' }
        }

    /** True while the fixture still belongs in "upcoming": a kick-off reads that for 4 h, a date-only day for 36 h (UTC-12..UTC+14 slack). */
    fun isUpcomingWindow(nowMs: Long): Boolean {
        val start = startEpochMs ?: return false
        val holdMs = if (isDateOnly) DATE_ONLY_HOLD_MS else UPCOMING_GRACE_MS
        return nowMs < start + holdMs
    }

    /** The best available backdrop image for the spotlight hero — wide banner, else the event thumb. */
    val heroImage: String?
        get() = banner?.takeIf { it.isNotBlank() } ?: thumb?.takeIf { it.isNotBlank() }

    val displayTitle: String
        get() = when {
            !home.isNullOrBlank() && !away.isNullOrBlank() -> "$home  v  $away"
            !event.isNullOrBlank() -> event
            else -> league ?: ""
        }

    /** "Round of 32" style label from TheSportsDB's intRound conventions, or null. */
    // Tennis' intRound is the tour week (e.g. "57"), not a knockout round: never label it.
    val roundLabel: String? get() = if (sport.equals("Tennis", ignoreCase = true)) null else radarRoundLabel(round)

    /** "2 – 1" when the API has a result for this fixture (finished/in-play), else null. */
    val scoreLabel: String?
        get() = if (!homeScore.isNullOrBlank() && !awayScore.isNullOrBlank()) "$homeScore – $awayScore" else null

    /**
     * In its live window? Kick-off reached and a sport-typical duration not yet elapsed.
     * The livescore feed overrides this for the sports it covers (soccer, NFL, NBA, MLB, NHL).
     */
    fun inferredLive(nowMs: Long): Boolean {
        if (postponed == "yes") return false
        val start = startEpochMs ?: return false
        return nowMs >= start && nowMs < start + typicalDurationMs(sport)
    }

    /**
     * A finished / postponed / cancelled fixture is never live, however stale the livescore feed's
     * live set is. Reads the TheSportsDB `strStatus` the live-badge logic previously ignored — the
     * root of finished games (a Sunday NFL game on Monday) reading "LIVE" (robustness inventory
     * T1/BK1/#4). Conservative: only known terminal statuses match; anything else falls through to
     * the window/feed logic, with [maxLiveWindowMs] as the backstop.
     */
    val isFinishedOrOff: Boolean
        get() {
            if (postponed == "yes") return true
            val s = status?.trim()?.lowercase()?.replace('_', ' ') ?: return false
            if (s.isEmpty()) return false
            return s in FINISHED_STATUSES ||
                s.contains("finish") || s.contains("full time") || s.contains("full-time") ||
                s.startsWith("final") || s.contains("ended")
        }

    /**
     * The longest a fixture of this sport can plausibly still be live — its typical duration plus a
     * grace for overruns / OT / delays. A hard cap so a stale live-set entry (the feed served past
     * its TTL, or a finished row it never dropped) can never read LIVE forever, even for a
     * feed-covered sport.
     */
    fun maxLiveWindowMs(): Long = typicalDurationMs(sport) + LIVE_WINDOW_GRACE_MS
}

/** TheSportsDB `strStatus` values (normalised: trimmed, lower-cased, `_`→space) that mean the
 *  fixture is over. Anything not here falls through to the window/feed logic. */
private val FINISHED_STATUSES = setOf(
    "match finished", "finished", "game finished", "ft", "aet", "pen", "ft pen", "aot",
    "final", "final ot", "ended", "cancelled", "canceled", "postponed", "abandoned",
    "awarded", "walkover", "wo",
)

/** Grace on top of a sport's typical duration before a fixture is force-expired from LIVE. */
private const val LIVE_WINDOW_GRACE_MS = 2L * 60 * 60 * 1000

@Serializable
data class RadarLiveScore(
    val eventId: String? = null,
    val status: String? = null,
    val progress: String? = null,
    val homeScore: String? = null,
    val awayScore: String? = null,
)

/** One broadcaster listing for an event (TheSportsDB lookuptv via the edge function). */
@Serializable
data class RadarTvStation(
    val country: String? = null,
    val channel: String? = null,
)

@Serializable
data class RadarFixturesResponse(
    val fixtures: Map<String, List<RadarFixture>> = emptyMap(),
    val livescore: Map<String, List<RadarLiveScore>> = emptyMap(),
    /** eventId → broadcasters; present only when tv_event_ids was requested. */
    val tv: Map<String, List<RadarTvStation>> = emptyMap(),
    /** teamId → that club's own schedule; present only when team_ids was requested. */
    val teamFixtures: Map<String, List<RadarFixture>> = emptyMap(),
    val fetchedAt: String? = null,
)

// --- Follows + prefs (persisted, synced) --------------------------------------

@Serializable
data class RadarFollow(
    @SerialName("league_id") val leagueId: String,
    val sport: String = "",
    @SerialName("sort_order") val sortOrder: Int = 0,
    /**
     * Display + matching metadata, carried ONLY for leagues the user added themselves.
     *
     * A catalog league deliberately leaves these null so the catalog stays the single source
     * of truth — a badge fix or a keyword tweak then reaches everyone without rewriting
     * anybody's follow rows. A user-added league isn't in the catalog at all, so without
     * these there'd be nothing to name it, draw it, or match it to a channel with.
     */
    val name: String? = null,
    val badge: String? = null,
    val banner: String? = null,
    val keywords: List<String> = emptyList(),
    val custom: Boolean = false,
)

/** A user-added follow rendered as a league. Null for catalog follows — look those up instead. */
fun RadarFollow.asLeague(): RadarLeague? =
    if (!custom || name.isNullOrBlank()) null
    else RadarLeague(
        id = leagueId,
        name = name,
        sport = sport.ifBlank { null },
        badge = badge,
        banner = banner,
        keywords = keywords,
    )

/** Opt-in state values mirror the backend enum-ish text column. */
object RadarOptIn {
    const val UNSET = "unset"
    const val ACCEPTED = "accepted"
    const val DECLINED = "declined"
}

@Serializable
data class RadarPrefs(
    @SerialName("featured_event_id") val featuredEventId: String = "",
    @SerialName("opt_in_state") val optInState: String = RadarOptIn.UNSET,
    @SerialName("promo_dismissed") val promoDismissed: Boolean = false,
    /** Hide-scores setting (false = scores hidden everywhere). Missing in old blobs = shown. */
    @SerialName("scores_shown") val scoresShown: Boolean = true,
    /** Score delay in seconds (0, 15, 30, 60; anything else reads as 0). */
    @SerialName("score_delay_s") val scoreDelayS: Int = 0,
    /** Device-local, never sent: a hide/delay change not yet pushed. A pull must not overwrite it. */
    @SerialName("spoiler_dirty") val spoilerDirty: Boolean = false,
    /** Sports-alerts settings (one object, synced per profile). Missing in old blobs = defaults. */
    @SerialName("alerts") @Serializable(with = com.nuvio.tv.core.radar.alerts.SportsAlertSettingsSerializer::class)
    val alerts: com.nuvio.tv.core.radar.alerts.SportsAlertSettings = com.nuvio.tv.core.radar.alerts.SportsAlertSettings(),
    /** Device-local, never sent: an alerts change not yet pushed. A pull must not overwrite it. */
    @SerialName("alerts_dirty") val alertsDirty: Boolean = false,
) {
    val spoiler: ScoreSpoilerSettings
        get() = ScoreSpoilerSettings(shown = scoresShown, delaySeconds = ScoreSpoilerSettings.sanitizeDelay(scoreDelayS))
}

/** The `p_prefs` payload of sync_push_radar. */
fun RadarPrefs.toSyncJson(): kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.buildJsonObject {
    put("featured_event_id", featuredEventId)
    put("opt_in_state", optInState)
    put("promo_dismissed", promoDismissed)
    put("scores_shown", scoresShown)
    put("score_delay_s", ScoreSpoilerSettings.sanitizeDelay(scoreDelayS))
    // Only while dirty: a clean device never overwrites what another device (or the web) stored; the backend keeps
    // the stored value when the key is absent.
    if (alertsDirty) put("alerts", alerts.toJson())
}

/** The one locally-persisted blob (follows + prefs together; fixtures cache is separate). */
@Serializable
data class RadarLocalState(
    val follows: List<RadarFollow> = emptyList(),
    val prefs: RadarPrefs = RadarPrefs(),
    val teams: List<RadarTeamFollow> = emptyList(),
)

/**
 * A followed club.
 *
 * Always carries its own display + matching metadata, because there is no team catalog to
 * resolve an id against — the opposite of [RadarFollow], where a catalog league deliberately
 * leaves those null so the catalog stays the single source of truth.
 */
@Serializable
data class RadarTeamFollow(
    @SerialName("team_id") val teamId: String,
    val name: String = "",
    val sport: String = "",
    val badge: String? = null,
    @SerialName("league_id") val leagueId: String? = null,
    val league: String? = null,
    val keywords: List<String> = emptyList(),
    @SerialName("sort_order") val sortOrder: Int = 0,
)

fun RadarTeam.asFollow(sortOrder: Int): RadarTeamFollow = RadarTeamFollow(
    teamId = id,
    name = name,
    sport = sport.orEmpty(),
    badge = badge,
    leagueId = leagueId,
    league = league,
    keywords = keywords,
    sortOrder = sortOrder,
)

fun RadarTeamFollow.asTeam(): RadarTeam = RadarTeam(
    id = teamId,
    name = name,
    sport = sport.ifBlank { null },
    badge = badge,
    leagueId = leagueId,
    league = league,
    keywords = keywords,
)

// --- Time helpers (no kotlinx-datetime dependency; UTC civil-date math) --------

internal const val DAY_MS: Long = 24 * 60 * 60 * 1000L

/** Sports the TheSportsDB v2 livescore endpoint covers — everything else infers from time. */
val RADAR_LIVESCORE_SPORTS: Set<String> =
    setOf("soccer", "american football", "basketball", "baseball", "ice hockey")

private fun typicalDurationMs(sport: String?): Long {
    val hours = when (sport?.lowercase()) {
        "soccer" -> 2.5
        "basketball" -> 3.0
        "american football" -> 4.0
        "baseball" -> 4.0
        "ice hockey" -> 3.0
        "motorsport" -> 4.0
        "fighting" -> 6.0
        "rugby" -> 2.5
        "australian football" -> 3.0
        "cricket" -> 9.0
        // Day-long tournament sports: "live" most of the day is the honest answer.
        "tennis", "golf", "cycling" -> 10.0
        else -> 3.0
    }
    return (hours * 60 * 60 * 1000).toLong()
}

/**
 * "YYYY-MM-DD" -> epoch ms at 00:00 UTC, or null.
 *
 * B320: allocation-free. `fixture.startEpochMs` is a computed getter hit per fixture by every sort, filter and
 * row render on the Sports hub (Main thread); the old `trim().split("-")` / `split("T")` / `split(":")` built
 * ~10 strings and 3 lists per call, enough churn to OOM a low-RAM TV. Same accepted inputs as before.
 */
internal fun radarDateToEpochMs(date: String?): Long? {
    if (date == null) return null
    var start = 0
    var end = date.length
    while (start < end && date[start].isWhitespace()) start++
    while (end > start && date[end - 1].isWhitespace()) end--
    return radarDateRangeToEpochMs(date, start, end)
}

private fun radarDateRangeToEpochMs(s: String, start: Int, end: Int): Long? {
    val d1 = s.indexOf('-', start).takeIf { it in start until end } ?: return null
    val d2 = s.indexOf('-', d1 + 1).takeIf { it in (d1 + 1) until end } ?: return null
    if (s.indexOf('-', d2 + 1).let { it in (d2 + 1) until end }) return null // exactly 3 parts
    val y = radarParseInt(s, start, d1) ?: return null
    val m = radarParseInt(s, d1 + 1, d2) ?: return null
    val d = radarParseInt(s, d2 + 1, end) ?: return null
    return daysFromCivil(y, m, d) * DAY_MS
}

/** "2026-07-02T14:00:00" or "2026-07-02 14:00:00" (UTC) -> epoch ms, or null. Allocation-free (B320). */
internal fun radarTimestampToEpochMs(ts: String?): Long? {
    if (ts == null) return null
    var start = 0
    var end = ts.length
    while (start < end && ts[start].isWhitespace()) start++
    while (end > start && ts[end - 1].isWhitespace()) end--
    // ' ' and 'T' both separate the date from the time.
    fun isSep(c: Char) = c == 'T' || c == ' '
    var sep = start
    while (sep < end && !isSep(ts[sep])) sep++
    val dayMs = radarDateRangeToEpochMs(ts, start, sep) ?: return null
    if (sep >= end) return dayMs
    var timeStart = sep + 1
    var timeEnd = timeStart
    while (timeEnd < end && !isSep(ts[timeEnd])) timeEnd++
    if (timeEnd > timeStart && ts[timeEnd - 1] == 'Z') timeEnd-- // removeSuffix("Z")
    val c1 = ts.indexOf(':', timeStart).takeIf { it in timeStart until timeEnd } ?: timeEnd
    val c2 = if (c1 < timeEnd) ts.indexOf(':', c1 + 1).takeIf { it in (c1 + 1) until timeEnd } ?: timeEnd else timeEnd
    val h = radarParseInt(ts, timeStart, c1) ?: 0
    val min = if (c1 < timeEnd) radarParseInt(ts, c1 + 1, c2) ?: 0 else 0
    var secEnd = c2
    if (c2 < timeEnd) {
        secEnd = timeEnd
        val dot = ts.indexOf('.', c2 + 1)
        if (dot in (c2 + 1) until timeEnd) secEnd = dot
    }
    val sec = if (c2 < timeEnd) radarParseInt(ts, c2 + 1, secEnd) ?: 0 else 0
    return dayMs + ((h * 60L + min) * 60L + sec) * 1000L
}

/** Int.toIntOrNull over `s[from, to)` without the substring: optional leading sign, then digits only. */
private fun radarParseInt(s: String, from: Int, to: Int): Int? {
    if (from >= to) return null
    var i = from
    var negative = false
    if (s[i] == '-' || s[i] == '+') {
        negative = s[i] == '-'
        i++
        if (i >= to) return null
    }
    var acc = 0L
    while (i < to) {
        val c = s[i]
        if (c !in '0'..'9') return null
        acc = acc * 10 + (c - '0')
        if (acc > Int.MAX_VALUE.toLong() + 1) return null
        i++
    }
    if (negative) acc = -acc
    return if (acc in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) acc.toInt() else null
}

/** Howard Hinnant's days-from-civil: civil UTC date -> days since 1970-01-01. */
private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146097L + doe - 719468L
}

/** TheSportsDB intRound → display label; null for blank/"0" (the provider default). */
fun radarRoundLabel(round: String?): String? = when (round?.trim()) {
    null, "", "0" -> null
    "125" -> "Quarter-final"
    "150" -> "Semi-final"
    "160" -> "Third place"
    "200" -> "Final"
    "500" -> "Play-off"
    else -> "Round ${round.trim()}"
}

private val DAY_LONG_SPORTS = setOf("tennis", "golf", "cycling")
private const val UPCOMING_GRACE_MS = 4L * 60 * 60 * 1000
private const val DATE_ONLY_HOLD_MS = 36L * 60 * 60 * 1000
