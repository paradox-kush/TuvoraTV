package com.nuvio.tv.core.assistant.device

import com.nuvio.tv.core.assistant.api.GuideProgrammeFact
import com.nuvio.tv.core.assistant.api.WatchProgressFact
import com.nuvio.tv.core.assistant.api.WatchedFact
import com.nuvio.tv.core.assistant.internal.device.ArgsResult
import com.nuvio.tv.core.assistant.internal.device.DeviceToolCache
import com.nuvio.tv.core.assistant.internal.device.DeviceToolCatalog
import com.nuvio.tv.core.assistant.internal.device.GuideLookupArgs
import com.nuvio.tv.core.assistant.internal.device.GuideLookupPolicy
import com.nuvio.tv.core.assistant.internal.device.GuideWhen
import com.nuvio.tv.core.assistant.internal.device.LookupWish
import com.nuvio.tv.core.assistant.internal.device.Media
import com.nuvio.tv.core.assistant.internal.device.TitleHit
import com.nuvio.tv.core.assistant.internal.device.TitleIds
import com.nuvio.tv.core.assistant.internal.device.TitleNames
import com.nuvio.tv.core.assistant.internal.device.TitleResolvePolicy
import com.nuvio.tv.core.assistant.internal.device.TitleShaping
import com.nuvio.tv.core.assistant.internal.device.TitleSort
import com.nuvio.tv.core.assistant.internal.device.TitleType
import com.nuvio.tv.core.assistant.internal.device.TitlesAvailabilityArgs
import com.nuvio.tv.core.assistant.internal.device.TitlesDiscoverArgs
import com.nuvio.tv.core.assistant.internal.device.TitlesLookupArgs
import com.nuvio.tv.core.assistant.internal.device.TmdbParse
import com.nuvio.tv.core.assistant.internal.device.TmdbQueries
import com.nuvio.tv.core.assistant.internal.device.WatchHistoryPolicy
import com.nuvio.tv.core.assistant.internal.device.WatchProgressPolicy
import java.time.ZoneOffset
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import kotlin.test.assertIs
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class DeviceToolPoliciesTest {
    private fun <T> ok(r: ArgsResult<T>): ArgsResult.Ok<T> = assertIs<ArgsResult.Ok<T>>(r)

    // ------------------------------------------------------------------ catalog

    @Test
    fun `the catalog offers the six device tools with closed schemas and no server prefix`() {
        assertEquals(
            setOf("titles_discover", "titles_lookup", "titles_availability", "watch_history", "watch_progress", "guide_lookup"),
            DeviceToolCatalog.names)
        DeviceToolCatalog.specs.forEach { spec ->
            assertFalse("${spec.name} must not look like a server tool", spec.name.startsWith("tuvora_"))
            assertEquals("${spec.name} is closed", "false", spec.parameters["additionalProperties"].toString())
            assertTrue(spec.description.isNotBlank())
        }
        assertTrue(DeviceToolCatalog.isDeviceTool("guide_lookup"))
        assertFalse(DeviceToolCatalog.isDeviceTool("tuvora_list_collections"))
    }

    // ------------------------------------------------------------------ args

    @Test
    fun `discover args clamp years and swap a reversed range`() {
        val r = ok(TitlesDiscoverArgs.parse("""{"year_from":2030,"year_to":1700,"limit":99,"max_runtime_min":9000}""", 2026))
        assertEquals(1900, r.args.yearFrom)
        assertEquals(2027, r.args.yearTo)
        assertEquals(TitlesDiscoverArgs.MAX_LIMIT, r.args.limit)
        assertEquals(TitlesDiscoverArgs.MAX_RUNTIME, r.args.maxRuntimeMin)
    }

    @Test
    fun `discover args keep known genres and name what they ignored`() {
        val r = ok(TitlesDiscoverArgs.parse("""{"genres":["Sci-Fi","thriller","telenovela"],"mood":"cosy","type":"films","language":"Korean"}""", 2026))
        assertEquals(listOf("science_fiction", "thriller"), r.args.genres)
        assertEquals(TitleType.MOVIE, r.args.type)
        assertNull(r.args.language)
        assertTrue("mood" in r.ignored)
        assertTrue("genres:telenovela" in r.ignored)
        assertTrue("language" in r.ignored)
    }

    @Test
    fun `discover args that are not an object are invalid`() {
        assertIs<ArgsResult.Invalid>(TitlesDiscoverArgs.parse("[1,2]", 2026))
    }

    @Test
    fun `lookup args accept bare names and drop duplicates`() {
        val r = ok(TitlesLookupArgs.parse("""{"titles":["The Matrix",{"name":"Matrix"},{"name":"Heat","year":"1995","type":"film"}]}"""))
        assertEquals(listOf(LookupWish("The Matrix", null, TitleType.ANY), LookupWish("Heat", 1995, TitleType.MOVIE)), r.args.titles)
    }

    @Test
    fun `lookup without any name is invalid`() {
        assertIs<ArgsResult.Invalid>(TitlesLookupArgs.parse("""{"titles":[{"year":2001}]}"""))
    }

    @Test
    fun `availability takes only device title ids`() {
        val r = ok(TitlesAvailabilityArgs.parse("""{"ids":["m603","tt0133093","tv1396","m603"]}"""))
        assertEquals(listOf("m603", "tv1396"), r.args.ids)
        assertIs<ArgsResult.Invalid>(TitlesAvailabilityArgs.parse("""{"ids":["tt0133093"]}"""))
    }

    @Test
    fun `guide args default to now and clamp hours`() {
        assertEquals(GuideLookupArgs(), ok(GuideLookupArgs.parse("")).args)
        val r = ok(GuideLookupArgs.parse("""{"when":"later","hours":40,"query":"f"}"""))
        assertEquals(GuideWhen.NEXT_HOURS, r.args.whenWanted)
        assertEquals(GuideLookupArgs.MAX_HOURS, r.args.hours)
        assertNull("one letter is no query", r.args.query)
    }

    // ------------------------------------------------------------------ ids, names, queries

    @Test
    fun `title ids round trip and app ids map only from tmdb`() {
        assertEquals("m603", TitleIds.of(Media.MOVIE, 603))
        assertEquals(Media.TV to 1396, TitleIds.parse("tv1396"))
        assertNull(TitleIds.parse("tt0133093"))
        assertEquals("tv1396", TitleIds.fromAppId("tmdb:1396", "series"))
        assertNull(TitleIds.fromAppId("tt0903747", "series"))
    }

    @Test
    fun `names normalise case accents punctuation and a leading article`() {
        assertEquals("matrix", TitleNames.normalise("The Matrix"))
        assertEquals("amelie", TitleNames.normalise("Amélie"))
        assertEquals("fast furious", TitleNames.normalise("Fast & Furious"))
        assertEquals("a", TitleNames.normalise("A"))
    }

    @Test
    fun `any type skips the list that lacks a wanted genre`() {
        val plan = TmdbQueries.plan(TitlesDiscoverArgs(genres = listOf("thriller")))
        assertEquals(listOf(Media.MOVIE), plan.medias)
        assertEquals(listOf("series (no such genre there)"), plan.notApplied)
        assertEquals(listOf(Media.MOVIE, Media.TV), TmdbQueries.plan(TitlesDiscoverArgs(genres = listOf("comedy"))).medias)
    }

    @Test
    fun `discover builds the filters and never asks for unreleased titles`() {
        val args = TitlesDiscoverArgs(
            genres = listOf("science_fiction"), yearFrom = 2020, yearTo = 2030, maxRuntimeMin = 105,
            language = "ko", minRating = 7.0, sort = TitleSort.RATING,
        )
        val d = TmdbQueries.discover(args, Media.MOVIE, "en-US", today = "2026-12-05")
        assertEquals("discover/movie", d.request.path)
        val q = d.request.query
        assertEquals("878", q["with_genres"])
        assertEquals("2020-01-01", q["primary_release_date.gte"])
        assertEquals("2026-12-05", q["primary_release_date.lte"])
        assertEquals("105", q["with_runtime.lte"])
        assertEquals("ko", q["with_original_language"])
        assertEquals("7", q["vote_average.gte"])
        assertEquals("vote_average.desc", q["sort_by"])
        assertEquals("false", q["include_adult"])
        assertEquals(TmdbQueries.RATING_MIN_VOTES.toString(), q["vote_count.gte"])
        assertTrue(d.notApplied.isEmpty())
    }

    @Test
    fun `search queries are percent encoded`() {
        val r = TmdbQueries.search(LookupWish("Amélie & co", null, TitleType.ANY), Media.MOVIE, "en")
        assertEquals("Am%C3%A9lie%20%26%20co", r.query["query"])
    }

    // ------------------------------------------------------------------ parse, resolve, shape

    private fun hit(id: Int, name: String, year: Int?, pop: Double = 10.0, media: Media = Media.MOVIE, rating: Double? = 7.44) =
        TitleHit(media, id, name, null, year, rating, 500, pop, "/p$id.jpg")

    @Test
    fun `a body that does not parse is a failure not an empty list`() {
        assertNull(TmdbParse.results("<html>", Media.MOVIE))
        assertEquals(emptyList<TitleHit>(), TmdbParse.results("""{"results":[]}""", Media.MOVIE))
        val hits = TmdbParse.results("""{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-31","vote_average":8.2,"poster_path":"/x.jpg"}]}""", Media.MOVIE)!!
        assertEquals("m603", hits.single().id)
        assertEquals(1999, hits.single().year)
        assertEquals("https://image.tmdb.org/t/p/w342/x.jpg", hits.single().posterUrl)
    }

    @Test
    fun `services are the subscription ones in the region`() {
        val body = """{"results":{"GB":{"flatrate":[{"provider_name":"Netflix"}],"rent":[{"provider_name":"Apple TV"}],"free":[{"provider_name":"BBC iPlayer"}]}}}"""
        assertEquals(listOf("Netflix", "BBC iPlayer"), TmdbParse.subscriptionServices(body, "gb"))
        assertEquals(emptyList<String>(), TmdbParse.subscriptionServices(body, "US"))
    }

    @Test
    fun `a named title resolves only to the same title`() {
        val wish = LookupWish("The Matrix", 1999, TitleType.ANY)
        val found = TitleResolvePolicy.resolve(wish, listOf(hit(603, "The Matrix", 1999), hit(604, "The Matrix Reloaded", 2003)))
        assertEquals("m603", assertIs<TitleResolvePolicy.Resolution.Found>(found).hit.id)
        assertEquals(TitleResolvePolicy.Resolution.NotFound, TitleResolvePolicy.resolve(LookupWish("Matrix 5", null, TitleType.ANY), listOf(hit(603, "The Matrix", 1999))))
    }

    @Test
    fun `equal matches are ambiguous unless one is clearly the famous one`() {
        val wish = LookupWish("Heat", null, TitleType.ANY)
        assertEquals(TitleResolvePolicy.Resolution.Ambiguous, TitleResolvePolicy.resolve(wish, listOf(hit(1, "Heat", 1995, 20.0), hit(2, "Heat", 1986, 15.0))))
        val famous = TitleResolvePolicy.resolve(wish, listOf(hit(1, "Heat", 1995, 100.0), hit(2, "Heat", 1986, 3.0)))
        assertEquals("m1", assertIs<TitleResolvePolicy.Resolution.Found>(famous).hit.id)
        val byYear = TitleResolvePolicy.resolve(LookupWish("Heat", 1986, TitleType.ANY), listOf(hit(1, "Heat", 1995, 20.0), hit(2, "Heat", 1986, 15.0)))
        assertEquals("m2", assertIs<TitleResolvePolicy.Resolution.Found>(byYear).hit.id)
    }

    @Test
    fun `shaping leaves out shown and watched titles and counts the watched ones`() {
        val hits = listOf(hit(1, "One", 2000), hit(2, "Two", 2001), hit(3, "The Three", 2002), hit(4, "Four", 2003))
        val f = TitleShaping.filter(hits, excludeIds = setOf("m1"), finishedIds = setOf("m2"), finishedNames = setOf("three"), includeWatched = false, limit = 5)
        assertEquals(listOf("m4"), f.kept.map { it.id })
        assertEquals(2, f.leftOutWatched)
        val all = TitleShaping.filter(hits, emptySet(), setOf("m2"), emptySet(), includeWatched = true, limit = 2)
        assertEquals(listOf("m1", "m2"), all.kept.map { it.id })
    }

    @Test
    fun `the model sees id name year type and a rounded rating only`() {
        val o = TitleShaping.titleJson(hit(603, "The Matrix", 1999))
        assertEquals(setOf("id", "name", "year", "type", "rating"), o.keys)
        assertEquals("7.4", o["rating"].toString())
        assertEquals("\"movie\"", o["type"].toString())
    }

    @Test
    fun `criteria name what was applied`() {
        val args = TitlesDiscoverArgs(type = TitleType.MOVIE, genres = listOf("thriller", "science_fiction"), yearFrom = 2010, yearTo = 2019, maxRuntimeMin = 105)
        assertEquals(
            listOf("Thriller", "Films", "2010s", "Under 1h 45m", "Not watched yet"),
            TitleShaping.criteria(args, notApplied = listOf("science_fiction for films")))
    }

    // ------------------------------------------------------------------ watch data

    private fun progress(id: String, name: String, type: String = "movie", at: Long, finished: Boolean = false, season: Int? = null, episode: Int? = null, percent: Int = 40) =
        WatchProgressFact(id, type, name, "https://img/$id", season, episode, percent, finished, at)

    @Test
    fun `history shares title database titles only newest first one row per title`() {
        val p = listOf(
            progress("tt1", "Film A", at = 100, finished = true),
            progress("tmdb:2", "Show B", type = "series", at = 300, season = 1, episode = 2),
            progress("tmdb:2", "Show B", type = "series", at = 200, season = 1, episode = 1),
            progress("iptv:acc:live:9", "BBC One", type = "tv", at = 400),
            progress("file:/x.mkv", "x.mkv", at = 500),
        )
        val w = listOf(WatchedFact("tt3", "movie", "Film C", null, 2001, null, null, 250))
        val recent = WatchHistoryPolicy.recent(p, w, limit = 10)
        assertEquals(listOf("tmdb:2", "tt3", "tt1"), recent.map { it.id })
        assertTrue(recent.first().watching)
        assertFalse(recent.last().watching)
        assertEquals(2001, recent[1].year)
    }

    @Test
    fun `seen ids and names cover finished films marks and started series`() {
        val p = listOf(progress("tmdb:5", "Half Film", at = 1), progress("tmdb:6", "Show", type = "series", at = 2))
        val w = listOf(WatchedFact("tmdb:7", "movie", "The Done Film", null, null, null, null, 3))
        assertEquals(setOf("tv6", "m7"), WatchHistoryPolicy.seenIds(p, w))
        assertEquals(setOf("show", "done film"), WatchHistoryPolicy.seenNames(p, w))
    }

    @Test
    fun `progress is found by name and the newest row wins`() {
        val p = listOf(
            progress("tt9", "Severance", type = "series", at = 1, season = 1, episode = 9),
            progress("tt9", "Severance", type = "series", at = 5, season = 2, episode = 4, percent = 30),
            progress("tt8", "Seven", at = 2),
        )
        val found = assertIs<WatchProgressPolicy.Match.Found>(WatchProgressPolicy.find("severance", p))
        assertEquals(2, found.fact.season)
        assertEquals(4, found.fact.episode)
        val answer = WatchProgressPolicy.answer(found.fact, 10)
        assertEquals(6, answer.episodesLeft)
        assertEquals(WatchProgressPolicy.Match.NotFound, WatchProgressPolicy.find("Lost", p))
    }

    @Test
    fun `a partial name that fits several titles names them`() {
        val p = listOf(progress("a", "Star Trek", at = 1), progress("b", "Star Wars", at = 2))
        assertEquals(WatchProgressPolicy.Match.Several(listOf("Star Wars", "Star Trek")), WatchProgressPolicy.find("star", p))
    }

    @Test
    fun `an episode count smaller than the episode reached is dropped not trusted`() {
        val f = progress("tt9", "Show", type = "series", at = 1, season = 1, episode = 12)
        assertNull(WatchProgressPolicy.answer(f, 10).episodesInSeason)
    }

    // ------------------------------------------------------------------ guide

    private val utc = ZoneOffset.UTC
    // 2026-12-05 20:30 UTC
    private val now = 1_796_502_600_000L
    private val hour = 3_600_000L

    @Test
    fun `tonight runs from now until one in the morning`() {
        val w = GuideLookupPolicy.window(GuideLookupArgs(GuideWhen.TONIGHT), now, utc)
        assertEquals(now, w.first)
        assertEquals("01:00", GuideLookupPolicy.clock(w.last, utc))
        assertEquals(now + 4 * hour + 30 * 60_000L, w.last)
    }

    @Test
    fun `tonight asked in the afternoon starts at six`() {
        val afternoon = now - 6 * hour // 14:30
        val w = GuideLookupPolicy.window(GuideLookupArgs(GuideWhen.TONIGHT), afternoon, utc)
        assertEquals("18:00", GuideLookupPolicy.clock(w.first, utc))
    }

    @Test
    fun `now keeps what is on and what follows per channel`() {
        val programmes = listOf(
            GuideProgrammeFact("BBC One", "News", now - hour, now + 10 * 60_000L),
            GuideProgrammeFact("BBC One", "Film", now + 10 * 60_000L, now + 2 * hour),
            GuideProgrammeFact("BBC One", "Late", now + 2 * hour, now + 3 * hour),
            GuideProgrammeFact("ITV", "Quiz", now - 10 * 60_000L, now + 20 * 60_000L),
        )
        val slots = GuideLookupPolicy.shape(programmes, GuideLookupArgs(), now, utc)
        assertEquals(listOf("News", "Quiz", "Film"), slots.map { it.title })
        assertEquals(listOf(true, true, false), slots.map { it.now })
        assertEquals("19:30", slots.first().start)
        assertTrue(slots.all { it.id.startsWith("p") && "BBC" !in it.id })
        assertEquals("ids are stable", slots.first().id, GuideLookupPolicy.idOf(programmes.first()))
    }

    // ------------------------------------------------------------------ cache

    @Test
    fun `the cache expires after a day and drops the oldest entry`() {
        val cache = DeviceToolCache(ttlMs = 1000, maxEntries = 2)
        cache.put("a", "A", 0)
        assertEquals("A", cache.get("a", 999))
        assertNull(cache.get("a", 1000))
        cache.put("a", "A", 0); cache.put("b", "B", 0); cache.put("c", "C", 0)
        assertNull(cache.get("a", 1))
        assertEquals(2, cache.size)
        assertEquals("p?a=1&b=2", DeviceToolCache.keyOf("p", mapOf("b" to "2", "a" to "1")))
    }
}
