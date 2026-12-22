package com.nuvio.tv.ui.screens.player

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 12-22: a stuck libmpv froze the TV through a position read on Main, before Back was pressed. */
class MpvCallLaneTest {
    /** The calling thread plays Main. JUnit runs a test with a timeout on its own thread, so ask here, not in a field. */
    private fun lane(budgetMs: Long = 100, backgroundMs: Long = 5_000): MpvCallLane {
        val main = Thread.currentThread()
        return MpvCallLane({ Thread.currentThread() === main }, budgetMs, backgroundMs)
    }

    private fun MpvCallLane.stick(): CountDownLatch {
        val release = CountDownLatch(1)
        write { release.await() }
        return release
    }

    @Test(timeout = 10_000)
    fun `a stuck core costs Main one short wait and then nothing`() {
        val lane = lane()
        assertEquals("healthy read", 42.0, lane.read("time-pos") { 42.0 }!!, 0.0)
        val release = lane.stick()

        val startedAt = System.nanoTime()
        repeat(200) { assertEquals("last known position", 42.0, lane.read("time-pos") { 99.0 }!!, 0.0) }
        repeat(200) { lane.write { } }
        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue("one budget, not one per call: $tookMs ms", tookMs < 1_000)

        release.countDown()
        assertEquals("the core answers again", 99.0, awaitFresh(lane), 0.0)
    }

    private fun awaitFresh(lane: MpvCallLane): Double {
        repeat(100) {
            val value = lane.read("time-pos") { 99.0 }!!
            if (value == 99.0) return value
            Thread.sleep(20)
        }
        return lane.read("time-pos") { 99.0 }!!
    }

    @Test(timeout = 10_000)
    fun `calls reach the core in the order they were made`() {
        val lane = lane(budgetMs = 5_000)
        val seen = Collections.synchronizedList(mutableListOf<Int>())
        repeat(50) { i -> lane.write { seen += i } }
        assertEquals("a read sees every write before it", (0 until 50).toList(), lane.read("seen") { seen.toList() })
    }

    @Test(timeout = 10_000)
    fun `a write is what a stuck core is reported to hold`() {
        val lane = lane()
        assertEquals("playing", false, lane.read("pause") { false })
        val release = lane.stick()
        lane.write("pause", true) { }
        assertEquals("paused by the viewer", true, lane.read("pause") { false })
        release.countDown()
    }

    @Test(timeout = 10_000)
    fun `retiring lets a waiting reader go and closes last`() {
        val lane = lane()
        val release = lane.stick()
        val order = Collections.synchronizedList(mutableListOf<String>())
        lane.write { order += "write" }
        val readerDone = CountDownLatch(1)
        thread { lane.read("path") { "x" }; readerDone.countDown() }
        assertFalse("off Main a read waits for the core", readerDone.await(300, TimeUnit.MILLISECONDS))

        val closed = lane.retire { order += "close" }
        assertTrue("the reader is let go", readerDone.await(5, TimeUnit.SECONDS))
        assertNull("a retired core answers nothing new", lane.read("other") { "y" })

        release.countDown()
        closed.get(5, TimeUnit.SECONDS)
        assertEquals("close runs after the queued write", listOf("write", "close"), order)
    }

    @Test(timeout = 10_000)
    fun `a background read of a stuck core ends too, so the startup watchdog keeps ticking`() {
        val lane = lane(backgroundMs = 200)
        assertEquals("healthy read", 7.0, lane.read("cache") { 7.0 }!!, 0.0)
        val release = lane.stick()
        val ticks = CountDownLatch(20)
        thread { repeat(20) { lane.read("cache") { 9.0 }; ticks.countDown() } }
        assertTrue("twenty ticks despite the stuck core", ticks.await(2, TimeUnit.SECONDS))
        release.countDown()
    }
}
