package com.nuvio.tv.playback.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JUnit twin of NuvioMobile commonTest `LiveStallWatchTest` (message-first assertions here). */
class LiveStallWatchTest {
    private val watch = LiveStallWatch()
    private var now = 1_000L

    private fun play(ms: Long) {
        val end = now + ms
        while (now < end) {
            now += 500L
            assertEquals("healthy at $now", LiveStallWatch.Verdict.Healthy, watch.onSample(now, true, true, true))
        }
    }

    private fun freeze(ms: Long, audioMoves: Boolean = false): LiveStallWatch.Verdict {
        var verdict: LiveStallWatch.Verdict = LiveStallWatch.Verdict.Healthy
        val end = now + ms
        while (now < end) {
            now += 500L
            verdict = watch.onSample(now, true, false, audioMoves)
        }
        return verdict
    }

    @Test
    fun `a frozen picture is shown within three seconds - P4-T3b UX353`() {
        play(10_000L)
        assertEquals("a 1.5 s hiccup is not shown", LiveStallWatch.Verdict.Healthy, freeze(1_500L))
        val shown = freeze(500L)
        assertTrue("shown at 2 s, was 7-8 s on TV 1.28.0: $shown", shown is LiveStallWatch.Verdict.Stalled)
    }

    @Test
    fun `the stall clears on the first moving frame - UX396 UX326`() {
        play(10_000L)
        assertTrue(freeze(4_000L) is LiveStallWatch.Verdict.Stalled)
        now += 500L
        assertEquals("moving again", LiveStallWatch.Verdict.Healthy, watch.onSample(now, true, true, true))
    }

    @Test
    fun `a stream that dies five seconds after every reconnect fails within ninety seconds - B272`() {
        play(30_000L)
        val first = now
        var verdict: LiveStallWatch.Verdict = LiveStallWatch.Verdict.Healthy
        while (verdict != LiveStallWatch.Verdict.Failed && now - first < 300_000L) {
            verdict = freeze(10_000L)
            if (verdict == LiveStallWatch.Verdict.Failed) break
            play(5_000L)
        }
        assertEquals("terminal", LiveStallWatch.Verdict.Failed, verdict)
        assertTrue("took ${now - first} ms (was ~217 s on TV 1.24.0)", now - first <= 90_000L)
    }

    @Test
    fun `a flaky channel that plays long enough between drops never fails`() {
        play(10_000L)
        repeat(10) {
            assertTrue(freeze(8_000L) is LiveStallWatch.Verdict.Stalled)
            play(LiveStallWatch.SUSTAINED_PLAYBACK_MS + 1_000L)
        }
        assertFalse("never failed", watch.hasFailed)
    }

    @Test
    fun `a video-only freeze is shown but never failed while audio plays`() {
        play(10_000L)
        val verdict = freeze(LiveStallWatch.FAIL_AFTER_MS * 2, audioMoves = true)
        assertTrue("still only stalled: $verdict", verdict is LiveStallWatch.Verdict.Stalled && verdict.pictureOnly)
    }

    @Test
    fun `Failed is sticky until reset and the counters rebase on an engine rebuild`() {
        val counters = LiveStallCounters()
        var t = 0L
        var frames = 0L
        repeat(20) { t += 500L; frames += 12; counters.sample(t, true, true, frames, t) }
        // The reconnect's new engine reports from zero: never progress.
        t += 500L
        assertEquals("rebuilt engine at zero", LiveStallWatch.Verdict.Healthy, counters.sample(t, true, true, 0L, 0L))
        var verdict: LiveStallWatch.Verdict = LiveStallWatch.Verdict.Healthy
        repeat(140) { t += 500L; verdict = counters.sample(t, true, true, 0L, 0L) }
        assertEquals("dead provider", LiveStallWatch.Verdict.Failed, verdict)
        t += 500L
        assertEquals("sticky", LiveStallWatch.Verdict.Failed, counters.sample(t, true, true, 10L, 500L))
        counters.reset()
        assertFalse("a zap or Retry", counters.hasFailed)
    }

    @Test
    fun `time away from the app is not a stall - 6CGW8YVP`() {
        play(30_000L)
        now += 500L
        watch.onSample(now, false, false, false)
        now += 2 * 60 * 60_000L
        assertTrue("not failed on return", watch.onSample(now, true, false, false) != LiveStallWatch.Verdict.Failed)
        val backAt = now
        var verdict: LiveStallWatch.Verdict = LiveStallWatch.Verdict.Healthy
        while (verdict != LiveStallWatch.Verdict.Failed && now - backAt < 200_000L) verdict = freeze(500L)
        assertTrue("took ${now - backAt} ms", now - backAt in 50_000L..90_000L)
    }

    @Test
    fun `leaving while the picture is stalled keeps only the time the viewer watched it`() {
        play(30_000L)
        assertTrue(freeze(10_000L) is LiveStallWatch.Verdict.Stalled)
        now += 2 * 60 * 60_000L
        val back = watch.onTick(now)
        assertTrue("still stalled: $back", back is LiveStallWatch.Verdict.Stalled && back.incidentAgeMs <= 16_000L)
    }

    @Test
    fun `a pause after a hiccup does not spend the reconnect budget - 6CGW8YVP`() {
        for (afterMs in listOf(6_000L, 120_000L)) {
            watch.reset()
            play(30_000L)
            freeze(4_000L)
            play(5_000L) // Playing again, but not yet long enough to close the incident.
            val resumeAt = now + afterMs
            while (now < resumeAt) { // Backgrounded but not frozen: the paused engine keeps reporting.
                now += 500L
                watch.onSample(now, false, false, false)
            }
            val back = freeze(55_000L - 4_000L - 5_000L - 5_000L)
            assertTrue("$afterMs ms: $back", back is LiveStallWatch.Verdict.Stalled)
        }
    }
}
