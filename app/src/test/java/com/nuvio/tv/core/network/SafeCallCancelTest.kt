package com.nuvio.tv.core.network

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletionHandlerException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class SafeCallCancelTest {
    private fun throwingCall(): Call = mockk<Call>().also {
        every { it.cancel() } throws IllegalStateException("socket close on main")
    }

    private val inline = Executor { it.run() }

    /** Documents the old behaviour: a raw throwing handler escapes cancel() as CompletionHandlerException. */
    @Test
    fun rawThrowingHandlerEscapesCancel() = runBlocking {
        val call = throwingCall()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { delay(60_000) }
        job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { c -> if (c != null) call.cancel() }
        try {
            job.cancel()
            fail("expected CompletionHandlerException from the old handler shape")
        } catch (e: CompletionHandlerException) {
            // the B319 crash shape
        }
        job.join()
    }

    @Test
    fun safeHandlerNeverThrowsFromCancel() = runBlocking {
        val errors = mutableListOf<Throwable>()
        val call = throwingCall()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { delay(60_000) }
        job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { c ->
            if (c != null) SafeCallCancel.cancel(call, inline) { errors += it }
        }
        job.cancel() // must not throw
        job.join()
        assertTrue("job ends cancelled", job.isCancelled)
        assertEquals("handler failure is reported, not thrown", 1, errors.size)
    }

    @Test
    fun cancelAllCancelsEveryCallEvenWhenOneThrows() {
        var cancelled = 0
        val ok = mockk<Call>().also { every { it.cancel() } answers { cancelled++ } }
        SafeCallCancel.cancelAll(listOf(throwingCall(), ok, ok), inline)
        assertEquals("the healthy calls are still cancelled", 2, cancelled)
    }

    @Test
    fun rejectedExecutorFallsBackWithoutThrowing() {
        val errors = mutableListOf<Throwable>()
        SafeCallCancel.cancel(throwingCall(), Executor { throw RejectedExecutionException() }) { errors += it }
        assertEquals(1, errors.size)
    }

    @Test
    fun cancelRunsOffTheCallingThread() {
        var ranOn: Thread? = null
        val call = mockk<Call>().also { every { it.cancel() } answers { ranOn = Thread.currentThread() } }
        val latch = java.util.concurrent.CountDownLatch(1)
        every { call.cancel() } answers { ranOn = Thread.currentThread(); latch.countDown() }
        SafeCallCancel.cancel(call)
        assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("socket close must not run on the cancelling thread", ranOn !== Thread.currentThread())
    }
}
