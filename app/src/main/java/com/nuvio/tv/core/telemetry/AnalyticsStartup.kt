package com.nuvio.tv.core.telemetry

import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Start-up of the analytics SDK, off the calling (main) thread.
 *
 * TUVORA-ANDROID-TV-1V (Background ANR during a headless start): `PostHog.register` right after
 * `PostHogAndroid.setup` in Application.onCreate blocked Main. Verified against the posthog-android 3.63.0 /
 * posthog 6.35.0 sources: `setup` does its file and SharedPreferences work (legacy preferences, queue folders,
 * cached remote config) on the CALLING thread, and `register` -> `PostHogSharedPreferences.setValue` takes the
 * store's lock and calls `SharedPreferences.edit()`, which waits for the prefs file to finish loading — on Main.
 * `optIn`/`optOut` write the same store.
 *
 * So every start-up SDK call runs on one [Lane], in submission order: [begin] sets the SDK up and registers the
 * super properties first, and whatever the app queues behind it (opt state, the consented start-up work, the
 * first-run funnel release, later consent changes) runs after — so nothing the app sends on purpose goes out
 * without `support_code` / `$geoip_disable`, and the order of those steps is the order they were queued.
 *
 * Thread-safety (same sources): `setup` assigns the config before the `@Volatile enabled` flag, so a capture
 * from another thread sees either a fully set-up SDK or a disabled one (then dropped, as before setup today);
 * the Android SDK posts its ProcessLifecycleOwner observer to Main itself when set up off Main.
 */
object AnalyticsStartup {

    /** The SDK calls [begin] makes. Production: PostHogAndroid.setup + PostHog.register. */
    interface Sdk {
        fun setup()
        fun register(key: String, value: Any)
    }

    /** One background thread; steps run in submission order and a failing step never stops the next. */
    class Lane(private val executor: Executor) {
        fun submit(step: () -> Unit) = executor.execute { runCatching(step) }

        companion object {
            const val THREAD_NAME = "startup-analytics"

            fun newThread(): Lane = Lane(
                Executors.newSingleThreadExecutor { r -> Thread(r, THREAD_NAME).apply { isDaemon = true } },
            )
        }
    }

    /**
     * Queues SDK setup, then [superProperties] (computed on the lane: some read prefs or ask a system service),
     * each registered in order. Returns at once.
     */
    fun begin(lane: Lane, sdk: Sdk, superProperties: () -> List<Pair<String, Any>>) {
        lane.submit {
            sdk.setup()
            superProperties().forEach { (key, value) -> runCatching { sdk.register(key, value) } }
        }
    }
}
