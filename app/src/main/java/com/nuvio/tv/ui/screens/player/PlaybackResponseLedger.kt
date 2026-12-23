package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * What the stream's server last answered the Media3 stack with, as two closed classes: its `Content-Type`
 * ([PlaybackTelemetryKeys.contentTypeClass]) and the shape of its first bytes ([PlaybackTelemetryKeys.bodyClass]).
 *
 * 12-13 (owner report on the phone, the same blind spot here): an Xtream movie failed as "unsupported" and the report
 * could not say whether the provider sent a video at all. This answers it with NO extra request: the playback OkHttp
 * stack notes its own responses ([PlaybackResponseSniffer]), so an Xtream line's connection count and a Stalker link's
 * single use are untouched. Neither the header value nor the bytes are kept; only their classes, and only for
 * [FRESH_MS]. libmpv fetches through its own FFmpeg stack and notes nothing. Twin of NuvioMobile's ledger.
 */
class PlaybackResponseLedger {
    private class Noted(val atMs: Long, val contentTypeClass: String, val bodyClass: String)

    @Volatile
    private var last: Noted? = null

    /** A new stream: whatever an earlier one answered no longer describes this one. */
    fun begin() {
        last = null
    }

    fun note(nowMs: Long, contentType: String?, head: ByteArray) {
        last = Noted(nowMs, PlaybackTelemetryKeys.contentTypeClass(contentType) ?: "other", PlaybackTelemetryKeys.bodyClass(head))
    }

    /** `content_type_class` + `body_class` of the last answer, or empty when there is none or it is stale. */
    fun factsAt(nowMs: Long): Map<String, String> {
        val noted = last ?: return emptyMap()
        if (nowMs - noted.atMs !in 0..FRESH_MS) return emptyMap()
        return mapOf("content_type_class" to noted.contentTypeClass, "body_class" to noted.bodyClass)
    }

    companion object {
        /** Long enough to span an open that fails after its retries; short enough that a later failure never borrows it. */
        const val FRESH_MS: Long = 2 * 60 * 1000L

        /** How many leading bytes the sniffer peeks: enough for a BOM, whitespace and any magic or tag. */
        const val HEAD_BYTES: Long = 64L

        /** The one ledger the playback OkHttp stack writes and the VOD report reads. */
        val shared: PlaybackResponseLedger = PlaybackResponseLedger()
    }
}

/**
 * Notes what each playback response looks like in [PlaybackResponseLedger]. It peeks, never consumes: the player reads
 * the same bytes. A redirect hop is not an answer; a failed peek notes nothing and the player meets the same failure.
 */
internal object PlaybackResponseSniffer : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.code in 300..399) return response
        if (StreamStartLedger.isRangeIgnored(chain.request().header("Range"), response.code)) {
            StreamStartLedger.shared.rangeIgnored()
        }
        val head = try {
            response.peekBody(PlaybackResponseLedger.HEAD_BYTES).bytes()
        } catch (_: IOException) {
            return response
        }
        PlaybackResponseLedger.shared.note(System.currentTimeMillis(), response.header("Content-Type"), head)
        return response
    }
}
