package com.nuvio.tv.ui.screens.search

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replaces the fork's SearchQueryChangePolicyTest, dropped when sync 21 took upstream's keyboard guard: the
 * Leanback IME restarts its session when the field is focused or selected again and reports an empty value
 * within milliseconds. That edit is dropped; a real delete of the last letter is not.
 */
class SearchImeResetGuardTest {

    private val focusedAt = 10_000L

    @Test
    fun `an empty value right after focus is the IME resetting, not the user`() {
        assertTrue("100 ms after focus", SearchImeResetGuard.isImeResetOnFocus("", "dune", focusedAt + 100, focusedAt))
        assertTrue("at focus", SearchImeResetGuard.isImeResetOnFocus("", "dune", focusedAt, focusedAt))
    }

    @Test
    fun `deleting the last letter after the window is a real edit`() {
        assertFalse("exactly the window", SearchImeResetGuard.isImeResetOnFocus("", "d", focusedAt + SearchImeResetGuard.WINDOW_MS, focusedAt))
        assertFalse("seconds later", SearchImeResetGuard.isImeResetOnFocus("", "d", focusedAt + 4_000, focusedAt))
    }

    @Test
    fun `typing and editing are never dropped`() {
        assertFalse("typing right after focus", SearchImeResetGuard.isImeResetOnFocus("du", "d", focusedAt + 10, focusedAt))
        assertFalse("already empty", SearchImeResetGuard.isImeResetOnFocus("", "", focusedAt + 10, focusedAt))
    }

    @Test
    fun `a field that never had focus never drops an edit`() {
        // Long.MIN_VALUE sentinel: `now - MIN_VALUE` overflows negative, which read as "inside the window".
        assertFalse(SearchImeResetGuard.isImeResetOnFocus("", "dune", 5_000, SearchImeResetGuard.NEVER_FOCUSED))
    }
}
