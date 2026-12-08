package com.nuvio.tv.core.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

object TvLoginCompletion {
    /** How long "Signing in…" may last after the code was approved before the screen shows the failure. */
    const val DEADLINE_MS: Long = 30_000L
}

class TvLoginCompletionTimeoutException(deadlineMs: Long) :
    IllegalStateException("TV login did not finish within ${deadlineMs / 1000} s")

/**
 * Runs an approved QR code's exchange + import within [deadlineMs]: success, or a failure the screen shows
 * with a fresh QR. The work runs in [workScope] and is awaited, so the deadline ends the wait even if the
 * work ignores cancellation. The caller's own cancellation is rethrown, never reported as a failure.
 * KMP twin: completeDeviceLinkWithin (NuvioMobile/NuvioDesktop DeviceLinkAuthRepository.kt).
 */
suspend fun <T> completeTvLoginWithin(
    deadlineMs: Long,
    workScope: CoroutineScope,
    work: suspend () -> T,
): Result<T> {
    val running = workScope.async { work() }
    return try {
        Result.success(withTimeout(deadlineMs) { running.await() })
    } catch (timeout: TimeoutCancellationException) {
        running.cancel()
        Result.failure(TvLoginCompletionTimeoutException(deadlineMs))
    } catch (cancelled: CancellationException) {
        running.cancel()
        currentCoroutineContext().ensureActive()
        Result.failure(cancelled)
    } catch (error: Throwable) {
        Result.failure(error)
    }
}
