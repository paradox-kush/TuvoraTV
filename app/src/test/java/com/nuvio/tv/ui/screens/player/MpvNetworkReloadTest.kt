package com.nuvio.tv.ui.screens.player

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * ANR rule: a network-switch reload reads the libmpv playhead while the core is likely stuck in a stalled read on
 * the old network. The read runs on the mpv lane; the reload (a write) runs back on the caller's Main thread.
 */
class MpvNetworkReloadTest {

    @Test
    fun thePlayheadReadNeverRunsOnMainAndTheReloadRunsOnMain() = runBlocking {
        val main = Executors.newSingleThreadExecutor { Thread(it, "fake-main") }.asCoroutineDispatcher()
        try {
            val mainThread = CompletableFuture.supplyAsync({ Thread.currentThread() }, main.executor).get()
            var readThread: Thread? = null
            var reloadThread: Thread? = null
            var reloadedAt: Long? = null
            MpvNetworkReload.launch(
                scope = CoroutineScope(main),
                readPositionMs = { readThread = Thread.currentThread(); 42_000L },
                isCurrent = { true },
                reload = { reloadThread = Thread.currentThread(); reloadedAt = it },
            ).join()
            assertNotSame("the libmpv playhead read ran on Main", mainThread, readThread)
            assertSame("the libmpv reload must run on Main", mainThread, reloadThread)
            assertEquals("reloads at the playhead it read", 42_000L, reloadedAt)
        } finally {
            main.close()
        }
    }

    @Test
    fun aReloadForAReleasedOrSwappedPlayerIsDropped() = runBlocking {
        var reloadedAt: Long? = null
        MpvNetworkReload.launch(
            scope = this,
            readPositionMs = { 42_000L },
            isCurrent = { false },
            reload = { reloadedAt = it },
        ).join()
        assertNull("a released player must not be reloaded", reloadedAt)
    }

    @Test
    fun aNegativePlayheadReloadsFromTheStart() = runBlocking {
        var reloadedAt: Long? = null
        MpvNetworkReload.launch(
            scope = this,
            readPositionMs = { -5L },
            isCurrent = { true },
            reload = { reloadedAt = it },
        ).join()
        assertEquals("a negative playhead reloads from 0", 0L, reloadedAt)
    }
}
