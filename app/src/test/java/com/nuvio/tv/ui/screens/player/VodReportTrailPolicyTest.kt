package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.telemetry.DiagArea
import com.nuvio.tv.core.telemetry.DiagEntry
import com.nuvio.tv.core.telemetry.DiagTrailPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VodReportTrailPolicyTest {

    @Test
    fun `a stuck load names its engine phase and how long it waited`() {
        val fields = VodReportTrailPolicy.fields(
            engine = "media3",
            phase = VodReportTrailPolicy.phaseOf(hasError = false, hasRenderedFirstFrame = false, isBuffering = true, loadingPhase = "buffering_before_first_frame"),
            loadingElapsedMs = 31_000L,
            failureCode = null,
            httpStatus = null,
            container = "mp4",
        )
        assertEquals("media3", fields["engine"])
        assertEquals("buffering_before_first_frame", fields["phase"])
        assertEquals(31_000L, fields["duration_ms"])
        assertEquals("mp4", fields["container"])
        assertFalse("no failure on a load that has not failed", "failure_code" in fields)
        assertFalse("no status without an HTTP failure", "http_status" in fields)
    }

    @Test
    fun `an HTTP failure carries its status and failure code`() {
        val fields = VodReportTrailPolicy.fields(
            engine = "media3", phase = "error", loadingElapsedMs = null,
            failureCode = "ERROR_CODE_IO_BAD_HTTP_STATUS", httpStatus = 458, container = "other",
        )
        assertEquals("ERROR_CODE_IO_BAD_HTTP_STATUS", fields["failure_code"])
        assertEquals(458, fields["http_status"])
        assertFalse("an untimed load has no duration", "duration_ms" in fields)
    }

    @Test
    fun `a status outside the HTTP range and a negative duration are dropped`() {
        val fields = VodReportTrailPolicy.fields("libmpv", "error", -5L, null, 0, "ts")
        assertNull(fields["http_status"])
        assertNull(fields["duration_ms"])
    }

    @Test
    fun `phase says error first then playing then the loader stage`() {
        assertEquals("error", VodReportTrailPolicy.phaseOf(true, true, false, "preparing"))
        assertEquals("playing", VodReportTrailPolicy.phaseOf(false, true, false, "preparing"))
        assertEquals("rebuffering", VodReportTrailPolicy.phaseOf(false, true, true, "preparing"))
        assertEquals("starting_stream", VodReportTrailPolicy.phaseOf(false, false, false, "starting_stream"))
        assertEquals("loading", VodReportTrailPolicy.phaseOf(false, false, false, ""))
    }

    @Test
    fun `every field survives the trail allow-list so the report line is not emptied`() {
        val fields = VodReportTrailPolicy.fields("media3", "error", 1_200L, "ERROR_CODE_IO_BAD_HTTP_STATUS", 403, "mkv")
        val kept = DiagTrailPolicy.sanitize(fields)
        assertEquals("the allow-list dropped a field of the VOD report line", fields, kept)
        val line = DiagTrailPolicy.render(listOf(DiagEntry(1_000L, DiagArea.PLAYBACK, VodReportTrailPolicy.CODE, kept)), 10)
        assertTrue(line, line.contains("playback/vod_report_state"))
        assertTrue(line, line.contains("http_status=403"))
        assertFalse("no URL or host in the line", line.contains("://") || line.contains("."))
    }
}
