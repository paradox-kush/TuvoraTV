package com.nuvio.tv.core.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * TUVORA-ANDROID-TV-1V: `PostHog.register` right after `PostHogAndroid.setup` in Application.onCreate blocked Main on
 * PostHog's SharedPreferences (Background ANR during a headless start on a slow box). Every start-up SDK call must run
 * on the analytics lane, never on the thread that calls [AnalyticsStartup.begin], and super properties must be
 * registered right after setup and before anything queued behind it (opt state, consented work, funnel release), so
 * no event the app sends through the SDK goes out without them.
 *
 * Red on the old shape: setup and every register ran inline on the caller (Main).
 */
class AnalyticsStartupTest {

    private class RecordingSdk : AnalyticsStartup.Sdk {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val threads: MutableList<Thread> = Collections.synchronizedList(mutableListOf())

        private fun note(call: String) {
            threads += Thread.currentThread()
            calls += call
        }

        override fun setup() = note("setup")
        override fun register(key: String, value: Any) = note("register:$key=$value")
    }

    @Test
    fun setupAndSuperPropertiesNeverRunOnTheCallingThread() {
        val sdk = RecordingSdk()
        val lane = AnalyticsStartup.Lane.newThread()
        val caller = Thread.currentThread()

        AnalyticsStartup.begin(lane, sdk) { listOf("support_code" to "ABCD", "\$geoip_disable" to true) }
        val drained = CountDownLatch(1)
        lane.submit { drained.countDown() }

        assertTrue("lane drained", drained.await(5, TimeUnit.SECONDS))
        assertTrue("SDK was called", sdk.threads.isNotEmpty())
        assertTrue("no SDK call ran on the caller thread", sdk.threads.none { it === caller })
    }

    @Test
    fun setupThenSuperPropertiesThenWhateverWasQueuedBehindThem() {
        val sdk = RecordingSdk()
        val lane = AnalyticsStartup.Lane.newThread()
        val done = CountDownLatch(1)

        AnalyticsStartup.begin(lane, sdk) { listOf("support_code" to "ABCD", "build_flavor" to "full") }
        // What NuvioApplication queues next: opt state, consented work, funnel release.
        lane.submit { sdk.calls += "opt_in" }
        lane.submit { sdk.calls += "release_funnel"; done.countDown() }

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(
            "order on the lane",
            listOf("setup", "register:support_code=ABCD", "register:build_flavor=full", "opt_in", "release_funnel"),
            sdk.calls.toList(),
        )
    }

    @Test
    fun superPropertiesAreComputedOnTheLaneNotTheCaller() {
        val sdk = RecordingSdk()
        val lane = AnalyticsStartup.Lane.newThread()
        val caller = Thread.currentThread()
        var computedOn: Thread? = null
        val done = CountDownLatch(1)

        AnalyticsStartup.begin(lane, sdk) {
            computedOn = Thread.currentThread()
            emptyList()
        }
        lane.submit { done.countDown() }

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertTrue("super properties computed off the caller", computedOn != null && computedOn !== caller)
    }

    @Test
    fun aFailingStepDoesNotStopTheLane() {
        val lane = AnalyticsStartup.Lane.newThread()
        val done = CountDownLatch(1)

        lane.submit { error("boom") }
        lane.submit { done.countDown() }

        assertTrue("later steps still run", done.await(5, TimeUnit.SECONDS))
    }
}
