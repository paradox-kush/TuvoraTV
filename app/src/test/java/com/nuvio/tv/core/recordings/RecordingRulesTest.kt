package com.nuvio.tv.core.recordings

import com.nuvio.tv.core.recordings.api.ArmKind
import com.nuvio.tv.core.recordings.api.KeywordRule
import com.nuvio.tv.core.recordings.api.ListingInfo
import com.nuvio.tv.core.recordings.api.RecordingAlarms
import com.nuvio.tv.core.recordings.api.RecordingCapabilities
import com.nuvio.tv.core.recordings.api.RecordingChannel
import com.nuvio.tv.core.recordings.api.RecordingFiles
import com.nuvio.tv.core.recordings.api.RecordingRuleGuide
import com.nuvio.tv.core.recordings.api.RecordingSaver
import com.nuvio.tv.core.recordings.api.RepeatCadence
import com.nuvio.tv.core.recordings.api.RepeatingRule
import com.nuvio.tv.core.recordings.api.RuleEvaluation
import com.nuvio.tv.core.recordings.api.RuleGuideHit
import com.nuvio.tv.core.recordings.api.SaveOutcome
import com.nuvio.tv.core.recordings.api.SaveRequest
import com.nuvio.tv.core.recordings.internal.RecordingRuleIds
import com.nuvio.tv.core.recordings.internal.RecordingRulesRunner
import com.nuvio.tv.core.recordings.internal.RecordingsCodec
import com.nuvio.tv.core.recordings.internal.RecordingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

private class RuleAlarms : RecordingAlarms {
    val armed = LinkedHashMap<String, Long>()
    override fun arm(scheduleId: String, atMs: Long): ArmKind { armed[scheduleId] = atMs; return ArmKind.EXACT }
    override fun disarm(scheduleId: String) { armed.remove(scheduleId) }
    override fun exactAllowed() = true
}

private class RuleFiles : RecordingFiles {
    val texts = HashMap<String, String>()
    override suspend fun read(name: String) = texts[name]
    override suspend fun write(name: String, text: String) { texts[name] = text }
    override suspend fun keepAside(name: String) { texts.remove(name) }
    override fun pathFor(fileName: String) = "/rec/$fileName"
    override fun freeBytes() = 100L * 1024 * 1024 * 1024
    override fun sizeOf(path: String) = 0L
    override suspend fun delete(path: String) {}
    override suspend fun rename(from: String, to: String) = false
}

private object NoSaver : RecordingSaver {
    override suspend fun save(req: SaveRequest, progress: (Long) -> Unit): SaveOutcome = error("rules never save")
}

/** The stored guide, counting every read so a test can prove when evaluation happened (and that it did not). */
private class FakeGuide : RecordingRuleGuide {
    val generation = MutableStateFlow(0L)
    override val changes: Flow<Any> = generation
    var hits: List<RuleGuideHit> = emptyList()
    var listings: Map<String, List<ListingInfo>> = emptyMap()
    val channels = HashMap<String, RecordingChannel>()
    var failing = false
    var reads = 0

    override suspend fun listings(channelKey: String, fromMs: Long, toMs: Long): List<ListingInfo> {
        reads++
        if (failing) error("store locked")
        return listings[channelKey].orEmpty().filter { it.endMs > fromMs && it.startMs < toMs }
    }

    override suspend fun search(tokens: List<String>, fromMs: Long, toMs: Long, limit: Int): List<RuleGuideHit> {
        reads++
        if (failing) error("store locked")
        return hits.filter { h -> tokens.all { h.listing.title.lowercase().contains(it) } }.take(limit)
    }

    override suspend fun channel(channelKey: String): RecordingChannel? = channels[channelKey]
}

private class RulesRig(capabilities: RecordingCapabilities = RecordingCapabilities.ANDROID) {
    val files = RuleFiles()
    val alarms = RuleAlarms()
    var wall = NOW
    val repo = RecordingsRepository(files, alarms, NoSaver, capabilities, clock = { wall })
    val guide = FakeGuide()
    val runner = RecordingRulesRunner(repo, guide, FixedOffsetCalendar(), clock = { wall })

