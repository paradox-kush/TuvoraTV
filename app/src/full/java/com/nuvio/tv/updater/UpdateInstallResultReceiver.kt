package com.nuvio.tv.updater

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import java.io.File

private const val TAG = "UpdateInstall"

/**
 * Receives the outcome of an update install session. A confirmation request is shown only for installs the user
 * started; a background install that still needs confirmation is dropped and the downloaded APK waits for the banner.
 * A failed session is retried without dex metadata, then falls back to the system installer screen. A session the
 * user declined, or that was abandoned on purpose, is left alone so the user is not asked again.
 */
class UpdateInstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val background = intent.getBooleanExtra(EXTRA_BACKGROUND, false)
        val withDexMetadata = intent.getBooleanExtra(EXTRA_WITH_DEX_METADATA, false)
        val apkFile = intent.getStringExtra(EXTRA_APK_PATH)?.let(::File)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(TAG, "Session $sessionId status=$status background=$background dm=$withDexMetadata message=$message")

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (background) {
                    runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
                } else {
                    confirmationIntent(intent)?.let { confirm ->
                        runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            .onFailure {
                                Log.w(TAG, "Install confirmation screen unavailable", it)
                                runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
                                retryAfterFailure(context, apkFile, background = false, withDexMetadata = false)
                            }
                    }
                }
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateRelaunchReceiver.cancelReopen(context)
            else -> {
                UpdateRelaunchReceiver.cancelReopen(context)
                retryAfterFailure(context, apkFile, background, withDexMetadata)
            }
        }
    }

    /**
     * The retry copies the APK into a new session (or opens the system installer): never on Main, where onReceive runs.
     * goAsync keeps the process alive until the background thread is done.
     */
    private fun retryAfterFailure(context: Context, apkFile: File?, background: Boolean, withDexMetadata: Boolean) {
        val retry = InstallRetryPolicy.decide(
            apkExists = apkFile != null && apkFile.exists(),
            background = background,
            withDexMetadata = withDexMetadata,
        )
        if (retry == InstallRetryPolicy.Retry.None || apkFile == null) return
        val appContext = context.applicationContext
        val pending = goAsync()
        InstallRetryPolicy.runRetry(
            retry = retry,
            runOffMain = { work -> Thread(work, "update-install-retry").start() },
            perform = { what ->
                runCatching {
                    when (what) {
                        InstallRetryPolicy.Retry.SessionWithoutDexMetadata ->
                            ApkInstaller.install(appContext, apkFile, background, withDexMetadata = false)
                        InstallRetryPolicy.Retry.SystemInstaller -> ApkInstaller.launchSystemInstaller(appContext, apkFile)
                        InstallRetryPolicy.Retry.None -> Unit
                    }
                }.onFailure { Log.w(TAG, "Update install retry failed", it) }
            },
            onDone = { pending.finish() },
        )
    }

    private fun confirmationIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    companion object {
        private const val EXTRA_APK_PATH = "com.nuvio.tv.updater.APK_PATH"
        private const val EXTRA_BACKGROUND = "com.nuvio.tv.updater.BACKGROUND"
        private const val EXTRA_WITH_DEX_METADATA = "com.nuvio.tv.updater.WITH_DEX_METADATA"

        fun statusReceiver(
            context: Context,
            sessionId: Int,
            apkFile: File,
            background: Boolean,
            withDexMetadata: Boolean
        ): PendingIntent {
            val intent = Intent(context, UpdateInstallResultReceiver::class.java)
                .putExtra(EXTRA_APK_PATH, apkFile.absolutePath)
                .putExtra(EXTRA_BACKGROUND, background)
                .putExtra(EXTRA_WITH_DEX_METADATA, withDexMetadata)
            // The installer adds the status extras, so the intent has to stay mutable.
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            return PendingIntent.getBroadcast(
                context,
                sessionId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
            )
        }
    }
}
