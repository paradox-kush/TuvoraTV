package com.nuvio.tv.playback.mpv

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * B269: `pthread_mutex_lock called on a destroyed mutex` (FORTIFY SIGABRT) closing an mpv session. The stock
 * mpv-android-lib core was destroyed by forced termination on its own lane while the graceful lane could still
 * be inside a native call. The gate destroys only when no call is inside the core.
 */
class MpvNativeCloseGateTest {
    private val graceful = Executors.newSingleThreadExecutor { Thread(it, "graceful-lane") }

    @After
    fun tearDown() {
        graceful.shutdownNow()
    }

    @Test
    fun `close waits for an in-flight native call before destroying`() {
        val gate = MpvNativeCloseGate(drainTimeoutMs = 2_000)
        val inside = CountDownLatch(1)
        val callStillRunning = AtomicBoolean(false)
        val destroyedWhileCallRunning = AtomicBoolean(false)
        graceful.execute {
            gate.call {
                callStillRunning.set(true)
                inside.countDown()
                Thread.sleep(200) // e.g. `stop` blocked on a slow demuxer
                callStillRunning.set(false)
            }
        }
        assertTrue(inside.await(2, TimeUnit.SECONDS))

        val closed = gate.close { destroyedWhileCallRunning.set(callStillRunning.get()) }

        assertTrue(closed)
        assertFalse("the core was destroyed under a live call", destroyedWhileCallRunning.get())
    }

    @Test
    fun `a wedged call makes close fail without destroying, and a later close finishes the job`() {
        val gate = MpvNativeCloseGate(drainTimeoutMs = 100)
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val destroys = AtomicInteger()
        graceful.execute { gate.call { inside.countDown(); release.await(5, TimeUnit.SECONDS) } }
        assertTrue(inside.await(2, TimeUnit.SECONDS))

        assertFalse(gate.close { destroys.incrementAndGet() })
        assertEquals("never free the core under a wedged call", 0, destroys.get())

        release.countDown()
        graceful.submit {}.get(2, TimeUnit.SECONDS)
        assertTrue(gate.close { destroys.incrementAndGet() })
        assertEquals(1, destroys.get())
    }

    @Test
    fun `calls are refused once close has started, so nothing enters a dying core`() {
        val gate = MpvNativeCloseGate()
        assertTrue(gate.close { })
        val entered = AtomicBoolean(false)
        try {
            gate.call { entered.set(true) }
            fail("a call after close must be refused")
        } catch (expected: IllegalStateException) {
            // every MpvNativeCore caller maps a throw to a failure
        }
        assertFalse(entered.get())
    }

    @Test
    fun `close destroys exactly once however often it is asked`() {
        val gate = MpvNativeCloseGate()
        val destroys = AtomicInteger()
        repeat(3) { assertTrue(gate.close { destroys.incrementAndGet() }) }
        assertEquals(1, destroys.get())
    }
}
