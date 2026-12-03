package com.nuvio.tv.core.downloads

import com.nuvio.tv.core.downloads.api.DownloadSpacePolicy as S
import com.nuvio.tv.core.downloads.api.DownloadSpacePolicy.Verdict
import com.nuvio.tv.core.downloads.api.DownloadStoragePolicy as St
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadSpaceAndStoragePolicyTest {
    private val GB = 1_000_000_000L
    private val floor = S.MIN_FREE_BYTES

    @Test
    fun `a known size that fits above the floor proceeds`() {
        assertEquals("fits", Verdict.Proceed, S.beforeStart(freeBytes = 5 * GB, remainingBytes = 2 * GB))
    }

    @Test
    fun `a known size that would eat the floor is refused with the numbers`() {
        assertEquals("refuse", Verdict.Refuse(2 * GB, 2 * GB), S.beforeStart(freeBytes = 2 * GB, remainingBytes = 2 * GB))
    }

    @Test
    fun `an unknown size proceeds only above the floor`() {
        assertEquals("above", Verdict.Proceed, S.beforeStart(floor + 1, null))
        assertEquals("at floor", Verdict.Refuse(null, floor), S.beforeStart(floor, null))
    }

    @Test
    fun `writing stops before the next chunk would cross the floor`() {
        assertEquals("room", Verdict.Proceed, S.whileWriting(floor + S.CHECK_EVERY_BYTES))
        assertEquals("tight", Verdict.Refuse(null, floor + 10), S.whileWriting(floor + 10))
    }

    @Test
    fun `a mounted usb drive is used when chosen`() {
        assertEquals("usb", St.Choice("vol:ABCD", false), St.choose(setOf("vol:ABCD"), "vol:ABCD"))
    }

    @Test
    fun `an unplugged drive falls back to internal and says so`() {
        assertEquals("fallback", St.Choice(St.INTERNAL_ID, true), St.choose(emptySet(), "vol:ABCD"))
        assertEquals("default", St.Choice(St.INTERNAL_ID, false), St.choose(setOf("vol:ABCD"), null))
    }

    @Test
    fun `a download on an unplugged drive is unreachable`() {
        assertEquals("internal", true, St.reachable(St.INTERNAL_ID, emptySet()))
        assertEquals("unplugged", false, St.reachable("vol:ABCD", emptySet()))
        assertEquals("plugged", true, St.reachable("vol:ABCD", setOf("vol:ABCD")))
    }
}
