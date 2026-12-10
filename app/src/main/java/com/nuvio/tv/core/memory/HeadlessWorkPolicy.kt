package com.nuvio.tv.core.memory

import android.content.Context
import com.nuvio.tv.core.contracts.HeadlessBackoff
import com.nuvio.tv.core.contracts.HeadlessJobKind
import com.nuvio.tv.core.contracts.HeadlessWorkPlan
import com.nuvio.tv.core.contracts.HeadlessWorkPlanner
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure decision for headless background work, by memory tier and job kind (house pattern:
 * [MemoryTierPolicy]). Field finding 2026-12-10: ~88% of TV "low-memory kills" are processes with no
 * screen killed within 30 s of start at PERCEPTIBLE importance (job-bound), on 1.3–2 GB boxes. The
 * launcher-channel job ran on a 5 s deadline (which overrides every constraint) right after boot, and
 * `onStopJob` asked to be rescheduled, so a box under pressure killed and restarted the process repeatedly.
 *
 * Sources (checked 2026-12-10):
 * - developer.android.com/training/tv/playback/memory, "Jobs and Alarms": "It's particularly important to
 *   call setRequiresDeviceIdle(true) for low-RAM devices"; keep a regular job under 30 MB.
 * - JobInfo.Builder reference: idle = "not currently being used interactively"; a back-off on an idle job
 *   throws in build(); setOverrideDeadline ignores all other constraints once passed; the charging
 *   constraint is satisfied by "a non-battery-powered device connected to permanent power, such as Android
 *   TV devices".
 * - WorkManager SystemJobInfoConverter: skips setBackoffCriteria when the work requires device idle.
 *
 * Rules:
 * - LOW: wait for device-idle, no deadline, no back-off, never reschedule on stop.
 * - MID/HIGH: no idle constraint; the launcher job waits past the boot rush on MID; a stopped job comes
 *   back only through an explicit back-off (minutes), never immediately.
 * - Charging (LOW) / battery-not-low only when [batteryPowered]; a TV box passes false.
 */
object HeadlessWorkPolicy {

    fun plan(tier: MemoryTier, kind: HeadlessJobKind, batteryPowered: Boolean): HeadlessWorkPlan {
        val idle = tier == MemoryTier.LOW
        return HeadlessWorkPlan(
            requiresDeviceIdle = idle,
            requiresCharging = batteryPowered && idle,
            requiresBatteryNotLow = batteryPowered,
            requiresStorageNotLow = kind == HeadlessJobKind.IPTV_REFRESH,
            minLatencyMs = if (!idle && kind == HeadlessJobKind.TV_CHANNEL_REFRESH && tier == MemoryTier.MID) {
                MID_CHANNEL_LATENCY_MS
            } else {
                0L
            },
            overrideDeadlineMs = when {
                idle -> null // a deadline would override the idle constraint
                kind != HeadlessJobKind.TV_CHANNEL_REFRESH -> null
                tier == MemoryTier.MID -> MID_CHANNEL_DEADLINE_MS
                else -> HIGH_CHANNEL_DEADLINE_MS // unchanged from before on roomy boxes
            },
            rescheduleOnStop = !idle,
            backoff = if (idle) null else HeadlessBackoff(
                initialMs = when (kind) {
                    HeadlessJobKind.TV_CHANNEL_REFRESH -> 60_000L
                    HeadlessJobKind.IPTV_REFRESH -> 15 * 60_000L
                },
            ),
        )
    }

    const val MID_CHANNEL_LATENCY_MS = 30_000L
    const val MID_CHANNEL_DEADLINE_MS = 10 * 60_000L
    const val HIGH_CHANNEL_DEADLINE_MS = 5_000L
}

/** The [HeadlessWorkPlanner] port on a TV box: tier from [AndroidMemoryTierProbe], always mains-powered. */
@Singleton
class AndroidHeadlessWorkPlanner @Inject constructor(
    @ApplicationContext private val context: Context,
) : HeadlessWorkPlanner {
    override fun plan(kind: HeadlessJobKind): HeadlessWorkPlan =
        HeadlessWorkPolicy.plan(AndroidMemoryTierProbe.tier(context), kind, batteryPowered = false)
}
