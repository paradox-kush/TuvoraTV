package com.nuvio.tv.core.recordings.internal

import com.nuvio.tv.core.recordings.api.CaptureMode
import com.nuvio.tv.core.recordings.api.KeywordRule
import com.nuvio.tv.core.recordings.api.ListingInfo
import com.nuvio.tv.core.recordings.api.Recording
import com.nuvio.tv.core.recordings.api.RecordingChannel
import com.nuvio.tv.core.recordings.api.RecordingRule
import com.nuvio.tv.core.recordings.api.RecordingSchedule
import com.nuvio.tv.core.recordings.api.RecordingStatus
import com.nuvio.tv.core.recordings.api.RepeatCadence
import com.nuvio.tv.core.recordings.api.RepeatingRule
import com.nuvio.tv.core.recordings.api.RuleCandidate
import com.nuvio.tv.core.recordings.api.RuleGuideHit
import com.nuvio.tv.core.recordings.api.SeriesRule

/** Local-calendar arithmetic, supplied by the platform (kotlinx-datetime in the KMP apps, java.time on TV). */
interface RuleCalendar {
    /** Days since 1970-01-01 of the local date [epochMs] falls on. */
    fun localEpochDay(epochMs: Long): Long

    /** Minutes past local midnight at [epochMs] (wall clock, so 21:00 is 1260 on a DST day too). */
    fun localMinuteOfDay(epochMs: Long): Int

    /** When local date [epochDay] reaches [minuteOfDay] (a DST gap resolves forward, an overlap to the earlier instant). */
    fun instantOf(epochDay: Long, minuteOfDay: Int): Long
}

/** The id formulas, so the repository that saves a rule, the policy and the UI agree. */
object RecordingRuleIds {
    fun repeating(channelKey: String, cadence: RepeatCadence, weekday: Int, startMinute: Int): String =
        "repeat:$channelKey:${cadence.name.lowercase()}:${if (cadence == RepeatCadence.WEEKLY) weekday else "-"}:$startMinute"

    fun keyword(keyword: String, channelKeys: List<String>): String =
        "keyword:${SeriesExpansion.normalizeTitle(keyword)}:${channelKeys.sorted().joinToString(",").ifEmpty { "*" }}"

    /** One airing of a rule: what a skip remembers. */
    fun occurrence(channelKey: String, startMs: Long): String = "$channelKey@$startMs"

    fun schedule(ruleId: String, channelKey: String, startMs: Long): String = "$ruleId:$channelKey:$startMs"
}

/**
 * Turns rules plus the stored guide into schedules: pure, idempotent, every branch testable without a device.
 *
 * - **Repeating** rules make one airing per matching local day inside [HORIZON_MS]; the guide only names it.
 * - **Keyword** rules take guide programmes whose title contains the keyword as whole words.
 * - **Series** rules keep [SeriesExpansion]; this policy adds "new episodes only" and remembered skips.
 *
 * Shared by all three: an airing that already has a schedule or a recording on the same channel and start is
 * left alone (so two rules matching one programme record it once); a skipped occurrence is never re-created;
 * a LIVE airing must start in the future; a rule holds at most [MAX_UPCOMING_PER_RULE] waiting schedules so a
 * broad keyword cannot fill the disk. A clash (two live captures on one source at once) is reported, never
 * blocked — the same warn-not-block the manual Record follows.
 */
object RecordingRulePolicy {
    const val HORIZON_MS = 7L * 24 * 60 * 60_000
    const val MAX_UPCOMING_PER_RULE = 30

    /** How far the guide is searched for a keyword rule in one evaluation. */
    const val SEARCH_LIMIT = 400

    /** A slot's guide title counts when that programme starts this close to the slot. */
    const val SLOT_TITLE_TOLERANCE_MS = 15L * 60_000
    private const val DAY_MINUTES = 24 * 60
    private const val MINUTE_MS = 60_000L
    private const val MAX_SKIPS_KEPT = 200

    // ---- matching -----------------------------------------------------------------------------

