package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.core.diagnostics.LogRedaction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One thread per mpv core, and every call into that core runs on it, in the order it was made.
 *
 * Any libmpv get, set or command takes the core's lock, and a core stuck in its decoder or demuxer holds that lock for
 * good. The film player calls libmpv from Main in some eighty places, so a stuck core froze the TV until Android
 * closed the app (12-22: a position read and an audio-delay write, both before Back was even pressed).
 *
 * Writes are queued. A read waits at most [mainBudgetMs] on Main or [backgroundBudgetMs] elsewhere, then answers with
 * the last known value; while that call is still stuck, later reads answer at once. The bound off Main is what lets the
 * startup watchdog end a "Starting stream" that a stuck core would otherwise hold for good: it runs on those reads.
 */
internal class MpvCallLane(
    private val isMainThread: () -> Boolean,
    private val mainBudgetMs: Long = MAIN_BUDGET_MS,
    private val backgroundBudgetMs: Long = BACKGROUND_BUDGET_MS,
) {
    @Volatile private var laneThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mpv-vod-ctl").apply { isDaemon = true }.also { laneThread = it }
    }
    private val lastKnown = ConcurrentHashMap<String, Any>()
    @Volatile private var stuckCall: Future<*>? = null
    @Volatile private var retired = false

    /** [key] and [value]: what a read of the property should answer if the core gets stuck before applying this. */
    fun write(key: String? = null, value: Any? = null, block: () -> Unit) {
        if (key != null && value != null) lastKnown[key] = value
        submit(block)
    }

    /** A write whose effect the caller needs before going on, such as letting go of a Surface. Bounded on Main. */
    fun writeAndWait(block: () -> Unit) {
        val call = submit(block) ?: return
        await(call)
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> read(key: String, block: () -> T?): T? {
        if (Thread.currentThread() === laneThread) return block()
        if (!isStuck()) {
            val call = submit { block().also { if (it == null) lastKnown.remove(key) else lastKnown[key] = it } }
            if (call != null && await(call)) return call.get() as T?
        }
        return lastKnown[key] as T?
    }

    /** Runs [block] after every call already made, and refuses new ones. Readers still waiting are let go. */
    fun retire(block: () -> Unit): Future<*> {
        val call = executor.submit(block)
        retired = true
        executor.shutdown()
        return call
    }

    private fun isStuck(): Boolean = stuckCall?.isDone == false

    private fun <T> submit(block: () -> T): Future<T?>? {
        if (retired) return null
        return try {
            executor.submit<T?> {
                runCatching(block)
                    .onFailure { Log.w(TAG, "libmpv call failed: ${LogRedaction.text(it.message)}") }
                    .getOrNull()
            }
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    /** True when [call] finished in time. Waits in short steps, so a reader is let go once the core is retired. */
    private fun await(call: Future<*>): Boolean {
        if (isStuck()) return false
        val budgetMs = if (isMainThread()) mainBudgetMs else backgroundBudgetMs
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        while (true) {
            val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (leftMs <= 0L) {
                stuckCall = call
                Log.w(TAG, "libmpv did not answer in $budgetMs ms; using the last known values")
                return false
            }
            try {
                call.get(minOf(leftMs, RETIRED_CHECK_MS), TimeUnit.MILLISECONDS)
                return true
            } catch (_: TimeoutException) {
                if (retired) return false
            } catch (_: ExecutionException) {
                return false
            }
        }
    }

    companion object {
        private const val TAG = "MpvCallLane"

        /** A healthy core answers in a millisecond or two; starting its video output can take a few hundred. */
        const val MAIN_BUDGET_MS = 300L

        /** Loading an external subtitle file holds the core for a moment too, so off Main there is more patience. */
        const val BACKGROUND_BUDGET_MS = 3_000L
        private const val RETIRED_CHECK_MS = 100L
    }
}
