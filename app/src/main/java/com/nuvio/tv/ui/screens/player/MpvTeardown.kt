package com.nuvio.tv.ui.screens.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Shuts an mpv core down without letting it hold the caller (Sentry TUVORA-ANDROID-TV-28). `mpv_terminate_destroy`
 * joins the demuxer, which can sit in a dead network read: Back out of a stalled film froze the TV until Android
 * offered to close the app.
 *
 * The caller still waits up to [BUDGET_MS], which a healthy core never needs. That keeps the old order in the normal
 * case (the core is gone before its Surface is, and before the next stream opens on a one-connection provider). Past
 * the budget the shutdown finishes on its own thread. One thread per shutdown, so a stuck one never holds up the next.
 */
internal object MpvTeardown {
    const val BUDGET_MS = 1_000L

    /** True when [teardown] finished within [budgetMs]. A failure in it goes to [onFailure], never to the caller. */
    fun run(budgetMs: Long = BUDGET_MS, onFailure: (Throwable) -> Unit = {}, teardown: () -> Unit): Boolean {
        val done = CountDownLatch(1)
        thread(name = "mpv-teardown", isDaemon = true) {
            try {
                runCatching(teardown).onFailure(onFailure)
            } finally {
                done.countDown()
            }
        }
        return done.await(budgetMs, TimeUnit.MILLISECONDS)
    }
}
