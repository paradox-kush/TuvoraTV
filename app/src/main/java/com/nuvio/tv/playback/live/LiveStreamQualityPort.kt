package com.nuvio.tv.playback.live

/**
 * F61 / S3a: where a live player reports what it is showing, so the channel's quality badge can be learned for free
 * (no request). Neutral on purpose: the live player is not a fork feature, so it hands over plain facts and the
 * badge store (core/iptv/quality, bound in core/di) decides when a sample counts. One [Session] per player view
 * model; it resets itself when the channel changes.
 */
fun interface LiveStreamQualityPort {
    fun session(): Session

    fun interface Session {
        /**
         * One playback snapshot of [contentId]. [started] = a video frame has rendered and the stream is not
         * buffering. Sizes and rate are the engine's own report (null when unknown). Must be cheap: called per snapshot.
         */
        fun onSnapshot(contentId: String, started: Boolean, width: Int?, height: Int?, fps: Float?, nowMs: Long)
    }

    companion object {
        val None = LiveStreamQualityPort { Session { _, _, _, _, _, _ -> } }
    }
}