    fun saved() = RecordingsCodec.decode(files.texts["recordings.json"])!!
}

private fun keywordRule(keyword: String = "news", onlyNew: Boolean = false) =
    KeywordRule(id = RecordingRuleIds.keyword(keyword, emptyList()), keyword = keyword, onlyNew = onlyNew)

private fun hit(key: String, title: String, start: Long) = RuleGuideHit(key, ListingInfo(title, null, start, start + HOUR))

class RecordingRulesTest {

    // ---- evaluation is event-driven -------------------------------------------------------------

    @Test
    fun `with no rules a guide change reads nothing`() = runTest {
        val rig = RulesRig()
        // On the test's own scope, not backgroundScope: advanceUntilIdle() only drives foreground work.
        val listening = rig.runner.start(this)
        advanceUntilIdle()
        rig.guide.generation.value = 1
        advanceUntilIdle()
        assertEquals(0, rig.guide.reads)
        listening.cancel()
    }

    @Test
    fun `a keyword rule schedules matching airings when the guide changes and only then`() = runTest {
        val rig = RulesRig()
        rig.guide.channels["ch1"] = channel("ch1")
        rig.guide.channels["ch2"] = channel("ch2")
        rig.repo.saveRule(keywordRule())
        // On the test's own scope, not backgroundScope: advanceUntilIdle() only drives foreground work.
        val listening = rig.runner.start(this)
        advanceUntilIdle()
        assertEquals("the start evaluates once (the current guide)", 1, rig.guide.reads)
        assertTrue("nothing in the guide yet", rig.repo.state.value.schedules.isEmpty())

        rig.guide.hits = listOf(hit("ch1", "Evening News", NOW + HOUR), hit("ch2", "News Review", NOW + 2 * HOUR), hit("ch1", "Newsnight", NOW + 3 * HOUR))
        advanceTimeBy(3 * DAY)
        assertEquals("no timer: days pass and nothing is read until the guide changes", 1, rig.guide.reads)

        rig.guide.generation.value = 1
        advanceUntilIdle()
        assertEquals("one search for one keyword rule", 2, rig.guide.reads)
        val titles = rig.repo.state.value.schedules.map { it.title }
        assertEquals(listOf("Evening News", "News Review"), titles)
        assertTrue(rig.repo.state.value.schedules.all { it.seriesRuleId == keywordRule().id })
        assertEquals(2, rig.alarms.armed.size)
        assertTrue("evaluated", rig.runner.results.value[keywordRule().id] is RuleEvaluation.Scheduled)

        rig.guide.generation.value = 2
        advanceUntilIdle()
        assertEquals("the same guide again adds nothing", 2, rig.repo.state.value.schedules.size)
        listening.cancel()
    }

    @Test
    fun `a guide that cannot be read is reported on the rule never as nothing found`() = runTest {
        val rig = RulesRig()
        rig.repo.saveRule(keywordRule())
        rig.guide.failing = true
        rig.runner.evaluateAll()
        assertEquals(RuleEvaluation.GuideUnreadable, rig.runner.results.value[keywordRule().id])
        assertTrue(rig.repo.state.value.schedules.isEmpty())
    }

    @Test
    fun `a keyword hit on a channel that cannot be recorded from here is left out`() = runTest {
        val rig = RulesRig()
        rig.repo.saveRule(keywordRule())
        rig.guide.hits = listOf(hit("gone", "News", NOW + HOUR))
        rig.runner.evaluateAll()
        assertTrue(rig.repo.state.value.schedules.isEmpty())
        assertEquals(RuleEvaluation.Scheduled(0), rig.runner.results.value[keywordRule().id])
    }

    // ---- repeating ------------------------------------------------------------------------------

