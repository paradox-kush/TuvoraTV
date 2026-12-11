package com.nuvio.tv.core.recordings

import com.nuvio.tv.core.recordings.api.CaptureMode
import com.nuvio.tv.core.recordings.api.KeywordRule
import com.nuvio.tv.core.recordings.api.ListingInfo
import com.nuvio.tv.core.recordings.api.RecordingChannel
import com.nuvio.tv.core.recordings.api.RecordingStatus
import com.nuvio.tv.core.recordings.api.RepeatCadence
import com.nuvio.tv.core.recordings.api.RepeatingRule
import com.nuvio.tv.core.recordings.api.RuleCandidate
import com.nuvio.tv.core.recordings.api.RuleGuideHit
import com.nuvio.tv.core.recordings.api.SeriesRule
import com.nuvio.tv.core.recordings.internal.RecordingRuleIds
import com.nuvio.tv.core.recordings.internal.RecordingRulePolicy
import com.nuvio.tv.core.recordings.internal.RuleCalendar
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** A zone with a fixed UTC offset: enough to test local days and slots without a platform clock. */
internal class FixedOffsetCalendar(private val offsetMs: Long = 0L) : RuleCalendar {
    private fun floorDiv(a: Long, b: Long): Long = if (a >= 0) a / b else -((-a + b - 1) / b)
    override fun localEpochDay(epochMs: Long): Long = floorDiv(epochMs + offsetMs, DAY)
    override fun localMinuteOfDay(epochMs: Long): Int = (((epochMs + offsetMs) - localEpochDay(epochMs) * DAY) / MIN).toInt()
    override fun instantOf(epochDay: Long, minuteOfDay: Int): Long = epochDay * DAY + minuteOfDay * MIN - offsetMs
}

/**
 * NOW (fixtures) is Friday 2026-11-06 21:20 UTC; local day 20763.
 */
class RecordingRulePolicyTest {
    private val utc = FixedOffsetCalendar()
    private val today = 20763L
    private val live: (RecordingChannel, Long, Long) -> CaptureMode? = { _, _, _ -> CaptureMode.LIVE }

    private fun slot(
        cadence: RepeatCadence,
        minute: Int = 22 * 60,
        weekday: Int = 0,
        duration: Int = 60,
        skipped: List<String> = emptyList(),
    ) = RepeatingRule(
        id = RecordingRuleIds.repeating("ch1", cadence, weekday, minute), channel = channel(), cadence = cadence,
        startMinute = minute, durationMinutes = duration, label = "Late slot", weekday = weekday, skipped = skipped,
    )

    private fun listing(title: String, start: Long, desc: String? = null, ep: String? = null, firstShowing: Boolean? = null) =
        ListingInfo(title, desc, start, start + HOUR, ep, firstShowing)

    private fun kw(keyword: String, channels: List<RecordingChannel> = emptyList(), onlyNew: Boolean = false, skipped: List<String> = emptyList()) =
        KeywordRule(id = RecordingRuleIds.keyword(keyword, channels.map { it.key }), keyword = keyword, channels = channels, onlyNew = onlyNew, skipped = skipped)

    // ---- the test calendar itself ------------------------------------------------------------

    @Test
    fun `the fixture day is a Friday`() {
        assertEquals(today, utc.localEpochDay(NOW))
        assertEquals(4, RecordingRulePolicy.weekdayOf(today))
        assertEquals("1970-01-01 was a Thursday", 3, RecordingRulePolicy.weekdayOf(0))
        assertEquals("1969-12-28 was a Sunday", 6, RecordingRulePolicy.weekdayOf(-4))
    }

    // ---- repeating ----------------------------------------------------------------------------

    @Test
    fun `a daily slot makes one airing a day for a week and none in the past`() {
        val occ = RecordingRulePolicy.occurrences(slot(RepeatCadence.DAILY), NOW, utc)
        assertEquals("tonight at 22:00 is first", utc.instantOf(today, 22 * 60), occ.first().first)
        assertTrue(occ.all { it.second > NOW })
        assertTrue(occ.all { it.first <= NOW + RecordingRulePolicy.HORIZON_MS })
        assertEquals("one per day", occ.size, occ.map { utc.localEpochDay(it.first) }.distinct().size)
        assertEquals("tonight plus the next six nights: next Friday 22:00 is past the 7-day horizon", 7, occ.size)
    }

