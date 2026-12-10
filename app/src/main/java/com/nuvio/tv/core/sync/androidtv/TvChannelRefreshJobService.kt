package com.nuvio.tv.core.sync.androidtv

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.nuvio.tv.core.analytics.AppExitReporter
import com.nuvio.tv.core.analytics.StartKind
import com.nuvio.tv.core.contracts.HeadlessJobKind
import com.nuvio.tv.core.contracts.HeadlessWorkPlan
import com.nuvio.tv.core.contracts.HeadlessWorkPlanner
import com.nuvio.tv.core.util.scheduleSafely
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private const val TAG = "TvChannelSync"
private const val JOB_ID_PERIODIC = 10_010
private const val JOB_ID_IMMEDIATE = 10_011

/**
 * Background job that keeps the Continue Watching preview channel in sync when the app
 * is not in the foreground. Reads from the CW enrichment cache on disk, which is
 * populated by the HomeViewModel CW pipeline during normal app usage.
 *
 * This ensures the launcher channel stays up-to-date even when the app is backgrounded,
 * using the same enriched data and settings-aware filtering as the in-app UI.
 *
 * Dependencies are obtained via Hilt EntryPoint since JobService is not a supported
 * Hilt injection target.
 */
class TvChannelRefreshJobService : JobService() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface TvChannelJobEntryPoint {
        fun channelSyncService(): AndroidTvChannelSyncService
        fun channelManager(): AndroidTvChannelManager
        fun headlessWorkPlanner(): HeadlessWorkPlanner
    }

    private var jobScope: CoroutineScope? = null

    override fun onStartJob(params: JobParameters): Boolean {
        AppExitReporter.recordStartKind(applicationContext, StartKind.TV_CHANNEL_JOB)
        val entryPoint = EntryPointAccessors.fromApplication(
            applicationContext, TvChannelJobEntryPoint::class.java
        )
        val syncService = entryPoint.channelSyncService()
        val manager = entryPoint.channelManager()

        if (!manager.isSupported()) {
            jobFinished(params, false)
            return false
        }
        // Recovery safe mode: the app is crash-looping before it reaches an interactive screen. This
        // is a headless entry point (a JobService run triggers Application.onCreate, which only takes
        // the DECISION — it does not open a startup attempt, so this run never inflates the crash-loop
        // counter). Skip the reconcile this run; the next healthy launch clears safe mode.
        if (com.nuvio.tv.core.journal.StartupJournal.isSafeMode) {
            Log.i(TAG, "recovery safe mode — skipping channel refresh")
            jobFinished(params, false)
            return false
        }

        jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        jobScope!!.launch {
            try {
                // Read from CW enrichment cache and reconcile with current settings.
                // The cache is on disk so it's available even when the app hasn't been
                // in the foreground recently.
                syncService.reconcileFromCache()
                Log.d(TAG, "Background job: reconciled from CW cache")
            } catch (e: Exception) {
                Log.w(TAG, "Background job reconcile failed", e)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        jobScope?.cancel()
        // LOW tier: never come back on stop — the box stopped us because it needs the memory, and a
        // reschedule is exactly the kill/restart loop seen in the field. The app's live observer
        // reconciles the channel on the next foreground. Above LOW the job returns through its back-off.
        return plan(applicationContext).rescheduleOnStop
    }

    companion object {
        fun cancelPeriodic(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            scheduler.cancel(JOB_ID_PERIODIC)
        }

        /** Constraints for this device (memory tier inside the port; TV boxes are mains-powered). */
        private fun plan(context: Context): HeadlessWorkPlan =
            EntryPointAccessors.fromApplication(context.applicationContext, TvChannelJobEntryPoint::class.java)
                .headlessWorkPlanner()
                .plan(HeadlessJobKind.TV_CHANNEL_REFRESH)

        /**
         * Scheduled from boot / INITIALIZE_PROGRAMS. Constraints come from the [HeadlessWorkPlanner] port: on a LOW-tier
         * box the job waits for device-idle with no deadline (a deadline overrides every constraint), instead
         * of the old fixed 5 s deadline that forced it into the boot-time memory rush.
         */
        fun scheduleImmediate(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val plan = plan(context)
            val builder = JobInfo.Builder(
                JOB_ID_IMMEDIATE,
                ComponentName(context, TvChannelRefreshJobService::class.java)
            )
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setRequiresDeviceIdle(plan.requiresDeviceIdle)
                .setRequiresCharging(plan.requiresCharging)
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                builder.setRequiresBatteryNotLow(plan.requiresBatteryNotLow)
                builder.setRequiresStorageNotLow(plan.requiresStorageNotLow)
            }
            if (plan.minLatencyMs > 0L) builder.setMinimumLatency(plan.minLatencyMs)
            plan.overrideDeadlineMs?.let { builder.setOverrideDeadline(it) }
            // Never on an idle job: JobInfo.Builder.build() throws for idle + back-off (the policy returns null then).
            plan.backoff?.let { builder.setBackoffCriteria(it.initialMs, JobInfo.BACKOFF_POLICY_EXPONENTIAL) }
            val job = runCatching { builder.build() }.getOrElse {
                Log.w(TAG, "TV channel job rejected by JobInfo.Builder: ${it.javaClass.simpleName}")
                return
            }
            if (!scheduler.scheduleSafely(job)) return
            Log.d(TAG, "Scheduled TV channel refresh (idle=${plan.requiresDeviceIdle}, deadline=${plan.overrideDeadlineMs})")
        }
    }
}
