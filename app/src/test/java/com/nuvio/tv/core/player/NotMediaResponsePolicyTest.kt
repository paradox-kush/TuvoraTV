package com.nuvio.tv.core.player

import com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class NotMediaResponsePolicyTest {

    private fun notMedia(contentType: String?, head: String): Boolean =
        notMedia(contentType, head.toByteArray(Charsets.UTF_8))

    private fun notMedia(contentType: String?, head: ByteArray): Boolean =
        NotMediaResponsePolicy.isDefinitelyNotMedia(
            PlaybackTelemetryKeys.contentTypeClass(contentType),
            PlaybackTelemetryKeys.bodyClass(head),
            NotMediaResponsePolicy.xmlRootOf(head),
        )

    private val mp4Head = byteArrayOf(0, 0, 0, 0x20) + "ftypisom".toByteArray(Charsets.ISO_8859_1)
    private val mkvHead = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 1, 2, 3, 4)
    private val binaryHead = byteArrayOf(0x00, 0x01, 0x7F, 0x80.toByte(), 0x90.toByte(), 0x10, 0x20, 0x30)

    @Test
    fun `the reported answer - an html label with an empty body - is not media`() {
        assertTrue("html + empty (12-18 reports)", notMedia("text/html; charset=utf-8", ""))
    }

    @Test
    fun `an html error page is not media under any label`() {
        assertTrue("text/html page", notMedia("text/html", "<!DOCTYPE html><html><head>"))
        assertTrue("octet-stream page", notMedia("application/octet-stream", "<html><body>Link expired"))
        assertTrue("video label page", notMedia("video/mp4", "  <html>"))
        assertTrue("no label page", notMedia(null, "<!doctype html>"))
        assertTrue("xhtml page", notMedia("text/html", "<?xml version=\"1.0\"?><html"))
        assertTrue("plain text under html", notMedia("text/html", "File not found"))
    }

    @Test
    fun `a json refusal is not media`() {
        assertTrue("json api answer", notMedia("application/json", "{\"error\":\"expired\"}"))
        assertTrue("json under octet", notMedia("application/octet-stream", "[]"))
    }

    @Test
    fun `media bytes win over a wrong label`() {
        assertFalse("mp4 served as text/html", notMedia("text/html", mp4Head))
        assertFalse("mkv served as text/html", notMedia("text/html", mkvHead))
        assertFalse("binary served as text/html", notMedia("text/html", binaryHead))
        assertFalse("ts served as text/html", notMedia("text/html", byteArrayOf(0x47, 0x40, 0x11, 0x10)))
        assertFalse("mp4 as octet-stream", notMedia("application/octet-stream", mp4Head))
        assertFalse("binary with no label", notMedia(null, binaryHead))
    }

    @Test
    fun `playlists and manifests are left to the engine`() {
        assertFalse("hls apple label", notMedia("application/vnd.apple.mpegurl", "#EXTM3U\n#EXT-X-VERSION:3"))
        assertFalse("hls audio label", notMedia("audio/mpegurl", "#EXTM3U"))
        assertFalse("hls text/plain label", notMedia("text/plain", "﻿#EXTM3U\n"))
        assertFalse("hls under an html label", notMedia("text/html", "#EXTM3U\n"))
        assertFalse("dash manifest", notMedia("application/dash+xml", "<?xml version=\"1.0\"?><MPD"))
        assertFalse("srt subtitle text", notMedia("text/plain", "1\n00:00:01,000 --> 00:00:02,000"))
    }

    @Test
    fun `an empty body under a non-html label is left to the engine`() {
        assertFalse("empty octet", notMedia("application/octet-stream", ""))
        assertFalse("empty video", notMedia("video/mp4", ""))
        assertFalse("empty unlabelled", notMedia(null, ""))
    }

    @Test
    fun `an xml error document is not media (12-19 report - mkv link answered with xml)`() {
        assertTrue("storage error, xml label", notMedia("application/xml",
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Error><Code>AccessDenied</Code>"))
        assertTrue("expired link, unknown label", notMedia(null, "<?xml version=\"1.0\"?><Error><Code>ExpiredToken"))
        assertTrue("xml error under a video label", notMedia("video/x-matroska", "<?xml version=\"1.0\"?>\n<!-- note -->\n<response status=\"fail\">"))
    }

    @Test
    fun `xml that may be media is left to the engine`() {
        assertFalse("dash under xml label", notMedia("application/xml", "<?xml version=\"1.0\"?>\n<MPD xmlns=\"urn:mpeg:dash\">"))
        assertFalse("ttml subtitle", notMedia("application/ttml+xml", "<?xml version=\"1.0\"?><tt xmlns=\"http://www.w3.org/ns/ttml\">"))
        assertFalse("prefixed ttml", notMedia(null, "<?xml version=\"1.0\"?><tt:tt xmlns:tt=\"x\">"))
        assertFalse("smil", notMedia("application/smil+xml", "<?xml version=\"1.0\"?><smil>"))
        assertFalse("root not yet in the peeked bytes", notMedia("application/xml", "<?xml version=\"1.0\"?>"))
    }

    // 12-19 sim pass: an XML error document was worded "sent a web page", which it is not.
    @Test
    fun anXmlOrJsonAnswerIsWordedAsAnErrorMessage() {
        assertEquals("xml", NotMediaResponsePolicy.Wording.ERROR_MESSAGE, NotMediaResponsePolicy.wordingFor("xml"))
        assertEquals("json", NotMediaResponsePolicy.Wording.ERROR_MESSAGE, NotMediaResponsePolicy.wordingFor("json"))
    }

    @Test
    fun anHtmlOrEmptyAnswerIsWordedAsAWebPage() {
        assertEquals("html", NotMediaResponsePolicy.Wording.WEB_PAGE, NotMediaResponsePolicy.wordingFor("html"))
        assertEquals("empty", NotMediaResponsePolicy.Wording.WEB_PAGE, NotMediaResponsePolicy.wordingFor("empty"))
        assertEquals("text", NotMediaResponsePolicy.Wording.WEB_PAGE, NotMediaResponsePolicy.wordingFor("text"))
    }
}
