package com.nuvio.tv.core.recordings.internal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.nuvio.tv.core.recordings.api.RecordingsAccess
import com.nuvio.tv.core.recordings.api.RecordingsPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * An alarm went off: hand the schedule id to the foreground service. An EXACT alarm may start a
 * foreground service from the background; an INEXACT one can be refused (Android 12+). A refusal is
 * recorded as BACKGROUND_NOT_ALLOWED (a FAILED row with Retry on the Recordings screen) and the user
 * is told which programme could not be recorded ([RecordingInterruptionPolicy]).
 */
class RecordingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val id = intent?.getStringExtra(AndroidRecordingAlarms.EXTRA_SCHEDULE_ID)?.takeIf { it.isNotBlank() } ?: return
        try {
            RecordingServiceLaunch.start(context, RecordingService.fireIntent(context, id), RecordingStartOrigin.ALARM)
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) and the pre-31 background-start limit both land here.
            refused(context, id)
        } catch (e: SecurityException) {
            refused(context, id)
        }
    }

    private fun refused(context: Context, id: String) {
        val port = RecordingsAccess.current()
        if (port == null) {
            // Nowhere to record it: the schedule stays and the next app start sweeps it.
            RecordingNotifications.couldNotStart(context)
            return
        }
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                reportRefused(port, id, System.currentTimeMillis())?.let { RecordingNotifications.problem(app, it, id) }
            } finally {
                pending.finish()
            }
        }
    }

    internal companion object {
        /** Records the refusal and returns what to tell the user; null when nothing was recorded (gone, or already running). */
        suspend fun reportRefused(port: RecordingsPort, id: String, nowMs: Long): RecordingInterruptionPolicy.Notice? =
            port.notStarted(id, RecordingInterruptionPolicy.problemFor(RecordingStopCause.START_REFUSED), nowMs)
                ?.let(RecordingInterruptionPolicy::notice)
    }
}
