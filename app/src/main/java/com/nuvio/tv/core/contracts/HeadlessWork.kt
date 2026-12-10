package com.nuvio.tv.core.contracts

/** Deferrable background work this app schedules (user-started downloads are not deferrable and not here). */
enum class HeadlessJobKind {
    /** Launcher "Continue Watching" channel reconcile from the on-disk cache (JobScheduler, one-shot). */
    TV_CHANNEL_REFRESH,

    /** Periodic IPTV catalogue re-ingest (WorkManager). The heaviest headless job: M3U parse + index build. */
    IPTV_REFRESH,
}

/** Exponential back-off; JobScheduler's minimum is 10 s and it caps at 5 h. */
data class HeadlessBackoff(val initialMs: Long)

/**
 * What a scheduler should ask the OS for. [backoff] is null whenever [requiresDeviceIdle] is true:
 * JobInfo.Builder.build() THROWS for an idle job that sets back-off criteria (WorkManager silently drops
 * it instead), so a plan never carries that combination.
 */
data class HeadlessWorkPlan(
    val requiresDeviceIdle: Boolean,
    val requiresCharging: Boolean,
    val requiresBatteryNotLow: Boolean,
    val requiresStorageNotLow: Boolean,
    /** JobScheduler only: earliest run after scheduling. 0 = no delay. */
    val minLatencyMs: Long,
    /** JobScheduler only: the deadline after which every other constraint is IGNORED. null = none. */
    val overrideDeadlineMs: Long?,
    /** What `onStopJob` returns. Never true without a back-off, so a stop is never followed by an immediate rerun. */
    val rescheduleOnStop: Boolean,
    val backoff: HeadlessBackoff?,
)

/**
 * Neutral port: the constraints for a headless job on THIS device, so job services and schedulers never
 * name core.memory. Implemented by `core.memory.AndroidHeadlessWorkPlanner` (bound in core/di).
 */
interface HeadlessWorkPlanner {
    fun plan(kind: HeadlessJobKind): HeadlessWorkPlan
}