    /** Lower-case words of the keyword, for the store's title search (the store narrows, [matchesKeyword] decides). */
    fun searchTokens(keyword: String): List<String> =
        SeriesExpansion.normalizeTitle(keyword).split(' ').filter { it.isNotBlank() }

    /** [keyword] appears in [title] as whole words, in order, ignoring case, punctuation and NEW/LIVE marks. */
    fun matchesKeyword(keyword: String, title: String): Boolean {
        val k = SeriesExpansion.normalizeTitle(keyword)
        if (k.isEmpty()) return false
        return " ${SeriesExpansion.normalizeTitle(title)} ".contains(" $k ")
    }

    private val REPEAT_MARK = Regex("""[\[(]\s*(r|rpt|repeat|encore)\s*[\])]|^\s*(repeat|rpt)\s*[:\-]|\b(previously shown|repeat of)\b""", RegexOption.IGNORE_CASE)
    // Never open a character class with "[:" here: Android's ICU regex reads "[:" up to a later ":]" as a POSIX
    // class name, and this pattern's "[-|:]" closed one, so the class failed to load (ExceptionInInitializerError,
    // Mobile 1.29.0; TV and Desktop share the pattern) the first time a recording rule touched it. RegexPosixSetRuleTest keeps it that way.
    private val NEW_MARK = Regex("""[\[(]\s*new\s*[\])]|^\s*new\s*[\-:]|\s[-|:]\s*new\s*$|ᴺᴱᵂ|ᴺᵉʷ""", RegexOption.IGNORE_CASE)

    /**
     * The guide says this airing is a repeat: its own flag ([ListingInfo.firstShowing] false) first, then the marks
     * guides put in titles and descriptions ("(R)", "[Repeat]", "Rpt:", "Previously shown"). An explicit NEW
     * mark wins over a repeat mark. Unknown (no flag, no mark) is NOT a repeat: it is recorded.
     */
    fun isRepeatAiring(l: ListingInfo): Boolean {
        l.firstShowing?.let { return !it }
        if (NEW_MARK.containsMatchIn(l.title)) return false
        return REPEAT_MARK.containsMatchIn(l.title) || l.description?.let { REPEAT_MARK.containsMatchIn(it.take(80)) } == true
    }

    // ---- series -------------------------------------------------------------------------------

    /** The listings a series rule may expand: its skips removed, and with "new episodes only" its repeats too. */
    fun seriesListings(rule: SeriesRule, listings: List<ListingInfo>): List<ListingInfo> {
        val skipped = rule.skipped.toHashSet()
        return listings.filter { l ->
            RecordingRuleIds.occurrence(rule.channel.key, l.startMs) !in skipped && !(rule.onlyNew && isRepeatAiring(l))
        }
    }

    // ---- repeating ------------------------------------------------------------------------------

    /** Airings of [rule] whose slot has not ended, from now to now + [HORIZON_MS], as (start, end). */
    fun occurrences(rule: RepeatingRule, nowMs: Long, calendar: RuleCalendar): List<Pair<Long, Long>> {
        if (rule.durationMinutes <= 0 || rule.startMinute !in 0 until DAY_MINUTES) return emptyList()
        val first = calendar.localEpochDay(nowMs) - 1 // yesterday: a slot past midnight may still be running
        val last = calendar.localEpochDay(nowMs + HORIZON_MS)
        val out = ArrayList<Pair<Long, Long>>()
        for (day in first..last) {
            if (!runsOn(rule, day)) continue
            val start = calendar.instantOf(day, rule.startMinute)
            val end = start + rule.durationMinutes * MINUTE_MS
            if (end <= nowMs || start > nowMs + HORIZON_MS) continue
            out += start to end
        }
        return out
    }

    /** 1970-01-01 was a Thursday: zero-based Monday is (epochDay + 3) mod 7. */
    fun weekdayOf(epochDay: Long): Int = (((epochDay + 3) % 7 + 7) % 7).toInt()

