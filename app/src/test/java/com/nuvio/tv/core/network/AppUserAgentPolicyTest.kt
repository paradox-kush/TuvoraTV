package com.nuvio.tv.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Twin of NuvioMobile/NuvioDesktop `AppUserAgentPolicyTest`, plus the trailer request rule. */
class AppUserAgentPolicyTest {
    private val noPanels: (String) -> Boolean = { false }

    @Test
    fun `a request without an agent names the app`() {
        assertTrue(AppUserAgentPolicy.shouldNameApp(null, "addon.example.com", "/manifest.json", noPanels))
    }

    @Test
    fun `a request that sets its own agent keeps it`() {
        assertFalse(AppUserAgentPolicy.shouldNameApp("VLC/3.0.20", "addon.example.com", "/manifest.json", noPanels))
    }

    @Test
    fun `a saved iptv panel host is never given the app agent`() {
        val panels: (String) -> Boolean = { it == "panel.example.net" }
        assertFalse(AppUserAgentPolicy.shouldNameApp(null, "panel.example.net", "/live/a/b/1.ts", panels))
    }

    @Test
    fun `panel api paths keep their old agent before any account is saved`() {
        listOf("/player_api.php", "/get.php", "/xmltv.php", "/portal.php", "/stalker_portal/server/load.php", "/c/")
            .forEach { path -> assertFalse(path, AppUserAgentPolicy.shouldNameApp(null, "new.example.net", path, noPanels)) }
    }

    @Test
    fun `the app agent says tuvora`() {
        assertEquals("Tuvora/1.26.0", AppUserAgentPolicy.appUserAgent("1.26.0"))
        assertEquals("Tuvora/dev", AppUserAgentPolicy.appUserAgent(""))
    }

    @Test
    fun `youtube and add-on trailers name the app`() {
        assertEquals(
            "youtube",
            "Tuvora/1.29.0",
            AppUserAgentPolicy.trailerUserAgent("https://rr1---sn-abc.googlevideo.com/videoplayback?id=1", null, "1.29.0", noPanels),
        )
        assertEquals(
            "add-on direct url",
            "Tuvora/1.29.0",
            AppUserAgentPolicy.trailerUserAgent("https://cdn.example.com/trailers/x.mp4", null, "1.29.0", noPanels),
        )
    }

    @Test
    fun `a trailer from an iptv host keeps its old agent`() {
        val panels: (String) -> Boolean = { it == "panel.example.net" }
        assertNull("panel host", AppUserAgentPolicy.trailerUserAgent("http://panel.example.net/movie/u/p/1.mp4", null, "1", panels))
        assertNull("panel path", AppUserAgentPolicy.trailerUserAgent("http://new.example.net/get.php?x=1", null, "1", noPanels))
    }

    @Test
    fun `a trailer request that already names an agent or is not http is left alone`() {
        assertNull("own agent", AppUserAgentPolicy.trailerUserAgent("https://cdn.example.com/t.mp4", "Custom/1", "1", noPanels))
        assertNull("file", AppUserAgentPolicy.trailerUserAgent("file:///sdcard/t.mp4", null, "1", noPanels))
        assertNull("garbage", AppUserAgentPolicy.trailerUserAgent("not a url", null, "1", noPanels))
    }
}
