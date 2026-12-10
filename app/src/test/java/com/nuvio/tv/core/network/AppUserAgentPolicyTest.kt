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
    fun `an add-on direct-url trailer names the app`() {
        assertEquals(
            "add-on direct url",
            "Tuvora/1.29.0",
            AppUserAgentPolicy.trailerUserAgent("https://cdn.example.com/trailers/x.mp4", null, "1.29.0", noPanels),
        )
    }

    @Test
    fun `a googlevideo trailer request gets no app agent`() {
        assertNull(
            AppUserAgentPolicy.trailerUserAgent("https://rr1---sn-abc.googlevideo.com/videoplayback?id=1&itag=137", null, "1.29.0", noPanels),
        )
    }

    @Test
    fun `a youtube-extracted source gets no app agent`() {
        // The shapes InAppYouTubeExtractor hands the player: split adaptive streams and an HLS manifest.
        listOf(
            "https://rr1---sn-abc.googlevideo.com/videoplayback?id=1&itag=137",
            "https://rr1---sn-abc.googlevideo.com/videoplayback?id=1&itag=140",
            "https://manifest.googlevideo.com/api/manifest/hls_variant/id/1/file/index.m3u8",
        ).forEach { url -> assertNull(url, AppUserAgentPolicy.trailerUserAgent(url, null, "1.29.0", noPanels)) }
    }

    @Test
    fun `youtube hosts and their subdomains get no app agent`() {
        listOf(
            "https://googlevideo.com/v.mp4",
            "https://www.youtube.com/watch?v=abc",
            "https://YOUTUBE.COM./x",
            "https://i.ytimg.com/vi/abc/hq.jpg",
            "https://www.youtube-nocookie.com/embed/abc",
        ).forEach { url -> assertNull(url, AppUserAgentPolicy.trailerUserAgent(url, null, "1", noPanels)) }
    }

    @Test
    fun `a lookalike host is not youtube`() {
        assertEquals("Tuvora/1", AppUserAgentPolicy.trailerUserAgent("https://notyoutube.com/t.mp4", null, "1", noPanels))
        assertEquals("Tuvora/1", AppUserAgentPolicy.trailerUserAgent("https://youtube.com.example.net/t.mp4", null, "1", noPanels))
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
