package com.nuvio.tv.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** B325: removing an in-progress series came back as "Up Next" on the next rebuild. */
class ContinueWatchingRemoveDismissNextUpTest {
    @Test
    fun `removing an in-progress episode dismisses the series Next Up`() {
        assertEquals(
            "a series card removal must dismiss its Next Up",
            nextUpDismissKey("tt123", 1, 4),
            inProgressRemovalNextUpDismissKey("tt123", 1, 4)
        )
    }

    @Test
    fun `removing a movie writes no Next Up dismissal`() {
        assertNull(inProgressRemovalNextUpDismissKey("tt999", null, null))
    }
}
