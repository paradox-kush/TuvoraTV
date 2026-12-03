package com.nuvio.tv.core.sports.detail.screen

import com.nuvio.tv.core.radar.radarRoundLabel
import com.nuvio.tv.core.sports.detail.BlockType
import com.nuvio.tv.core.sports.detail.GameBlock
import com.nuvio.tv.core.sports.detail.GameDetail
import com.nuvio.tv.core.sports.detail.GameHeader
import com.nuvio.tv.core.sports.detail.GameState
import com.nuvio.tv.core.sports.detail.LiveInfo
import com.nuvio.tv.core.sports.detail.MarketPolicy
import com.nuvio.tv.core.sports.detail.Side
import com.nuvio.tv.core.sports.detail.SideKey
import com.nuvio.tv.core.sports.detail.SourceId
import com.nuvio.tv.core.sports.detail.TimelineKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** One line of the by-period table: a team, its period cells and its total. */
data class TvLineRow(val label: String, val badgeUrl: String?, val cells: List<String>, val total: String?, val leading: Boolean)

/**
 * [currentIndex] is the period being played (highlighted) while live; [totalLabel] is null when the sport's own
 * columns already end in totals (baseball R/H/E).
 */
data class TvLinescore(val columns: List<String>, val rows: List<TvLineRow>, val totalLabel: String?, val currentIndex: Int?)

/** One play line; [tag] is the short name of the side it belongs to, [scoring] marks goals/baskets. */
data class TvPlay(
    val time: String, val text: String, val tag: String?, val side: SideKey?, val scoring: Boolean,
    /** Running score "10–21" after the play, and the period it belongs to (Plays section, Phase A). */
    val score: String? = null, val period: String? = null,
    /** A goal scored on the power play (the feed's own `strength`). */
    val ppg: Boolean = false,
)

/** The newest play, one line, on the left column (never an empty card: null hides it). */
data class TvLastPlay(val time: String, val text: String, val tag: String?, val side: SideKey?, val kind: TimelineKind?)

/** [leader] is the side whose value wins (flipped for lower-is-better rows); null = tie or not comparable. */
data class TvStatLine(val label: String, val home: String, val away: String, val homeFraction: Float?, val leader: SideKey?)

/** Lineups on a pitch (both halves); built only when [LineupPitchPolicy] can place a full XI for at least one side. */
data class TvPitch(val homeFormation: String?, val awayFormation: String?, val home: List<PitchSpot>, val away: List<PitchSpot>)

/** Win-chance chart: the PLOTTED value per point (the leader's chance, [WinChanceSeries]), oldest first, 0..1, at most 120; [reference] is the dashed line (50 % / 1/3). Drawn only with >= 2 points. */
data class TvChart(val values: List<Float>, val reference: Float = 0.5f, val leaderIsAway: Boolean = false, val markers: List<ChartMarker> = emptyList(), val dividers: List<Pair<Float, String>> = emptyList())

data class TvLeader(val category: String, val athlete: String, val value: String, val tag: String?, val side: SideKey?)

/** A compact comparison row; [homeFraction] is the home share (0..1) the bar is drawn from. */
data class TvStat(val label: String, val home: String, val away: String, val homeFraction: Float)

data class TvForm(val home: List<String>, val away: List<String>)

/** Short name (abbreviation) when the source has one, else the full name. */
val Side.tvName: String get() = short?.takeIf { it.isNotBlank() } ?: name

/**
 * What the TV screen shows: a 10-foot, two-pane layout. Left: scoreboard header, situation + win probability,
 * by-period table, source row. Right: top performers, a compact stats comparison (at most [STATS] rows) and the
 * latest plays. Lineups, standings and results tables are never included. Upcoming games swap the live
 * blocks for kickoff, venue and form.
 */
data class TvWinChance(
    val homePercent: Int,
    val awayPercent: Int,
    val drawPercent: Int?,
    val caption: String?,
    val line: String?,
    val staleLabel: String?,
)