    @Test
    fun `weekdays skip Saturday and Sunday`() {
        val occ = RecordingRulePolicy.occurrences(slot(RepeatCadence.WEEKDAYS), NOW, utc)
        val weekdays = occ.map { RecordingRulePolicy.weekdayOf(utc.localEpochDay(it.first)) }
        assertTrue("no weekend: $weekdays", weekdays.none { it == 5 || it == 6 })
        assertEquals("Fri tonight, then Mon to Thu inside the horizon", listOf(4, 0, 1, 2, 3), weekdays)
    }

    @Test
    fun `weekly runs only on its weekday`() {
        val occ = RecordingRulePolicy.occurrences(slot(RepeatCadence.WEEKLY, weekday = 2), NOW, utc)
        assertEquals(1, occ.size)
        assertEquals(2, RecordingRulePolicy.weekdayOf(utc.localEpochDay(occ.single().first)))
    }

    @Test
    fun `a slot already running is kept so a live capture can still start late but a finished one is not`() {
        // 21:00 for an hour: it is 21:20 now, so tonight's airing is on.
        val running = RecordingRulePolicy.occurrences(slot(RepeatCadence.DAILY, minute = 21 * 60), NOW, utc)
        assertEquals(utc.instantOf(today, 21 * 60), running.first().first)
        // 20:00 for an hour ended at 21:00.
        val over = RecordingRulePolicy.occurrences(slot(RepeatCadence.DAILY, minute = 20 * 60), NOW, utc)
        assertEquals(utc.instantOf(today + 1, 20 * 60), over.first().first)
    }

    @Test
    fun `a slot past midnight that began yesterday is still found`() {
        // 21:00 + 4 h from yesterday ended at 01:00 today: over. 23:30 + 2 h tonight is upcoming.
        val occ = RecordingRulePolicy.occurrences(slot(RepeatCadence.DAILY, minute = 23 * 60 + 30, duration = 120), NOW, utc)
        assertEquals(utc.instantOf(today, 23 * 60 + 30), occ.first().first)
    }

    @Test
    fun `slots follow local time in a zone with an offset`() {
        val plus2 = FixedOffsetCalendar(2 * HOUR) // local 23:20 Friday
        val occ = RecordingRulePolicy.occurrences(slot(RepeatCadence.DAILY, minute = 22 * 60), NOW, plus2)
        assertEquals("local 22:00 has passed: tomorrow 22:00 local = 20:00 UTC", NOW - 20 * MIN + DAY - HOUR, occ.first().first)
    }

    @Test
    fun `a broken slot yields nothing`() {
        assertTrue(RecordingRulePolicy.occurrences(slot(RepeatCadence.DAILY, duration = 0), NOW, utc).isEmpty())
        assertTrue(RecordingRulePolicy.occurrences(slot(RepeatCadence.DAILY, minute = 24 * 60), NOW, utc).isEmpty())
    }

    @Test
    fun `a slot takes the guide title of the programme that starts there and keeps its own times`() {
        val start = utc.instantOf(today, 22 * 60)
        val guide = listOf(listing("News", start - HOUR), listing("Film Night", start + 5 * MIN, desc = "A film"))
        val named = RecordingRulePolicy.slotListing(slot(RepeatCadence.DAILY), start, start + HOUR, guide)
        assertEquals("Film Night", named.title)
        assertEquals("A film", named.description)
        assertEquals("the slot's times, not the programme's", start, named.startMs)
        val unnamed = RecordingRulePolicy.slotListing(slot(RepeatCadence.DAILY), start, start + HOUR, listOf(listing("News", start - HOUR)))
        assertEquals("nothing near the slot: the rule's label", "Late slot", unnamed.title)
    }

    // ---- keyword ------------------------------------------------------------------------------

    @Test
    fun `keyword matches whole words ignoring case punctuation and NEW marks`() {
        assertTrue(RecordingRulePolicy.matchesKeyword("news", "BBC News at Ten"))
        assertTrue(RecordingRulePolicy.matchesKeyword("Match of the Day", "Match of the Day (New)"))
        assertTrue(RecordingRulePolicy.matchesKeyword("f1", "F1: Grand Prix - Live"))
        assertFalse("not inside a word", RecordingRulePolicy.matchesKeyword("news", "Newsnight"))
        assertFalse("words in order", RecordingRulePolicy.matchesKeyword("day match", "Match of the Day"))
        assertFalse("blank never matches", RecordingRulePolicy.matchesKeyword("  ", "Anything"))
    }

    @Test
    fun `search tokens are the normalised words`() {
        assertEquals(listOf("match", "of", "the", "day"), RecordingRulePolicy.searchTokens("Match of the Day!"))
        assertTrue(RecordingRulePolicy.searchTokens(" - ").isEmpty())
    }

