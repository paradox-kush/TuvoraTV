package com.nuvio.tv.ui.screens.search

/**
 * Upstream's keyboard guard (sync 21), extracted so it is tested: the Leanback IME restarts its input session when
 * the search field regains focus or is selected again, and within milliseconds reports an empty value nobody typed.
 * That edit is dropped so the query survives; deleting the last letter after the window is a real edit. Pure.
 */
internal object SearchImeResetGuard {
    const val WINDOW_MS = 500L

    /** The field has not been focused yet. */
    const val NEVER_FOCUSED = Long.MIN_VALUE

    fun isImeResetOnFocus(newText: String, currentText: String, nowMs: Long, focusGainedAtMs: Long): Boolean {
        if (newText.isNotEmpty() || currentText.isEmpty()) return false
        // Never `now - NEVER_FOCUSED`: it overflows negative and reads as "inside the window".
        if (focusGainedAtMs == NEVER_FOCUSED || nowMs < focusGainedAtMs) return false
        return nowMs - focusGainedAtMs < WINDOW_MS
    }
}