/**
 * The game's highlights (S4), as Mobile's "Watch highlights" row. [kind] decides what the button does: a media file plays in
 * the app's player; a YouTube link goes to the YouTube app when one is installed; anything else shows [notice] — the TV
 * never offers a button that silently does nothing.
 */
data class TvHighlights(val url: String, val thumbnail: String?, val kind: HighlightsLinkPolicy.Kind) {
    val notice: String? get() = HighlightsLinkPolicy.tvNotice(kind)

    companion object {
        fun of(block: GameBlock.Highlights?): TvHighlights? {
            val url = block?.url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return TvHighlights(url, block.thumbnail?.takeIf { it.isNotBlank() }, HighlightsLinkPolicy.kind(url))
        }
    }
}

data class GameDetailTvModel(
    val title: String,
    val subtitle: String?,
    val sides: List<Side>,
    val state: GameState,
    /** "LIVE · 3rd 10:12", "FINAL", "POSTPONED"; null for an upcoming game (kickoff is shown instead). */
    val pill: String?,
    val liveLine: String?,
    val isLive: Boolean,
    val situation: String?,
    val homeWinPercent: Int?,
    /** The win-chance card: bar, caption ("via Polymarket") and at most ONE extra line (comeback watch, else a storyline). */
    val winChance: TvWinChance?,
    val linescore: TvLinescore?,
    val leaders: List<TvLeader>,
    val stats: List<TvStat>,
    val form: TvForm?,
    val latestPlays: List<TvPlay>,
    /** Right-column section chips (without OVERVIEW; TV has no lineup parser yet, so no LINEUPS chip). Empty = today's cards. */
    val sections: List<GameSection>,
    val lastPlay: TvLastPlay?,
    /** Plays section rows, newest first (the screen caps them with [PanelFit]). */
    val playRows: List<TvPlay>,
    val statLines: List<TvStatLine>,
    val leadersAll: List<TvLeader>,
    val standings: GameBlock.StandingsTable?,
    val chart: TvChart?,
    /** Phase B: live field strip (football), soccer strip, pitch lineups. */
    val field: GameBlock.Field?,
    val soccer: GameBlock.SoccerStrip?,
    val pitch: TvPitch?,
    /** Phase C: basketball and hockey strips. */
    val basketball: GameBlock.BasketballStrip?,
    val hockey: GameBlock.HockeyStrip?,
    val kickoffLabel: String?,
    val venue: String?,
    val updatedLabel: String?,
    val shownBlocks: Set<BlockType>,
    /** S4: Mobile's "Watch highlights"; null when the feed has none for this game state. */
    val highlights: TvHighlights? = null,
) {
    companion object {
        /** Spec 02: ONE chip "Leaders | Lineups". A game with both shows Leaders; Lineups appears when there are no leaders (soccer). */
        internal fun singleLeadersOrLineups(sections: List<GameSection>): List<GameSection> =
            if (GameSection.LEADERS in sections && GameSection.LINEUPS in sections) sections - GameSection.LINEUPS else sections

        const val PLAYS = 12
        const val STATS = 3
        const val LEADERS = 3
        const val LEADERS_ALL = 4
        const val PLAY_ROWS = 12
        const val STAT_LINES = 8
        const val STALE_AFTER_MS = 20_000L

        /** Home/away/draw whole percents (the market gives all three, ESPN only home) and the card's single extra line. */
        private fun tvWinChance(b: GameBlock.WinProbability, d: GameDetail, sides: List<Side>, nowMs: Long): TvWinChance {
            val home = b.homePercent.roundToInt().coerceIn(0, 100)
            val draw = b.drawPercent?.roundToInt()?.coerceIn(0, 100)?.takeIf { it > 0 }
            val away = (b.awayPercent?.roundToInt() ?: (100 - home - (draw ?: 0))).coerceIn(0, 100)
            val homeTag = sides.getOrNull(0)?.tvName
            val awayTag = sides.getOrNull(1)?.tvName
            val comeback = MarketPolicy.comebackWatch(b.history, home, away, d.state, b.asOfMs)
                ?.let { MarketPolicy.comebackText(it, homeTag, awayTag) }
            val line = comeback ?: MarketPolicy.visibleStorylines(b.storylines, d.state, d.live, d.sport)
                .firstOrNull()?.let { MarketPolicy.storylineText(it, homeTag, awayTag) }
            val credit = b.extrasAttribution?.takeIf { line != null && b.source != SourceId.MARKET }
                ?.let { "storyline " + it.replaceFirstChar { c -> c.lowercase() } }
            return TvWinChance(
                homePercent = home, awayPercent = away, drawPercent = draw,
                caption = listOfNotNull(MarketPolicy.caption(b), credit).joinToString(" · ").ifBlank { null },
                line = line,
                staleLabel = MarketPolicy.staleLabel(b, d.state, nowMs),
            )
        }

        fun from(
            d: GameDetail,
            nowMs: Long,
            zone: ZoneId = ZoneId.systemDefault(),
            locale: Locale = Locale.getDefault(),
        ): GameDetailTvModel {
            val sides = when (val h = d.header) {
                is GameHeader.Teams -> listOf(h.home, h.away)
                is GameHeader.Versus -> listOf(h.a, h.b)
                is GameHeader.Event -> emptyList()
            }
            val title = when (val h = d.header) {
                is GameHeader.Teams -> "${h.home.name} v ${h.away.name}"
                is GameHeader.Versus -> "${h.a.name} v ${h.b.name}"
                is GameHeader.Event -> h.name
            }
            val live = d.state == GameState.LIVE
            val line = liveLine(d.live)
            val situation = (d.block(BlockType.SITUATION) as? GameBlock.Situation)?.text
            val winBlock = d.block(BlockType.WIN_PROBABILITY) as? GameBlock.WinProbability
            val win = winBlock?.homePercent?.toInt()?.coerceIn(0, 100)
            val winChance = winBlock?.let { tvWinChance(it, d, sides, nowMs) }
            val linescore = (d.block(BlockType.LINESCORE) as? GameBlock.Linescore)?.let { linescore(it, sides, live, d.state) }
            val leaders = leaders(d, sides)
            val stats = stats(d)
            val form = (d.block(BlockType.FORM) as? GameBlock.Form)?.let { TvForm(it.home.takeLast(5), it.away.takeLast(5)) }
            val plays = (d.block(BlockType.TIMELINE) as? GameBlock.Timeline)?.items?.takeLast(PLAYS)?.reversed().orEmpty().map {
                TvPlay(
                    time = it.time, text = condensePlay(it.text),
                    tag = when (it.side) { SideKey.HOME -> sides.getOrNull(0)?.tvName; SideKey.AWAY -> sides.getOrNull(1)?.tvName; null -> null },
                    side = it.side,
                    scoring = it.kind == TimelineKind.GOAL || it.kind == TimelineKind.SCORE,
                )
            }
            val field = d.block(BlockType.FIELD) as? GameBlock.Field
            val soccer = d.block(BlockType.SOCCER_STRIP) as? GameBlock.SoccerStrip
            val pitch = (d.block(BlockType.LINEUP) as? GameBlock.Lineup)?.let { l ->
                val home = l.sides.getOrNull(0); val away = l.sides.getOrNull(1)
                val h = home?.let { LineupPitchPolicy.positions(it.formation, it.players) }.orEmpty()
                val a = away?.let { LineupPitchPolicy.positions(it.formation, it.players) }.orEmpty()
                if (h.isEmpty() && a.isEmpty()) null else TvPitch(home?.formation, away?.formation, h, a)
            }
            val sections = singleLeadersOrLineups(GameSectionsPolicy.sections(d).filter { it != GameSection.OVERVIEW && (it != GameSection.LINEUPS || pitch != null) })
            val newest = GameMomentPolicy.newest(d)
            val lastPlay = newest?.let { n ->
                TvLastPlay(n.time, condensePlay(n.text), sideTag(n.side, sides), n.side, n.kind)
            }
            val playRows = GameSectionsPolicy.blocksFor(GameSection.PLAYS, d).firstOrNull().let { b ->
                when (b) {
                    is GameBlock.Plays -> b.items
                    is GameBlock.Timeline -> b.items.reversed() // oldest first in the block
                    else -> emptyList()
                }
            }.take(PLAY_ROWS).map {
                TvPlay(
                    time = it.time, text = condensePlay(it.text), tag = sideTag(it.side, sides), side = it.side,
                    scoring = it.kind == TimelineKind.GOAL || it.kind == TimelineKind.SCORE || it.kind == TimelineKind.PPG, score = it.score, period = it.period,
                    ppg = it.kind == TimelineKind.PPG,
                )
            }
            val statLines = (d.block(BlockType.STATS) as? GameBlock.Stats)?.rows.orEmpty().take(STAT_LINES).map { statLine(it) }
            val chart = winBlock?.let { w -> WinChanceSeries.specOf(w).let { spec -> WinChanceSeries.chart(w.history, spec)?.let { it to spec } } }?.let { (pts, spec) ->
                TvChart(pts, spec.reference, spec.leaderSide == "away", ChartMarkers.markersFor(d, ChartMarkers.TV_MAX_MARKERS), ChartMarkers.dividersFor(d))
            }
            val pill = when (d.state) {
                GameState.LIVE -> if (line != null) "LIVE · ${line.replace(" · ", " ")}" else "LIVE"
                GameState.FINAL -> "FINAL"
                GameState.POSTPONED -> "POSTPONED"
                GameState.UPCOMING -> null
            }
            return GameDetailTvModel(
                title = title,
                subtitle = gameSubtitle(d.leagueName, d.round, d.sport),
                sides = sides, state = d.state, pill = pill,
                liveLine = line ?: (d.header as? GameHeader.Event)?.session,
                isLive = live, situation = if (field != null) null else situation, // the field strip carries the same information
                field = field, soccer = soccer, pitch = pitch,
                basketball = d.block(BlockType.BASKETBALL_STRIP) as? GameBlock.BasketballStrip, hockey = d.block(BlockType.HOCKEY_STRIP) as? GameBlock.HockeyStrip, homeWinPercent = win, winChance = winChance, linescore = linescore,
                leaders = leaders, stats = stats, form = form, latestPlays = plays,
                sections = sections, lastPlay = lastPlay, playRows = playRows, statLines = statLines,
                leadersAll = leaders(d, sides, LEADERS_ALL), standings = d.block(BlockType.STANDINGS_TABLE) as? GameBlock.StandingsTable, chart = chart,
                kickoffLabel = if (d.state == GameState.UPCOMING && d.startsAtMs > 0) kickoff(d.startsAtMs, zone, locale) else null,
                venue = d.venue ?: (d.header as? GameHeader.Event)?.venue,
                updatedLabel = updatedLabel(d, nowMs),
                highlights = TvHighlights.of(d.block(BlockType.HIGHLIGHTS) as? GameBlock.Highlights),
                shownBlocks = buildSet {
                    if (situation != null) add(BlockType.SITUATION)
                    if (win != null) add(BlockType.WIN_PROBABILITY)
                    if (linescore != null) add(BlockType.LINESCORE)
                    if (leaders.isNotEmpty()) add(BlockType.LEADERS)
                    if (stats.isNotEmpty()) add(BlockType.STATS)
                    if (form != null) add(BlockType.FORM)
                    if (plays.isNotEmpty()) add(BlockType.TIMELINE)
                },
            )
        }

        private fun kickoff(ms: Long, zone: ZoneId, locale: Locale): String =
            DateTimeFormatter.ofPattern("EEE d MMM · h:mm a", locale).withZone(zone).format(Instant.ofEpochMilli(ms))

        private fun linescore(b: GameBlock.Linescore, sides: List<Side>, live: Boolean, state: GameState): TvLinescore? {
            if (b.rows.isEmpty() || b.columns.isEmpty()) return null
            val ownTotals = b.columns.takeLast(3) == listOf("R", "H", "E")
            val current = if (live) b.columns.indices.lastOrNull { i -> b.rows.any { r -> r.getOrNull(i)?.isNotBlank() == true } } else null
            val totals = b.rows.mapIndexed { i, r ->
                if (ownTotals) null
                else sides.getOrNull(i)?.score?.takeIf { it.isNotBlank() } ?: r.mapNotNull { it.toIntOrNull() }.takeIf { it.isNotEmpty() }?.sum()?.toString()
            }
            val best = totals.mapNotNull { it?.toIntOrNull() }.maxOrNull()
            val rows = b.rows.mapIndexed { i, r ->
                val side = sides.getOrNull(i)
                TvLineRow(
                    label = side?.tvName.orEmpty(), badgeUrl = side?.badgeUrl, cells = r, total = totals[i],
                    leading = state == GameState.FINAL && best != null && totals[i]?.toIntOrNull() == best && totals.count { it?.toIntOrNull() == best } == 1,
                )
            }
            return TvLinescore(b.columns, rows, if (ownTotals) null else "T", current)
        }

        private val abbreviations = mapOf(
            "goals" to "G", "assists" to "A", "points" to "P", "rebounds" to "REB", "steals" to "STL", "blocks" to "BLK",
            "saves" to "SV", "shots" to "SOG",
        )

        private fun sideTag(s: SideKey?, sides: List<Side>) = when (s) { SideKey.HOME -> sides.getOrNull(0)?.tvName; SideKey.AWAY -> sides.getOrNull(1)?.tvName; null -> null }

        private fun statLine(r: com.nuvio.tv.core.sports.detail.StatRow): TvStatLine {
            val h = number(r.home); val a = number(r.away)
            val homeLeads = h != null && a != null && h != a && ((h > a) != GameDetailUiPolicy.lowerIsBetter(r.label))
            val awayLeads = h != null && a != null && h != a && !homeLeads
            return TvStatLine(
                r.label, r.home + (r.unit ?: ""), r.away + (r.unit ?: ""),
                if (h != null && a != null && h + a > 0) (h / (h + a)).toFloat() else null,
                when { homeLeads -> SideKey.HOME; awayLeads -> SideKey.AWAY; else -> null },
            )
        }

        private fun leaders(d: GameDetail, sides: List<Side>, cap: Int = LEADERS): List<TvLeader> {
            val items = (d.block(BlockType.LEADERS) as? GameBlock.Leaders)?.items.orEmpty().distinctBy { it.category }
            fun tag(s: SideKey?) = when (s) { SideKey.HOME -> sides.getOrNull(0)?.tvName; SideKey.AWAY -> sides.getOrNull(1)?.tvName; null -> null }
            // One player leading several categories is shown once ("Mika Zibanejad · 2 A, 2 P"), not once per category.
            val rows = ArrayList<TvLeader>()
            items.groupBy { it.athlete }.forEach { (athlete, own) ->
                val first = own.first()
                rows += if (own.size == 1) TvLeader(pretty(first.category), athlete, first.value, tag(first.side), first.side)
                else TvLeader(
                    category = "Leader", athlete = athlete,
                    value = own.joinToString(", ") { "${it.value} ${abbreviations[it.category.lowercase()] ?: pretty(it.category)}" },
                    tag = tag(first.side), side = first.side,
                )
            }
            return rows.take(cap)
        }

        /**
         * Keeps a play line to two lines on TV: the scorer and the first assist, dropping the rest of the assist list
         * ("Pavel Dorofeyev Goal (6) Backhand, assists: Mika Zibanejad (12), Alexis Lafreniere (11)" ->
         * "Pavel Dorofeyev Goal (6) Backhand · assist Mika Zibanejad").
         */
        fun condensePlay(text: String): String {
            val i = text.indexOf("assists:", ignoreCase = true).takeIf { it >= 0 } ?: return text
            // Drop the shot type after "Goal (n)" ("Goal (6) Backhand" -> "Goal (6)"): the assist is worth more of the 2 lines.
            val head = text.substring(0, i).trim().trimEnd(',', ' ').replace(Regex("(Goal \\(\\d+\\)).*$"), "$1")
            val first = text.substring(i + "assists:".length).trim().split(Regex("\\s*\\(\\d+\\)\\s*,?|,")).firstOrNull { it.isNotBlank() }?.trim()
            return if (first == null) head else "$head · assist $first"
        }

        private fun pretty(k: String): String =
            k.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace('_', ' ').trim().lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }

        private fun stats(d: GameDetail): List<TvStat> {
            val rows = (d.block(BlockType.STATS) as? GameBlock.Stats)?.rows.orEmpty()
            return rows.mapNotNull { r ->
                val h = number(r.home) ?: return@mapNotNull null
                val a = number(r.away) ?: return@mapNotNull null
                TvStat(r.label, r.home + (r.unit ?: ""), r.away + (r.unit ?: ""), if (h + a > 0) (h / (h + a)).toFloat() else 0.5f)
            }.take(STATS)
        }

        private fun number(s: String): Double? = s.trim().removeSuffix("%").toDoubleOrNull()?.takeIf { it >= 0 }

        private val pauseWords = Regex("halftime|half time|intermission|break|end of", RegexOption.IGNORE_CASE)

        /** "2nd · 0:00" while play runs, the pause name ("Intermission", "Halftime") while it doesn't, else the bare clock/detail. */
        fun liveLine(l: LiveInfo?): String? {
            if (l == null) return null
            val detail = l.detail?.takeIf { it.isNotBlank() }
            if (detail != null && pauseWords.containsMatchIn(detail)) return detail
            val clock = l.clock?.takeIf { it.isNotBlank() }
            val period = l.periodLabel?.takeIf { it.isNotBlank() }
            return when {
                period != null && clock != null -> "$period · $clock"
                clock != null -> clock
                period != null -> period
                else -> detail
            }
        }

        private fun updatedLabel(d: GameDetail, nowMs: Long): String? {
            val at = d.asOf.values.maxOrNull() ?: return null
            val age = nowMs - at
            if (age <= STALE_AFTER_MS) return null
            return if (age < 60_000) "Updated ${age / 1000} s ago" else "Updated ${age / 60_000} min ago"
        }
    }
}

/** "NBA", "FA Cup · Round 3": league plus a round only when the provider gave a real one (UX313: "0" is its default). */
internal fun gameSubtitle(league: String, round: String?, sport: String? = null): String? =
    listOfNotNull(league.takeIf { it.isNotBlank() }, roundText(round, sport)).joinToString(" · ").ifBlank { null }

/**
 * The header's round text. A numeric round counts in weeks for American football ("Week 11") and in rounds elsewhere ("Round 11");
 * the radar's stage codes keep their names ("125" -> "Quarter-final"); a non-numeric round ("Quarterfinal") is shown as the feed wrote it.
 */
internal fun roundText(round: String?, sport: String?): String? {
    val r = round?.trim()
    if (r.isNullOrEmpty() || r == "0") return null
    if (!r.all { it.isDigit() }) return r
    val label = radarRoundLabel(r) ?: return null
    return if (sport?.trim().equals("American Football", ignoreCase = true) && label.startsWith("Round ")) "Week ${label.removePrefix("Round ")}" else label
}
