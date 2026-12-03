package com.nuvio.tv.core.radar

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

class NowShowingGamePolicyTest {
    private val arsenal = RadarFixture(id = "e1", leagueId = "4328", home = "Arsenal", away = "Chelsea", sport = "Soccer",
        event = "Arsenal vs Chelsea", ts = "2026-12-03T20:00:00")
    private val spurs = RadarFixture(id = "e2", leagueId = "4328", home = "Tottenham Hotspur", away = "Liverpool", sport = "Soccer",
        event = "Tottenham Hotspur vs Liverpool", ts = "2026-12-03T20:00:00")
    private val keywords = listOf("premier league", "epl")
    private val slate = listOf(NowShowingGamePolicy.Candidate(arsenal, keywords), NowShowingGamePolicy.Candidate(spurs, keywords))
    private val kickoff = arsenal.startEpochMs!!
    private val min = 60_000L

    private fun programme(title: String, from: Long = kickoff - 15 * min, to: Long = kickoff + 2 * 60 * min, desc: String = "") =
        NowShowingGamePolicy.Programme(title, desc, from, to)

    @Test
    fun guide_programme_aligned_with_one_kickoff_names_that_game() {
        val got = NowShowingGamePolicy.decide("UK Sky Sports Main Event", programme("Live: Arsenal v Chelsea"), slate, kickoff + 30 * min)
        assertEquals("e1", got?.fixture?.id)
        assertEquals(NowShowingGamePolicy.Via.GUIDE, got?.via)
    }

    @Test
    fun competition_only_programme_is_not_confident() {
        assertNull(NowShowingGamePolicy.decide("UK Sky Sports Main Event", programme("Premier League Live"), slate, kickoff + 30 * min))
    }

    @Test
    fun programme_not_airing_now_is_ignored() {
        val earlier = programme("Arsenal v Chelsea", from = kickoff - 26 * 60 * min, to = kickoff - 24 * 60 * min)
        assertNull(NowShowingGamePolicy.decide("Sky Sports Main Event", earlier, slate, kickoff + 30 * min))
    }

    @Test
    fun highlights_programme_is_not_the_live_game() {
        assertNull(NowShowingGamePolicy.decide("Sky Sports", programme("Arsenal v Chelsea Highlights"), slate, kickoff + 30 * min))
    }

    @Test
    fun programme_naming_two_games_is_ambiguous() {
        val whip = programme("Arsenal v Chelsea | Tottenham Hotspur v Liverpool")
        assertNull(NowShowingGamePolicy.decide("Sky Sports", whip, slate, kickoff + 30 * min))
    }

    @Test
    fun event_channel_name_names_a_live_game() {
        val got = NowShowingGamePolicy.decide("EPL 03: Arsenal vs Chelsea", null, slate, kickoff + 10 * min)
        assertEquals("e1", got?.fixture?.id)
        assertEquals(NowShowingGamePolicy.Via.CHANNEL_NAME, got?.via)
    }

    @Test
    fun event_channel_name_is_stale_long_after_kickoff() {
        assertNull(NowShowingGamePolicy.decide("EPL 03: Arsenal vs Chelsea", null, slate, kickoff + 4 * 60 * min))
    }

    @Test
    fun event_channel_name_is_too_early_hours_before_kickoff() {
        assertNull(NowShowingGamePolicy.decide("EPL 03: Arsenal vs Chelsea", null, slate, kickoff - 60 * min))
    }

    @Test
    fun one_team_in_the_channel_name_is_not_enough() {
        assertNull(NowShowingGamePolicy.decide("Arsenal TV", null, slate, kickoff + 10 * min))
    }

    @Test
    fun generic_channel_without_guide_shows_nothing() {
        assertNull(NowShowingGamePolicy.decide("Sky Sports Premier League", null, slate, kickoff + 10 * min))
    }

    @Test
    fun guide_beats_a_conflicting_channel_name() {
        val got = NowShowingGamePolicy.decide("EPL 03: Arsenal vs Chelsea", programme("Tottenham Hotspur v Liverpool"), slate, kickoff + 10 * min)
        assertEquals("e2", got?.fixture?.id)
    }

    @Test
    fun date_only_fixtures_never_match() {
        val golf = RadarFixture(id = "g1", leagueId = "golf", sport = "Golf", event = "Arsenal vs Chelsea", ts = "2026-12-03T00:00:00")
        assertNull(NowShowingGamePolicy.decide("Arsenal vs Chelsea", null, listOf(NowShowingGamePolicy.Candidate(golf)), kickoff))
    }

    @Test
    fun the_same_fixture_listed_twice_is_still_one_game() {
        val doubled = slate + NowShowingGamePolicy.Candidate(arsenal, keywords)
        assertEquals("e1", NowShowingGamePolicy.decide("Sky Sports", programme("Arsenal v Chelsea"), doubled, kickoff + 5 * min)?.fixture?.id)
    }

    @Test
    fun empty_slate_shows_nothing() {
        assertNull(NowShowingGamePolicy.decide("EPL 03: Arsenal vs Chelsea", programme("Arsenal v Chelsea"), emptyList(), kickoff))
    }
}