    @Test
    fun `a repeating rule schedules its slots named from the guide`() = runTest {
        val rig = RulesRig()
        val ch = channel("ch1")
        val rule = RepeatingRule(
            id = RecordingRuleIds.repeating("ch1", RepeatCadence.DAILY, 0, 22 * 60), channel = ch, cadence = RepeatCadence.DAILY,
            startMinute = 22 * 60, durationMinutes = 30, label = "Late news",
        )
        val tonight = FixedOffsetCalendar().instantOf(20763, 22 * 60)
        rig.guide.listings = mapOf("ch1" to listOf(ListingInfo("Newsnight", null, tonight, tonight + 30 * MIN)))
        rig.repo.saveRule(rule)
        rig.runner.evaluate(rule.id)
        val s = rig.repo.state.value.schedules.sortedBy { it.programmeStartMs }
        assertEquals(7, s.size)
        assertEquals("Newsnight", s.first().title)
        assertEquals("no guide entry: the rule's label", "Late news", s[1].title)
        assertEquals(30 * MIN, s.first().programmeEndMs - s.first().programmeStartMs)
    }

    // ---- skip -----------------------------------------------------------------------------------

    @Test
    fun `a skipped airing is removed and does not come back on the next guide change`() = runTest {
        val rig = RulesRig()
        rig.guide.channels["ch1"] = channel("ch1")
        rig.guide.hits = listOf(hit("ch1", "News", NOW + HOUR), hit("ch1", "News", NOW + 3 * HOUR))
        rig.repo.saveRule(keywordRule())
        rig.runner.evaluateAll()
        val first = rig.repo.state.value.schedules.minBy { it.programmeStartMs }
        rig.repo.skip(first.id)
        assertEquals(listOf(NOW + 3 * HOUR), rig.repo.state.value.schedules.map { it.programmeStartMs })
        assertFalse(rig.alarms.armed.containsKey(first.id))
        rig.runner.evaluateAll()
        assertEquals("the skip is remembered", 1, rig.repo.state.value.schedules.size)
        val persisted = rig.saved().ruleValues.single()
        assertEquals(listOf(RecordingRuleIds.occurrence("ch1", NOW + HOUR)), persisted.skipped)
    }

    @Test
    fun `skipping a series airing is remembered on the series rule`() = runTest {
        val rig = RulesRig()
        val listings = listOf(ListingInfo("Show", null, NOW + HOUR, NOW + 2 * HOUR, "S01E01"), ListingInfo("Show", null, NOW + DAY, NOW + DAY + HOUR, "S01E02"))
        rig.repo.addSeriesRule(channel("ch1"), "Show", 0, listings, NOW)
        val ruleId = rig.repo.state.value.series.single().id
        val first = rig.repo.state.value.schedules.minBy { it.programmeStartMs }
        rig.repo.skip(first.id)
        assertTrue("a guide refresh does not bring it back", rig.repo.expandSeries(ruleId, listings, NOW).isEmpty())
        assertEquals(1, rig.repo.state.value.schedules.size)
        // Recording the series again keeps the skip.
        rig.repo.addSeriesRule(channel("ch1"), "Show", 0, listings, NOW)
        assertEquals(1, rig.repo.state.value.schedules.size)
    }

    @Test
    fun `a one-off recording is just cancelled by skip`() = runTest {
        val rig = RulesRig()
        rig.repo.scheduleProgramme(channel("ch1"), "Film", null, null, NOW + HOUR, NOW + 3 * HOUR, NOW)
        rig.repo.skip(rig.repo.state.value.schedules.single().id)
        assertTrue(rig.repo.state.value.schedules.isEmpty())
    }

    // ---- series new only ------------------------------------------------------------------------

