package com.nuvio.tv.core.recordings.internal

import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.nuvio.tv.core.foreground.ForegroundServiceGate
import com.nuvio.tv.core.recordings.api.RecordingStatus
import com.nuvio.tv.core.recordings.api.RecordingsAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Keeps the process alive (foreground) while a recording runs. The foreground type is the one the manifest declares
 * for this build — mediaPlayback in the full build (owner decision), dataSync on Play (saving a programme is a
 * download; Play policy) — read back at runtime, so startForeground can never name a type the manifest lacks (that
 * throws on Android 14+). Each fire runs the repository's `fire()` in a service-owned scope; the service stops itself
 * when none is left. START_NOT_STICKY: if the system kills it, the repository's startup recovery (not a sticky
 * restart) decides what to retry.
 *
 * When Android will not let it run or stops it, the user is told which programme and why, and the Recordings screen
 * shows the same reason ([RecordingInterruptionPolicy]): a refused startForeground records BACKGROUND_NOT_ALLOWED
 * (FAILED, Retry); Android 15's dataSync budget ([onTimeout]) records TIME_LIMIT and keeps what was saved.
 */
open class RecordingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Records outcomes and posts notices that must outlive the service: after onTimeout the service stops within
     * seconds (onDestroy cancels [scope]), but the capture's outcome and its notice still land.
     */
    private val outcomeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var timedOut = false

    // Touched on the main thread only (onStartCommand and completion posts).
    private val active = HashMap<String, Job>()
    private var notifier: Job? = null
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val id = intent?.getStringExtra(AndroidRecordingAlarms.EXTRA_SCHEDULE_ID)?.takeIf { it.isNotBlank() }
        val port = RecordingsAccess.current()
        if (id == null || port == null) {
            // startForegroundService() obliges us to call startForeground even to quit.
            promote(RecordingNotifications.ongoing(this, "Recording", "Nothing to record", null, null))
            // A fire with no recordings store to run it: the schedule stays (the next app start sweeps it); say so.
            if (id != null && intent?.action != ACTION_CANCEL) RecordingNotifications.couldNotStart(this)
            finish()
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_CANCEL) {
            scope.launch {
                port.cancel(id)
                // A stale Cancel (nothing running) must not leave a started service behind.
                android.os.Handler(mainLooper).post { if (active.isEmpty()) finish() }
            }
            return START_NOT_STICKY
        }
        if (!promote(RecordingNotifications.ongoing(this, "Recording", "Starting…", null, id))) {
            // Android would not hold us in the foreground: the recording cannot run. Record why (FAILED, Retry) and
            // say so, naming the programme; the claim in the ledger keeps a second start from racing it.
            reportNotStarted(port, id, RecordingStopCause.FOREGROUND_REFUSED)
            return START_NOT_STICKY
        }
        if (active.containsKey(id)) return START_NOT_STICKY
        active[id] = scope.launch {
            val now = System.currentTimeMillis()
            port.start(now)
            port.fire(id, now)
        }.also { job -> stopWhenDone(id, job) }
        startNotifier()
        return START_NOT_STICKY
    }

    /** Refreshes the ongoing notification from the repository: title, bytes so far, a percent against the estimate. */
    private fun startNotifier() {
        if (notifier?.isActive == true) return
        val port = RecordingsAccess.current() ?: return
        notifier = scope.launch {
            combine(port.state, port.progress) { state, progress -> state to progress }
                .sample(notificationIntervalMs)
                .collect { (state, progress) ->
                    val live = state.recordings.filter { it.status == RecordingStatus.RECORDING }
                    val first = live.firstOrNull() ?: return@collect
                    val bytes = progress[first.id] ?: first.sizeBytes
                    val estimate = RecordingSpacePolicy.estimateBytes(first.programmeEndMs - first.programmeStartMs)
                    val percent = if (estimate > 0) (bytes * 100 / estimate).toInt().coerceAtMost(99) else null
                    val title = if (live.size > 1) "Recording ${live.size} shows" else first.title
                    val text = "${bytes / (1024 * 1024)} MB saved"
                    first.scheduleId?.let { sid ->
                        refresh(RecordingNotifications.ongoing(this@RecordingService, title, text, percent, sid))
                    }
                }
        }
    }

    /**
     * Enters the foreground once per start command with its first notification. Re-calling
     * startForeground on every progress sample is a background-start policy risk on Android 14+
     * (and logs a warning each time); progress goes through [refresh] instead.
     * False when Android refuses to make us foreground (started from the background without an exemption,
     * a missing foreground-service permission, or Android 15's dataSync budget already spent).
     */
    private fun promote(notification: Notification): Boolean = try {
        enterForeground(notification)
        true
    } catch (e: IllegalStateException) {
        false
    } catch (e: SecurityException) {
        false
    }

    /** Records the refusal in the ledger (a FAILED row with Retry) and tells the user, then stops when idle. */
    private fun reportNotStarted(port: com.nuvio.tv.core.recordings.api.RecordingsPort, id: String, cause: RecordingStopCause) {
        if (active.containsKey(id)) return
        active[id] = outcomeScope.launch {
            val row = port.notStarted(id, RecordingInterruptionPolicy.problemFor(cause), System.currentTimeMillis())
            row?.let(RecordingInterruptionPolicy::notice)?.let { showProblem(it, id) }
        }.also { job -> stopWhenDone(id, job) }
    }

    private fun stopWhenDone(id: String, job: Job) {
        job.invokeOnCompletion {
            android.os.Handler(mainLooper).post {
                if (active[id] === job) active.remove(id)
                if (active.isEmpty()) finish()
            }
        }
    }

    /**
     * Android 14 (shortService only, kept for symmetry) and Android 15+ (dataSync: 6 h per 24 h, behavior-changes-15)
     * call this when the foreground time is up; the service must stopSelf within a few seconds or Android raises
     * RemoteServiceException ("did not stop within its timeout").
     */
    override fun onTimeout(startId: Int) {
        onForegroundTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        onForegroundTimeout()
    }

    /**
     * Ends every running capture with TIME_LIMIT (the part saved so far is kept when it plays) and tells the user, then
     * stops: when the captures settle, or after [timeoutStopGraceMs] whatever happens (a save stuck in a blocking read
     * must not hold the service past Android's deadline; its outcome still lands from [outcomeScope]).
     */
    internal fun onForegroundTimeout() {
        if (timedOut) return
        timedOut = true
        notifier?.cancel()
        val port = RecordingsAccess.current()
        val ids = active.keys.toList()
        if (port != null) {
            val problem = RecordingInterruptionPolicy.problemFor(RecordingStopCause.TIME_LIMIT)
            for (id in ids) {
                outcomeScope.launch {
                    port.interrupt(id, problem)?.let(RecordingInterruptionPolicy::notice)?.let { showProblem(it, id) }
                }
            }
        }
        if (ids.isEmpty() || port == null) finish()
        android.os.Handler(mainLooper).postDelayed({ finish() }, timeoutStopGraceMs)
    }

    /** Seam: the single startForeground call (tests count it). */
    internal open fun enterForeground(notification: Notification) {
        ServiceCompat.startForeground(this, RecordingNotifications.ONGOING_ID, notification, foregroundType())
    }

    /** Seam: the foreground type this build's manifest declares for the service (dataSync on Play, mediaPlayback in full). */
    internal open fun foregroundType(): Int =
        foregroundTypeFor(ForegroundServiceGate.declaredForegroundTypes(this, ComponentName(this, RecordingService::class.java)))

    /** Seam: tells the user what Android did to a recording (tests capture it). */
    internal open fun showProblem(notice: RecordingInterruptionPolicy.Notice, scheduleId: String) {
        RecordingNotifications.problem(this, notice, scheduleId)
    }

    /** Seam: how long after onTimeout the service stops even if a capture has not settled. */
    internal open val timeoutStopGraceMs: Long get() = TIMEOUT_STOP_GRACE_MS

    /** Seam: progress update of the SAME ongoing notification id, no startForeground. */
    internal open fun refresh(notification: Notification) {
        try {
            NotificationManagerCompat.from(this).notify(RecordingNotifications.ONGOING_ID, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted: the foreground notification itself is unaffected.
        }
    }

    /** Seam: progress refresh cadence. */
    internal open val notificationIntervalMs: Long get() = NOTIFICATION_INTERVAL_MS

    private fun finish() {
        notifier?.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // The latest start id: a newer start that arrived meanwhile keeps the service alive.
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        // Anything still running is cancelled by the system, not the user: the repository records each
        // as STALLED and re-arms it (only an explicit cancel() is CANCELLED_BY_USER).
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_FIRE = "com.nuvio.tv.recordings.action.SERVICE_FIRE"
        const val ACTION_CANCEL = "com.nuvio.tv.recordings.action.SERVICE_CANCEL"
        private const val NOTIFICATION_INTERVAL_MS = 2_000L
        private const val TIMEOUT_STOP_GRACE_MS = 2_000L

        /**
         * The type to pass to startForeground: exactly what the manifest declares. Unknown (pre-29, or unreadable)
         * means "the manifest's types" — never a hard-coded type that one flavor's manifest lacks.
         */
        internal fun foregroundTypeFor(declared: Int?): Int =
            declared?.takeIf { it != 0 } ?: ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST

        fun fireIntent(context: Context, scheduleId: String): Intent =
            Intent(context, RecordingService::class.java).setAction(ACTION_FIRE)
                .putExtra(AndroidRecordingAlarms.EXTRA_SCHEDULE_ID, scheduleId)

        fun cancelIntent(context: Context, scheduleId: String): Intent =
            Intent(context, RecordingService::class.java).setAction(ACTION_CANCEL)
                .putExtra(AndroidRecordingAlarms.EXTRA_SCHEDULE_ID, scheduleId)
    }
}
