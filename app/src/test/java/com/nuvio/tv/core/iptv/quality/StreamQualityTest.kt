package com.nuvio.tv.core.iptv.quality

import com.nuvio.tv.core.iptv.quality.StreamQualityProbePolicy.Decision
import com.nuvio.tv.core.iptv.quality.StreamQualityProbePolicy.Refusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F61 / S3a — twin of TuvoraMobile commonTest StreamQualityTest. JUnit: (message, expected, actual). */
class StreamQualityClassifierTest {
    private fun label(w: Int?, h: Int?, fps: Float? = null) = StreamQualityClassifier.classify(w, h, fps)?.label

    @Test
    fun `broadcast sizes map to the class people name them by`() {
        assertEquals("PAL SD", "SD", label(720, 576))
        assertEquals("720p", "HD", label(1280, 720))
        assertEquals("1080p", "FHD", label(1920, 1080))
        assertEquals("UHD", "4K", label(3840, 2160))
        assertEquals("anamorphic FHD feed", "FHD", label(1440, 1080))
        assertEquals("scope 1080p", "FHD", label(1920, 804))
        assertEquals("height only", "FHD 50", label(null, 1080, 50f))
    }

    @Test
    fun `fps badge only for 50 and 60 family rates`() {
        assertEquals("50 fps", "FHD 50", label(1920, 1080, 50f))
        assertEquals("59.94 reads as 60", "FHD 60", label(1920, 1080, 59.94f))
        assertEquals("25 fps has no fps badge", "FHD", label(1920, 1080, 25f))
        assertEquals("absurd rate dropped", "FHD", label(1920, 1080, 1000f))
    }

    @Test
    fun `no size gives no badge`() {
        assertNull("no height", label(1920, null))
        assertNull("zero", label(0, 0))
    }

    @Test
    fun `hls master picks the best variant`() {
        val master = "#EXTM3U\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=640x360,FRAME-RATE=25.000\nlow.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=7800000,CODECS=\"avc1.640028,mp4a.40.2\",RESOLUTION=1920x1080,FRAME-RATE=50.000\nhigh.m3u8\n"
        assertEquals("top rung", "FHD 50", StreamQualityClassifier.fromHlsMaster(master)?.label)
        assertNull("media playlist", StreamQualityClassifier.fromHlsMaster("#EXTM3U\n#EXTINF:6.0,\nseg.ts\n"))
    }
}

class StreamQualityMemoryTest {
    private var now = 1_000L
    private var saved: String? = null
    private var writes = 0
    private fun memory(initial: String? = saved) = StreamQualityMemory(load = { initial }, save = { saved = it; writes++ }, nowMs = { now })

    @Test
    fun `a played quality survives a restart and an unchanged one is not rewritten`() {
        val m = memory()
        m.record("ch1", StreamQuality(StreamResolutionClass.FHD, 50), StreamQualitySource.PLAYED)
        now += 60_000
        m.record("ch1", StreamQuality(StreamResolutionClass.FHD, 50), StreamQualitySource.PLAYED)
        assertEquals("one write for two identical tunes", 1, writes)
        assertEquals("reloaded", "FHD 50", memory(saved).qualityOf("ch1")?.label)
    }

    @Test
    fun `stale or corrupt entries are not shown`() {
        assertTrue("corrupt blob", memory("{nope").badges.value.isEmpty())
        val m = memory()
        m.record("ch1", StreamQuality(StreamResolutionClass.UHD_4K), StreamQualitySource.CHECKED)
        now += StreamQualityCachePolicy.TTL_MS + 1
        assertNull("expired", memory(saved).qualityOf("ch1"))
    }

    @Test
    fun `the cache is capped`() {
        val many = (0 until StreamQualityCachePolicy.MAX_ENTRIES + 5).map { StoredStreamQuality("c$it", "FHD", null, at = 100L + it) }
        val kept = StreamQualityCachePolicy.prune(many, nowMs = 10_000)
        assertEquals("capped", StreamQualityCachePolicy.MAX_ENTRIES, kept.size)
        assertFalse("oldest dropped first", kept.any { it.id == "c0" })
    }
}

class StreamQualityTuneLearnerTest {
    private val fhd = StreamQuality(StreamResolutionClass.FHD)
    private val fhd50 = StreamQuality(StreamResolutionClass.FHD, 50)

