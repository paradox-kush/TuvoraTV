package com.nuvio.tv.core.torrent

import com.nuvio.tv.core.torrent.TorrentStartWatch.Sample
import com.nuvio.tv.core.torrent.TorrentStartWatch.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Torrent preload had no end (TV 1.30.4, Onn 4K Pro: torrent_preloading, empty body, ~50 s, three attempts,
 * user gave up each time). A start with nobody sharing must end in a failure with Retry; a start whose bytes
 * keep arriving must keep waiting (a stall deadline, not a wall).
 */
class TorrentStartWatchTest {

    /** Feeds one sample per second from [fromMs] up to and including [toMs]; returns the last verdict. */
    private fun TorrentStartWatch.feed(fromMs: Long, toMs: Long, sample: (Long) -> Sample): Verdict {
        var verdict = Verdict.WAIT
        var t = fromMs
        while (t <= toMs) {
            verdict = onSample(t, sample(t))
            if (verdict != Verdict.WAIT) return verdict
            t += 1_000L
        }
        return verdict
    }

    @Test
    fun noPeersAndNoBytesEndsAsNoPeers() {
        val watch = TorrentStartWatch()
        assertEquals("nobody sharing for the whole window", Verdict.NO_PEERS,
            watch.feed(0L, TorrentStartWatch.NO_PEERS_MS) { Sample.NONE })
    }

    @Test
    fun noPeersWaitsInsideTheWindow() {
        val watch = TorrentStartWatch()
        assertEquals("still inside the no-peer window", Verdict.WAIT,
            watch.feed(0L, TorrentStartWatch.NO_PEERS_MS - 1_000L) { Sample.NONE })
    }

    @Test
    fun theReportedFiftySecondEmptyPreloadEnds() {
        // The report: ~50 s in torrent_preloading with nothing delivered. It must not still be waiting.
        val watch = TorrentStartWatch()
        assertTrue("a 50 s empty preload with no peers has ended",
            watch.feed(0L, 50_000L) { Sample.NONE } != Verdict.WAIT)
    }

    @Test
    fun peersButNoBytesEndsAsStalled() {
        val watch = TorrentStartWatch()
        val peersNoBytes = Sample(peers = 3, seeds = 1, loadedBytes = 0L)
        assertEquals("peers connected for 60 s but nothing sent: keep waiting", Verdict.WAIT,
            watch.feed(0L, 60_000L) { peersNoBytes })
        assertEquals("nothing arrived for the stall window", Verdict.STALLED,
            watch.feed(61_000L, TorrentStartWatch.STALL_MS) { peersNoBytes })
    }

    @Test
    fun steadyProgressNeverFails() {
        val watch = TorrentStartWatch()
        // A slow torrent: 100 KiB a second for five minutes is slow but alive.
        assertEquals("bytes keep arriving: no deadline", Verdict.WAIT,
            watch.feed(0L, 300_000L) { t -> Sample(peers = 1, seeds = 0, loadedBytes = (t / 1_000L) * 100L * 1024L) })
    }

    @Test
    fun progressThenStopEndsAsStalledFromTheLastProgress() {
        val watch = TorrentStartWatch()
        assertEquals(Verdict.WAIT, watch.feed(0L, 30_000L) { t -> Sample(2, 1, (t / 1_000L) * 200_000L) })
        val frozen = Sample(2, 1, 30L * 200_000L)
        assertEquals("the window counts from the last progress", Verdict.WAIT,
            watch.feed(31_000L, 30_000L + TorrentStartWatch.STALL_MS - 1_000L) { frozen })
        assertEquals(Verdict.STALLED, watch.onSample(30_000L + TorrentStartWatch.STALL_MS, frozen))
    }

    @Test
    fun peersLostAfterProgressEndsAsNoPeersAfterTheShortWindow() {
        val watch = TorrentStartWatch()
        assertEquals(Verdict.WAIT, watch.feed(0L, 10_000L) { t -> Sample(1, 1, (t / 1_000L) * 200_000L) })
        val gone = Sample(0, 0, 10L * 200_000L)
        assertEquals(Verdict.WAIT, watch.feed(11_000L, 10_000L + TorrentStartWatch.NO_PEERS_MS - 1_000L) { gone })
        assertEquals(Verdict.NO_PEERS, watch.onSample(10_000L + TorrentStartWatch.NO_PEERS_MS, gone))
    }

    @Test
    fun aPeerArrivingLateGetsTheStallWindow() {
        val watch = TorrentStartWatch()
        assertEquals(Verdict.WAIT, watch.feed(0L, 30_000L) { Sample.NONE })
        // A peer turns up at 31 s: the no-peer window no longer applies, the stall window does (from the start).
        assertEquals(Verdict.WAIT, watch.feed(31_000L, TorrentStartWatch.STALL_MS - 1_000L) { Sample(1, 0, 0L) })
        assertEquals(Verdict.STALLED, watch.onSample(TorrentStartWatch.STALL_MS, Sample(1, 0, 0L)))
    }

    @Test
    fun tinyTrickleBelowTheStepIsNotProgress() {
        val watch = TorrentStartWatch()
        assertEquals("a few bytes a second is not a start", Verdict.STALLED,
            watch.feed(0L, TorrentStartWatch.STALL_MS) { t -> Sample(1, 0, t / 1_000L * 100L) })
    }

    @Test
    fun timeGoingBackwardsStartsANewWindow() {
        val watch = TorrentStartWatch()
        assertEquals(Verdict.WAIT, watch.feed(0L, 39_000L) { Sample.NONE })
        // A new attempt's clock restarts at zero: the old wait is not carried into it.
        assertEquals(Verdict.WAIT, watch.feed(0L, 39_000L) { Sample.NONE })
    }

    @Test
    fun sampleOfStateReadsPeersAndBytes() {
        assertEquals(Sample(4, 2, 0L), Sample.of(TorrentState.Connecting(peers = 4, seeds = 2)))
        assertEquals(Sample(5, 1, 900L), Sample.of(
            TorrentState.Streaming(
                localUrl = "http://127.0.0.1/x", downloadSpeed = 0L, uploadSpeed = 0L, peers = 5, seeds = 1,
                bufferProgress = 0f, totalProgress = 0f, downloadedBytes = 900L, deliveredBytes = 300L,
            ),
        ))
        assertEquals(Sample.NONE, Sample.of(TorrentState.Idle))
    }

    @Test
    fun outcomesAreNamed() {
        assertEquals(null, TorrentStartWatch.outcomeOf(Verdict.WAIT))
        assertEquals("no_peers", TorrentStartWatch.outcomeOf(Verdict.NO_PEERS))
        assertEquals("stalled", TorrentStartWatch.outcomeOf(Verdict.STALLED))
    }

    @Test
    fun reportCarriesOnlyClosedFields() {
        val props = TorrentStartWatch.reportProperties("no_peers", 40_123L, Sample(0, 0, 0L))
        assertEquals("no_peers", props["outcome"])
        assertEquals(40_123L, props["duration_ms"])
        assertEquals(0, props["peers"])
        assertEquals(false, props["had_bytes"])
        assertEquals("only closed fields", setOf("outcome", "duration_ms", "peers", "seeds", "had_bytes"), props.keys)
        assertFalse("never a url", props.values.any { it is String && it.contains("://") })
    }
}
