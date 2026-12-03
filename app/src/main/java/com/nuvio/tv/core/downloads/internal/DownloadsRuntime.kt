package com.nuvio.tv.core.downloads.internal

/** What the Android runners (not injected) need: the store for the notification, the engine to drain. */
internal class DownloadsRuntime(val store: DownloadsStore, val engine: DownloadsEngine) {
    companion object {
        @Volatile var current: DownloadsRuntime? = null
    }
}
