package com.nuvio.tv.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TUVORA-ANDROID-TV-R golden vectors. The KMP twin (`com.nuvio.app.core.diag.NativePlayerBlackBoxPolicyTest`,
 * commonTest) carries the SAME vectors — change both together. Secrets: user `alice`, password `s3cr3t`,
 * token `TOKabc123`, host `provider.example.com`, IP `203.0.113.7`, MAC `00:1A:79:12:34:56`.
 */
class NativePlayerBlackBoxPolicyTest {
    private val secrets = listOf(
        "alice", "s3cr3t", "TOKabc123", "provider.example.com", "example.com", "203.0.113.7",
        "00:1A:79:12:34:56", "cdn.provider.tv", "1234567", "98765432",
    )

    private fun assertNoSecret(value: String?) {
        if (value == null) return
        secrets.forEach { assertFalse("secret '$it' leaked in: $value", value.contains(it)) }
    }

    @Test
    fun `an FFmpeg assertion keeps only the library source file and line`() {
        assertEquals(
            "expression dropped",
            "ffmpeg:fatal assert libavcodec/get_bits.h:123",
            NativePlayerBlackBoxPolicy.sanitize("ffmpeg", 10, "Assertion n >= 0 && n < 32 failed at libavcodec/get_bits.h:123\n"),
        )
        assertEquals(
            "a build-machine path prefix is dropped",
            "ffmpeg:fatal assert libavcodec/hevc_refs.c:97",
            NativePlayerBlackBoxPolicy.sanitize("ffmpeg", 10, "Assertion x failed at /home/builder/src/ffmpeg/libavcodec/hevc_refs.c:97"),
        )
        assertEquals(
            "a non-library path is not kept",
            "ffmpeg:fatal assert",
            NativePlayerBlackBoxPolicy.sanitize("ffmpeg", 10, "Assertion x failed at src/other/foo.c:9"),
        )
    }

    @Test
    fun `URLs with credentials and query are removed`() {
        val line = NativePlayerBlackBoxPolicy.sanitize(
            "stream",
            20,
            "Failed to open http://alice:s3cr3t@provider.example.com:8080/live/alice/s3cr3t/123456.ts?token=TOKabc123.",
        )
        assertEquals("url replaced", "stream:error Failed to open <url>", line)
        assertNoSecret(line)
    }

    @Test
    fun `a bare Xtream path an IP and a host are removed`() {
        val path = NativePlayerBlackBoxPolicy.sanitize(
            "ffmpeg/demuxer",
            30,
            "hls: keepalive request failed for '/live/alice/s3cr3t/1234567.ts' with error",
        )
        assertEquals("path replaced", "ffmpeg/demuxer:warn hls: keepalive request failed for <path> with error", path)
        val ip = NativePlayerBlackBoxPolicy.sanitize("ffmpeg", 30, "tcp: Connection to tcp://203.0.113.7:8080 failed: Connection refused")
        assertEquals("ip url replaced", "ffmpeg:warn tcp: Connection to <url> failed: Connection refused", ip)
        val host = NativePlayerBlackBoxPolicy.sanitize("ffmpeg", 30, "Failed to resolve hostname cdn.provider.tv: Unknown error")
        assertEquals("host replaced", "ffmpeg:warn Failed to resolve hostname <host>: Unknown error", host)
        val mixed = NativePlayerBlackBoxPolicy.sanitize(
            "ffmpeg",
            20,
            "password=s3cr3t user alice@example.com device 00:1A:79:12:34:56 id 98765432",
        )
        assertEquals("values masked", "ffmpeg:error password=<v> user <redacted> device <ip> id <n>", mixed)
        listOf(path, ip, host, mixed).forEach(::assertNoSecret)
    }

    @Test
    fun `a library source path in free text is kept`() {
        assertEquals(
            "lib path kept",
            "ffmpeg:error <ip> fail; libavformat/hls.c:812 ok",
            NativePlayerBlackBoxPolicy.sanitize("ffmpeg", 20, "[fe80::1]:443 fail; libavformat/hls.c:812 ok"),
        )
    }

    @Test
    fun `only errors and decode or demux warnings are kept`() {
        assertEquals(
            "decoder error kept",
            "vd:error Error while decoding frame (hardware decoding)!",
            NativePlayerBlackBoxPolicy.sanitize("vd", 20, "Error while decoding frame (hardware decoding)!"),
        )
        assertEquals(
            "decoder warn kept",
            "ffmpeg/video:warn h264: decode_slice_header error",
            NativePlayerBlackBoxPolicy.sanitize("ffmpeg/video", 30, "h264: decode_slice_header error"),
        )
        assertNull("warn from another module dropped", NativePlayerBlackBoxPolicy.sanitize("cplayer", 30, "something"))
        assertNull("info dropped", NativePlayerBlackBoxPolicy.sanitize("vd", 40, "Using hardware decoding"))
        assertEquals("odd prefix closed", "other:error x", NativePlayerBlackBoxPolicy.sanitize("WeIrd Prefix!", 20, "x"))
    }

