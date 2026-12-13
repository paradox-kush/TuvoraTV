package com.nuvio.tv.core.recordings

import android.content.pm.ServiceInfo
import com.nuvio.tv.core.recordings.api.RecordingProblem
import com.nuvio.tv.core.recordings.api.RecordingStatus
import com.nuvio.tv.core.recordings.internal.RecordingInterruptionPolicy
import com.nuvio.tv.core.recordings.internal.RecordingService
import com.nuvio.tv.core.recordings.internal.RecordingStopCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stop causes -> the problem recorded, what is kept, and what the user is told (JUnit: message, expected, actual). */
class RecordingInterruptionPolicyTest {

    @Test
    fun `each stop cause records its own problem`() {
        assertEquals("startForeground refused", RecordingProblem.BACKGROUND_NOT_ALLOWED, RecordingInterruptionPolicy.problemFor(RecordingStopCause.FOREGROUND_REFUSED))
        assertEquals("start refused at the alarm", RecordingProblem.BACKGROUND_NOT_ALLOWED, RecordingInterruptionPolicy.problemFor(RecordingStopCause.START_REFUSED))
        assertEquals("onTimeout", RecordingProblem.TIME_LIMIT, RecordingInterruptionPolicy.problemFor(RecordingStopCause.TIME_LIMIT))
    }

    @Test
    fun `a refused start names the programme and says what to do`() {
        val n = RecordingInterruptionPolicy.notice(RecordingProblem.BACKGROUND_NOT_ALLOWED, "The Match", savedSomething = false)!!
        assertEquals("title", "Couldn't record The Match", n.title)
        assertTrue("says why: ${n.text}", n.text.startsWith("Android didn't let Tuvora record in the background."))
        assertTrue("offers Retry: ${n.text}", n.text.contains("Retry"))
    }

    @Test
    fun `the daily limit says the saved part is kept only when it is`() {
        val kept = RecordingInterruptionPolicy.notice(RecordingProblem.TIME_LIMIT, "The Match", savedSomething = true)!!
        assertEquals("title", "Recording of The Match stopped", kept.title)
        assertEquals(
            "kept",
            "Android's daily background limit was reached. The part recorded so far is saved.",
            kept.text,
        )
        val nothing = RecordingInterruptionPolicy.notice(RecordingProblem.TIME_LIMIT, "The Match", savedSomething = false)!!
        assertFalse("never claims a save that did not happen: ${nothing.text}", nothing.text.contains("is saved"))
        assertTrue("offers Retry: ${nothing.text}", nothing.text.contains("Retry"))
    }

    @Test
    fun `the notice follows the row the repository recorded`() {
        val done = recording("r", status = RecordingStatus.DONE, title = "News").copy(problem = RecordingProblem.TIME_LIMIT)
        assertEquals("DONE row = saved", "Android's daily background limit was reached. The part recorded so far is saved.", RecordingInterruptionPolicy.notice(done)!!.text)
        val failed = recording("r", status = RecordingStatus.FAILED, title = "News").copy(problem = RecordingProblem.BACKGROUND_NOT_ALLOWED)
        assertEquals("title", "Couldn't record News", RecordingInterruptionPolicy.notice(failed)!!.title)
    }

    @Test
    fun `a blank programme name falls back to a plain title`() {
        assertEquals("no name", "Recording couldn't start", RecordingInterruptionPolicy.notice(RecordingProblem.BACKGROUND_NOT_ALLOWED, "  ", false)!!.title)
    }

    @Test
    fun `outcomes Android did not cause are not announced here`() {
        assertNull("network", RecordingInterruptionPolicy.notice(RecordingProblem.NETWORK, "X", false))
        assertNull("user cancel", RecordingInterruptionPolicy.notice(RecordingProblem.CANCELLED_BY_USER, "X", false))
        assertNull("clean save", RecordingInterruptionPolicy.notice(null, "X", true))
    }

    @Test
    fun `only a plausible transport stream part is kept`() {
        assertTrue("4 MB of TS", RecordingInterruptionPolicy.keepsPartial("/rec/Show.ts", 4_000_000L))
        assertFalse("an MP4 has no index until whole", RecordingInterruptionPolicy.keepsPartial("/rec/Show.MP4", 4_000_000L))
        assertFalse("a few KiB is not a recording", RecordingInterruptionPolicy.keepsPartial("/rec/Show.ts", 10_000L))
        assertFalse("nothing", RecordingInterruptionPolicy.keepsPartial("/rec/Show.ts", 0L))
    }

    @Test
    fun `startForeground gets the declared type and never a hard-coded one`() {
        assertEquals("Play manifest: dataSync", ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, RecordingService.foregroundTypeFor(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
        assertEquals("full manifest: mediaPlayback", ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, RecordingService.foregroundTypeFor(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK))
        assertEquals("unknown: the manifest's own types", ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST, RecordingService.foregroundTypeFor(null))
        assertEquals("none declared: the manifest's own types", ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST, RecordingService.foregroundTypeFor(0))
    }
}