    private fun runsOn(rule: RepeatingRule, epochDay: Long): Boolean = when (rule.cadence) {
        RepeatCadence.DAILY -> true
        RepeatCadence.WEEKDAYS -> weekdayOf(epochDay) <= 4
        RepeatCadence.WEEKLY -> weekdayOf(epochDay) == rule.weekday
    }

    /**
     * What a slot airing is called: the guide programme that starts within [SLOT_TITLE_TOLERANCE_MS] of the
     * slot (nearest first), else the rule's label. The slot's own times are kept either way.
     */
    fun slotListing(rule: RepeatingRule, start: Long, end: Long, guide: List<ListingInfo>): ListingInfo {
        val named = guide
            .filter { kotlin.math.abs(it.startMs - start) <= SLOT_TITLE_TOLERANCE_MS && it.title.isNotBlank() }
            .minByOrNull { kotlin.math.abs(it.startMs - start) }
        return ListingInfo(
            title = named?.title?.trim() ?: rule.label,
            description = named?.description,
            startMs = start,
            endMs = end,
            episodeText = named?.episodeText,
            firstShowing = named?.firstShowing,
        )
    }

    fun repeatingCandidates(rule: RepeatingRule, nowMs: Long, calendar: RuleCalendar, guide: List<ListingInfo>): List<RuleCandidate> =
        occurrences(rule, nowMs, calendar).map { (s, e) -> RuleCandidate(rule.channel, slotListing(rule, s, e, guide)) }

    // ---- keyword --------------------------------------------------------------------------------

    /**
     * Which search hits the keyword rule wants, before any channel is resolved: whole-word title match, on one
     * of its channels (when it names some), not ended, not skipped, one per channel and start. Sorted by start.
     */
    fun keywordHits(rule: KeywordRule, hits: List<RuleGuideHit>, nowMs: Long): List<RuleGuideHit> {
        val allowed = rule.channels.map { it.key }.toHashSet()
        val skipped = rule.skipped.toHashSet()
        return hits
            .asSequence()
            .filter { allowed.isEmpty() || it.channelKey in allowed }
            .filter { it.listing.endMs > nowMs && it.listing.startMs <= nowMs + HORIZON_MS }
            .filter { matchesKeyword(rule.keyword, it.listing.title) }
            .filter { RecordingRuleIds.occurrence(it.channelKey, it.listing.startMs) !in skipped }
            .filterNot { rule.onlyNew && isRepeatAiring(it.listing) }
            .distinctBy { it.channelKey to it.listing.startMs }
            .sortedWith(compareBy<RuleGuideHit> { it.listing.startMs }.thenBy { it.channelKey })
            .toList()
    }

    // ---- turning candidates into schedules ------------------------------------------------------

