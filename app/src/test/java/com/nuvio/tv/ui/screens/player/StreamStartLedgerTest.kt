package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.telemetry.DiagTrailPolicy
import com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys
import com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryPrivacy
import com.nuvio.tv.core.telemetry.playback.SlowStartCause
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamStartLedgerTest {
    private val ledger = StreamStartLedger()

    @Test
    fun aServerThatNeverAnswersShowsAsAnOpenStillWaiting() {
        ledger.opening(1_000L, 0L)
        val facts = ledger.factsAt(13_000L)
        assertEquals(12_000L, facts["open_waiting_ms"])
        assertEquals(1, facts["stream_opens"])
        assertEquals(0L, facts["received_kb"])
        assertFalse("nothing arrived, so there is no last byte", "quiet_ms" in facts)
    }

    @Test
    fun aDownloadThatWentSilentShowsHowLongAgo() {
        ledger.opening(0L, 0L)
        ledger.opened(100L)
        ledger.read(200L, 4_096, 1_000_000L)
        val facts = ledger.factsAt(9_200L)
        assertEquals(9_000L, facts["quiet_ms"])
        assertEquals(4L, facts["received_kb"])
        assertFalse("answered", "open_waiting_ms" in facts)
    }

    @Test
    fun aSlowStartIsNamedByWhatItWaitedFor() {
        repeat(3) { ledger.opening(it * 4_000L, it * 10L); ledger.opened(it * 4_000L + 4_000L) }
        assertEquals(SlowStartCause.SERVER_WAIT, ledger.slowCause(12_700L))
        assertNull("not slow", ledger.slowCause(7_999L))

        ledger.begin()
        ledger.opening(0L, 0L)
        ledger.opened(100L)
        ledger.read(9_000L, 1_000, 8_000_000_000L)
        assertEquals(SlowStartCause.SLOW_DOWNLOAD, ledger.slowCause(9_500L))
        assertEquals("most of it was not the network", SlowStartCause.APP, ledger.slowCause(20_000L))

        ledger.openFailed(9_100L, cancelled = true)
        assertEquals("a cancelled load is not a failure", SlowStartCause.SLOW_DOWNLOAD, ledger.slowCause(9_500L))
        ledger.openFailed(9_100L, cancelled = false)
        assertEquals(SlowStartCause.RETRIES, ledger.slowCause(9_500L))
        ledger.rangeIgnored()
        assertEquals(SlowStartCause.RANGE_IGNORED, ledger.slowCause(9_500L))
    }

    @Test
    fun onlyAnInterruptedLoadIsCancelled() {
        assertTrue(StreamStartLedger.isCancelled(IOException(InterruptedIOException())))
        assertFalse(StreamStartLedger.isCancelled(IOException(SocketTimeoutException("timeout"))))
        assertFalse("OkHttp's whole-call limit", StreamStartLedger.isCancelled(InterruptedIOException("timeout")))
        assertFalse(StreamStartLedger.isCancelled(IOException("unexpected end of stream")))
    }

    @Test
    fun aNewStreamStartsFromNothing() {
        ledger.opening(0L, 5L)
        ledger.rangeIgnored()
        ledger.begin()
        assertEquals(emptyMap<String, Any>(), ledger.factsAt(1_000L))
    }

    @Test
    fun aWholeFileForALaterPartIsAnIgnoredRange() {
        assertTrue(StreamStartLedger.isRangeIgnored("bytes=500-", 200))
        assertFalse("honoured", StreamStartLedger.isRangeIgnored("bytes=500-", 206))
        assertFalse("from the start, all of it is right", StreamStartLedger.isRangeIgnored("bytes=0-", 200))
        assertFalse(StreamStartLedger.isRangeIgnored(null, 200))
    }

    @Test
    fun everyFactReachesTheReportAndEveryCauseIsInTheContract() {
        ledger.opening(0L, 5L)
        ledger.opened(10L)
        ledger.read(20L, 2_048, 1L)
        ledger.rangeIgnored()
        ledger.opening(30L, 9L)
        val fields = VodReportTrailPolicy.fields("media3", "starting_stream", 60_000L, "CODE", 500, "mkv",
            mapOf("content_type_class" to "octet", "body_class" to "binary"), ledger.factsAt(40L))
        assertEquals("the allow-list dropped a field", fields, DiagTrailPolicy.sanitize(fields))
        assertEquals(7, ledger.factsAt(40L).size)
        for (cause in SlowStartCause.entries) {
            assertNull(PlaybackTelemetryPrivacy.countKeyViolation(PlaybackTelemetryKeys.slowStart(cause)))
        }
    }
}
