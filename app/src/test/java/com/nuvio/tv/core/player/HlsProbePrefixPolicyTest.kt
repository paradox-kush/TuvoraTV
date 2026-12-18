package com.nuvio.tv.core.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sync 21: upstream's HLS frame-rate probe falls back to a plain GET of the segment prefix when the server
 * ignores Range, buffering up to 32 MiB in a ByteArray (plus the stream's growth copies) while the player is
 * starting. On a low-RAM box that is the heap the player needs, so the fallback is capped by memory tier.
 */
class HlsProbePrefixPolicyTest {

    private val mib = 1024L * 1024

    @Test
    fun `a normal device keeps upstream's 32 MiB fallback`() {
        assertTrue("first 512 KiB chunk", HlsProbePrefixPolicy.allowsPlainGet(0, 512 * 1024, lowRamTier = false))
        assertTrue("exactly the cap", HlsProbePrefixPolicy.allowsPlainGet(24 * mib, 8 * mib, lowRamTier = false))
        assertFalse("past the cap", HlsProbePrefixPolicy.allowsPlainGet(24 * mib, 8 * mib + 1, lowRamTier = false))
    }

    @Test
    fun `a low-RAM box never buffers more than an honoured Range would`() {
        assertEquals("cap", 8 * mib, HlsProbePrefixPolicy.plainGetCap(lowRamTier = true))
        assertTrue("first 512 KiB chunk", HlsProbePrefixPolicy.allowsPlainGet(0, 512 * 1024, lowRamTier = true))
        assertTrue("one full 8 MiB segment probe from the start", HlsProbePrefixPolicy.allowsPlainGet(0, 8 * mib, lowRamTier = true))
        assertFalse("a 16 MiB prefix to reach a byte-range offset", HlsProbePrefixPolicy.allowsPlainGet(15 * mib, mib, lowRamTier = true))
    }

    @Test
    fun `nonsense windows are refused`() {
        assertFalse("empty", HlsProbePrefixPolicy.allowsPlainGet(0, 0, lowRamTier = false))
        assertFalse("negative offset", HlsProbePrefixPolicy.allowsPlainGet(-1, 10, lowRamTier = false))
        assertFalse("overflowing offset", HlsProbePrefixPolicy.allowsPlainGet(Long.MAX_VALUE, 10, lowRamTier = false))
    }

    @Test
    fun `the probe asks the policy with the device tier`() {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) { it.parentFile }
            .first { File(it, "app/src/main").isDirectory }
        val text = File(root, "app/src/main/java/com/nuvio/tv/core/player/FrameRateUtils.kt").readText()
        val body = text.substring(text.indexOf("private fun fetchHlsSegmentPrefix("))
            .let { it.substring(0, it.indexOf("\n    private fun ", 1)) }
        assertTrue(body.contains("HlsProbePrefixPolicy.allowsPlainGet(rangeBase, length, MemoryBudget.isLowRamTier)"))
        assertFalse("upstream's flat cap is gone", text.contains("HLS_PROBE_PREFIX_FALLBACK_MAX_BYTES"))
    }
}
