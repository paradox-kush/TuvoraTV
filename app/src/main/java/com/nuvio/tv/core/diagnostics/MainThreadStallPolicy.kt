package com.nuvio.tv.core.diagnostics

/**
 * Every decision the main-thread stall watchdog makes, with no Android, Sentry or clock in it.
 *
 * Why this exists: Sentry's ANR reports come from ApplicationExitInfo, whose thread dump is taken when the
 * system declares the ANR - often after the expensive work has finished. The watchdog notes *how* the main
 * thread was stuck while it was stuck, and the next launch attaches that to the ANR event.
 *
 * It never reads the main thread's stack. Doing so makes ART suspend the thread, and ART aborts the whole
 * process when a thread does not stop in time - which a stuck one may not (TUVORA-ANDROID-TV-2F / TV-R: this
 * watchdog crashed the app it was watching). [Probe] holds only facts the kernel and the VM give away
 * without stopping anything; the stack itself still comes from the system's own ANR trace.
 *
 * Protocol, driven by [MainThreadStallWatchdog] once per tick:
 *  1. [onTick] with the time the outstanding ack was posted (`null` once the main thread ran it).
 *  2. If the action says [TickAction.sample], probe the main thread and [recordSample] it.
 *  3. If it says [TickAction.writeScope], persist [summary]; on a [Recovery], add its breadcrumb and
 *     clear the persisted summary.
 *
 * Privacy: a summary holds durations, counts and closed state names only.
 */
internal class MainThreadStallPolicy(
    private val stallThresholdMs: Long = 1_000L,
    private val breadcrumbThresholdMs: Long = 2_000L,
    private val scopeWriteIntervalMs: Long = 2_000L,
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

    /** One look at the main thread. [cpuMs] and [diskFaults] are totals since the thread started. */
    data class Probe(
        val atMs: Long,
        val javaState: Thread.State?,
        val kernelState: Char?,
        val cpuMs: Long?,
        val diskFaults: Long?,
    )

    private var stallPendingSinceMs: Long? = null
    private var blockedMs = 0L
    private var lastScopeWriteMs: Long? = null
    private var firstProbe: Probe? = null
    private var lastProbe: Probe? = null
    private var probes = 0
    private val javaStates = LinkedHashMap<Thread.State, Int>()
    private var diskWaits = 0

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
                "main thread blocked $stalledFor ms, ${cause()}"
            } else {
                null
            }
            return finishStall(breadcrumb)
        }
        if (pendingSinceMs == null) return TickAction.NONE

        val waitedMs = nowMs - pendingSinceMs
        if (waitedMs < stallThresholdMs) return TickAction.NONE

        if (stallSince == null) {
            clearStall()
            stallPendingSinceMs = pendingSinceMs
        }
        blockedMs = waitedMs
        val lastWrite = lastScopeWriteMs
        val writeScope = lastWrite == null || nowMs - lastWrite >= scopeWriteIntervalMs
        if (writeScope) lastScopeWriteMs = nowMs
        return TickAction(sample = true, writeScope = writeScope, recovery = null)
    }

    /** Folds one probe into running counts, so a stall of any length costs the same memory. */
    fun recordSample(probe: Probe) {
        if (firstProbe == null) firstProbe = probe
        lastProbe = probe
        probes++
        probe.javaState?.let { javaStates[it] = (javaStates[it] ?: 0) + 1 }
        if (probe.kernelState == KERNEL_DISK_WAIT) diskWaits++
    }

    /** The persisted summary: durations, counts and closed state names only. */
    fun summary(): Map<String, Any> = linkedMapOf(
        "blocked_ms" to blockedMs,
        "samples" to probes,
        "cause" to cause(),
        "cpu_ms" to (cpuUsedMs() ?: -1L),
        "disk_faults" to (diskFaults() ?: -1L),
        "disk_waits" to diskWaits,
        "java_states" to javaStates.entries.sortedByDescending { it.value }.map { "${it.key.name.lowercase()} x${it.value}" },
    )

    /**
     * What held the main thread, as far as probes can tell. Between the first and last probe:
     * mostly on the CPU is our own work; waiting on disk (including memory swapped out) and runnable
     * without getting the CPU are the device; blocked and waiting are another thread's.
     */
    private fun cause(): String {
        val first = firstProbe
        val last = lastProbe
        if (first == null || last == null) return "unknown"
        val span = last.atMs - first.atMs
        val cpu = cpuUsedMs()
        val state = javaStates.maxByOrNull { it.value }?.key
        return when {
            cpu != null && span > 0 && cpu * 2 >= span -> "busy"
            diskWaits * 2 >= probes -> "disk"
            state == Thread.State.BLOCKED -> "lock"
            state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING -> "waiting"
            state == Thread.State.RUNNABLE && last.kernelState == KERNEL_RUNNABLE && span > 0 -> "starved"
            state == Thread.State.RUNNABLE -> "native_call"
            else -> "unknown"
        }
    }

    private fun cpuUsedMs(): Long? = delta { it.cpuMs }

    private fun diskFaults(): Long? = delta { it.diskFaults }

    private inline fun delta(value: (Probe) -> Long?): Long? {
        val from = firstProbe?.let(value) ?: return null
        val to = lastProbe?.let(value) ?: return null
        return (to - from).coerceAtLeast(0L)
    }

    private fun finishStall(breadcrumb: String?): TickAction {
        val wroteScope = lastScopeWriteMs != null
        clearStall()
        return TickAction(sample = false, writeScope = false, recovery = Recovery(breadcrumb, clearScope = wroteScope))
    }

    private fun clearStall() {
        stallPendingSinceMs = null
        blockedMs = 0L
        lastScopeWriteMs = null
        firstProbe = null
        lastProbe = null
        probes = 0
        javaStates.clear()
        diskWaits = 0
    }

    companion object {
        private const val KERNEL_DISK_WAIT = 'D'
        private const val KERNEL_RUNNABLE = 'R'

        /**
         * A probe from `/proc/self/task/<tid>/stat` (null when it could not be read). The second field is
         * the thread name in brackets and may hold spaces or brackets, so fields count from the last `)`.
         */
        fun probeOf(atMs: Long, javaState: Thread.State?, statLine: String?, ticksPerSecond: Long): Probe {
            val fields = statLine?.substringAfterLast(')', "")?.trim()?.split(' ').orEmpty()
            // proc(5): state is field 3, majflt 12, utime 14, stime 15; index 0 here is field 3.
            val userTicks = fields.getOrNull(11)?.toLongOrNull()
            val systemTicks = fields.getOrNull(12)?.toLongOrNull()
            val cpuMs = if (userTicks != null && systemTicks != null && ticksPerSecond > 0) {
                (userTicks + systemTicks) * 1_000L / ticksPerSecond
            } else {
                null
            }
            return Probe(
                atMs = atMs,
                javaState = javaState,
                kernelState = fields.firstOrNull()?.singleOrNull(),
                cpuMs = cpuMs,
                diskFaults = fields.getOrNull(9)?.toLongOrNull(),
            )
        }
    }
}
