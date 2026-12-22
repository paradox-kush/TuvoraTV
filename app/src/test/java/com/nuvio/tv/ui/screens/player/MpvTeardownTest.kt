package com.nuvio.tv.ui.screens.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sentry TUVORA-ANDROID-TV-28: Back out of a stalled film waited on the demuxer's dead network read. */
class MpvTeardownTest {
    @Test(timeout = 10_000)
    fun `a stuck shutdown does not hold the caller and still finishes`() {
        val networkRead = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val finished = MpvTeardown.run(budgetMs = 50) {
            networkRead.await()
            closed.countDown()
        }
        assertFalse("the caller gave up waiting", finished)
        networkRead.countDown()
        assertTrue("the core is still closed later", closed.await(5, TimeUnit.SECONDS))
    }

    @Test(timeout = 10_000)
    fun `a healthy shutdown completes before the caller goes on`() {
        var closedOn: Thread? = null
        assertTrue("finished in budget", MpvTeardown.run(budgetMs = 5_000) { closedOn = Thread.currentThread() })
        assertNotEquals("off the caller's thread", Thread.currentThread(), closedOn)
    }

    @Test(timeout = 10_000)
    fun `a stuck shutdown does not hold up the next one and a failure reaches the handler`() {
        val stuck = CountDownLatch(1)
        MpvTeardown.run(budgetMs = 20) { stuck.await() }
        var failure: Throwable? = null
        assertTrue("next one ran", MpvTeardown.run(budgetMs = 5_000, onFailure = { failure = it }) { error("native") })
        assertTrue("failure reported", failure is IllegalStateException)
        stuck.countDown()
    }
}