    @Test
    fun `keyword hits keep matching upcoming airings on allowed channels once each in time order`() {
        val ch2 = channel(key = "ch2")
        val hits = listOf(
            RuleGuideHit("ch1", listing("Evening News", NOW + 2 * HOUR)),
            RuleGuideHit("ch1", listing("Evening News", NOW + 2 * HOUR)), // the same airing twice (two partitions)
            RuleGuideHit("ch2", listing("News Review", NOW + HOUR)),
            RuleGuideHit("ch3", listing("Newsnight", NOW + 3 * HOUR)), // store LIKE matched; not a whole word
            RuleGuideHit("ch1", listing("Old News", NOW - 2 * HOUR)), // over
            RuleGuideHit("ch1", listing("Far News", NOW + RecordingRulePolicy.HORIZON_MS + HOUR)), // beyond the horizon
        )
        val any = RecordingRulePolicy.keywordHits(kw("news"), hits, NOW)
        assertEquals(listOf("News Review", "Evening News"), any.map { it.listing.title })
        val limited = RecordingRulePolicy.keywordHits(kw("news", channels = listOf(ch2)), hits, NOW)
        assertEquals(listOf("ch2"), limited.map { it.channelKey })
    }

    @Test
    fun `keyword hits drop skipped airings and repeats when new only`() {
        val hits = listOf(
            RuleGuideHit("ch1", listing("Quiz Night", NOW + HOUR)),
            RuleGuideHit("ch1", listing("Quiz Night (R)", NOW + 2 * HOUR)),
            RuleGuideHit("ch1", listing("Quiz Night", NOW + 3 * HOUR)),
        )
        val skipped = listOf(RecordingRuleIds.occurrence("ch1", NOW + 3 * HOUR))
        val kept = RecordingRulePolicy.keywordHits(kw("quiz night", onlyNew = true, skipped = skipped), hits, NOW)
        assertEquals(listOf(NOW + HOUR), kept.map { it.listing.startMs })
        assertEquals("repeats stay without new-only", 2, RecordingRulePolicy.keywordHits(kw("quiz night", skipped = skipped), hits, NOW).size)
    }

    // ---- repeat detection ---------------------------------------------------------------------

    @Test
    fun `repeat airings are read from the guide flag first then from marks`() {
        assertTrue(RecordingRulePolicy.isRepeatAiring(listing("Show", NOW, firstShowing = false)))
        assertFalse("the guide's flag wins", RecordingRulePolicy.isRepeatAiring(listing("Show (R)", NOW, firstShowing = true)))
        assertTrue(RecordingRulePolicy.isRepeatAiring(listing("Show (R)", NOW)))
        assertTrue(RecordingRulePolicy.isRepeatAiring(listing("Show [Repeat]", NOW)))
        assertTrue(RecordingRulePolicy.isRepeatAiring(listing("Rpt: Show", NOW)))
        assertTrue(RecordingRulePolicy.isRepeatAiring(listing("Show", NOW, desc = "Repeat of Monday's episode.")))
        assertTrue(RecordingRulePolicy.isRepeatAiring(listing("Show", NOW, desc = "(R) The team returns.")))
        assertFalse("an explicit NEW mark wins", RecordingRulePolicy.isRepeatAiring(listing("Show (New) (R)", NOW)))
        assertFalse("unknown is recorded, not skipped", RecordingRulePolicy.isRepeatAiring(listing("Show", NOW)))
        assertFalse(RecordingRulePolicy.isRepeatAiring(listing("R&B Hits", NOW)))
        assertFalse(RecordingRulePolicy.isRepeatAiring(listing("Repeaters: The Story", NOW)))
    }

    @Test
    fun `every NEW mark form beats a repeat mark`() {
        assertFalse("bracketed", RecordingRulePolicy.isRepeatAiring(listing("Show [New] (R)", NOW)))
        assertFalse("leading with a colon", RecordingRulePolicy.isRepeatAiring(listing("New: Show (R)", NOW)))
        assertFalse("leading with a dash", RecordingRulePolicy.isRepeatAiring(listing("New - Show (R)", NOW)))
        assertFalse("trailing after a dash", RecordingRulePolicy.isRepeatAiring(listing("(R) Show - New", NOW)))
        assertFalse("trailing after a bar", RecordingRulePolicy.isRepeatAiring(listing("(R) Show | New", NOW)))
        assertFalse("trailing after a colon", RecordingRulePolicy.isRepeatAiring(listing("(R) Show : New", NOW)))
        assertFalse("superscript", RecordingRulePolicy.isRepeatAiring(listing("Show ᴺᴱᵂ (R)", NOW)))
        assertTrue("a word starting with new is no mark", RecordingRulePolicy.isRepeatAiring(listing("Newsround (R)", NOW)))
    }