    @Test
    fun `a new-only series leaves repeats alone`() = runTest {
        val rig = RulesRig()
        val listings = listOf(ListingInfo("Show", null, NOW + HOUR, NOW + 2 * HOUR), ListingInfo("Show (R)", "Repeat.", NOW + DAY, NOW + DAY + HOUR))
        val created = rig.repo.addSeriesRule(channel("ch1"), "Show", 0, listings, NOW, onlyNew = true)
        assertEquals(listOf(NOW + HOUR), created.map { it.programmeStartMs })
        assertTrue(rig.saved().seriesValues.single().onlyNew)
    }

    // ---- removing, saving -------------------------------------------------------------------------

    @Test
    fun `removing a keyword rule drops it and its waiting airings`() = runTest {
        val rig = RulesRig()
        rig.guide.channels["ch1"] = channel("ch1")
        rig.guide.hits = listOf(hit("ch1", "News", NOW + HOUR))
        rig.repo.saveRule(keywordRule())
        rig.runner.evaluateAll()
        assertEquals(1, rig.repo.state.value.schedules.size)
        rig.repo.removeSeriesRule(keywordRule().id)
        assertTrue(rig.repo.state.value.rules.isEmpty())
        assertTrue(rig.repo.state.value.schedules.isEmpty())
        assertTrue(rig.alarms.armed.isEmpty())
        assertTrue(rig.saved().ruleValues.isEmpty())
    }

    @Test
    fun `saving a rule again keeps the skips of the one it replaces`() = runTest {
        val rig = RulesRig()
        val occurrence = RecordingRuleIds.occurrence("ch1", NOW + HOUR)
        rig.repo.saveRule(keywordRule().copy(skipped = listOf(occurrence)))
        rig.repo.saveRule(keywordRule(onlyNew = true))
        val r = rig.repo.state.value.rules.single() as KeywordRule
        assertTrue(r.onlyNew)
        assertEquals(listOf(occurrence), r.skipped)
    }

    @Test
    fun `apply for a rule that is gone schedules nothing`() = runTest {
        val rig = RulesRig()
        assertTrue(rig.repo.applyRule("keyword:gone:*", emptyList(), NOW).isEmpty())
    }

    // ---- persistence ------------------------------------------------------------------------------

    @Test
    fun `rules round-trip through the document and a file without rules has no rules key`() = runTest {
        val rig = RulesRig()
        rig.repo.scheduleProgramme(channel("ch1"), "Film", null, null, NOW + HOUR, NOW + 3 * HOUR, NOW)
        val plain = Json.parseToJsonElement(rig.files.texts["recordings.json"]!!).jsonObject
        assertFalse("an app with no rules writes what older apps wrote", plain.containsKey("rules"))
        rig.repo.saveRule(keywordRule())
        val decoded = rig.saved()
        assertEquals(listOf(keywordRule()), decoded.ruleValues)
        assertEquals(decoded.rules.size, RecordingsCodec.decode(RecordingsCodec.encode(decoded))!!.rules.size)
    }

    @Test
    fun `a rule of a kind this version does not know is kept verbatim`() {
        val text = """{"schemaVersion":2,"schedules":[],"series":[],"recordings":[],"rules":[{"kind":"sports","id":"x","team":"Arsenal"}]}"""
        val doc = RecordingsCodec.decode(text)!!
        assertTrue(doc.ruleValues.isEmpty())
        val rules = Json.parseToJsonElement(RecordingsCodec.encode(doc)).jsonObject["rules"]!!.jsonArray
        assertEquals("Arsenal", (rules.single() as JsonObject)["team"].toString().trim('"'))
    }

    @Test
    fun `an older file without rules loads with none`() {
        val doc = RecordingsCodec.decode("""{"schemaVersion":2,"schedules":[],"series":[{"id":"s","channel":{"key":"ch1","sourceId":"src1","name":"C","logo":null,"liveUrl":"u"},"title":"Show"}],"recordings":[]}""")!!
        assertTrue(doc.ruleValues.isEmpty())
        val s = doc.seriesValues.single()
        assertFalse(s.onlyNew)
        assertTrue(s.skipped.isEmpty())
    }
}
