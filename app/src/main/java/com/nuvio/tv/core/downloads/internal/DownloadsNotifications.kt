package com.nuvio.tv.core.downloads.internal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.nuvio.tv.R
import com.nuvio.tv.core.downloads.api.DownloadFormat
import com.nuvio.tv.core.downloads.api.DownloadItem
import com.nuvio.tv.core.downloads.api.DownloadStatus

/** The one ongoing notification while downloads run (Android requires it for the job / foreground worker). */
internal object DownloadsNotifications {
    const val CHANNEL_ID = "downloads"
    const val ONGOING_ID = 0x7D01

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.downloads_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.downloads_channel_description)
            },
        )
    }

    fun ongoing(context: Context, items: List<DownloadItem>): Notification {
        ensureChannel(context)
        val active = items.filter { it.status == DownloadStatus.DOWNLOADING }
        val first = active.firstOrNull()
        val total = active.sumOf { it.totalBytes ?: 0L }
        val done = active.sumOf { it.downloadedBytes }
        val launch = (context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(context.getString(R.string.downloads_channel_name))
            .setContentText(
                first?.let { context.getString(R.string.downloads_live_downloading, it.title, DownloadFormat.size(it.downloadedBytes)) }
                    ?: context.getString(R.string.downloads_live_waiting),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        if (total > 0) builder.setProgress(100, ((done * 100) / total).toInt().coerceIn(0, 100), false) else builder.setProgress(0, 0, true)
        return builder.build()
    }

    fun update(context: Context, items: List<DownloadItem>) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { manager.notify(ONGOING_ID, ongoing(context, items)) }
    }
}

