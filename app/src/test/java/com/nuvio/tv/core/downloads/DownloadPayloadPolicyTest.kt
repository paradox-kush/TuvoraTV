package com.nuvio.tv.core.downloads

import com.nuvio.tv.core.downloads.api.DownloadPayloadPolicy as P
import com.nuvio.tv.core.downloads.api.DownloadPayloadPolicy.Kind
import com.nuvio.tv.core.downloads.api.DownloadPayloadPolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadPayloadPolicyTest {
    private fun b(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private val mp4Head = byteArrayOf(0, 0, 0, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())

    @Test
    fun `video bytes are media whatever the server calls them`() {
        assertEquals("video/mp4", Kind.MEDIA, P.classify("video/mp4", mp4Head))
        assertEquals("octet-stream", Kind.MEDIA, P.classify("application/octet-stream", mp4Head))
        assertEquals("no type", Kind.MEDIA, P.classify(null, mp4Head))
    }

    @Test
    fun `an hls playlist is recognised by type or by its first bytes`() {
        assertEquals("type", Kind.HLS_PLAYLIST, P.classify("application/vnd.apple.mpegurl", mp4Head))
        assertEquals("bytes", Kind.HLS_PLAYLIST, P.classify("application/octet-stream", b("#EXTM3U\n#EXT-X-VERSION:3")))
        assertEquals("bom + blank", Kind.HLS_PLAYLIST, P.classify(null, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + b("\n #EXTM3U")))
    }

    @Test
    fun `a dash manifest is recognised`() {
        assertEquals("type", Kind.DASH_MANIFEST, P.classify("application/dash+xml", b("x")))
        assertEquals("bytes", Kind.DASH_MANIFEST, P.classify(null, b("<?xml version=\"1.0\"?><MPD xmlns")))
    }

    @Test
    fun `an error page or json is not a video`() {
        assertEquals("html", Kind.PAGE, P.classify("text/html; charset=utf-8", b("<!DOCTYPE html>")))
        assertEquals("html sniffed", Kind.PAGE, P.classify("video/mp4", b("<html><body>Token expired")))
        assertEquals("json", Kind.PAGE, P.classify("application/json", b("{\"error\":1}")))
        assertEquals("text/plain", Kind.PAGE, P.classify("text/plain", b("Forbidden")))
    }

    @Test
    fun `complete means exactly the declared length`() {
        assertEquals("exact", Verdict.Complete, P.verdict(1_000, 1_000))
        assertEquals("short", Verdict.ShortRead, P.verdict(999, 1_000))
        assertEquals("long", Verdict.ShortRead, P.verdict(1_001, 1_000))
    }

    @Test
    fun `with no declared length a tiny body is not a download`() {
        assertEquals("tiny", Verdict.TooSmall, P.verdict(4_096, null))
        assertEquals("plausible", Verdict.Complete, P.verdict(P.MIN_PLAUSIBLE_BYTES, null))
    }
}
