package com.nuvio.tv.core.iptv.quality

/**
 * Learns a channel's quality from the tune that is already playing it — the free path: no request, no
 * probe, just what the engine reported. One instance per player surface; [reset] on every channel change.
 *
 * It waits [settleMs] after the first frame (mpv's fps and size settle after the first keyframes, and an
 * HLS ladder climbs from its lowest rung), then reads the engine at most every [sampleEveryMs], up to
 * [maxSamples] reads per tune. A size without a frame rate is held while reads remain, so a 50 fps feed
 * is not filed as plain FHD because the rate arrived one second late. Returns the quality to record once
 * per tune, else null. Pure: the read is a lambda and time is passed in.
 */
class StreamQualityTuneLearner(
    private val settleMs: Long = SETTLE_MS,
    private val sampleEveryMs: Long = SAMPLE_EVERY_MS,
    private val maxSamples: Int = MAX_SAMPLES,
) {
    private var firstFrameAtMs: Long? = null
    private var lastSampleAtMs: Long? = null
    private var samples = 0
    private var pending: StreamQuality? = null
    private var done = false
    private var tuneKey: String? = null

    /**
     * [onSnapshot] for the tune identified by [key] (the channel's content id): a new key resets the learner, so a
     * surface that keeps one learner across zaps can never file the old channel's size under the new one.
     */
    fun onSnapshot(key: String, started: Boolean, nowMs: Long, read: () -> StreamQuality?): StreamQuality? {
        if (key != tuneKey) {
            reset()
            tuneKey = key
        }
        return onSnapshot(started, nowMs, read)
    }

    fun reset() {
        firstFrameAtMs = null
        lastSampleAtMs = null
        samples = 0
        pending = null
        done = false
    }

    /**
     * Feed one player snapshot. [started] = the first frame has rendered for this tune. [read] is only
     * called when a sample is due, so a costly engine read is never made per snapshot.
     */
    fun onSnapshot(started: Boolean, nowMs: Long, read: () -> StreamQuality?): StreamQuality? {
        if (done) return null
        if (!started) {
            // Buffering or a fresh open restarts the settle window: the engine may still be reporting the
            // previous stream's size until this one's first frame.
            firstFrameAtMs = null
            lastSampleAtMs = null
            return null
        }
        val first = firstFrameAtMs ?: nowMs.also { firstFrameAtMs = it }
        if (nowMs - first < settleMs) return null
        val last = lastSampleAtMs
        if (last != null && nowMs - last < sampleEveryMs) return null
        lastSampleAtMs = nowMs
        samples++
        val read = runCatching(read).getOrNull()
        if (read != null) {
            if (read.highFrameRate != null || samples >= maxSamples) return finish(read)
            pending = read
        }
        if (samples >= maxSamples) return finish(pending)
        return null
    }

    private fun finish(quality: StreamQuality?): StreamQuality? {
        done = true
        return quality
    }

    companion object {
        const val SETTLE_MS = 3_000L
        const val SAMPLE_EVERY_MS = 1_000L
        const val MAX_SAMPLES = 5
    }
}
