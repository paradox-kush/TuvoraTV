package com.nuvio.tv.core.recordings.api

import com.nuvio.tv.core.recordings.internal.JavaTimeRuleCalendar
import com.nuvio.tv.core.recordings.internal.RecordingRulesRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** How a rule's last evaluation ended. Shown on the rule: a guide that could not be read is never "nothing found". */
sealed interface RuleEvaluation {
    data class Scheduled(val created: Int) : RuleEvaluation
    data object GuideUnreadable : RuleEvaluation
}

/** What screens use to make rules take effect now and to show how each rule's last evaluation went. */
interface RecordingRulesPort {
    val results: StateFlow<Map<String, RuleEvaluation>>

    /** Evaluates [ruleId] (or every rule, when null) on the rules' own scope. Event-driven: a save, a screen opening. */
    fun evaluateSoon(ruleId: String? = null)
}

/**
 * Builds the process's one [RecordingRulesPort] (a Hilt singleton in `core/di`): it starts listening for guide
 * changes at once — an event, never a timer — and lives as long as the process.
 */
object RecordingRulesAndroid {
    fun start(port: RecordingsPort, guide: RecordingRuleGuide): RecordingRulesPort {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runner = RecordingRulesRunner(port, guide, JavaTimeRuleCalendar(), clock = System::currentTimeMillis)
        runner.start(scope)
        return object : RecordingRulesPort {
            override val results: StateFlow<Map<String, RuleEvaluation>> = runner.results
            override fun evaluateSoon(ruleId: String?) {
                scope.launch {
                    try {
                        if (ruleId == null) runner.evaluateAll() else runner.evaluate(ruleId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Each rule records its own outcome; nothing else to report.
                    }
                }
            }
        }
    }
}
