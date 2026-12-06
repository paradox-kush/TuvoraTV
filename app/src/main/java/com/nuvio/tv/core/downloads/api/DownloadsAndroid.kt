package com.nuvio.tv.core.downloads.api

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import com.nuvio.tv.core.downloads.internal.AndroidDownloadVolumes
import com.nuvio.tv.core.downloads.internal.DownloadTransfer
import com.nuvio.tv.core.downloads.internal.DownloadsEngine
import com.nuvio.tv.core.downloads.internal.DownloadsRepository
import com.nuvio.tv.core.downloads.internal.DownloadsRunners
import com.nuvio.tv.core.downloads.internal.DownloadsRuntime
import com.nuvio.tv.core.downloads.internal.DownloadsStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * The Android composition of downloads on TV. Hilt builds the one port ([create], from DownloadsModule);
 * NuvioApplication publishes it to [DownloadsAccess] off Main (StartupTask.DOWNLOADS_PORT) and calls
 * [installAppStartHook] on a UI start (StartupTask.DOWNLOADS_RESUME).
 */
object DownloadsAndroid {
    /** Cheap (no I/O). [mint] turns a deferred source link (a Stalker edition) into a fresh real link, or null. */
    fun create(context: Context, mint: suspend (String) -> String?): DownloadsPort {
        val app = context.applicationContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = DownloadsStore(File(File(app.filesDir, "downloads-state"), "downloads.json"))
        val volumes = AndroidDownloadVolumes(app)
        val engine = DownloadsEngine(
            store = store,
            volumes = volumes,
            transfer = DownloadTransfer(freeBytes = volumes::freeBytes),
            mint = mint,
            isOnline = { isOnline(app) },
        )
        DownloadsRuntime.current = DownloadsRuntime(store, engine)
        return DownloadsRepository(
            store = store,
            volumes = volumes,
            engine = engine,
            prefs = app.getSharedPreferences("downloads", Context.MODE_PRIVATE),
            startRunner = { DownloadsRunners.start(app) },
            scope = scope,
        )
    }

    /**
     * Once per process, when the first Activity starts: a visible app may schedule a user-initiated job
     * or a foreground worker, so this is where interrupted downloads resume.
     */
    fun installAppStartHook(app: Application, port: () -> DownloadsPort) {
        // B322: the port lookup can wait on a Hilt lock behind background start-up work; never do it on Main.
        val kick = com.nuvio.tv.core.startup.OnceOffMain()
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                kick.fire { (port() as? DownloadsRepository)?.start() }
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
