package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.iptv.IptvLiveSearchSourcePolicy.Source
import org.junit.Assert.assertEquals
import org.junit.Test

class IptvLiveSearchSourcePolicyTest {

    @Test
    fun `each source type reads its own stored lineup`() {
        assertEquals("M3U url/file", Source.M3U_CONTENT_DB, IptvLiveSearchSourcePolicy.decide(XtreamAccount.SOURCE_XTREAM, isM3uBacked = true, xtreamLiveIndexBuiltAt = null))
        assertEquals("Stalker", Source.STALKER_CONTENT_DB, IptvLiveSearchSourcePolicy.decide(XtreamAccount.SOURCE_STALKER, isM3uBacked = false, xtreamLiveIndexBuiltAt = null))
        assertEquals("Xtream with a built index", Source.XTREAM_INDEX, IptvLiveSearchSourcePolicy.decide(XtreamAccount.SOURCE_XTREAM, isM3uBacked = false, xtreamLiveIndexBuiltAt = 5L))
    }

    @Test
    fun `an Xtream playlist without a live index waits for it - it never falls back to the whole lineup`() {
        assertEquals(Source.XTREAM_INDEX_PENDING, IptvLiveSearchSourcePolicy.decide(XtreamAccount.SOURCE_XTREAM, isM3uBacked = false, xtreamLiveIndexBuiltAt = null))
    }

    @Test
    fun `the probe is the longest normalized word`() {
        assertEquals("sports", IptvLiveSearchSourcePolicy.probe("Sky Sports"))
        assertEquals("bbc", IptvLiveSearchSourcePolicy.probe("  UK | BBC  "))
        assertEquals("punctuation-only query falls back to itself", "++", IptvLiveSearchSourcePolicy.probe(" ++ "))
    }
}
