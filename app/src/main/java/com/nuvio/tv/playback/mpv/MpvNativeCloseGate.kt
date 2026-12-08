package com.nuvio.tv.playback.mpv

/**
 * B269: the stock `mpv-android-lib` 0.2.1 core (sync 16) is not safe to destroy while another thread is inside
 * a call on it. `MPV.close()` runs `mpv_terminate_destroy`, which frees the core's mutexes; a thread still in
 * `mpv_command` / `mpv_set_property` then returns into `pthread_mutex_lock` on a destroyed mutex and bionic
 * aborts the process (FORTIFY SIGABRT). The backend's forced termination runs on its own lane *precisely while*
 * the graceful lane may be stuck in such a call, and the comment there relied on the fork's patched,
 * concurrent-safe terminate entry, which sync 16 removed.
 *
 * So every native call enters this gate, and [close] destroys only once no call is in flight:
 * - a call after close starts is refused (it throws, which every caller already maps to a failure);
 * - [close] waits for in-flight calls up to [drainTimeoutMs], then destroys exactly once;
 * - if a call is still wedged at the bound, [close] returns false and destroys nothing: a leaked, wedged core
 *   is contained by the session's fail-closed release, an abort takes the whole app down. The wedged call's
 *   own lane, once it returns, finds new calls refused and its later [close] completes the destroy.
 */
internal class MpvNativeCloseGate(private val drainTimeoutMs: Long = DRAIN_TIMEOUT_MS) {
    private val lock = Object()
    private var inFlight = 0
    private var closing = false
    private var closed = false

    val isClosing: Boolean get() = synchronized(lock) { closing || closed }

    fun <T> call(block: () -> T): T {
        synchronized(lock) {
            check(!closing && !closed) { "mpv core is closing" }
            inFlight++
        }
        try {
            return block()
        } finally {
            synchronized(lock) {
                inFlight--
                if (inFlight == 0) lock.notifyAll()
            }
        }
    }

    /** True when the core is destroyed (now or earlier); false when a call is still inside it. */
    fun close(destroy: () -> Unit): Boolean {
        synchronized(lock) {
            if (closed) return true
            closing = true
            val deadline = System.nanoTime() + drainTimeoutMs * 1_000_000L
            while (inFlight > 0) {
                val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0) return false
                lock.wait(remainingMs)
            }
            closed = true
        }
        return runCatching(destroy).isSuccess
    }

    companion object {
        /** Under the backend's 4 s native-call abandon bound, so the caller still gets a typed answer. */
        const val DRAIN_TIMEOUT_MS = 1_500L
    }
}
