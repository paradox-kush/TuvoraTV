package com.nuvio.tv.core.downloads.internal

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Starts the process-wide drain the way Android wants a user-started download run:
 * Android 14+ a user-initiated data transfer job (exempt from the dataSync foreground-service time
 * limit Android 15 added: 6 h per 24 h); earlier, a WorkManager worker running as a dataSync
 * foreground service. Both reschedule themselves when the network is the only thing missing.
 */
internal object DownloadsRunners {
    private const val TAG = "Downloads"
    const val JOB_ID = 0x7D02
    const val WORK_NAME = "tuvora-downloads"

    fun start(context: Context) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 34 && scheduleUserInitiated(app)) return
        val work = OneTimeWorkRequestBuilder<DownloadsWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, work)
    }

    @RequiresApi(34)
    private fun scheduleUserInitiated(context: Context): Boolean = try {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, DownloadsJobService::class.java))
            .setUserInitiated(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
    } catch (e: Exception) {
        // Not visible, permission missing on an odd build: fall back to the worker.
        Log.w(TAG, "user-initiated job refused: ${e.javaClass.simpleName}")
        false
    }
}

@RequiresApi(34)
class DownloadsJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var run: Job? = null

    @OptIn(FlowPreview::class)
    override fun onStartJob(params: JobParameters): Boolean {
        com.nuvio.tv.core.analytics.AppExitReporter.recordStartKind(applicationContext, com.nuvio.tv.core.analytics.StartKind.DOWNLOADS_JOB)
        val runtime = DownloadsRuntime.obtain(this) ?: return false
        setNotification(
            params, DownloadsNotifications.ONGOING_ID,
            DownloadsNotifications.ongoing(this, runtime.store.items.value), JOB_END_NOTIFICATION_POLICY_REMOVE,
        )
        run = scope.launch {
            val notifier = launch { runtime.store.items.sample(2_000).collect { DownloadsNotifications.update(this@DownloadsJobService, it) } }
            val result = runtime.engine.drain()
            notifier.cancel()
            jobFinished(params, result == DrainResult.NEEDS_NETWORK)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        run?.cancel()
        // The viewer stopped it from the system's task manager: that is a pause, not a reason to come back.
        if (params.stopReason == JobParameters.STOP_REASON_USER) {
            (com.nuvio.tv.core.downloads.api.DownloadsAccess.current() ?: runCatching {
                dagger.hilt.android.EntryPointAccessors.fromApplication(applicationContext, DownloadsEntryPoint::class.java).downloadsPort()
            }.getOrNull())?.pauseAll()
            return false
        }
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** Android 13 and below. Not a @HiltWorker: WorkManager's default factory builds it, the runtime comes from [DownloadsRuntime]. */
class DownloadsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    @OptIn(FlowPreview::class)
    override suspend fun doWork(): Result {
        com.nuvio.tv.core.analytics.AppExitReporter.recordStartKind(applicationContext, com.nuvio.tv.core.analytics.StartKind.DOWNLOADS_WORKER)
        val runtime = DownloadsRuntime.obtain(applicationContext) ?: return Result.retry()
        // setForeground makes WorkManager startForegroundService its SystemForegroundService (dataSync). Where that
        // service cannot enter the foreground (no FOREGROUND_SERVICE, or on 34+ no FOREGROUND_SERVICE_DATA_SYNC) its
        // startForeground fails and the app is killed for the broken contract. The drain then runs as ordinary
        // background work instead (WorkManager retries if stopped).
        if (com.nuvio.tv.core.foreground.ForegroundServiceGate.canWorkerEnterForeground(applicationContext)) {
            setForeground(foregroundInfo(runtime))
        }
        val result = kotlinx.coroutines.coroutineScope {
            val notifier = launch { runtime.store.items.sample(2_000).collect { DownloadsNotifications.update(applicationContext, it) } }
            runtime.engine.drain().also { notifier.cancel() }
        }
        return if (result == DrainResult.NEEDS_NETWORK) Result.retry() else Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(DownloadsRuntime.obtain(applicationContext))

    private fun foregroundInfo(runtime: DownloadsRuntime?): ForegroundInfo {
        val notification = DownloadsNotifications.ongoing(applicationContext, runtime?.store?.items?.value.orEmpty())
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(DownloadsNotifications.ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(DownloadsNotifications.ONGOING_ID, notification)
        }
    }
}

