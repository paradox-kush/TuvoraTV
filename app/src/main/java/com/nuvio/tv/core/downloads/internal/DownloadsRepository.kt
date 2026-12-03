package com.nuvio.tv.core.downloads.internal

import android.content.SharedPreferences
import com.nuvio.tv.core.downloads.api.DownloadEnqueueResult
import com.nuvio.tv.core.downloads.api.DownloadItem
import com.nuvio.tv.core.downloads.api.DownloadNames
import com.nuvio.tv.core.downloads.api.DownloadRequest
import com.nuvio.tv.core.downloads.api.DownloadStatus
import com.nuvio.tv.core.downloads.api.DownloadStoragePolicy
import com.nuvio.tv.core.downloads.api.DownloadsPort
import com.nuvio.tv.core.downloads.api.DownloadsSnapshot
import com.nuvio.tv.core.recordings.api.RecordingFileUri
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The one downloads port of the process. Mutations go through [store]; the engine reacts to the store. */
internal class DownloadsRepository(
    internal val store: DownloadsStore,
    private val volumes: AndroidDownloadVolumes,
    internal val engine: DownloadsEngine,
    private val prefs: SharedPreferences,
    private val startRunner: () -> Unit,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) : DownloadsPort {
    private val mounted = MutableStateFlow<List<AndroidDownloadVolumes.Mounted>>(emptyList())
    private val selected = MutableStateFlow(prefs.getString(KEY_VOLUME, null) ?: DownloadStoragePolicy.INTERNAL_ID)
    private val loaded = MutableStateFlow(false)
    private val ids = AtomicLong(0)

    override val snapshot: StateFlow<DownloadsSnapshot> =
        combine(store.items, mounted, selected, loaded) { items, vols, sel, isLoaded ->
            val mountedIds = vols.map { it.volume.id }.toSet()
            val choice = DownloadStoragePolicy.choose(mountedIds, sel)
            DownloadsSnapshot(
                items = items.sortedByDescending { it.createdAtMs },
                volumes = vols.map { it.volume },
                selectedVolumeId = choice.volumeId,
                preferredVolumeMissing = isLoaded && choice.fellBack,
                usedBytes = items.sumOf { it.downloadedBytes },
                available = items.filter { it.status == DownloadStatus.COMPLETED && DownloadStoragePolicy.reachable(it.volumeId, mountedIds) && it.localPath?.let { p -> File(p).isFile } == true }
                    .map { it.id }.toSet(),
                loaded = isLoaded,
            )
        }.flowOn(Dispatchers.IO).stateIn(scope, SharingStarted.Eagerly, DownloadsSnapshot())

    /** Once, when the app becomes visible: what a dead process left DOWNLOADING is QUEUED again, then the queue resumes. */
    fun start() {
        scope.launch(Dispatchers.IO) {
            mounted.value = volumes.list()
            if (engine.kick()) {
                store.mutate { list -> list.map { if (it.status == DownloadStatus.DOWNLOADING) it.copy(status = DownloadStatus.QUEUED) else it } }
            }
            loaded.value = true
            kick()
        }
    }

    override suspend fun enqueue(request: DownloadRequest): DownloadEnqueueResult = withContext(Dispatchers.IO) {
        val vols = volumes.list().also { mounted.value = it }
        val choice = DownloadStoragePolicy.choose(vols.map { it.volume.id }.toSet(), selected.value)
        val key = DownloadNames.logicalKey(request.contentId, request.season, request.episode)
        val existing = store.items.value.firstOrNull { it.logicalKey == key }
        if (existing != null) removeAndDelete(existing)
        val t = now()
        val id = "${t}${ids.incrementAndGet()}"
        val item = DownloadItem(
            id = id,
            contentType = request.contentType,
            contentId = request.contentId,
            videoId = request.videoId,
            title = request.title,
            poster = request.poster,
            backdrop = request.backdrop,
            logo = request.logo,
            season = request.season,
            episode = request.episode,
            episodeTitle = request.episodeTitle,
            streamName = request.streamName,
            providerName = request.providerName,
            sourceUrl = request.url,
            sourceHeaders = request.headers.filterKeys { k -> !k.equals("Range", true) && !k.equals("Accept-Encoding", true) }
                .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() },
            linkKind = request.linkKind,
            renewUrl = request.renewUrl,
            connectionGroup = request.connectionGroup,
            volumeId = choice.volumeId,
            fileName = DownloadNames.fileName(
                request.title, request.season, request.episode, request.episodeTitle, request.streamName,
                // A deferred link has no file name of its own yet.
                if (request.renewUrl != null) "" else request.url, id,
            ),
            status = DownloadStatus.QUEUED,
            createdAtMs = t,
            updatedAtMs = t,
        )
        store.mutate { it + item }
        kick()
        if (existing != null) DownloadEnqueueResult.REPLACED else DownloadEnqueueResult.STARTED
    }

    override fun pause(id: String) {
        store.update(id, { it.isWanted }) { it.copy(status = DownloadStatus.PAUSED, notBeforeMs = 0L, updatedAtMs = now()) }
    }

    override fun resume(id: String) = requeue(id) { it.status == DownloadStatus.PAUSED }

    override fun retry(id: String) = requeue(id) { it.status == DownloadStatus.FAILED }

    private fun requeue(id: String, condition: (DownloadItem) -> Boolean) {
        store.update(id, condition) {
            it.copy(status = DownloadStatus.QUEUED, problem = null, problemNeedBytes = null, problemFreeBytes = null, retryCount = 0, notBeforeMs = 0L, updatedAtMs = now())
        }
        kick()
    }

    override fun delete(id: String) {
        val item = store.get(id) ?: return
        scope.launch(Dispatchers.IO) { removeAndDelete(item) }
    }

    private suspend fun removeAndDelete(item: DownloadItem) {
        store.mutate { list -> list.filterNot { it.id == item.id } }
        engine.stop(item.id)
        volumes.directoryFor(item.volumeId)?.let { dir ->
            File(dir, item.fileName).delete()
            File(dir, item.fileName + ".part").delete()
        }
    }

    override fun pauseAll() {
        store.mutate { list -> list.map { if (it.isWanted) it.copy(status = DownloadStatus.PAUSED, notBeforeMs = 0L) else it } }
    }

    override fun resumeAll() {
        store.mutate { list -> list.map { if (it.status == DownloadStatus.PAUSED) it.copy(status = DownloadStatus.QUEUED, retryCount = 0) else it } }
        kick()
    }

    override fun selectVolume(id: String) {
        prefs.edit().putString(KEY_VOLUME, id).apply()
        selected.value = id
    }

    override fun refreshVolumes() {
        scope.launch(Dispatchers.IO) { mounted.value = volumes.list() }
    }

    override fun kick() {
        if (store.items.value.none { it.isWanted }) return
        if (engine.kick()) startRunner()
    }

    override fun playableUri(id: String): String? {
        val item = store.get(id)?.takeIf { it.status == DownloadStatus.COMPLETED } ?: return null
        val mountedIds = mounted.value.map { it.volume.id }.toSet()
        if (!DownloadStoragePolicy.reachable(item.volumeId, mountedIds)) return null
        val path = item.localPath?.takeIf { File(it).isFile } ?: return null
        return RecordingFileUri.fromPath(path)
    }

    private companion object {
        const val KEY_VOLUME = "volume"
    }
}