    // ---- series -------------------------------------------------------------------------------

    @Test
    fun `series new only drops repeats and every series drops skipped airings`() {
        val ls = listOf(listing("Show", NOW + HOUR), listing("Show (R)", NOW + 2 * HOUR), listing("Show", NOW + 3 * HOUR))
        val skip = listOf(RecordingRuleIds.occurrence("ch1", NOW + 3 * HOUR))
        val every = SeriesRule("s", channel(), "Show", skipped = skip)
        assertEquals(listOf(NOW + HOUR, NOW + 2 * HOUR), RecordingRulePolicy.seriesListings(every, ls).map { it.startMs })
        val onlyNew = every.copy(onlyNew = true)
        assertEquals(listOf(NOW + HOUR), RecordingRulePolicy.seriesListings(onlyNew, ls).map { it.startMs })
    }

    // ---- plan ---------------------------------------------------------------------------------

    @Test
    fun `plan schedules each upcoming candidate once with the rule id and is idempotent`() {
        val rule = kw("news")
        val c = listOf(RuleCandidate(channel(), listing("News", NOW + HOUR)), RuleCandidate(channel(), listing("News", NOW + 3 * HOUR)))
        val first = RecordingRulePolicy.plan(rule, c, emptyList(), emptyList(), NOW, 2 * MIN, 5 * MIN, live)
        assertEquals(2, first.size)
        assertTrue(first.all { it.seriesRuleId == rule.id })
        assertEquals(RecordingRuleIds.schedule(rule.id, "ch1", NOW + HOUR), first.first().id)
        val again = RecordingRulePolicy.plan(rule, c, first, emptyList(), NOW, 2 * MIN, 5 * MIN, live)
        assertTrue("a second evaluation over the same guide adds nothing", again.isEmpty())
    }

    @Test
    fun `plan leaves an airing another rule or a manual record already holds`() {
        val manual = schedule(id = "ch1:${NOW + HOUR}", start = NOW + HOUR, end = NOW + 2 * HOUR)
        val c = listOf(RuleCandidate(channel(), listing("News", NOW + HOUR)))
        assertTrue(RecordingRulePolicy.plan(kw("news"), c, listOf(manual), emptyList(), NOW, 0, 0, live).isEmpty())
        val done = recording("r", start = NOW + HOUR, status = RecordingStatus.DONE)
        assertTrue(RecordingRulePolicy.plan(kw("news"), c, emptyList(), listOf(done), NOW, 0, 0, live).isEmpty())
        val failed = recording("f", start = NOW + HOUR, status = RecordingStatus.FAILED)
        assertEquals("a failed try does not block", 1, RecordingRulePolicy.plan(kw("news"), c, emptyList(), listOf(failed), NOW, 0, 0, live).size)
    }

    @Test
    fun `plan never re-creates a skipped airing`() {
        val rule = kw("news", skipped = listOf(RecordingRuleIds.occurrence("ch1", NOW + HOUR)))
        val c = listOf(RuleCandidate(channel(), listing("News", NOW + HOUR)))
        assertTrue(RecordingRulePolicy.plan(rule, c, emptyList(), emptyList(), NOW, 0, 0, live).isEmpty())
    }

    @Test
    fun `plan skips what this platform cannot capture and a live airing that already began`() {
        val c = listOf(
            RuleCandidate(channel(), listing("News", NOW - 10 * MIN)), // on now
            RuleCandidate(channel(), listing("News", NOW + HOUR)),
        )
        assertEquals(listOf(NOW + HOUR), RecordingRulePolicy.plan(kw("news"), c, emptyList(), emptyList(), NOW, 0, 0, live).map { it.programmeStartMs })
        assertTrue(RecordingRulePolicy.plan(kw("news"), c, emptyList(), emptyList(), NOW, 0, 0) { _, _, _ -> null }.isEmpty())
        val catchUp = RecordingRulePolicy.plan(kw("news"), c, emptyList(), emptyList(), NOW, 0, 0) { _, _, _ -> CaptureMode.CATCH_UP }
        assertEquals("a catch-up save of the airing on now is fine: it is saved after it ends", 2, catchUp.size)
    }

    @Test
    fun `plan caps the waiting airings of one rule`() {
        val rule = kw("news")
        val many = (1..50).map { RuleCandidate(channel(), listing("News", NOW + it * HOUR)) }
        val created = RecordingRulePolicy.plan(rule, many, emptyList(), emptyList(), NOW, 0, 0, live)
        assertEquals(RecordingRulePolicy.MAX_UPCOMING_PER_RULE, created.size)
        assertEquals("the soonest are kept", NOW + HOUR, created.first().programmeStartMs)
        assertTrue("full stays full", RecordingRulePolicy.plan(rule, many, created, emptyList(), NOW, 0, 0, live).isEmpty())
    }