    /**
     * The new schedules [rule] makes from [candidates], against what is already scheduled and recorded.
     * [modeFor] = how this platform would capture the airing ([RecordingSchedulePolicy.modeFor]), null = it can't.
     */
    fun plan(
        rule: RecordingRule,
        candidates: List<RuleCandidate>,
        existingSchedules: List<RecordingSchedule>,
        existingRecordings: List<Recording>,
        nowMs: Long,
        preMs: Long,
        postMs: Long,
        modeFor: (channel: RecordingChannel, startMs: Long, endMs: Long) -> CaptureMode?,
    ): List<RecordingSchedule> {
        val skipped = rule.skipped.toHashSet()
        val onlyNew = (rule as? KeywordRule)?.onlyNew == true
        var room = MAX_UPCOMING_PER_RULE - existingSchedules.count { it.seriesRuleId == rule.id }
        if (room <= 0) return emptyList()

        // Episodes this rule already has (scheduled or kept), per title: a new-only keyword rule skips them.
        val seenEpisodes = HashSet<String>()
        if (onlyNew) {
            existingSchedules.filter { it.seriesRuleId == rule.id }
                .forEach { episodeKey(it.title, it.episode, it.description)?.let(seenEpisodes::add) }
            existingRecordings.filter { it.status in COUNTING }
                .forEach { episodeKey(it.title, it.episode, it.description)?.let(seenEpisodes::add) }
        }

        val taken = HashSet<String>()
        existingSchedules.forEach { taken += RecordingRuleIds.occurrence(it.channel.key, it.programmeStartMs) }
        existingRecordings.filter { it.status in COUNTING }
            .forEach { taken += RecordingRuleIds.occurrence(it.channelKey, it.programmeStartMs) }

        val out = ArrayList<RecordingSchedule>()
        for (c in candidates.sortedBy { it.listing.startMs }) {
            if (room <= 0) break
            val l = c.listing
            val occurrence = RecordingRuleIds.occurrence(c.channel.key, l.startMs)
            if (occurrence in skipped || occurrence in taken) continue
            if (l.endMs <= l.startMs || l.endMs <= nowMs) continue
            val mode = modeFor(c.channel, l.startMs, l.endMs) ?: continue
            if (mode == CaptureMode.LIVE && l.startMs <= nowMs) continue
            val episode = SeriesEpisodeKey.fromProgramme(l.title, l.description, l.episodeText)
            if (onlyNew) {
                val key = episodeKey(l.title, episode?.normalized, l.description)
                if (key != null && !seenEpisodes.add(key)) continue
            }
            taken += occurrence
            room--
            out += RecordingSchedule(
                id = RecordingRuleIds.schedule(rule.id, c.channel.key, l.startMs),
                channel = c.channel,
                title = l.title.trim(),
                episode = episode?.normalized,
                description = l.description,
                programmeStartMs = l.startMs,
                programmeEndMs = l.endMs,
                mode = mode,
                seriesRuleId = rule.id,
                preMs = preMs,
                postMs = postMs,
            )
        }
        return out
    }

    /** Live captures among [schedules] that overlap another on the same source: id -> the ones it clashes with. */
    fun clashes(schedules: List<RecordingSchedule>): Map<String, List<RecordingSchedule>> =
        schedules.mapNotNull { s ->
            RecordingSchedulePolicy.clashes(s, schedules).takeIf { it.isNotEmpty() }?.let { s.id to it }
        }.toMap()

    // ---- skips ----------------------------------------------------------------------------------

    /**
     * [skipped] plus [occurrence], without ones that ended more than a day ago (they can never come back)
     * and never more than [MAX_SKIPS_KEPT]: the list stays small however long the rule lives.
     */
    fun withSkip(skipped: List<String>, occurrence: String, nowMs: Long): List<String> {
        val horizon = nowMs - 24L * 60 * MINUTE_MS
        return (skipped + occurrence).distinct()
            .filter { (it.substringAfterLast('@').toLongOrNull() ?: Long.MAX_VALUE) >= horizon }
            .takeLast(MAX_SKIPS_KEPT)
    }

    /** The rule carrying [skipped] (a re-saved rule keeps the skips of the one it replaces). */
    fun withSkips(rule: RecordingRule, skipped: List<String>): RecordingRule = when (rule) {
        is RepeatingRule -> rule.copy(skipped = skipped)
        is KeywordRule -> rule.copy(skipped = skipped)
    }

    /** The rule with one more skipped occurrence. */
    fun skip(rule: RecordingRule, occurrence: String, nowMs: Long): RecordingRule = when (rule) {
        is RepeatingRule -> rule.copy(skipped = withSkip(rule.skipped, occurrence, nowMs))
        is KeywordRule -> rule.copy(skipped = withSkip(rule.skipped, occurrence, nowMs))
    }

    /** The slot's start as "HH:mm" (24 h), for the rule's line in a list. */
    fun slotTime(rule: RepeatingRule): String {
        val h = rule.startMinute / 60
        val m = rule.startMinute % 60
        return "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}"
    }

    private fun episodeKey(title: String, episode: String?, description: String?): String? {
        val ep = episode?.let { SeriesEpisodeKey.fromText(it)?.normalized ?: it }
            ?: SeriesEpisodeKey.fromProgramme(title, description)?.normalized
            ?: return null
        return "${SeriesExpansion.normalizeTitle(title)}|$ep"
    }

    private val COUNTING = setOf(RecordingStatus.SCHEDULED, RecordingStatus.RECORDING, RecordingStatus.DONE)
}
