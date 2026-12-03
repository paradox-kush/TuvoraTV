package com.nuvio.tv.core.sports.detail.screen

import com.nuvio.tv.core.sports.detail.screen.HighlightsLinkPolicy.Kind
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull

class HighlightsLinkPolicyTest {
    @Test fun direct_media_files_play_in_the_app() {
        assertEquals(Kind.PLAYABLE, HighlightsLinkPolicy.kind("https://cdn.example.com/clips/arsenal-chelsea.mp4"))
        assertEquals(Kind.PLAYABLE, HighlightsLinkPolicy.kind("https://cdn.example.com/hls/master.M3U8?token=abc"))
        assertEquals(Kind.PLAYABLE, HighlightsLinkPolicy.kind("http://cdn.example.com/dash/manifest.mpd#t=0"))
    }

    @Test fun youtube_links_are_youtube_in_every_form() {
        assertEquals(Kind.YOUTUBE, HighlightsLinkPolicy.kind("https://www.youtube.com/watch?v=abc123"))
        assertEquals(Kind.YOUTUBE, HighlightsLinkPolicy.kind("https://youtu.be/abc123"))
        assertEquals(Kind.YOUTUBE, HighlightsLinkPolicy.kind("https://m.youtube.com/watch?v=abc123"))
    }

    @Test fun a_youtube_lookalike_host_is_not_youtube() {
        assertEquals(Kind.WEB, HighlightsLinkPolicy.kind("https://youtube.com.evil.example/watch.html"))
    }

    @Test fun other_pages_are_web() {
        assertEquals(Kind.WEB, HighlightsLinkPolicy.kind("https://www.example.com/highlights/123"))
        assertEquals(Kind.WEB, HighlightsLinkPolicy.kind("https://www.example.com/"))
    }

    @Test fun blank_and_non_http_links_are_never_opened() {
        assertEquals(Kind.UNSAFE, HighlightsLinkPolicy.kind(null))
        assertEquals(Kind.UNSAFE, HighlightsLinkPolicy.kind(" "))
        assertEquals(Kind.UNSAFE, HighlightsLinkPolicy.kind("javascript:alert(1)"))
        assertEquals(Kind.UNSAFE, HighlightsLinkPolicy.kind("file:///etc/passwd.mp4"))
        assertEquals(Kind.UNSAFE, HighlightsLinkPolicy.kind("https:///nohost.mp4"))
    }

    @Test fun only_unplayable_links_carry_a_tv_notice() {
        assertNull(HighlightsLinkPolicy.tvNotice(Kind.PLAYABLE))
        assertNotNull(HighlightsLinkPolicy.tvNotice(Kind.YOUTUBE))
        assertNotNull(HighlightsLinkPolicy.tvNotice(Kind.WEB))
    }
}
