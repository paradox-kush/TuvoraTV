package com.nuvio.tv.core.startup

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** B322: the downloads resume kick looked its port up on Main in onActivityStarted (a Dagger DoubleCheck lock). */
class OnceOffMainTest {

    @Test
    fun `the block runs off the calling thread`() {
        val caller = Thread.currentThread()
        var ranOn: Thread? = null
        val done = CountDownLatch(1)
        OnceOffMain().fire { ranOn = Thread.currentThread(); done.countDown() }
        assertTrue("ran", done.await(5, TimeUnit.SECONDS))
        assertNotEquals(caller, ranOn)
    }

    @Test
    fun `fires exactly once however many starts follow`() {
        val runs = AtomicInteger()
        val kick = OnceOffMain(runner = { it.run() })
        repeat(3) { kick.fire { runs.incrementAndGet() } }
        assertEquals(1, runs.get())
    }
}
