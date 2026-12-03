package com.nuvio.tv.playback.core

import kotlin.math.roundToInt

// Fork (B316): what a live display switch reports, and the link from a later freeze back to it.
// Wire values and numbers only: no host, URL or channel name.

enum class LiveSwitchOutcome(val wire: String) {
    VERIFIED("verified"),
    TIMEOUT("timeout"),
    DECLINED("declined"),
}

data class LiveDisplaySwitchReport(
    val decision: LiveDisplaySwitchPolicy.Decision,
    val fromHz: Float?,
    val toHz: Float?,
    val contentFps: Float?,
    val devicePref: DeviceMatchPreference,
    val appSetting: LiveFrameRateSetting,
    /** Only for [LiveDisplaySwitchPolicy.Decision.SWITCH]. */
    val outcome: LiveSwitchOutcome? = null,
    val switchMs: Long? = null,
    val paused: Boolean = false,
) {
    fun toProperties(): Map<String, Any> = buildMap {
        put("decision", decision.wire)
        fromHz?.let { put("from_hz", round3(it)) }
        toHz?.let { put("to_hz", round3(it)) }
        contentFps?.let { put("content_fps", round3(it)) }
        put("device_pref", devicePref.wire)
        put("app_setting", appSetting.wire)
        outcome?.let { put("outcome", it.wire) }
        switchMs?.let { put("switch_ms", it) }
        put("paused", paused)
    }

    /** `display_switch from=60 to=50 outcome=verified ms=1400` fields for the on-device trail. */
    fun toBreadcrumbFields(): Map<String, Any> = toProperties()

    private fun round3(v: Float): Double = (v * 1000.0).roundToInt() / 1000.0
}

/** Process-wide memory of the latest completed live switch, so a later freeze can name it. */
object LiveDisplaySwitchLog {
    /** Monotonic, JVM-safe. */
    internal var clockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    @Volatile
    private var lastAtMs: Long? = null

    @Volatile
    private var lastOutcome: LiveSwitchOutcome? = null

    fun recordSwitch(outcome: LiveSwitchOutcome) {
        lastOutcome = outcome
        lastAtMs = clockMs()
    }

    fun correlation(): LiveDisplaySwitchCorrelation.Result? =
        LiveDisplaySwitchCorrelation.within(lastAtMs, lastOutcome, clockMs())

    /** Extra properties for any live freeze, stall or reconnect event; empty when no recent switch. */
    fun correlationProperties(): Map<String, Any> = correlation()?.toProperties().orEmpty()

    internal fun resetForTest() {
        lastAtMs = null
        lastOutcome = null
        clockMs = { System.nanoTime() / 1_000_000L }
    }
}

object LiveDisplaySwitchCorrelation {
    const val WINDOW_MS = 60_000L

    data class Result(val msSinceSwitch: Long, val outcome: LiveSwitchOutcome) {
        fun toProperties(): Map<String, Any> = mapOf(
            "ms_since_display_switch" to msSinceSwitch,
            "display_switch_outcome" to outcome.wire,
        )
    }

    /** Null when there was no switch, or it was more than [WINDOW_MS] ago. */
    fun within(switchedAtMs: Long?, outcome: LiveSwitchOutcome?, nowMs: Long): Result? {
        if (switchedAtMs == null || outcome == null) return null
        val since = nowMs - switchedAtMs
        if (since < 0 || since > WINDOW_MS) return null
        return Result(since, outcome)
    }
}

/** Keeps live display-switch events to one per tune and bounds the skip chatter. */
class LiveDisplaySwitchReportLimiter(
    private val maxSkipsPerHour: Int = 20,
) {
    private var lastGeneration: Long? = null
    private val skipTimesMs = ArrayDeque<Long>()

    fun shouldReport(generation: Long, decision: LiveDisplaySwitchPolicy.Decision, nowMs: Long): Boolean {
        if (decision == LiveDisplaySwitchPolicy.Decision.GUIDE_NEVER_SWITCHES) return false
        if (lastGeneration == generation) return false
        if (!decision.switches) {
            while (skipTimesMs.isNotEmpty() && nowMs - skipTimesMs.first() > HOUR_MS) skipTimesMs.removeFirst()
            if (skipTimesMs.size >= maxSkipsPerHour) return false
            skipTimesMs.addLast(nowMs)
        }
        lastGeneration = generation
        return true
    }

    private companion object {
        const val HOUR_MS = 60L * 60L * 1000L
    }
}

/** Where a finished live switch decision goes. */
fun interface LiveDisplaySwitchSink {
    fun report(report: LiveDisplaySwitchReport)

    object None : LiveDisplaySwitchSink {
        override fun report(report: LiveDisplaySwitchReport) = Unit
    }
}

/** Decides when the watchdogs must ignore a window because the display was re-syncing. */
object DisplaySwitchWatchdogPolicy {
    /** The TV's HDMI re-sync can outlast the display callback; keep ignoring this long after the hold ends. */
    const val SETTLE_GRACE_MS = 3_000L

    fun shouldIgnoreWindow(holdActive: Boolean, holdEndedAtMs: Long?, nowMs: Long, windowMs: Long): Boolean {
        if (holdActive) return true
        val ended = holdEndedAtMs ?: return false
        return nowMs - ended in 0 until (windowMs + SETTLE_GRACE_MS)
    }
}
