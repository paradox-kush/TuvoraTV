package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.telemetry.playback.SlowStartCause

/**
 * What the current stream's start has been waiting for: how often the file was opened, whether an answer is still
 * outstanding, how much arrived and when the last byte did.
 *
 * 12-23: 13 reports of a movie stuck on "Starting stream…" could not say whether the server was silent, slow, or
 * sending the whole file for a small part of it, and 15% of TV movie starts took 8 s or more for unknown reasons.
 * Numbers only, noted from the player's own reads (no extra request); never a URL, host or byte of content.
 * Times are the caller's monotonic clock. Written by the loader thread, read by the UI thread.
 */
class StreamStartLedger {
    private var opens = 0
    private var failed = 0
    private var pendingSinceMs: Long? = null
    private var lastPosition = 0L
    private var openWaitMs = 0L
    private var readWaitNs = 0L
    private var bytes = 0L
    private var lastByteAtMs: Long? = null
    private var ignoredRange = false

    /** A new playback: nothing an earlier stream did describes this one. */
    @Synchronized
    fun begin() {
        opens = 0
        failed = 0
        pendingSinceMs = null
        lastPosition = 0L
        openWaitMs = 0L
        readWaitNs = 0L
        bytes = 0L
        lastByteAtMs = null
        ignoredRange = false
    }

    @Synchronized
    fun opening(nowMs: Long, position: Long) {
        opens++
        lastPosition = position
        pendingSinceMs = nowMs
    }

    @Synchronized
    fun opened(nowMs: Long) = settle(nowMs)

    @Synchronized
    fun openFailed(nowMs: Long, cancelled: Boolean) {
        settle(nowMs)
        if (!cancelled) failed++
    }

    /** One read returned [count] bytes (negative at the end of the file) after blocking for [blockedNs]. */
    @Synchronized
    fun read(nowMs: Long, count: Int, blockedNs: Long) {
        readWaitNs += blockedNs
        if (count <= 0) return
        bytes += count
        lastByteAtMs = nowMs
    }

    @Synchronized
    fun rangeIgnored() {
        ignoredRange = true
    }

    private fun settle(nowMs: Long) {
        pendingSinceMs?.let { openWaitMs += (nowMs - it).coerceAtLeast(0L) }
        pendingSinceMs = null
    }

    /** Fields for the report line; empty when the player has not asked the server for anything yet. */
    @Synchronized
    fun factsAt(nowMs: Long): Map<String, Any> {
        if (opens == 0) return emptyMap()
        return buildMap {
            put("stream_opens", opens)
            put("stream_opens_failed", failed)
            put("open_mid_file", lastPosition > 0L)
            put("received_kb", bytes / 1024L)
            pendingSinceMs?.let { put("open_waiting_ms", (nowMs - it).coerceAtLeast(0L)) }
            lastByteAtMs?.let { put("quiet_ms", (nowMs - it).coerceAtLeast(0L)) }
            if (ignoredRange) put("range_ignored", true)
        }
    }

    /** Why a start that took [tookMs] was slow, or null when it was not. */
    @Synchronized
    fun slowCause(tookMs: Long): SlowStartCause? {
        if (tookMs < SLOW_MS) return null
        val readMs = readWaitNs / 1_000_000L
        return when {
            ignoredRange -> SlowStartCause.RANGE_IGNORED
            failed > 0 -> SlowStartCause.RETRIES
            (openWaitMs + readMs) * 2 < tookMs -> SlowStartCause.APP
            openWaitMs >= readMs -> SlowStartCause.SERVER_WAIT
            else -> SlowStartCause.SLOW_DOWNLOAD
        }
    }

    companion object {
        /** The slowest `ttff` bucket starts here, so the two counts can be compared. */
        const val SLOW_MS = 8_000L

        val shared: StreamStartLedger = StreamStartLedger()

        /** The player stopped this load itself (Media3 wraps the interruption); a timeout is a real failure. */
        fun isCancelled(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8)
            .any { it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException && it.message != "timeout" }

        /** The request asked for a later part of the file and the server answered with all of it (200, not 206). */
        fun isRangeIgnored(rangeHeader: String?, httpStatus: Int): Boolean {
            if (httpStatus != 200 || rangeHeader == null) return false
            val start = rangeHeader.substringAfter("bytes=", "").substringBefore('-').toLongOrNull() ?: return false
            return start > 0L
        }
    }
}
