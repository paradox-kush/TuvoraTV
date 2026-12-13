package com.nuvio.tv.core.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TV-B: a burst of add-on manifests landing used to queue one whole-cache SharedPreferences write each (apply(), drained
 * on Main at Activity stop). The writer runs one write at a time and folds a burst into one more pass.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CoalescingWriterTest {

    @Test
    fun oneRequestWritesOnce() = runTest {
        var writes = 0
        val writer = CoalescingWriter(this) { writes++ }
        writer.request()
        advanceUntilIdle()
        assertEquals("one request, one write", 1, writes)
    }

    @Test
    fun aBurstWhileAWriteRunsFoldsIntoOneMoreWrite() = runTest {
        var writes = 0
        val gate = CompletableDeferred<Unit>()
        val writer = CoalescingWriter(this) {
            writes++
            if (writes == 1) gate.await()
        }
        writer.request()
        runCurrent()
        assertEquals("the first write started", 1, writes)
        repeat(6) { writer.request() } // six more manifests land while the first write is on disk
        runCurrent()
        assertEquals("no second write while one is running", 1, writes)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("seven requests cost two writes, not seven", 2, writes)
    }

    @Test
    fun theFoldedWriteSeesTheLatestState() = runTest {
        var state = 0
        val written = mutableListOf<Int>()
        val gate = CompletableDeferred<Unit>()
        val writer = CoalescingWriter(this) {
            written += state
            if (written.size == 1) gate.await()
        }
        state = 1; writer.request()
        runCurrent()
        state = 2; writer.request()
        state = 3; writer.request()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("the last write carries the newest snapshot", listOf(1, 3), written)
    }

    @Test
    fun aFailedWriteDoesNotWedgeLaterRequests() = runTest {
        var writes = 0
        val writer = CoalescingWriter(this) {
            writes++
            if (writes == 1) error("disk full")
        }
        writer.request()
        advanceUntilIdle()
        writer.request()
        advanceUntilIdle()
        assertEquals("the next request still writes", 2, writes)
    }

    @Test
    fun requestsAfterTheWriterWentIdleWriteAgain() {
        val scope = TestScope(StandardTestDispatcher())
        var writes = 0
        val writer = CoalescingWriter(scope) { writes++ }
        writer.request(); scope.advanceUntilIdle()
        writer.request(); scope.advanceUntilIdle()
        assertEquals(2, writes)
    }
}