    @Test
    fun `a new-only keyword rule records each episode once`() {
        val rule = kw("quiz", onlyNew = true)
        val c = listOf(
            RuleCandidate(channel(), listing("Quiz", NOW + HOUR, ep = "S01E01")),
            RuleCandidate(channel(key = "ch2"), listing("Quiz", NOW + 2 * HOUR, ep = "S01E01")),
            RuleCandidate(channel(), listing("Quiz", NOW + 3 * HOUR, ep = "S01E02")),
        )
        val created = RecordingRulePolicy.plan(rule, c, emptyList(), emptyList(), NOW, 0, 0, live)
        assertEquals(listOf(NOW + HOUR, NOW + 3 * HOUR), created.map { it.programmeStartMs })
        val kept = recording("r", title = "Quiz", episode = "S01E02", start = NOW - DAY)
        val after = RecordingRulePolicy.plan(rule, c.takeLast(1), emptyList(), listOf(kept), NOW, 0, 0, live)
        assertTrue("an episode already kept is not recorded again", after.isEmpty())
        assertEquals("without new-only every airing", 3, RecordingRulePolicy.plan(kw("quiz"), c, emptyList(), emptyList(), NOW, 0, 0, live).size)
    }

    @Test
    fun `two rules over one programme schedule it once`() {
        val c = listOf(RuleCandidate(channel(), listing("Big Match", NOW + HOUR)))
        val a = RecordingRulePolicy.plan(kw("big match"), c, emptyList(), emptyList(), NOW, 0, 0, live)
        val b = RecordingRulePolicy.plan(kw("match"), c, a, emptyList(), NOW, 0, 0, live)
        assertEquals(1, a.size)
        assertTrue(b.isEmpty())
    }

    @Test
    fun `clashes report overlapping live captures on one source and never block`() {
        val a = schedule(id = "a", start = NOW + HOUR, end = NOW + 2 * HOUR)
        val b = schedule(id = "b", start = NOW + 90 * MIN, end = NOW + 3 * HOUR, ch = channel(key = "ch2"))
        val other = schedule(id = "c", start = NOW + HOUR, end = NOW + 2 * HOUR, ch = channel(key = "x", sourceId = "src2"))
        val clashes = RecordingRulePolicy.clashes(listOf(a, b, other))
        assertEquals(listOf("b"), clashes["a"]?.map { it.id })
        assertEquals(listOf("a"), clashes["b"]?.map { it.id })
        assertFalse("another playlist does not clash", clashes.containsKey("c"))
    }

    // ---- skips --------------------------------------------------------------------------------

    @Test
    fun `skips forget airings long over and stay bounded`() {
        val old = RecordingRuleIds.occurrence("ch1", NOW - 3 * DAY)
        val recent = RecordingRuleIds.occurrence("ch1", NOW - HOUR)
        val added = RecordingRulePolicy.withSkip(listOf(old, recent), RecordingRuleIds.occurrence("ch1", NOW + HOUR), NOW)
        assertEquals(listOf(recent, RecordingRuleIds.occurrence("ch1", NOW + HOUR)), added)
        val many = (1..500).map { RecordingRuleIds.occurrence("ch1", NOW + it * MIN) }
        assertEquals(200, RecordingRulePolicy.withSkip(many, RecordingRuleIds.occurrence("ch1", NOW + DAY), NOW).size)
        assertEquals("no duplicates", 1, RecordingRulePolicy.withSkip(listOf(recent), recent, NOW).size)
    }

    @Test
    fun `rule ids are stable and distinguish what matters`() {
        assertEquals(
            "case punctuation and channel order do not make a second rule",
            RecordingRuleIds.keyword("News", listOf("b", "a")),
            RecordingRuleIds.keyword("news!", listOf("a", "b")),
        )
        assertTrue(RecordingRuleIds.keyword("news", emptyList()) != RecordingRuleIds.keyword("news", listOf("a")))
        assertEquals(
            "the weekday only counts for weekly",
            RecordingRuleIds.repeating("c", RepeatCadence.DAILY, 3, 60),
            RecordingRuleIds.repeating("c", RepeatCadence.DAILY, 5, 60),
        )
        assertTrue(RecordingRuleIds.repeating("c", RepeatCadence.WEEKLY, 3, 60) != RecordingRuleIds.repeating("c", RepeatCadence.WEEKLY, 5, 60))
    }
}
