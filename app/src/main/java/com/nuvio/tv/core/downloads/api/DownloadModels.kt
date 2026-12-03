package com.nuvio.tv.core.downloads.api

import kotlinx.serialization.Serializable

/**
 * Where a download stands. QUEUED = wanted, waiting for a slot, a retry time or the network;
 * DOWNLOADING = bytes are moving now. Only the engine moves QUEUED -> DOWNLOADING.
 */
@Serializable
enum class DownloadStatus { QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED }

/** Why a download failed, in a form the screen turns into plain words. Never a host or an exception message. */
@Serializable
enum class DownloadProblem {
    /** The provider's link stopped working (debrid links expire); a new download from the stream list gets a fresh one. */
    LINK_EXPIRED,

    /** The provider's links work once (Stalker), so an interrupted download cannot carry on with the same link. */
    SINGLE_USE_LINK,

    /** A playlist (HLS/DASH) or other format that is not one file. */
    UNSUPPORTED_FORMAT,

    /** The server answered with a web page or text instead of the video. */
    NOT_A_VIDEO,
    NO_SPACE,

    /** The USB drive the download was saved to is not connected. */
    DRIVE_MISSING,
    PROVIDER_REFUSED,
    NETWORK,
    UNKNOWN,
}

/** How long the link a download fetches stays usable. Decides retry and the failure reason. */
@Serializable
enum class DownloadLinkKind {
    /** An ordinary URL that can be requested again and resumed with Range. */
    STABLE,

    /** Works for a while (a debrid download link), then answers 401/403/404/410. */
    EXPIRING,

    /** Each link is good for one request (Stalker create_link). */
    SINGLE_USE,
}

@Serializable
data class DownloadItem(
    val id: String,
    val contentType: String,
    val contentId: String,
    val videoId: String,
    val title: String,
    val poster: String? = null,
    val backdrop: String? = null,
    val logo: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val streamName: String,
    val providerName: String,
    val sourceUrl: String,
    val sourceHeaders: Map<String, String> = emptyMap(),
    val linkKind: DownloadLinkKind = DownloadLinkKind.STABLE,
    /** A deferred link to mint afresh before every attempt (a Stalker edition); null when [sourceUrl] is used as is. */
    val renewUrl: String? = null,
    /** Downloads that share one provider connection (an IPTV line) run one at a time. */
    val connectionGroup: String? = null,
    val volumeId: String,
    val fileName: String,
    val status: DownloadStatus,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val problem: DownloadProblem? = null,
    val problemNeedBytes: Long? = null,
    val problemFreeBytes: Long? = null,
    val retryCount: Int = 0,
    /** Not before this time (a retry back-off), epoch ms. */
    val notBeforeMs: Long = 0L,
    val validator: String? = null,
    val localPath: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val isEpisode: Boolean get() = season != null && episode != null

    val logicalKey: String get() = DownloadNames.logicalKey(contentId, season, episode)

    val progressFraction: Float
        get() {
            val total = totalBytes?.takeIf { it > 0L } ?: return 0f
            return (downloadedBytes.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
        }

    val isWanted: Boolean get() = status == DownloadStatus.QUEUED || status == DownloadStatus.DOWNLOADING
}

/** Result of asking for a download, worded like Mobile's toasts. */
enum class DownloadEnqueueResult { STARTED, REPLACED, MISSING_URL, UNSUPPORTED_FORMAT, LINK_UNAVAILABLE }

/** A place downloads can be saved: the TV's own storage or a mounted USB drive. */
data class DownloadVolume(
    val id: String,
    val label: String,
    val removable: Boolean,
    val freeBytes: Long,
    val totalBytes: Long,
)

/** Everything the Downloads screen shows. */
data class DownloadsSnapshot(
    val items: List<DownloadItem> = emptyList(),
    val volumes: List<DownloadVolume> = emptyList(),
    val selectedVolumeId: String = DownloadStoragePolicy.INTERNAL_ID,
    /** Completed and partial bytes on disk. */
    val usedBytes: Long = 0L,
    /** Ids whose file is on a volume that is mounted now. */
    val available: Set<String> = emptySet(),
    val loaded: Boolean = false,
    /** The viewer chose a USB drive that is not connected now; new downloads go to this TV. */
    val preferredVolumeMissing: Boolean = false,
)
