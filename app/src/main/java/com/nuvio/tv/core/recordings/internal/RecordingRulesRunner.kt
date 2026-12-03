package com.nuvio.tv.core.recordings.internal

import android.util.Log
import com.nuvio.tv.core.recordings.api.KeywordRule
import com.nuvio.tv.core.recordings.api.RecordingChannel
import com.nuvio.tv.core.recordings.api.RecordingRule
import com.nuvio.tv.core.recordings.api.RecordingRuleGuide
import com.nuvio.tv.core.recordings.api.RecordingsPort
import com.nuvio.tv.core.recordings.api.RepeatingRule
import com.nuvio.tv.core.recordings.api.RuleCandidate
import com.nuvio.tv.core.recordings.api.RuleEvaluation
import com.nuvio.tv.core.recordings.api.SeriesRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Evaluates every recording rule when the stored guide changes — an event ([RecordingRuleGuide.changes]), never a
 * timer (repo-root CLAUDE.md, recurring network work). Evaluation is local reads only: one stored-guide read per
 * series/repeating rule and one title search per keyword rule; with no rules it reads nothing at all.
 *
 * Runs on the process scope it is started on (rules must keep scheduling while no screen is open), one evaluation
 * at a time: guide events that arrive during one are conflated into a single follow-up.
 *
 * Every rule ends with a [RuleEvaluation]: Scheduled(n) or GuideUnreadable — a failed read is shown as such on the
 * rule, never as "nothing matched".
 */
class RecordingRulesRunner(
    private val port: RecordingsPort,
    private val guide: RecordingRuleGuide,
    private val calendar: RuleCalendar,
    private val clock: () -> Long,
) {
    private val gate = Mutex()
    private val _results = MutableStateFlow<Map<String, RuleEvaluation>>(emptyMap())
    val results: StateFlow<Map<String, RuleEvaluation>> = _results.asStateFlow()

    /** Listens for guide changes on [scope]. The returned job is the subscription; cancel it to stop. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        guide.changes.conflate().collect {
            try {
                evaluateAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The recordings store could not be read; the next guide event asks again.
                Log.w(TAG, "rules evaluation skipped: ${e::class.simpleName}")
            }
        }
    }

    /** Evaluates every rule now (a guide change, the Live TV screen opening, a rule saved). */
    suspend fun evaluateAll() = gate.withLock {
        val now = clock()
        if (!port.state.value.loaded) port.start(now)
        val state = port.state.value
        for (rule in state.series) record(rule.id) { evaluateSeries(rule, now) }
        for (rule in state.rules) record(rule.id) { evaluateRule(rule, now) }
        // Results of rules that no longer exist are dropped.
        val live = (state.series.map { it.id } + state.rules.map { it.id }).toSet()
        _results.update { it.filterKeys { id -> id in live } }
    }

    /** Evaluates one rule now (just saved). */
    suspend fun evaluate(ruleId: String) = gate.withLock {
        val now = clock()
        val state = port.state.value
        state.series.firstOrNull { it.id == ruleId }?.let { r -> record(r.id) { evaluateSeries(r, now) } }
        state.rules.firstOrNull { it.id == ruleId }?.let { r -> record(r.id) { evaluateRule(r, now) } }
    }

    private suspend fun record(ruleId: String, block: suspend () -> Int) {
        val outcome = try {
            RuleEvaluation.Scheduled(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Type only: a store error can quote a provider URL.
            Log.w(TAG, "rule evaluation failed: ${e::class.simpleName}")
            RuleEvaluation.GuideUnreadable
        }
        _results.update { it + (ruleId to outcome) }
    }

    private suspend fun evaluateSeries(rule: SeriesRule, now: Long): Int {
        val listings = guide.listings(rule.channel.key, now, now + RecordingRulePolicy.HORIZON_MS)
        if (listings.isEmpty()) return 0
        return port.expandSeries(rule.id, listings, now).size
    }

    private suspend fun evaluateRule(rule: RecordingRule, now: Long): Int = when (rule) {
        is RepeatingRule -> {
            // The guide only names the slot; a slot is recorded even when the guide has nothing there.
            val listings = guide.listings(rule.channel.key, now - DAY_MS, now + RecordingRulePolicy.HORIZON_MS)
            port.applyRule(rule.id, RecordingRulePolicy.repeatingCandidates(rule, now, calendar, listings), now).size
        }
        is KeywordRule -> {
            val tokens = RecordingRulePolicy.searchTokens(rule.keyword)
            if (tokens.isEmpty()) {
                0
            } else {
                val hits = guide.search(tokens, now, now + RecordingRulePolicy.HORIZON_MS, RecordingRulePolicy.SEARCH_LIMIT)
                val wanted = RecordingRulePolicy.keywordHits(rule, hits, now)
                val named = rule.channels.associateBy { it.key }
                val resolved = HashMap<String, RecordingChannel?>()
                val candidates = wanted.mapNotNull { hit ->
                    val channel = named[hit.channelKey]
                        ?: resolved.getOrPut(hit.channelKey) { guide.channel(hit.channelKey) }
                        ?: return@mapNotNull null
                    RuleCandidate(channel, hit.listing)
                }
                port.applyRule(rule.id, candidates, now).size
            }
        }
    }

    private companion object {
        const val TAG = "RecordingRules"
        const val DAY_MS = 24L * 60 * 60_000
    }
}
