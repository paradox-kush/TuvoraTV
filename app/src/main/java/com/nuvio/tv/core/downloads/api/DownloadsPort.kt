package com.nuvio.tv.core.downloads.api

import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicReference

/** What a picked stream becomes when the viewer asks to download it. The link is already resolved (debrid) or deferred (Stalker). */
data class DownloadRequest(
    val contentType: String,
    val contentId: String,
    val videoId: String,
    val title: String,
    val poster: String?,
    val backdrop: String?,
    val logo: String?,
    val season: Int?,
    val episode: Int?,
    val episodeTitle: String?,
    val streamName: String,
    val providerName: String,
    val url: String,
    val headers: Map<String, String>,
    val linkKind: DownloadLinkKind,
    val renewUrl: String?,
    val connectionGroup: String?,
)

/** The downloads feature as screens see it. One per process (Hilt); runners read it through [DownloadsAccess]. */
interface DownloadsPort {
    val snapshot: StateFlow<DownloadsSnapshot>

    /** Saves the request and makes sure a runner is going. Replaces an earlier download of the same movie or episode. */
    suspend fun enqueue(request: DownloadRequest): DownloadEnqueueResult

    fun pause(id: String)
    fun resume(id: String)
    fun retry(id: String)

    /** Stops if needed, forgets the download and deletes its file. */
    fun delete(id: String)
    fun pauseAll()
    fun resumeAll()
    fun selectVolume(id: String)

    /** Re-reads mounted drives and free space (a USB drive may have come or gone). */
    fun refreshVolumes()

    /** Makes sure wanted downloads are running. Called when the app becomes visible. */
    fun kick()

    /** A `file://` URI for a completed download whose drive is mounted, else null. */
    fun playableUri(id: String): String?
}

object DownloadsAccess {
    private val port = AtomicReference<DownloadsPort?>(null)
    fun register(value: DownloadsPort) = port.set(value)
    fun current(): DownloadsPort? = port.get()
}
