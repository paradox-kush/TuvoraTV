package com.nuvio.tv.core.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Twin of NuvioMobile DeviceLinkSignInCompletionTest (2026-12-07: Apple TV sat on "Finishing sign in…"
// forever). Here the exchange had no whole-call limit and no deadline, so a stalled exchange held
// "Signing in…" with no failure and no way out but leaving the screen.
@OptIn(ExperimentalCoroutinesApi::class)
class TvLoginCompletionTest {

    // The work's own supervisor scope on the test clock, as AuthManager's scope is in production: a failing
    // exchange is the Deferred's to report, not runTest's backgroundScope's.
    private fun TestScope.workScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

    @Test
    fun `an exchange that never returns fails at the deadline`() = runTest {
        val outcome = async { completeTvLoginWithin<Unit>(30_000L, workScope()) { awaitCancellation() } }

        delay(29_000L)
        assertFalse("still within the deadline", outcome.isCompleted)
        delay(2_000L)
        assertTrue("the wait must end at the deadline", outcome.isCompleted)
        assertTrue(
            "a timeout is reported as a failure",
            outcome.await().exceptionOrNull() is TvLoginCompletionTimeoutException,
        )
    }

    @Test
    fun `the deadline holds even when the work ignores cancellation`() = runTest {
        val release = CompletableDeferred<Unit>()
        val outcome = async {
            completeTvLoginWithin(30_000L, workScope()) { withContext(NonCancellable) { release.await() } }
        }

        delay(31_000L)
        assertTrue("the wait must end at the deadline", outcome.isCompleted)
        assertTrue("a timeout is reported as a failure", outcome.await().isFailure)
        release.complete(Unit)
    }

    @Test
    fun `a finished exchange succeeds`() = runTest {
        val outcome = completeTvLoginWithin(30_000L, workScope()) { delay(3_000L); "ok" }
        assertEquals("the exchange result is returned", "ok", outcome.getOrNull())
    }

    @Test
    fun `a failing exchange is a failure`() = runTest {
        val outcome = completeTvLoginWithin<Unit>(30_000L, workScope()) { error("exchange 500") }
        assertEquals("the exchange error is returned", "exchange 500", outcome.exceptionOrNull()?.message)
    }

    @Test
    fun `work cancelled underneath the caller is a failure and not a silent stop`() = runTest {
        val outcome = completeTvLoginWithin<Unit>(30_000L, workScope()) {
            throw CancellationException("call torn down")
        }
        assertTrue("an internal cancellation still ends as a failure", outcome.isFailure)
    }
}
