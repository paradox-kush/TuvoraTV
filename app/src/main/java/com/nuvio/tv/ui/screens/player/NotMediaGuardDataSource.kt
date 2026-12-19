package com.nuvio.tv.ui.screens.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.nuvio.tv.core.player.NotMediaResponsePolicy
import com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys
import java.io.IOException
import java.nio.ByteBuffer

/**
 * The VOD source answered with something that is definitely not media ([NotMediaResponsePolicy]): a web page, an
 * API refusal, or an empty answer under an HTML label. Only closed classes are carried, never the body or a host.
 * The loader never retries it (PlayerLoadErrorHandlingPolicy) and the player skips the rungs that would only fetch
 * the same page again (engine failover, auto-retry).
 */
class NotMediaResponseException(
    val contentTypeClass: String,
    val bodyClass: String,
) : IOException("The source answered with content_type_class=$contentTypeClass body_class=$bodyClass, not media")

/**
 * Ends a VOD open at once when its server answered with a page instead of video (12-18 reports: ~50 s of
 * "buffering before first frame" on `content_type_class=html body_class=empty`).
 *
 * Only opens of [requestedUrl] are checked, so sidecar subtitles loading through the same chain never count. A
 * response labelled as media (`video/`, octet-stream, an HLS or MPEG-TS type) is passed through untouched; any other
 * label gets its first [PlaybackResponseLedger.HEAD_BYTES] bytes read ahead, classified, and then served to the
 * reader unchanged. Sits below the disk cache and the redirect reporter, like [RedirectReportingDataSource].
 */
@OptIn(UnstableApi::class)
internal class NotMediaGuardDataSource(
    private val upstream: DataSource,
    private val requestedUrl: String,
) : DataSource by upstream, androidx.media3.common.ByteBufferDataReader {

    private var head: ByteArray = EMPTY
    private var headSize = 0
    private var headRead = 0

    override fun supportsByteBufferRead(): Boolean =
        upstream is androidx.media3.common.ByteBufferDataReader && upstream.supportsByteBufferRead()

    override fun open(dataSpec: DataSpec): Long {
        clearHead()
        val length = upstream.open(dataSpec)
        if (dataSpec.uri.toString() != requestedUrl) return length
        val contentType = upstream.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.firstOrNull()
        val contentTypeClass = PlaybackTelemetryKeys.contentTypeClass(contentType)
        if (contentTypeClass in MEDIA_LABELS) return length

        val limit = if (length == C.LENGTH_UNSET.toLong()) {
            PlaybackResponseLedger.HEAD_BYTES.toInt()
        } else {
            minOf(length, PlaybackResponseLedger.HEAD_BYTES).toInt()
        }
        val peeked = ByteArray(limit)
        var filled = 0
        while (filled < limit) {
            val n = upstream.read(peeked, filled, limit - filled)
            if (n == C.RESULT_END_OF_INPUT) break
            filled += n
        }
        val headBytes = peeked.copyOf(filled)
        val bodyClass = PlaybackTelemetryKeys.bodyClass(headBytes)
        val xmlRoot = if (bodyClass == "xml") NotMediaResponsePolicy.xmlRootOf(headBytes) else null
        if (NotMediaResponsePolicy.isDefinitelyNotMedia(contentTypeClass, bodyClass, xmlRoot)) {
            runCatching { upstream.close() }
            throw NotMediaResponseException(contentTypeClass ?: "other", bodyClass)
        }
        head = peeked
        headSize = filled
        headRead = 0
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val pending = headSize - headRead
        if (pending > 0) {
            val n = minOf(pending, length)
            System.arraycopy(head, headRead, buffer, offset, n)
            headRead += n
            return n
        }
        return upstream.read(buffer, offset, length)
    }

    override fun read(buffer: ByteBuffer, length: Int): Int {
        if (length == 0) return 0
        val pending = headSize - headRead
        if (pending > 0) {
            val n = minOf(pending, length, buffer.remaining())
            buffer.put(head, headRead, n)
            headRead += n
            return n
        }
        return (upstream as androidx.media3.common.ByteBufferDataReader).read(buffer, length)
    }

    override fun close() {
        clearHead()
        upstream.close()
    }

    private fun clearHead() {
        head = EMPTY
        headSize = 0
        headRead = 0
    }

    class Factory(
        private val upstream: DataSource.Factory,
        private val requestedUrl: String,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = NotMediaGuardDataSource(upstream.createDataSource(), requestedUrl)
    }

    private companion object {
        val EMPTY = ByteArray(0)

        /** Labels that already say "media": the bytes are not read ahead, the engine judges them as today. */
        val MEDIA_LABELS = setOf("video", "octet", "hls", "mp2t")
    }
}
