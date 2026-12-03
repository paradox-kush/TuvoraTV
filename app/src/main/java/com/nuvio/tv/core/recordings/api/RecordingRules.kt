package com.nuvio.tv.core.recordings.api

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Recording rules beyond "record series" (competitor gap R2): a repeating time slot on a channel, and a
 * keyword that records any guide programme whose title matches. Persisted in the recordings document under
 * `rules` (an older app keeps the key verbatim and ignores it). A schedule a rule produced carries the rule's
 * id in [RecordingSchedule.seriesRuleId] (the field predates these rules; it names "the rule that made this").
 *
 * Added fields always get a default and are never renamed (the codec is lossless both ways).
 */
@Serializable
sealed interface RecordingRule {
    val id: String

    /** Occurrences the viewer skipped ([RecordingRuleIds.occurrence]), so a later evaluation does not bring them back. */
    val skipped: List<String>
}

/** How often a [RepeatingRule] fires. WEEKDAYS = Monday to Friday. */
@Serializable
enum class RepeatCadence { DAILY, WEEKDAYS, WEEKLY }

/**
 * "Record this time slot": [startMinute] past local midnight for [durationMinutes], on [channel], every day /
 * weekday / week. [weekday] is ISO-like but zero-based (0 = Monday … 6 = Sunday) and only read for WEEKLY.
 * The slot is wall-clock time in the device's zone, so 21:00 stays 21:00 across a DST change.
 */
@Serializable
@SerialName("repeat")
data class RepeatingRule(
    override val id: String,
    val channel: RecordingChannel,
    val cadence: RepeatCadence,
    val startMinute: Int,
    val durationMinutes: Int,
    /** Shown when the guide has nothing at the slot (and as the rule's name). */
    val label: String,
    val weekday: Int = 0,
    override val skipped: List<String> = emptyList(),
) : RecordingRule

/**
 * "Record anything called …": every upcoming guide programme whose title contains [keyword] as whole words
 * (case and punctuation ignored). [channels] empty = any channel the viewer has; otherwise only those.
 * [onlyNew] skips airings the guide marks as repeats and episodes already recorded or scheduled.
 */
@Serializable
@SerialName("keyword")
data class KeywordRule(
    override val id: String,
    val keyword: String,
    val channels: List<RecordingChannel> = emptyList(),
    val onlyNew: Boolean = false,
    override val skipped: List<String> = emptyList(),
) : RecordingRule

/** A guide airing on a known channel: what a repeating or keyword rule hands the repository to schedule. */
data class RuleCandidate(val channel: RecordingChannel, val listing: ListingInfo)

/** One stored guide programme a keyword search found, and the channel it is on. */
data class RuleGuideHit(val channelKey: String, val listing: ListingInfo)

/**
 * What rule evaluation reads from the stored guide. Local reads only: evaluation never fetches a guide from
 * the network, it runs when one has landed. Implemented by Live TV, provided at the composition root.
 *
 * Every read THROWS when the store cannot be read: a failure is never "no programmes" (a rule evaluated over a
 * failed read would look satisfied while it scheduled nothing).
 */
interface RecordingRuleGuide {
    /**
     * Emits whenever stored guide data changed (an ingest or a mirror sync finished, a guide override was
     * applied). An event, never a timer: rules are evaluated on it. A StateFlow's current value also counts,
     * so the first evaluation runs once at start.
     */
    val changes: Flow<Any>

    /** Programmes stored for [channelKey] overlapping [fromMs, toMs). */
    suspend fun listings(channelKey: String, fromMs: Long, toMs: Long): List<ListingInfo>

    /** Programmes whose title contains every token (lower case), on any channel the viewer can see. At most [limit]. */
    suspend fun search(tokens: List<String>, fromMs: Long, toMs: Long, limit: Int): List<RuleGuideHit>

    /** A recordable snapshot of a channel a [search] returned, or null when it cannot be recorded from here. */
    suspend fun channel(channelKey: String): RecordingChannel?
}
