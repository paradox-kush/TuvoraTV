package com.nuvio.tv.core.network

import okhttp3.Call
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * B319: `Call.cancel()` from a coroutine cancellation handler.
 *
 * `invokeOnCompletion(onCancelling = true)` / `invokeOnCancellation` handlers run SYNCHRONOUSLY on whichever
 * thread cancels the job, and a handler that throws is rethrown as `CompletionHandlerException` out of
 * `JobSupport.notifyCancelling` -- i.e. out of whoever called `cancel()`. When the Live guide's
 * `guide_channels` deadline cancelled its load from the main thread, `Call.cancel()` closed the TLS socket
 * ON the main thread (a blocking network op: NetworkOnMainThreadException / SocketException), the handler
 * threw, and the app died on main ~200 ms after `iptv_load/timeout`.
 *
 * Handlers must be fast and non-throwing, so cancelling goes through here: the socket close is moved off
 * the cancelling thread onto a daemon executor, and nothing it throws can escape.
 */
object SafeCallCancel {
    private val closer: Executor by lazy {
        Executors.newCachedThreadPool { r -> Thread(r, "call-cancel").apply { isDaemon = true } }
    }

    /** Cancels [call] off the calling thread; never throws. [executor] / [onError] are test seams. */
    fun cancel(call: Call, executor: Executor = closer, onError: (Throwable) -> Unit = {}) {
        try {
            executor.execute {
                try { call.cancel() } catch (t: Throwable) { runCatching { onError(t) } }
            }
        } catch (t: Throwable) {
            // Executor refused (shutdown / saturated): fall back to a guarded inline cancel.
            try { call.cancel() } catch (t2: Throwable) { runCatching { onError(t2) } }
        }
    }

    fun cancelAll(calls: Iterable<Call>, executor: Executor = closer, onError: (Throwable) -> Unit = {}) {
        for (c in calls) cancel(c, executor, onError)
    }
}

