package com.nuvio.tv.core.diagnostics

/**
 * Every decision the main-thread stall watchdog makes, with no Android, Sentry or clock in it.
 *
 * Why this exists: Sentry's ANR v2 reports come from ApplicationExitInfo, whose thread dump is taken
 * when the system declares the ANR — often after the expensive work has finished, so the main thread
 * shows up Runnable in a cheap frame. The watchdog samples the main thread *while* it is stuck and
 * persists a summary into the Sentry scope, which the next launch attaches to the ANR event.
 *
 * Protocol, driven by [MainThreadStallWatchdog] once per tick:
 *  1. [onTick] with the time the outstanding ack was posted (`null` once the main thread ran it).
 *  2. If the action says [TickAction.sample], capture the main thread's stack and [recordSample] it.
 *  3. If it says [TickAction.writeScope], persist [summary]; on a [Recovery], add its breadcrumb and
 *     clear the persisted summary.
 *
 * Privacy: a summary holds durations, counts and frame names (`class.method(File:line)`) only.
 * Release builds are R8-obfuscated, so frames there need the build's mapping file to retrace.
 */
internal class MainThreadStallPolicy(
    private val stallThresholdMs: Long = 1_000L,
    private val breadcrumbThresholdMs: Long = 2_000L,
    private val scopeWriteIntervalMs: Long = 2_000L,
    private val maxSamples: Int = 40,
    private val maxReportedFrames: Int = 25,
    private val topFrameCount: Int = 3,
    private val appPackagePrefix: String = "com.nuvio",
) {
    data class Recovery(
        /** Breadcrumb message, or null when the stall was too short (or debugger-held) to be worth one. */
        val breadcrumb: String?,
        /** True when a stall summary was persisted and must now be removed. */
        val clearScope: Boolean,
    )

    data class TickAction(
        val sample: Boolean,
        val writeScope: Boolean,
        val recovery: Recovery?,
    ) {
        companion object {
            val NONE = TickAction(sample = false, writeScope = false, recovery = null)
        }
    }

    private class Sample(val frames: List<String>, val appFrame: String?)

    private var stallPendingSinceMs: Long? = null
    private var blockedMs = 0L
    private var stalledTicks = 0
    private var sampleStride = 1
    private var lastScopeWriteMs: Long? = null
    private val samples = ArrayList<Sample>()

    /**
     * @param pendingSinceMs when the outstanding no-op was posted to the main thread, or null when
     *   the main thread has already run it.
     * @param lastAckMs when the main thread last ran a posted no-op.
     */
    fun onTick(nowMs: Long, pendingSinceMs: Long?, lastAckMs: Long, debuggerAttached: Boolean): TickAction {
        val stallSince = stallPendingSinceMs
        if (debuggerAttached) {
            // A breakpoint pauses the main thread; that is never the app's fault.
            return if (stallSince == null) TickAction.NONE else finishStall(breadcrumb = null)
        }
        if (stallSince != null && pendingSinceMs != stallSince) {
            val stalledFor = maxOf(lastAckMs - stallSince, blockedMs)
            val breadcrumb = if (stalledFor >= breadcrumbThresholdMs) {
                "main thread blocked $stalledFor ms at ${hottestAppFrame() ?: "an unknown frame"}"
            } else {
                null
            }
            return finishStall(breadcrumb)
        }
        if (pendingSinceMs == null) return TickAction.NONE

        val waitedMs = nowMs - pendingSinceMs
        if (waitedMs < stallThresholdMs) return TickAction.NONE

        if (stallSince == null) {
            stallPendingSinceMs = pendingSinceMs
            stalledTicks = 0
            sampleStride = 1
            lastScopeWriteMs = null
            samples.clear()
        }
        blockedMs = waitedMs
        val sample = stalledTicks % sampleStride == 0
        stalledTicks++
        val lastWrite = lastScopeWriteMs
        val writeScope = lastWrite == null || nowMs - lastWrite >= scopeWriteIntervalMs
        if (writeScope) lastScopeWriteMs = nowMs
        return TickAction(sample = sample, writeScope = writeScope, recovery = null)
    }

    /** Records one main-thread stack. Keeps at most [maxSamples], halving them evenly when full. */
    fun recordSample(stack: Array<StackTraceElement>) {
        if (samples.size >= maxSamples) {
            val kept = samples.filterIndexed { index, _ -> index % 2 == 0 }
            samples.clear()
            samples.addAll(kept)
            sampleStride *= 2
        }
        val frames = stack.take(MAX_GROUPED_FRAMES).map(::formatFrame)
        samples.add(Sample(frames, appFrameOf(stack)))
    }

    /** The persisted summary: durations, counts and frame names only. */
    fun summary(): Map<String, Any> {
        val total = samples.size
        val topAppFrames = appFrameCounts().take(topFrameCount).map { (frame, count) -> "$frame x$count/$total" }
        val hot = hotStack()
        return linkedMapOf(
            "blocked_ms" to blockedMs,
            "samples" to total,
            "top_app_frames" to topAppFrames,
            "hot_stack" to (hot?.first?.take(maxReportedFrames) ?: emptyList<String>()),
            "hot_stack_samples" to (hot?.second ?: 0),
        )
    }

    private fun finishStall(breadcrumb: String?): TickAction {
        val wroteScope = lastScopeWriteMs != null
        stallPendingSinceMs = null
        blockedMs = 0L
        stalledTicks = 0
        sampleStride = 1
        lastScopeWriteMs = null
        samples.clear()
        return TickAction(sample = false, writeScope = false, recovery = Recovery(breadcrumb, clearScope = wroteScope))
    }

    private fun hottestAppFrame(): String? = appFrameCounts().firstOrNull()?.first

    /** App frames by how many samples they top, most first; ties keep first-seen order. */
    private fun appFrameCounts(): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Int>()
        samples.forEach { sample -> sample.appFrame?.let { counts[it] = (counts[it] ?: 0) + 1 } }
        return counts.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    /** The most frequent whole stack and its count; ties go to the one holding the hottest app frame. */
    private fun hotStack(): Pair<List<String>, Int>? {
        if (samples.isEmpty()) return null
        val hottest = hottestAppFrame()
        val groups = LinkedHashMap<List<String>, Int>()
        samples.forEach { groups[it.frames] = (groups[it.frames] ?: 0) + 1 }
        return groups.entries
            .sortedWith(
                compareByDescending<Map.Entry<List<String>, Int>> { it.value }
                    .thenByDescending { hottest != null && hottest in it.key },
            )
            .first()
            .let { it.key to it.value }
    }

    private fun appFrameOf(stack: Array<StackTraceElement>): String? {
        val frame = stack.firstOrNull { it.className.startsWith(appPackagePrefix) }
            // Release builds are obfuscated (R8 renames packages): fall back to the first frame that
            // is not platform or language runtime code.
            ?: stack.firstOrNull { element -> PLATFORM_PREFIXES.none { element.className.startsWith(it) } }
        return frame?.let(::formatFrame)
    }

    companion object {
        /** Frames kept per sample for grouping; deep enough to tell stacks apart, bounded in memory. */
        private const val MAX_GROUPED_FRAMES = 64

        private val PLATFORM_PREFIXES = listOf(
            "java.", "javax.", "sun.", "jdk.", "libcore.", "dalvik.", "android.", "com.android.",
            "kotlin.", "kotlinx.", "androidx.", "org.apache.harmony.",
        )

        /** `class.method(File:line)`, the shape stack traces and R8 retrace both use. */
        fun formatFrame(element: StackTraceElement): String {
            val location = when {
                element.isNativeMethod -> "Native Method"
                element.fileName == null -> "Unknown Source"
                element.lineNumber >= 0 -> "${element.fileName}:${element.lineNumber}"
                else -> element.fileName
            }
            return "${element.className}.${element.methodName}($location)"
        }
    }
}
