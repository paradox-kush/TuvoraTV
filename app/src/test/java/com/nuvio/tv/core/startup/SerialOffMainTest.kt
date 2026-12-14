package com.nuvio.tv.core.startup

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SerialOffMainTest {

    @Test
    fun postedCallsDoNotRunOnTheCallersStack() {
        val scheduler = TestCoroutineScheduler()
        val serial = SerialOffMain(StandardTestDispatcher(scheduler))
        var ran = false
        serial.post { ran = true }
        assertTrue("post returns before the call runs (the caller is Main)", !ran)
        scheduler.advanceUntilIdle()
        assertTrue(ran)
    }

    @Test
    fun callsRunInPostedOrderSoAStartIsNeverOvertakenByItsStop() {
        val scheduler = TestCoroutineScheduler()
        val serial = SerialOffMain(StandardTestDispatcher(scheduler))
        val calls = mutableListOf<String>()
        serial.post { calls += "start" }
        serial.post { calls += "stop" }
        serial.post { calls += "start" }
        scheduler.advanceUntilIdle()
        assertEquals("FIFO", listOf("start", "stop", "start"), calls)
    }

    @Test
    fun aFailingCallDoesNotStopLaterOnes() {
        val scheduler = TestCoroutineScheduler()
        val calls = mutableListOf<String>()
        val serial = SerialOffMain(
            StandardTestDispatcher(scheduler) + kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> calls += "handled" },
        )
        serial.post { error("boom") }
        serial.post { calls += "next" }
        scheduler.advanceUntilIdle()
        assertEquals(listOf("handled", "next"), calls)
    }
}
