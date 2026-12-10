package com.nuvio.tv.core.iptv.refresh

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.contracts.HeadlessJobKind
import com.nuvio.tv.core.contracts.HeadlessWorkPlanner
import com.nuvio.tv.data.local.XtreamAccountStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Schedules the single periodic [IptvRefreshWorker]. It observes the playlist list and (re)schedules
 * the worker whenever the shortest enabled `autoRefreshHours` changes, so the run cadence tracks the
 * most-frequent playlist. When no playlist opts into auto-refresh, the worker is cancelled.
 *
 * A single periodic worker (rather than per-playlist workers) keeps scheduling simple; the worker
 * itself picks which playlists are actually due each run via [IptvRefreshDue].
 */
@Singleton
class IptvRefreshScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accountStore: XtreamAccountStore,
    private val headlessWorkPlanner: HeadlessWorkPlanner,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Last interval we scheduled (minutes), so we only UPDATE (reset the clock) when it changes. */
    private val scheduledIntervalMinutes = AtomicLong(-1L)

    /** Start observing playlists and keep the periodic worker's schedule in sync. Called once at app start. */
    fun start() {
        accountStore.accounts
            .onEach { accounts -> reschedule(accounts) }
            .launchIn(scope)
    }

    private fun reschedule(accounts: List<XtreamAccount>) {
        val candidates = accounts.map {
            RefreshCandidate(it.id, it.availableOnDevice, it.autoRefreshHours, lastRefreshMs = null)
        }
        val shortestHours = IptvRefreshDue.shortestIntervalHours(candidates)
        val wm = WorkManager.getInstance(context)

        if (shortestHours == null) {
            wm.cancelUniqueWork(WORK_NAME)
            scheduledIntervalMinutes.set(-1L)
            Log.i(TAG, "no auto-refresh playlists — worker cancelled")
            return
        }

        // WorkManager's minimum periodic interval is 15 minutes; our options start at 6h, so the
        // shortest-hours value always clears the floor, but clamp defensively.
        val intervalMinutes = (shortestHours.toLong() * 60L).coerceAtLeast(15L)
        // Constraints from the HeadlessWorkPlanner port (core.memory HeadlessWorkPolicy): a LOW-tier box only
        // re-ingests while the device is idle (Google's TV memory guide: "particularly important to call
        // setRequiresDeviceIdle(true) for low-RAM devices"),
        // so a 190 MB M3U parse never lands in a headless process mid-evening. TV is mains-powered: no
        // charging / battery constraints. The new constraints reach an already-enqueued worker through the
        // UPDATE below, which every process start takes (scheduledIntervalMinutes starts at -1).
        val plan = headlessWorkPlanner.plan(HeadlessJobKind.IPTV_REFRESH)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresCharging(plan.requiresCharging)
            .setRequiresBatteryNotLow(plan.requiresBatteryNotLow)
            .setRequiresStorageNotLow(plan.requiresStorageNotLow)
            .setRequiresDeviceIdle(plan.requiresDeviceIdle) // minSdk 24 ≥ the API 23 floor
            .build()
        val request = PeriodicWorkRequestBuilder<IptvRefreshWorker>(intervalMinutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            // Playback-active returns retry(): back off in minutes, not WorkManager's 30 s default. Idle work
            // gets no back-off (JobScheduler forbids it; WorkManager drops it), so only set it when not idle.
            .apply { plan.backoff?.let { setBackoffCriteria(BackoffPolicy.EXPONENTIAL, it.initialMs, TimeUnit.MILLISECONDS) } }
            .build()

        // Only UPDATE (which restarts the interval clock) when the interval actually changed; KEEP
        // otherwise so an unrelated playlist edit doesn't reset the timer every emission.
        val policy = if (scheduledIntervalMinutes.getAndSet(intervalMinutes) == intervalMinutes) {
            ExistingPeriodicWorkPolicy.KEEP
        } else {
            ExistingPeriodicWorkPolicy.UPDATE
        }
        wm.enqueueUniquePeriodicWork(WORK_NAME, policy, request)
        Log.i(TAG, "scheduled IPTV refresh every ${intervalMinutes}min (shortest=${shortestHours}h, policy=$policy)")
    }

    companion object {
        private const val TAG = "IptvRefreshScheduler"
        private const val WORK_NAME = "iptv_auto_refresh"
    }
}
