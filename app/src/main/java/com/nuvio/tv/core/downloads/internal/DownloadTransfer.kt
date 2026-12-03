package com.nuvio.tv.core.downloads.internal

import com.nuvio.tv.core.downloads.api.DownloadFailure
import com.nuvio.tv.core.downloads.api.DownloadPayloadPolicy
import com.nuvio.tv.core.downloads.api.DownloadSpacePolicy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

internal sealed interface TransferOutcome {
    data class Done(val bytes: Long) : TransferOutcome
    data class Failed(val failure: DownloadFailure) : TransferOutcome
}

/**
 * One HTTP attempt into [partial], resuming from its length with Range (and If-Range when a validator
 * is known), as Mobile's `transferAndroidDownload`. Before writing a byte it checks the answer is the
 * video ([DownloadPayloadPolicy]) and that there is room ([DownloadSpacePolicy]); it re-checks room every
 * 64 MB. A server that ignores Range starts the file over instead of splicing two streams.
 * The read timeout (60 s) is the stall deadline: a provider that stops sending ends the attempt.
 */
internal class DownloadTransfer(
    private val client: OkHttpClient = defaultClient,
    private val freeBytes: (File) -> Long,
) {
    suspend fun run(
        url: String,
        headers: Map<String, String>,
        partial: File,
        validator: String?,
        onHeaders: (totalBytes: Long?, validator: String?) -> Unit,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): TransferOutcome = withContext(Dispatchers.IO) {
        var offset = partial.takeIf(File::isFile)?.length() ?: 0L
        var restarted = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val request = Request.Builder().url(url).apply {
                headers.forEach { (k, v) ->
                    if (!k.equals("Range", true) && !k.equals("If-Range", true) && !k.equals("Accept-Encoding", true)) header(k, v)
                }
                header("Accept-Encoding", "identity")
                if (offset > 0L) {
                    header("Range", "bytes=$offset-")
                    validator?.let { header("If-Range", it) }
                }
            }.build()
            val call = client.newCall(request)
            val outcome = try {
                executeCancellable(call) { response ->
                    if (response.code == 416 && offset > 0L && !restarted) return@executeCancellable RESTART
                    if (!response.isSuccessful) return@executeCancellable TransferOutcome.Failed(DownloadFailure.Http(response.code))
                    val resumed = response.code == 206
                    val range = response.header("Content-Range")?.let(::parseContentRange)
                    if (resumed && (range == null || range.first != offset)) {
                        return@executeCancellable if (!restarted) RESTART else TransferOutcome.Failed(DownloadFailure.ShortRead)
                    }
                    val body = response.body ?: return@executeCancellable TransferOutcome.Failed(DownloadFailure.ShortRead)
                    val source = body.source()
                    source.request(DownloadPayloadPolicy.PEEK_BYTES.toLong())
                    val head = source.peek().let { p -> ByteArray(minOf(source.buffer.size, DownloadPayloadPolicy.PEEK_BYTES.toLong()).toInt()).also { p.readFully(it) } }
                    // A resumed body starts mid-file: only the start of a file is judged.
                    val startingBytes = if (resumed) offset else 0L
                    if (startingBytes == 0L) {
                        val kind = DownloadPayloadPolicy.classify(response.header("Content-Type"), head)
                        if (kind != DownloadPayloadPolicy.Kind.MEDIA) return@executeCancellable TransferOutcome.Failed(DownloadFailure.NotMedia(kind))
                    }
                    val length = body.contentLength().takeIf { it >= 0L }
                    val total = range?.second ?: length?.let { startingBytes + it }
                    val dir = partial.parentFile ?: partial.absoluteFile.parentFile
                    when (val space = DownloadSpacePolicy.beforeStart(freeBytes(dir), total?.minus(startingBytes))) {
                        is DownloadSpacePolicy.Verdict.Refuse ->
                            return@executeCancellable TransferOutcome.Failed(DownloadFailure.NoSpace(space.needBytes, space.freeBytes))
                        DownloadSpacePolicy.Verdict.Proceed -> Unit
                    }
                    val responseValidator = response.header("ETag")?.takeUnless { it.startsWith("W/") } ?: response.header("Last-Modified")
                    onHeaders(total, responseValidator)
                    var written = startingBytes
                    var sinceCheck = 0L
                    onProgress(written, total)
                    FileOutputStream(partial, resumed).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        val input = source.inputStream()
                        while (true) {
                            val n = input.read(buffer)
                            if (n == -1) break
                            out.write(buffer, 0, n)
                            written += n
                            sinceCheck += n
                            onProgress(written, total)
                            if (sinceCheck >= DownloadSpacePolicy.CHECK_EVERY_BYTES) {
                                sinceCheck = 0L
                                val v = DownloadSpacePolicy.whileWriting(freeBytes(dir))
                                if (v is DownloadSpacePolicy.Verdict.Refuse) {
                                    out.fd.sync()
                                    return@executeCancellable TransferOutcome.Failed(DownloadFailure.NoSpace(total?.minus(written), v.freeBytes))
                                }
                            }
                        }
                        out.fd.sync()
                    }
                    when (DownloadPayloadPolicy.verdict(written, total)) {
                        DownloadPayloadPolicy.Verdict.Complete -> TransferOutcome.Done(written)
                        DownloadPayloadPolicy.Verdict.ShortRead -> TransferOutcome.Failed(DownloadFailure.ShortRead)
                        DownloadPayloadPolicy.Verdict.TooSmall -> TransferOutcome.Failed(DownloadFailure.NotMedia(DownloadPayloadPolicy.Kind.PAGE))
                    }
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                TransferOutcome.Failed(DownloadFailure.Io(timedOut = e is InterruptedIOException))
            }
            if (outcome === RESTART) {
                offset = 0L
                restarted = true
                partial.delete()
                continue
            }
            return@withContext outcome
        }
        @Suppress("UNREACHABLE_CODE")
        TransferOutcome.Failed(DownloadFailure.ShortRead)
    }

    /** Runs a blocking call; cancelling the coroutine cancels the call, so a stuck read ends at once. */
    private suspend fun executeCancellable(call: Call, block: (okhttp3.Response) -> TransferOutcome): TransferOutcome = coroutineScope {
        val work = async(Dispatchers.IO) { call.execute().use(block) }
        try {
            work.await()
        } finally {
            call.cancel()
        }
    }

    companion object {
        private val RESTART = TransferOutcome.Failed(DownloadFailure.ShortRead)

        val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        fun parseContentRange(value: String): Pair<Long, Long?>? {
            val m = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)").matchEntire(value.trim()) ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val end = m.groupValues[2].toLongOrNull() ?: return null
            val total = m.groupValues[3].toLongOrNull()
            if (end < start || (total != null && end >= total)) return null
            return start to total
        }
    }
}
