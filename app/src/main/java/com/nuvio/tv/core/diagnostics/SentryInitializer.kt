package com.nuvio.tv.core.diagnostics

import android.app.Application
import android.os.Build
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.data.local.SentrySettingsDataStore
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import io.sentry.android.core.SentryAndroid
import io.sentry.android.core.SentryAndroidOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

object SentryInitializer {
    private val droppedIssueText = listOf(
        "Large HTTP payload",
        "File IO on Main Thread"
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var started = false
    @Volatile private var active = false
    private val nativePlayerBlackBox = NativePlayerBlackBoxEventProcessor { NativePlayerBlackBox.crashRunFile() }

    fun start(application: Application, settings: SentrySettingsDataStore) {
        if (started) return
        started = true
        // The first emission applies the initial value: no blocking read on the main thread here
        // (Application.onCreate also runs for headless starts with a bindApplication deadline).
        scope.launch {
            // TUVORA-ANDROID-TV-R: the last run's native-player black box is set aside before Sentry starts,
            // so its tombstone backfill reads it and this run's playback cannot overwrite it first.
            NativePlayerBlackBox.rotateAtStartup(application.noBackupFilesDir)
            settings.enabled.distinctUntilChanged().collect { enabled ->
                applyEnabled(application, enabled)
            }
        }
    }

    private fun applyEnabled(application: Application, enabled: Boolean) {
        NativePlayerBlackBox.setEnabled(enabled && BuildConfig.SENTRY_DSN.isNotBlank())
        if (!enabled) {
            MainThreadStallWatchdog.stop()
            if (Sentry.isEnabled()) {
                Sentry.close()
            }
            active = false
            return
        }

        val dsn = BuildConfig.SENTRY_DSN.trim()
        if (dsn.isBlank()) return
        if (active && Sentry.isEnabled()) return

        val nativeCrashLog = NativeCrashLogEventProcessor(application.packageName, Build.VERSION.SDK_INT)
        SentryAndroid.init(application) { options ->
            options.dsn = dsn
            options.release = "${BuildConfig.APPLICATION_ID}@${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}"
            options.environment = BuildConfig.SENTRY_ENVIRONMENT
            configureCollection(options)
            options.beforeSend = SentryOptions.BeforeSendCallback { event, hint ->
                event.request = null
                event.user = null
                if (shouldDrop(event)) null else nativeCrashLog.process(nativePlayerBlackBox.process(event, hint), hint)
            }
        }

        Sentry.configureScope { scope ->
            scope.setTag("app.application_id", BuildConfig.APPLICATION_ID)
            scope.setTag("app.flavor", BuildConfig.FLAVOR)
            scope.setTag("app.build_type", BuildConfig.BUILD_TYPE)
            scope.setTag("app.version_name", BuildConfig.VERSION_NAME)
            scope.setTag("app.version_code", BuildConfig.VERSION_CODE.toString())
        }
        // Samples the main thread while it is stuck, so the next ANR report names the real cause.
        MainThreadStallWatchdog.start()
        active = true
    }

    /**
     * What Sentry collects and which crash signals it reports. Kept in one place and pinned by
     * SentryInitializerCollectionTest so an upstream merge cannot quietly widen it.
     */
    internal fun configureCollection(options: SentryAndroidOptions) {
        // Privacy: no user data and no IP inferred from the connection.
        options.isSendDefaultPii = false
        options.dataCollection.userInfo = false
        options.isAttachScreenshot = false
        options.isAttachViewHierarchy = false
        // No performance tracing: errors only, to stay inside the free event quota.
        options.tracesSampleRate = 0.0
        options.setMaxBreadcrumbs(50)
        options.setIgnoredErrors(droppedIssueText)
        options.setIgnoredTransactions(droppedIssueText)
        options.setTraceOptionsRequests(false)
        options.setEnableAutoActivityLifecycleTracing(false)
        options.setEnableTimeToFullDisplayTracing(false)
        options.setEnableFramesTracking(false)
        options.setEnablePerformanceV2(false)
        options.setEnableNetworkEventBreadcrumbs(false)
        // Crash signals: ANRs carry the full thread dump (what blocked the main thread), and native
        // crashes are read from the system tombstone on Android 12+.
        options.setReportHistoricalAnrs(false)
        options.isAttachAnrThreadDump = true
        options.isTombstoneEnabled = true
    }

    private fun shouldDrop(event: SentryEvent): Boolean {
        return eventText(event).any { text ->
            droppedIssueText.any { dropped ->
                text.contains(dropped, ignoreCase = true)
            }
        }
    }

    private fun eventText(event: SentryEvent): List<String> {
        val values = mutableListOf<String>()
        event.message?.formatted?.let(values::add)
        event.message?.message?.let(values::add)
        event.logger?.let(values::add)
        event.transaction?.let(values::add)
        event.exceptions?.forEach { exception ->
            exception.type?.let(values::add)
            exception.value?.let(values::add)
        }
        return values
    }
}
