package com.nuvio.tv.ui.screens.player

import `is`.xyz.mpv.MPVNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class MpvPlaybackFailureTest {
    private fun endFile(vararg entries: Pair<String, String>): MPVNode =
        MPVNode.MapNode(entries.associate { (key, value) -> key to MPVNode.StringNode(value) })

    @Test fun `explicit stream failure keeps libmpv's own reason from file_error`() {
        // mpv player/client.c mpv_event_to_node: END_FILE carries the reason string under
        // "file_error"; upstream read "error", so every failure became "libmpv playback failed".
        assertEquals(
            "file_error is the mpv end-file key",
            MpvPlaybackFailure("unrecognized file format"),
            mpvPlaybackFailure(endFile("reason" to "error", "file_error" to "unrecognized file format")),
        )
    }

    @Test fun `normal completion stop and redirects never trigger another stream`() {
        for (reason in listOf("eof", "stop", "quit", "redirect", "unknown")) {
            assertNull(reason, mpvPlaybackFailure(endFile("reason" to reason)))
        }
        assertNull(mpvPlaybackFailure(MPVNode.None))
    }

    @Test fun `an error without a reason string is still a failure`() {
        assertEquals("missing", MpvPlaybackFailure(null), mpvPlaybackFailure(endFile("reason" to "error")))
    }
}

class MpvPlaybackFailurePolicyTest {
    @Test fun `every mpv_error_string end-file value is kept`() {
        for (known in listOf(
            "loading failed",
            "audio output initialization failed",
            "video output initialization failed",
            "no audio or video data played",
            "unrecognized file format",
            "not supported",
        )) {
            assertEquals(known, known, MpvPlaybackFailurePolicy.fromEndFile("error", known)?.fileError)
        }
    }

    @Test fun `text outside libmpv's closed vocabulary never reaches the screen or the log`() {
        val leaked = MpvPlaybackFailurePolicy.fromEndFile(
            "error",
            "failed http://panel.example.test:8080/live/user/pass/123.ts?token=abc",
        )
        assertEquals("still a failure", MpvPlaybackFailure(null), leaked)
        val line = MpvPlaybackFailurePolicy.logLine(leaked!!, httpStatus = null)
        // The line's own "httpStatus=" key contains "http"; check for the leaked URL, host and token instead.
        for (secret in listOf("://", "panel.example.test", "token=abc", "/pass/")) {
            assertFalse("no $secret in the log line", line.contains(secret))
        }
    }

    @Test fun `only reason error is a failure`() {
        assertNull("eof", MpvPlaybackFailurePolicy.fromEndFile("eof", "loading failed"))
        assertNull("blank", MpvPlaybackFailurePolicy.fromEndFile(null, null))
        assertEquals("case", MpvPlaybackFailure("loading failed"), MpvPlaybackFailurePolicy.fromEndFile("ERROR", " Loading Failed "))
    }

    @Test fun `each reason maps to the explanation the viewer reads`() {
        assertEquals(
            "unreadable content",
            MpvNonHttpExplanationKind.InvalidContent,
            MpvPlaybackFailurePolicy.kind(MpvPlaybackFailure("unrecognized file format")),
        )
        assertEquals(
            "nothing played",
            MpvNonHttpExplanationKind.InvalidContent,
            MpvPlaybackFailurePolicy.kind(MpvPlaybackFailure("no audio or video data played")),
        )
        assertEquals(
            "audio output",
            MpvNonHttpExplanationKind.UnsupportedFormat,
            MpvPlaybackFailurePolicy.kind(MpvPlaybackFailure("audio output initialization failed")),
        )
        assertEquals(
            "video output",
            MpvNonHttpExplanationKind.UnsupportedFormat,
            MpvPlaybackFailurePolicy.kind(MpvPlaybackFailure("video output initialization failed")),
        )
        assertEquals(
            "loading failed",
            MpvNonHttpExplanationKind.OpenFailed,
            MpvPlaybackFailurePolicy.kind(MpvPlaybackFailure("loading failed")),
        )
        assertEquals("unknown", MpvNonHttpExplanationKind.OpenFailed, MpvPlaybackFailurePolicy.kind(MpvPlaybackFailure(null)))
    }

    @Test fun `log line is closed vocabulary`() {
        assertEquals(
            "with status",
            "MPV_PLAYBACK_FAILURE: file_error=loading_failed httpStatus=403",
            MpvPlaybackFailurePolicy.logLine(MpvPlaybackFailure("loading failed"), httpStatus = 403),
        )
        assertEquals(
            "unknown",
            "MPV_PLAYBACK_FAILURE: file_error=n/a httpStatus=n/a",
            MpvPlaybackFailurePolicy.logLine(MpvPlaybackFailure(null), httpStatus = null),
        )
    }
}
