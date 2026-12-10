package com.nuvio.tv.ui.screens.player

/**
 * An explicit libmpv end-file failure (upstream 53dffdd1a, made readable for the fork).
 *
 * [fileError] is libmpv's own reason, `mpv_error_string()` — a closed set of fixed phrases
 * (mpv `player/client.c`). Anything else is dropped to null, so no URL, host or token that
 * might appear in other engine text can reach the screen or a log line.
 */
internal data class MpvPlaybackFailure(val fileError: String?)

internal object MpvPlaybackFailurePolicy {
    /** mpv `err_table` values that can end a file (player/client.c, `mpv_error_string`). */
    private val KNOWN_FILE_ERRORS = setOf(
        "loading failed",
        "audio output initialization failed",
        "video output initialization failed",
        "no audio or video data played",
        "unrecognized file format",
        "not supported",
    )

    /** Only an explicit libmpv error is a failure; eof, stop, quit and playlist redirects are not. */
    fun fromEndFile(reason: String?, fileError: String?): MpvPlaybackFailure? {
        if (!reason.orEmpty().trim().equals("error", ignoreCase = true)) return null
        val normalized = fileError?.trim()?.lowercase()?.takeIf { it in KNOWN_FILE_ERRORS }
        return MpvPlaybackFailure(normalized)
    }

    /** Which explanation the viewer reads (the same three the legacy end-file path already shows). */
    fun kind(failure: MpvPlaybackFailure): MpvNonHttpExplanationKind =
        mpvNonHttpExplanationKind(failure.fileError, logLine = null)

    /** Diagnostics line: closed vocabulary only, never engine text. */
    fun logLine(failure: MpvPlaybackFailure, httpStatus: Int?): String =
        "MPV_PLAYBACK_FAILURE: file_error=${failure.fileError?.replace(' ', '_') ?: "n/a"} " +
            "httpStatus=${httpStatus ?: "n/a"}"
}
