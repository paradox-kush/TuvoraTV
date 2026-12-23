package com.nuvio.tv.core.diagnostics

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import io.sentry.Breadcrumb
import io.sentry.Sentry
import io.sentry.SentryLevel
import java.io.File

/**
 * Notes how the main thread is stuck while it is stuck, so the next ANR report says more than a late trace.
 *
 * Sentry's ANR v2 events are built on the next launch from ApplicationExitInfo, and that thread dump
 * is often taken after the expensive work finished. This watchdog posts one no-op to the main thread
 * per tick; once it has waited [MainThreadStallPolicy]'s threshold it probes the main thread every tick
 * and persists a summary as the `main_thread_stall` scope context. Sentry's PersistingScopeObserver writes
 * contexts to its `.scope-cache`, and on the next launch ApplicationExitInfoEventProcessor.backfillScope
 * copies them onto the ANR event.
 *
 * The probe reads the thread's state and its `/proc` counters, never its stack: `thread.stackTrace` on a
 * stuck main thread makes ART abort the process (see [MainThreadStallPolicy]; NoForeignThreadStackTest).
 *
 * It sends no events of its own (free-plan quota): only a breadcrumb when a long stall recovers.
 * Runs only while crash reporting is on — [SentryInitializer] starts and stops it.
 */
internal object MainThreadStallWatchdog {
    private const val TICK_MS = 500L
    private const val STALL_CONTEXT = "main_thread_stall"
    private const val WATCHDOG_CONTEXT = "main_thread_watchdog"
    private const val NOT_PENDING = -1L

    private var thread: Thread? = null

    @Synchronized
    fun start() {
        if (thread?.isAlive == true) return
        thread = Thread(Loop(), "tuvora-stall-watchdog").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.also { it.start() }
    }

    @Synchronized
    fun stop() {
        thread?.interrupt()
        thread = null
    }

    private class Loop : Runnable {
        private val mainHandler = Handler(Looper.getMainLooper())
        private val policy = MainThreadStallPolicy()
        private val mainThread = Looper.getMainLooper().thread
        private val mainStat = File("/proc/self/task/${Process.myPid()}/stat")
        private val ticksPerSecond = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L)

        @Volatile private var pendingSinceMs = NOT_PENDING
        @Volatile private var lastAckMs = SystemClock.uptimeMillis()

        // lastAckMs is written before pendingSinceMs is cleared, and read after it, so a tick that
        // sees "not pending" always sees the matching ack time.
        private val ack = Runnable {
            lastAckMs = SystemClock.uptimeMillis()
            pendingSinceMs = NOT_PENDING
        }

        override fun run() {
            // Marks that the watchdog was running, so an ANR without a stall context means "no stall
            // seen", not "watchdog absent". Re-setting it also forces a context write (see recover()).
            Sentry.configureScope { it.setContexts(WATCHDOG_CONTEXT, watchdogInfo()) }
            try {
                while (!Thread.currentThread().isInterrupted) {
                    Thread.sleep(TICK_MS)
                    tick()
                }
            } catch (stopped: InterruptedException) {
                // Stopped by stop().
            } finally {
                mainHandler.removeCallbacks(ack)
                Sentry.configureScope {
                    it.removeContexts(STALL_CONTEXT)
                    it.removeContexts(WATCHDOG_CONTEXT)
                }
            }
        }

        private fun tick() {
            val now = SystemClock.uptimeMillis()
            val pending = pendingSinceMs
            val acked = lastAckMs
            val action = policy.onTick(
                nowMs = now,
                pendingSinceMs = pending.takeIf { it != NOT_PENDING },
                lastAckMs = acked,
                debuggerAttached = Debug.isDebuggerConnected(),
            )
            if (action.sample) {
                policy.recordSample(probeMainThread(now))
            }
            if (action.writeScope) {
                val summary = policy.summary()
                Sentry.configureScope { it.setContexts(STALL_CONTEXT, summary) }
            }
            action.recovery?.let(::recover)
            if (pending == NOT_PENDING) {
                // One tiny post per tick, and never a second one while the first is still queued.
                pendingSinceMs = now
                mainHandler.post(ack)
            }
        }

        /** Nothing here stops the main thread. Its thread id is the process id. */
        private fun probeMainThread(nowMs: Long): MainThreadStallPolicy.Probe =
            MainThreadStallPolicy.probeOf(
                atMs = nowMs,
                javaState = mainThread.state,
                statLine = runCatching { mainStat.readText() }.getOrNull(),
                ticksPerSecond = ticksPerSecond,
            )

        private fun recover(recovery: MainThreadStallPolicy.Recovery) {
            recovery.breadcrumb?.let { text ->
                Sentry.addBreadcrumb(
                    Breadcrumb().apply {
                        category = "main_thread"
                        level = SentryLevel.WARNING
                        message = text
                    },
                )
            }
            if (recovery.clearScope) {
                Sentry.configureScope {
                    it.removeContexts(STALL_CONTEXT)
                    // Scope.removeContexts does not notify scope observers, so the persisted
                    // contexts.json would keep the stale stall. Any setContexts re-persists the
                    // whole context map, now without it.
                    it.setContexts(WATCHDOG_CONTEXT, watchdogInfo())
                }
            }
        }

        private fun watchdogInfo(): Map<String, Any> = mapOf("running" to true, "tick_ms" to TICK_MS)
    }
}
