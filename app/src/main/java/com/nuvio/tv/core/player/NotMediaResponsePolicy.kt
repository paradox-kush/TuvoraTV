package com.nuvio.tv.core.player

/**
 * Whether a VOD server's answer is definitely not media, from the two closed classes the playback stack already
 * computes: the `Content-Type` ([com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys.contentTypeClass]) and the
 * shape of the first bytes ([com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys.bodyClass]).
 *
 * 12-18 (in-app reports, TV 1.30.4): a movie sat in "buffering before first frame" for ~50 s while the report already
 * said `content_type_class=html body_class=empty` — a dead debrid / add-on link answering with a web page. Such an
 * answer ends the load as Failed at once instead.
 *
 * Media bytes always win over a label: a server that sends a video as `text/html` or `application/octet-stream`
 * still plays. Only text-shaped (or empty) bodies under an HTML label, and HTML / JSON bodies under any label, count.
 * Playlists (`#EXTM3U`) and DASH / subtitle text under a non-HTML label are left to the engine. Twin of NuvioMobile's
 * `NotMediaResponsePolicy`.
 */
object NotMediaResponsePolicy {
    /** First bytes that are, or may be, media: a container's magic, a playlist, or bytes that are not text. */
    private val MEDIA_BODIES = setOf("mp4", "mkv", "ts", "hls", "binary")

    /** Bodies that are a page or an API answer whatever the label says. */
    private val PAGE_BODIES = setOf("html", "json")

    fun isDefinitelyNotMedia(contentTypeClass: String?, bodyClass: String): Boolean = when {
        bodyClass in MEDIA_BODIES -> false
        bodyClass in PAGE_BODIES -> true
        contentTypeClass == "html" -> true
        else -> false
    }
}
