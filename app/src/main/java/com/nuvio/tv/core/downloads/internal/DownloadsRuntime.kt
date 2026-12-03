package com.nuvio.tv.core.downloads.internal

import android.content.Context
import com.nuvio.tv.core.downloads.api.DownloadsPort
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/** What the Android runners (not injected) need: the store for the notification, the engine to drain. */
internal class DownloadsRuntime(val store: DownloadsStore, val engine: DownloadsEngine) {
    companion object {
        @Volatile var current: DownloadsRuntime? = null

        /**
         * The runtime, building the port through Hilt when this process has not yet (a persisted job or a
         * worker restarted in a fresh, headless process can run before the BACKGROUND startup task). Cheap: no I/O.
         */
        fun obtain(context: Context): DownloadsRuntime? = current ?: runCatching {
            EntryPointAccessors.fromApplication(context.applicationContext, DownloadsEntryPoint::class.java).downloadsPort()
            current
        }.getOrNull()
    }
}

/** Lets the job / worker reach the one Hilt-built port without field injection. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface DownloadsEntryPoint {
    fun downloadsPort(): DownloadsPort
}
