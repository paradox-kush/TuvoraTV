package com.nuvio.tv.ui.screens.player

/**
 * What a VOD "Send report" adds to the on-device trail just before it is sent.
 *
 * The VOD player writes nothing to the flight recorder while it loads or fails (only the first-frame breadcrumb),
 * so a report made on a stuck load carried the screens and memory and nothing about the player: of the ten TV
 * reports of 12-09/12-10 (seven on VOD) four had no playback line at all, and the HTTP-status failure of another
 * (ERROR_CODE_IO_BAD_HTTP_STATUS) did not say which status. One line answers the first questions: which engine,
 * which phase it was stuck in and for how long, the failure and (for an HTTP failure) its status, and the
 * container the URL names. Pure: identifier-safe tokens and numbers only (see DiagTrailPolicy); never a URL or host.
 */
internal object VodReportTrailPolicy {

    const val CODE = "vod_report_state"

    /** The stage the viewer was looking at when they pressed Send report. */
    internal fun phaseOf(hasError: Boolean, hasRenderedFirstFrame: Boolean, isBuffering: Boolean, loadingPhase: String): String =
        when {
            hasError -> "error"
            hasRenderedFirstFrame -> if (isBuffering) "rebuffering" else "playing"
            // A load that has not drawn a frame is named by the stage the loader is in (resolving, opening, ...);
            // "idle" means nothing set one, which is its own answer.
            loadingPhase.isNotBlank() -> loadingPhase
            else -> "loading"
        }

    /** [loadingElapsedMs] is null when no load attempt was timed; [httpStatus] only for an HTTP failure. */
    fun fields(
        engine: String,
        phase: String,
        loadingElapsedMs: Long?,
        failureCode: String?,
        httpStatus: Int?,
        container: String,
        /** What the server answered the Media3 stack with (PlaybackResponseLedger); empty for libmpv, which fetches itself. */
        response: Map<String, String> = emptyMap(),
        /** What the start has been waiting for (StreamStartLedger); empty for libmpv. */
        start: Map<String, Any> = emptyMap(),
    ): Map<String, Any> = buildMap {
        put("engine", engine)
        put("phase", phase)
        loadingElapsedMs?.takeIf { it >= 0L }?.let { put("duration_ms", it) }
        failureCode?.takeIf { it.isNotBlank() }?.let { put("failure_code", it) }
        httpStatus?.takeIf { it in 100..599 }?.let { put("http_status", it) }
        put("container", container)
        putAll(response)
        putAll(start)
    }
}