    @Test
    fun `kept text is at most sixty characters`() {
        val line = NativePlayerBlackBoxPolicy.sanitize("vd", 20, "x".repeat(500))!!
        assertEquals("body capped", "vd:error " + "x".repeat(NativePlayerBlackBoxPolicy.MAX_TEXT), line)
    }

    @Test
    fun `the ring keeps the last eight lines and folds repeats`() {
        val ring = NativePlayerBlackBoxPolicy.Ring()
        (1..10).forEach { ring.add("line $it") }
        ring.add("line 10")
        ring.add("line 10")
        val entries = ring.snapshot()
        assertEquals("bounded", 8, entries.size)
        assertEquals("oldest dropped", "line 3", entries.first().line)
        assertEquals("repeat folded", NativePlayerBlackBoxPolicy.Entry("line 10", 3), entries.last())
    }

    @Test
    fun `the blob round-trips`() {
        val entries = listOf(
            NativePlayerBlackBoxPolicy.Entry("vd:error Error while decoding frame!", 2),
            NativePlayerBlackBoxPolicy.Entry("ffmpeg:fatal assert libavcodec/hevc_refs.c:97"),
        )
        val parsed = NativePlayerBlackBoxPolicy.parse(NativePlayerBlackBoxPolicy.serialize(1_700_000_000_000L, entries))
        assertEquals("round trip", NativePlayerBlackBoxPolicy.Snapshot(1_700_000_000_000L, entries), parsed)
        assertEquals(
            "context lines",
            listOf("vd:error Error while decoding frame! (x2)", "ffmpeg:fatal assert libavcodec/hevc_refs.c:97"),
            NativePlayerBlackBoxPolicy.contextLines(parsed!!),
        )
        assertNull("garbage", NativePlayerBlackBoxPolicy.parse("not a box"))
    }

    @Test
    fun `the box attaches only when written in the two minutes before the crash`() {
        val crash = 1_700_000_120_000L
        assertTrue("written 1 s before", NativePlayerBlackBoxPolicy.attachTo(crash, crash - 1_000))
        assertTrue("written 120 s before", NativePlayerBlackBoxPolicy.attachTo(crash, crash - 120_000))
        assertFalse("written 121 s before", NativePlayerBlackBoxPolicy.attachTo(crash, crash - 121_000))
        assertFalse("written after the crash (a later run)", NativePlayerBlackBoxPolicy.attachTo(crash, crash + 60_000))
    }

    @Test
    fun `the write limiter allows twenty writes a second`() {
        val limiter = NativePlayerBlackBoxPolicy.WriteLimiter()
        val granted = (0 until 25).count { limiter.tryAcquire(1_000L + it) }
        assertEquals("capped in the window", 20, granted)
        assertTrue("next window", limiter.tryAcquire(2_000L))
    }

    @Test
    fun `facts are closed codes`() {
        val facts = NativePlayerFacts(
            surface = NativePlayerFacts.surfaceOf(true),
            hwdec = NativePlayerFacts.hwdecOf("mediacodec,mediacodec-copy"),
            videoCodec = NativePlayerFacts.videoCodecOf("HEVC (High Efficiency Video Coding)"),
            container = NativePlayerFacts.containerOfUrl("http://provider.example.com/live/alice/s3cr3t/1.ts?x=1"),
            heightBucket = NativePlayerFacts.heightBucketOf(2160),
            sourceType = NativePlayerFacts.sourceTypeOf("XTREAM"),
        )
        assertEquals(
            "context",
            mapOf(
                "engine" to "libmpv", "surface" to "live", "hwdec" to "mediacodec", "video_codec" to "hevc",
                "container" to "ts", "height_bucket" to "2160", "source_type" to "xtream",
            ),
            facts.toContext(),
        )
        assertEquals("h264 description", "h264", NativePlayerFacts.videoCodecOf("H.264 / AVC / MPEG-4 AVC / MPEG-4 part 10"))
        assertEquals("unknown codec", "other", NativePlayerFacts.videoCodecOf("provider.example.com"))
        assertEquals("iptv id", "iptv", NativePlayerFacts.sourceTypeOfContentId("xtream:abc|alice:live:1"))
        assertEquals("addon id", "addon", NativePlayerFacts.sourceTypeOfContentId("tt0111161"))
        assertEquals("free source text", "other", NativePlayerFacts.sourceTypeOf("provider.example.com"))
    }
}
