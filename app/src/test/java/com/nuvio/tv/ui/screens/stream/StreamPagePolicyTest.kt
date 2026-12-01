package com.nuvio.tv.ui.screens.stream

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamPagePolicyTest {
    @Test
    fun `first page is capped at the page size`() {
        assertEquals("250 streams, nothing shown yet", 100, StreamPagePolicy.visibleEnd(0, 250))
        assertEquals("30 streams fit in one page", 30, StreamPagePolicy.visibleEnd(0, 30))
    }

    @Test
    fun `a late lane never shrinks what the user scrolled to`() {
        assertEquals("200 shown, 260 now exist", 200, StreamPagePolicy.visibleEnd(200, 260))
        assertEquals("list shrank under a narrower filter", 50, StreamPagePolicy.visibleEnd(200, 50))
    }

    @Test
    fun `load more adds a page and stops at the end`() {
        assertEquals("100 of 250", 200, StreamPagePolicy.nextEnd(100, 250))
        assertEquals("last partial page", 250, StreamPagePolicy.nextEnd(200, 250))
        assertEquals("already all shown", 250, StreamPagePolicy.nextEnd(250, 250))
        assertEquals("empty list", 0, StreamPagePolicy.nextEnd(0, 0))
    }
}