    @Test
    fun `reads once after the first frame settles`() {
        val learner = StreamQualityTuneLearner()
        var reads = 0
        assertNull("not started", learner.onSnapshot("a", false, 0) { reads++; fhd50 })
        assertNull("first frame", learner.onSnapshot("a", true, 1_000) { reads++; fhd50 })
        assertNull("settling", learner.onSnapshot("a", true, 3_500) { reads++; fhd50 })
        assertEquals("settled", fhd50, learner.onSnapshot("a", true, 4_000) { reads++; fhd50 })
        assertNull("once per tune", learner.onSnapshot("a", true, 9_000) { reads++; fhd50 })
        assertEquals("one engine read", 1, reads)
    }

    @Test
    fun `a size without a rate waits for the rate while samples remain`() {
        val learner = StreamQualityTuneLearner(settleMs = 0, sampleEveryMs = 1_000, maxSamples = 3)
        assertNull("size only", learner.onSnapshot("a", true, 0) { fhd })
        assertEquals("rate arrived", fhd50, learner.onSnapshot("a", true, 1_000) { fhd50 })
    }

    @Test
    fun `buffering after a zap restarts the settle window`() {
        val learner = StreamQualityTuneLearner(settleMs = 3_000)
        assertNull("a", learner.onSnapshot("a", true, 0) { fhd50 })
        assertNull("b stale started", learner.onSnapshot("b", true, 2_000) { fhd50 })
        assertNull("b buffering", learner.onSnapshot("b", false, 2_500) { fhd50 })
        assertNull("b first frame", learner.onSnapshot("b", true, 3_000) { fhd })
        assertNull("b settling", learner.onSnapshot("b", true, 5_500) { fhd })
    }
}

class StreamQualityProbePolicyTest {
    private fun gate(type: String, playing: Boolean = false, last: Long? = null, recent: List<Long> = emptyList()) =
        StreamQualityProbePolicy.beforeResolve(type, playing, last, recent, nowMs = 1_000_000)

    @Test
    fun `stalker and xtream are never probed`() {
        assertEquals("single-use create_link", Decision.LearnOnPlay(Refusal.SINGLE_USE_SOURCE), gate("stalker"))
        assertEquals("connection-counted panel", Decision.LearnOnPlay(Refusal.CONNECTION_LIMITED_SOURCE), gate("xtream"))
        assertEquals("playing now", Decision.LearnOnPlay(Refusal.PLAYING_NOW), gate("url", playing = true))
    }

    @Test
    fun `m3u passes unless asked too often`() {
        assertNull("m3u url", gate("url"))
        assertNull("m3u file", gate("file"))
        assertEquals("a minute ago", Decision.LearnOnPlay(Refusal.TOO_SOON), gate("url", last = 940_000))
        assertEquals("three this minute", Decision.LearnOnPlay(Refusal.TOO_SOON), gate("url", recent = listOf(999_000L, 998_000L, 997_000L)))
    }

    @Test
    fun `only a plain hls playlist url is fetched`() {
        assertEquals("hls", Decision.Probe, StreamQualityProbePolicy.forUrl("https://cdn.example.com/live/sport1/master.m3u8", false))
        assertEquals("raw ts", Decision.LearnOnPlay(Refusal.NOT_A_PLAYLIST), StreamQualityProbePolicy.forUrl("http://cdn.example.com/a.ts", false))
        assertEquals(
            "xtream path inside an m3u",
            Decision.LearnOnPlay(Refusal.CONNECTION_LIMITED_SOURCE),
            StreamQualityProbePolicy.forUrl("http://panel.example:8080/live/u/p/1234.m3u8", false),
        )
    }

    @Test
    fun `recheck messages name the outcome`() {
        assertEquals(
            "updated",
            "Sport 1 now shows FHD 50",
            StreamQualityBadgeStore.recheckMessage(StreamQualityBadgeStore.RecheckOutcome.Updated(StreamQuality(StreamResolutionClass.FHD, 50)), "Sport 1"),
        )
        assertTrue(
            "refused waits for playback",
            StreamQualityBadgeStore.recheckMessage(StreamQualityBadgeStore.RecheckOutcome.OnNextPlay(Refusal.SINGLE_USE_SOURCE), "Sport 1").contains("next time it plays"),
        )
    }
}
