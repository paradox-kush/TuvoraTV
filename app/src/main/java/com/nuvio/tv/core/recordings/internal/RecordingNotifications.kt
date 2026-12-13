package com.nuvio.tv.core.recordings.internal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.nuvio.tv.R

/** The notifications of the recordings feature: the ongoing capture, and "could not start". */
internal object RecordingNotifications {
    const val CHANNEL_ID = "recordings"
    const val ONGOING_ID = 0x7EC0
    private const val COULD_NOT_START_ID = 0x7EC1
    private const val PROBLEM_ID = 0x7EC2

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Recordings", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun openApp(context: Context): PendingIntent {
        // The package's own launch intent (LEANBACK or LAUNCHER), never a hard-coded activity.
        val launch = (context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * [percent] null = no estimate (indeterminate bar). [cancelScheduleId] adds the Cancel action
     * (a service intent, so it works with the app closed).
     */
    fun ongoing(context: Context, title: String, text: String, percent: Int?, cancelScheduleId: String?): Notification {
        ensureChannel(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openApp(context))
        if (percent == null) builder.setProgress(0, 0, true) else builder.setProgress(100, percent.coerceIn(0, 100), false)
        if (cancelScheduleId != null) {
            val cancel = PendingIntent.getService(
                context, cancelScheduleId.hashCode(), RecordingService.cancelIntent(context, cancelScheduleId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "Cancel", cancel)
        }
        return builder.build()
    }

    /**
     * Shown when Android refused to start a recording and the recordings store was not reachable to record it (the
     * app was not initialised). The schedule stays; opening the app runs it (the overdue sweep).
     */
    fun couldNotStart(context: Context) {
        post(
            context, COULD_NOT_START_ID, null,
            RecordingInterruptionPolicy.Notice(
                title = "Recording couldn't start",
                text = "Android didn't let Tuvora record in the background. Open Tuvora to record it.",
            ),
        )
    }

    /**
     * What Android did to one recording ([RecordingInterruptionPolicy.notice]): one notification per schedule (tagged
     * by its id), so two stopped recordings are two notices. It stays until the user opens or clears it (DR-12/DR-50).
     */
    fun problem(context: Context, notice: RecordingInterruptionPolicy.Notice, scheduleId: String) {
        post(context, PROBLEM_ID, scheduleId, notice)
    }

    private fun post(context: Context, id: Int, tag: String?, notice: RecordingInterruptionPolicy.Notice) {
        ensureChannel(context)
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.text))
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()
        try {
            NotificationManagerCompat.from(context).notify(tag, id, n)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted: the Recordings screen still shows the reason.
        }
    }
}
