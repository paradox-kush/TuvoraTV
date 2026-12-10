package com.nuvio.tv.core.player.dvmkv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EbmlElementSkipPolicyTest {

    @Test
    fun `a skip larger than 2 GB is split into positive Int steps`() {
        var remaining = 2_835_160_980L // low 32 bits of this are -1459806316 when narrowed with toInt
        assertEquals("narrowing is the bug", -1_459_806_316, remaining.toInt())
        var total = 0L
        while (remaining > 0) {
            val step = EbmlElementSkipPolicy.nextChunk(remaining)
            assertTrue("step must be positive: $step", step > 0)
            total += step
            remaining -= step
        }
        assertEquals("every byte is skipped", 2_835_160_980L, total)
    }

    @Test
    fun `a small skip is a single exact step`() {
        assertEquals("small", 1234, EbmlElementSkipPolicy.nextChunk(1234L))
    }

    @Test
    fun `a size past the end of the input is not skippable`() {
        assertFalse("beyond end", EbmlElementSkipPolicy.isSkippable(5_000_000_000L, 2_835_160_980L, 3_000_000_000L))
        assertFalse("negative", EbmlElementSkipPolicy.isSkippable(-1L, 0L, 100L))
        assertTrue("inside", EbmlElementSkipPolicy.isSkippable(100L, 10L, 200L))
        assertTrue("unknown length", EbmlElementSkipPolicy.isSkippable(100L, 10L, -1L))
    }

    @Test
    fun `a binary size over Int max is rejected`() {
        assertFalse("over", EbmlElementSkipPolicy.fitsInt(Int.MAX_VALUE.toLong() + 1))
        assertFalse("negative", EbmlElementSkipPolicy.fitsInt(-1L))
        assertTrue("fits", EbmlElementSkipPolicy.fitsInt(4096L))
    }
}
