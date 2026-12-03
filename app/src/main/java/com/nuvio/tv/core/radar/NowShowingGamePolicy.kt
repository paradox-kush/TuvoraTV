package com.nuvio.tv.core.radar

/**
 * "Which game is this live channel showing right now?" — the reverse of [RadarChannelMatcher] (fixture → channels),
 * for the live player's Game control. Pure: no IO, no clock read; the caller passes the channel's name, the guide's
 * programme airing now, and the Sports slate.
 *
 * Confident only, because a wrong game page is worse than no button:
 *  1. **Guide** — the programme airing now is time-aligned with exactly one kick-off and names it
 *     ([SportsEventMatchEngine.programme] says CONFIRMED). The same evidence that earns a channel "Play" on the game page.
 *  2. **Event channel** — no guide answer, but the channel's own name pairs both sides (or the exact card/race) of exactly
 *     one game that is under way or about to start ("EPL 03: Arsenal v Chelsea"). Name evidence alone is only POSSIBLE
 *     in the matcher, so this tier is held to a tight live window instead.
 *
 * Two different games at the same tier → no answer (a multi-game programme or a whip-around channel).
 */
internal object NowShowingGamePolicy {

    /** A guide programme on the playing channel. */
    data class Programme(val title: String, val description: String, val startMs: Long, val endMs: Long)

    /** One Sports fixture plus its competition's channel-matching keywords. */
    data class Candidate(val fixture: RadarFixture, val keywords: List<String> = emptyList())

    enum class Via { GUIDE, CHANNEL_NAME }

    data class Showing(val fixture: RadarFixture, val via: Via)

    /** Kick-offs this far back can still be on air (extra time, a long cricket session is guide-checked anyway). */
    const val GUIDE_BACK_MS = 5 * 60 * 60_000L
    /** Pre-match shows: a programme may start up to 30 min before kick-off (the engine's own alignment window). */
    const val GUIDE_AHEAD_MS = 45 * 60_000L
    /** Name-only: the game must be under way or within a quarter of an hour of starting. */
    const val NAME_BACK_MS = 3 * 60 * 60_000L
    const val NAME_AHEAD_MS = 15 * 60_000L

    fun decide(channelName: String?, programme: Programme?, slate: List<Candidate>, nowMs: Long): Showing? {
        val inWindow = slate.asSequence()
            .filter { !it.fixture.isDateOnly }
            .mapNotNull { c -> c.fixture.startEpochMs?.let { c to it } }
            .filter { (_, kickoff) -> kickoff >= nowMs - GUIDE_BACK_MS && kickoff <= nowMs + GUIDE_AHEAD_MS }
            .distinctBy { (c, _) -> fixtureKey(c.fixture) }
            .toList()
        if (inWindow.isEmpty()) return null
        val airing = programme?.takeIf { it.startMs <= nowMs && nowMs < it.endMs && it.title.isNotBlank() }

        if (airing != null) {
            val confirmed = inWindow.filter { (c, _) ->
                val p = SportsEventMatchEngine.prepare(c.fixture, c.keywords)
                SportsEventMatchEngine.programme(p, airing.title, airing.description, airing.startMs, airing.endMs)
                    .confidence == MatchConfidence.CONFIRMED
            }
            when (confirmed.size) {
                1 -> return Showing(confirmed.single().first.fixture, Via.GUIDE)
                0 -> Unit
                else -> return null
            }
        }

        val name = channelName?.takeIf { it.isNotBlank() } ?: return null
        val named = inWindow.filter { (c, kickoff) ->
            if (kickoff < nowMs - NAME_BACK_MS || kickoff > nowMs + NAME_AHEAD_MS) return@filter false
            val p = SportsEventMatchEngine.prepare(c.fixture, c.keywords)
            if (!SportsEventMatchEngine.nameMayMatch(p, name)) return@filter false
            val evidence = SportsEventMatchEngine.name(p, name)
            evidence.strength >= IDENTITY_STRENGTH && "card_segment_only" !in evidence.reasons
        }
        return named.singleOrNull()?.let { Showing(it.first.fixture, Via.CHANNEL_NAME) }
    }

    /** Every fixture the Sports feature holds (followed leagues and teams), with its competition's keywords. */
    fun slate(state: RadarUiState): List<Candidate> =
        (state.fixturesByLeague.values.asSequence() + state.fixturesByTeam.values.asSequence()).flatten()
            .map { f -> Candidate(f, f.leagueId?.let(state::leagueById)?.keywords.orEmpty()) }
            .toList()

    /** Both sides / the exact card / the race: the engine's identity tier (competition-only scores 20). */
    private const val IDENTITY_STRENGTH = 60

    private fun fixtureKey(f: RadarFixture): String = f.id ?: "${f.leagueId}|${f.home}|${f.away}|${f.event}|${f.ts}"
}
