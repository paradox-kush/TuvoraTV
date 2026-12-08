package com.nuvio.tv.core.assistant.device

import com.nuvio.tv.core.assistant.api.AssistantDeviceDataPort
import com.nuvio.tv.core.assistant.api.GuideEmptyCause
import com.nuvio.tv.core.assistant.api.GuideProgrammeFact
import com.nuvio.tv.core.assistant.api.GuideRead
import com.nuvio.tv.core.assistant.api.WatchProgressFact
import com.nuvio.tv.core.assistant.api.WatchedFact
import com.nuvio.tv.core.assistant.api.HandedOutKind
import com.nuvio.tv.core.assistant.internal.device.DeviceToolOutcome
import com.nuvio.tv.core.assistant.internal.device.DeviceToolRunner
import com.nuvio.tv.core.assistant.internal.device.WatchSharing
import com.nuvio.tv.core.assistant.internal.device.WatchSharingPolicy
import kotlinx.coroutines.test.runTest
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import kotlin.test.assertIs
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class DeviceToolRunnerTest {
    private class FakeData : FakeDataBase()

    private open class FakeDataBase : AssistantDeviceDataPort {
        val bodies = mutableMapOf<String, String>()
        val asked = mutableListOf<Pair<String, Map<String, String>>>()
        var down = false
        var progress = listOf<WatchProgressFact>()
        var watched = listOf<WatchedFact>()
        var guide: GuideRead = GuideRead.Nothing(GuideEmptyCause.NO_GUIDE)

        override suspend fun titleDatabase(path: String, query: Map<String, String>): String {
            asked += path to query
            if (down) error("offline")
            return bodies[path] ?: bodies.entries.firstOrNull { path.startsWith(it.key) }?.value ?: """{"results":[]}"""
        }
        override fun titleLanguage() = "en-US"
        override suspend fun watchProgress(): List<WatchProgressFact> = progress
        override suspend fun watched(): List<WatchedFact> = watched
        override suspend fun guide(query: String?, fromMs: Long, toMs: Long, limit: Int) = guide
    }

    private val now = 1_796_502_600_000L // 2026-12-05 20:30 UTC

    private fun runner(data: FakeDataBase, region: String? = "GB") = DeviceToolRunner(
        data = data, nowMs = { now }, zone = { ZoneOffset.UTC }, currentYear = { 2026 }, today = { "2026-12-05" }, region = { region },
    )

    private fun facts(o: DeviceToolOutcome): JsonObject =
        Json.parseToJsonElement(assertIs<DeviceToolOutcome.Done>(o).modelOutput) as JsonObject

    private val matrix = """{"results":[{"id":603,"title":"The Matrix","release_date":"1999-03-31","vote_average":8.2,"popularity":80,"poster_path":"/m.jpg"},
        {"id":604,"title":"The Matrix Reloaded","release_date":"2003-05-15","vote_average":7.0,"popularity":40}]}"""

    @Test
    fun `discover hands out the ids it returns and leaves out what this profile finished`() = runTest {
        val data = FakeData()
        data.bodies["discover/movie"] = matrix
        data.watched = listOf(WatchedFact("tmdb:604", "movie", "The Matrix Reloaded", null, 2003, null, null, 1))
        val out = runner(data).run("titles_discover", """{"type":"movie","genres":["science_fiction"]}""", WatchSharing.SHARED)
        val done = assertIs<DeviceToolOutcome.Done>(out)
        assertEquals(mapOf(HandedOutKind.TITLE to setOf("m603")), done.handedOut)
        val f = facts(out)
        assertEquals(1, (f["titles"] as JsonArray).size)
        assertEquals("1", f["left_out_watched"].toString())
        assertEquals("https://image.tmdb.org/t/p/w342/m.jpg", done.titles["m603"]?.posterUrl)
        assertFalse("art never goes to the model", "poster" in done.modelOutput)
    }

    @Test
    fun `an unreachable title database ends the turn with T8 instead of an empty list`() = runTest {
        val data = FakeData().apply { down = true }
        assertEquals(DeviceToolOutcome.TitleDatabaseDown, runner(data).run("titles_discover", "{}", WatchSharing.SHARED))
        assertEquals(DeviceToolOutcome.TitleDatabaseDown, runner(data).run("titles_lookup", """{"titles":["Heat"]}""", WatchSharing.SHARED))
    }

    @Test
    fun `lookup resolves names and lists the ones it could not`() = runTest {
        val data = FakeData()
        data.bodies["search/movie"] = matrix
        val out = runner(data).run("titles_lookup", """{"titles":[{"name":"The Matrix","year":1999,"type":"movie"},{"name":"Nope Film","type":"movie"}]}""", WatchSharing.SHARED)
        val f = facts(out)
        assertEquals("\"m603\"", ((f["titles"] as JsonArray)[0] as JsonObject)["id"].toString())
        assertEquals("[\"Nope Film\"]", f["unresolved"].toString())
    }

    @Test
    fun `the same request is asked of the title database once a day`() = runTest {
        val data = FakeData()
        data.bodies["discover/movie"] = matrix
        val r = runner(data)
        r.run("titles_discover", """{"type":"movie"}""", WatchSharing.SHARED)
        r.run("titles_discover", """{"type":"movie"}""", WatchSharing.SHARED)
        assertEquals(1, data.asked.size)
    }

    @Test
    fun `availability needs a country and returns at most three services`() = runTest {
        val data = FakeData()
        data.bodies["movie/603/watch/providers"] = """{"results":{"GB":{"flatrate":[{"provider_name":"A"},{"provider_name":"B"},{"provider_name":"C"},{"provider_name":"D"}]}}}"""
        val f = facts(runner(data).run("titles_availability", """{"ids":["m603"]}""", WatchSharing.SHARED))
        assertEquals("\"GB\"", f["country"].toString())
        assertEquals("[\"A\",\"B\",\"C\"]", ((f["titles"] as JsonArray)[0] as JsonObject)["services"].toString())
        val none = facts(runner(data, region = null).run("titles_availability", """{"ids":["m603"]}""", WatchSharing.SHARED))
        assertEquals("no_country", none["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a connected account with the notice runs history with no consent outcome`() = runTest {
        val data = FakeData()
        data.progress = listOf(WatchProgressFact("tt1", "movie", "Film", null, null, null, 50, false, 10))
        val sharing = WatchSharingPolicy.sharing(noticeVersion = WatchSharingPolicy.NOTICE_VERSION, settingOn = true)
        val out = assertIs<DeviceToolOutcome.Done>(runner(data).run("watch_history", "{}", sharing))
        assertTrue("Film" in out.modelOutput)
    }

    @Test
    fun `with sharing off history and progress say so and read nothing`() = runTest {
        val data = object : FakeDataBase() {
            override suspend fun watchProgress(): List<WatchProgressFact> = error("must not be read")
            override suspend fun watched(): List<WatchedFact> = error("must not be read")
        }
        for (tool in listOf("watch_history", "watch_progress")) {
            val out = assertIs<DeviceToolOutcome.Done>(runner(data).run(tool, """{"title":"Heat"}""", WatchSharing.OFF))
            assertEquals(tool, DeviceToolRunner.SHARING_OFF, facts(out)["error"]?.jsonPrimitive?.content)
            assertTrue(tool, "Assistant settings" in out.modelOutput)
            assertTrue(tool, out.handedOut.isEmpty())
        }
    }

    @Test
    fun `with sharing off discover keeps watched titles and says why`() = runTest {
        val data = object : FakeDataBase() {
            override suspend fun watched(): List<WatchedFact> = error("must not be read")
        }
        data.bodies["discover/movie"] = matrix
        val f = facts(runner(data).run("titles_discover", """{"type":"movie"}""", WatchSharing.OFF))
        assertEquals(2, (f["titles"] as JsonArray).size)
        assertTrue(DeviceToolRunner.NOT_WATCHED_OFF in f["not_applied"].toString())
        assertFalse("Not watched yet" in f["criteria"].toString())
    }

    @Test
    fun `sharing is on after the notice unless the setting is off`() {
        assertEquals(WatchSharing.SHARED, WatchSharingPolicy.sharing(WatchSharingPolicy.NOTICE_VERSION, settingOn = true))
        assertEquals(WatchSharing.OFF, WatchSharingPolicy.sharing(WatchSharingPolicy.NOTICE_VERSION, settingOn = false))
        assertEquals(WatchSharing.NO_NOTICE, WatchSharingPolicy.sharing(null, settingOn = true))
        assertTrue(WatchSharingPolicy.needsBanner(connected = true, noticeVersion = null))
        assertFalse(WatchSharingPolicy.needsBanner(connected = true, noticeVersion = WatchSharingPolicy.NOTICE_VERSION))
        assertFalse(WatchSharingPolicy.needsBanner(connected = false, noticeVersion = null))
    }

    @Test
    fun `shared watch history sends titles and states only`() = runTest {
        val data = FakeData()
        data.progress = listOf(WatchProgressFact("tt1", "movie", "Film", "https://img/1", null, null, 50, false, 1_700_000_000_000))
        val out = assertIs<DeviceToolOutcome.Done>(runner(data).run("watch_history", "{}", WatchSharing.SHARED))
        val row = ((facts(out)["titles"] as JsonArray)[0] as JsonObject)
        assertEquals(setOf("id", "name", "type", "state"), row.keys)
        assertEquals(mapOf(HandedOutKind.TITLE to setOf("tt1")), out.handedOut)
        assertFalse("no dates", "1700000000000" in out.modelOutput)
    }

    @Test
    fun `progress counts the episodes left from the season`() = runTest {
        val data = FakeData()
        data.progress = listOf(WatchProgressFact("tmdb:95396", "series", "Severance", null, 2, 4, 30, false, 5))
        data.bodies["tv/95396/season/2"] = """{"episodes":[{},{},{},{},{},{},{},{},{},{}]}"""
        val out = assertIs<DeviceToolOutcome.Done>(runner(data).run("watch_progress", """{"title":"severance"}""", WatchSharing.SHARED))
        val f = facts(out)
        assertEquals("6", f["episodes_left"].toString())
        assertEquals("30", f["episode_percent"].toString())
        assertEquals(mapOf(HandedOutKind.PROGRESS to setOf("tmdb:95396")), out.handedOut)
        assertEquals(10, out.progress["tmdb:95396"]?.episodesInSeason)
    }

    @Test
    fun `progress for an unknown title says not found`() = runTest {
        val f = facts(runner(FakeData()).run("watch_progress", """{"title":"Lost"}""", WatchSharing.SHARED))
        assertEquals("false", f["found"].toString())
    }

    @Test
    fun `the guide hands out programme ids and names why it is empty`() = runTest {
        val data = FakeData()
        data.guide = GuideRead.Ok(listOf(GuideProgrammeFact("BBC One", "News", now - 600_000, now + 600_000)))
        val out = assertIs<DeviceToolOutcome.Done>(runner(data).run("guide_lookup", "{}", WatchSharing.SHARED))
        val id = out.programmes.keys.single()
        assertEquals(mapOf(HandedOutKind.PROGRAMME to setOf(id)), out.handedOut)
        assertEquals("true", ((facts(out)["programmes"] as JsonArray)[0] as JsonObject)["now"].toString())
        data.guide = GuideRead.Nothing(GuideEmptyCause.NO_FAVOURITE_CHANNELS)
        assertEquals("\"no_favourite_channels\"", facts(runner(data).run("guide_lookup", "{}", WatchSharing.SHARED))["cause"].toString())
        data.guide = GuideRead.Failed
        assertEquals("unavailable", facts(runner(data).run("guide_lookup", "{}", WatchSharing.SHARED))["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `bad arguments come back to the model as an error it can fix`() = runTest {
        val out = assertIs<DeviceToolOutcome.Done>(runner(FakeData()).run("titles_lookup", """{"titles":[]}""", WatchSharing.SHARED))
        assertNull(out.facts)
        assertEquals("invalid_arguments", facts(out)["error"]?.jsonPrimitive?.content)
    }
}
