package com.nuvio.tv.core.startup

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs a block once, off the calling thread. For a lifecycle callback (Main) that only needs to kick work whose
 * first step is a Hilt lookup: B322 showed such a lookup can wait on Dagger's DoubleCheck lock behind a background
 * start-up task long enough to ANR.
 */
class OnceOffMain(
    private val runner: (Runnable) -> Unit = { r -> Thread(r, "once-off-main").apply { isDaemon = true }.start() },
) {
    private val done = AtomicBoolean(false)

    fun fire(block: () -> Unit) {
        if (done.compareAndSet(false, true)) runner(Runnable(block))
    }
}
