package com.nuvio.tv.core.util

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Persists "the latest state" without piling up writes: one [write] at a time on [scope], and every request that
 * arrives while one is running folds into a single further pass (which reads the then-current state itself).
 *
 * For a whole-snapshot write that is triggered in bursts (TV-B: seven add-on manifests landing within three seconds,
 * each one rewriting and fsyncing the whole manifest cache). Pair it with a synchronous `commit()` in [write]: an
 * `apply()` parks the write in QueuedWork, which Android drains on Main when an Activity stops.
 */
class CoalescingWriter(
    private val scope: CoroutineScope,
    private val write: suspend () -> Unit,
) {
    private val pending = AtomicBoolean(false)
    private val running = AtomicBoolean(false)

    fun request() {
        pending.set(true)
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (pending.getAndSet(false)) {
                    runCatching { write() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                }
            } finally {
                running.set(false)
            }
            // A request that lost the race with the loop's last check (it saw running = true) is picked up here.
            if (pending.get()) request()
        }
    }
}
