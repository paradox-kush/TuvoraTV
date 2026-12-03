package com.nuvio.tv.core.downloads.internal

import com.nuvio.tv.core.downloads.api.DownloadFailure
import com.nuvio.tv.core.downloads.api.DownloadItem
import com.nuvio.tv.core.downloads.api.DownloadQueuePolicy
import com.nuvio.tv.core.downloads.api.DownloadRetryPolicy
import com.nuvio.tv.core.downloads.api.DownloadStatus
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class DrainResult { DONE, NEEDS_NETWORK, ALREADY_RUNNING }

/**
 * Runs the queue until nothing is wanted. One drain per process, owned by whichever Android runner
 * started it (a user-initiated job on Android 14+, a foreground WorkManager worker before); a new
 * download while a drain runs is picked up by that drain ([kick] returns false), never by a second one.
 * Every decision is a policy call: what runs ([DownloadQueuePolicy]), retry or give up
 * ([DownloadRetryPolicy]), complete or not (in [DownloadTransfer], [com.nuvio.tv.core.downloads.api.DownloadPayloadPolicy]).
 */
internal class DownloadsEngine(
    private val store: DownloadsStore,
    private val volumes: AndroidDownloadVolumes,
    private val transfer: DownloadTransfer,
    private val mint: suspend (String) -> String?,
    private val isOnline: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    @Volatile private var draining = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val running = ConcurrentHashMap<String, Job>()

    /** True when no drain is running here, so the caller must start a runner; otherwise the running drain is woken. */
    fun kick(): Boolean = synchronized(lock) {
        if (draining) { wake.trySend(Unit); false } else true
    }

    /** Stops [id]'s transfer and waits until it has let go of its files. */
    suspend fun stop(id: String) {
        running[id]?.cancelAndJoin()
    }

    suspend fun drain(): DrainResult {
        synchronized(lock) {
            if (draining) return DrainResult.ALREADY_RUNNING
            draining = true
        }
        try {
            return coroutineScope {
                val watcher = launch { store.items.collect { wake.trySend(Unit) } }
                try {
                    while (true) {
                        running.entries.removeAll { !it.value.isActive }
                        val items = store.items.value
                        val plan = DownloadQueuePolicy.plan(items, running.keys.toSet(), now())
                        plan.stop.forEach { running.remove(it)?.cancel() }
                        plan.start.forEach { id ->
                            running[id] = launch {
                                try { runItem(id) } finally { wake.trySend(Unit) }
                            }
                        }
                        if (running.isEmpty()) {
                            val finished = synchronized(lock) {
                                if (DownloadQueuePolicy.idle(store.items.value)) { draining = false; true } else false
                            }
                            if (finished) return@coroutineScope DrainResult.DONE
                            if (!isOnline()) return@coroutineScope DrainResult.NEEDS_NETWORK
                        }
                        val waitMs = plan.nextWakeMs?.let { (it - now()).coerceAtLeast(1L) } ?: Long.MAX_VALUE
                        withTimeoutOrNull(waitMs) { wake.receive() }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    DrainResult.DONE
                } finally {
                    watcher.cancel()
                    running.values.forEach { it.cancel() }
                }
            }
        } finally {
            synchronized(lock) { draining = false }
        }
    }

    private fun stillMine(item: DownloadItem) = item.status == DownloadStatus.DOWNLOADING

    private suspend fun runItem(id: String) {
        val item = store.update(id, { it.isWanted }) { it.copy(status = DownloadStatus.DOWNLOADING, problem = null, updatedAtMs = now()) } ?: return
        val dir = volumes.directoryFor(item.volumeId) ?: return settle(item, DownloadFailure.DriveMissing, null)
        val final = File(dir, item.fileName)
        val partial = File(dir, item.fileName + ".part")
        if (final.isFile) return complete(item, final)
        val url = if (item.renewUrl != null) {
            mint(item.renewUrl) ?: return settle(item, DownloadFailure.MintFailed, partial)
        } else item.sourceUrl
        var lastSaveAt = 0L
        val outcome = try {
            transfer.run(
                url = url,
                headers = item.sourceHeaders,
                partial = partial,
                validator = item.validator.takeIf { item.renewUrl == null },
                onHeaders = { total, validator ->
                    store.update(id, ::stillMine) { it.copy(totalBytes = total, validator = validator) }
                },
                onProgress = { bytes, total ->
                    val t = now()
                    if (t - lastSaveAt >= PROGRESS_EVERY_MS || bytes == total) {
                        lastSaveAt = t
                        store.update(id, ::stillMine) { it.copy(downloadedBytes = bytes, totalBytes = total, updatedAtMs = t) }
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TransferOutcome.Failed(DownloadFailure.Io(timedOut = false))
        }
        when (outcome) {
            is TransferOutcome.Done -> {
                if (!partial.renameTo(final)) return settle(item, DownloadFailure.Io(timedOut = false), partial)
                complete(item, final)
            }
            is TransferOutcome.Failed -> settle(item, outcome.failure, partial)
        }
    }

    private fun complete(item: DownloadItem, final: File) {
        val bytes = final.length()
        store.update(item.id, ::stillMine) {
            it.copy(
                status = DownloadStatus.COMPLETED, localPath = final.path, downloadedBytes = bytes, totalBytes = bytes,
                problem = null, retryCount = 0, notBeforeMs = 0L, updatedAtMs = now(),
            )
        }
    }

    private fun settle(item: DownloadItem, failure: DownloadFailure, partial: File?) {
        val observed = when {
            failure is DownloadFailure.Io || failure is DownloadFailure.ShortRead || failure is DownloadFailure.MintFailed ->
                if (isOnline()) failure else DownloadFailure.Offline
            else -> failure
        }
        val current = store.get(item.id) ?: return
        val decision = DownloadRetryPolicy.decide(observed, current.linkKind, current.renewUrl != null, current.retryCount)
        val t = now()
        when (decision) {
            is DownloadRetryPolicy.Decision.Retry -> store.update(item.id, ::stillMine) {
                it.copy(status = DownloadStatus.QUEUED, retryCount = it.retryCount + 1, notBeforeMs = t + decision.delayMs, updatedAtMs = t)
            }
            DownloadRetryPolicy.Decision.WaitForNetwork -> store.update(item.id, ::stillMine) {
                it.copy(status = DownloadStatus.QUEUED, notBeforeMs = t + DownloadRetryPolicy.NETWORK_RECHECK_MS, updatedAtMs = t)
            }
            is DownloadRetryPolicy.Decision.Fail -> {
                val updated = store.update(item.id, ::stillMine) {
                    it.copy(
                        status = DownloadStatus.FAILED, problem = decision.problem, problemNeedBytes = decision.needBytes,
                        problemFreeBytes = decision.freeBytes, notBeforeMs = 0L, updatedAtMs = t,
                        downloadedBytes = if (decision.keepPartial) it.downloadedBytes else 0L,
                        validator = if (decision.keepPartial) it.validator else null,
                    )
                }
                // Never leave a page, a playlist or a spent stream's bytes behind as if they were the film.
                if (updated != null && !decision.keepPartial) partial?.delete()
            }
        }
    }

    private companion object {
        const val PROGRESS_EVERY_MS = 1_000L
    }
}
