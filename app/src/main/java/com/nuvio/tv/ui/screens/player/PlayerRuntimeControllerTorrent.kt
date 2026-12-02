package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.diagnostics.LogRedaction

import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.torrent.TorrentErrorAction
import com.nuvio.tv.core.torrent.TorrentState
import com.nuvio.tv.core.torrent.torrentInitialLoadingProgress
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "PlayerTorrent"

internal suspend fun PlayerRuntimeController.startTorrentStream(
    infoHash: String,
    fileIdx: Int?,
    filename: String? = null,
    trackers: List<String> = emptyList()
): String {
    isTorrentStream = true
    currentInfoHash = infoHash
    currentFileIdx = fileIdx

    setLoadingStatus(
        phase = "torrent_starting_engine",
        message = context.getString(R.string.player_torrent_starting_engine),
        showOverlay = true
    )
    _uiState.update {
        it.copy(
            showLoadingOverlay = true,
            loadingMessage = context.getString(R.string.player_torrent_starting_engine),
            loadingProgress = null,
            isTorrentStream = true
        )
    }

    val effectiveFilename = filename ?: currentFilename
    return torrentService.startStream(infoHash, fileIdx, effectiveFilename, trackers)
}

internal fun PlayerRuntimeController.stopTorrentStream() {
    torrentStreamJob?.cancel()
    torrentStreamJob = null
    torrentStateObserverJob?.cancel()
    torrentStateObserverJob = null

    if (isTorrentStream) {
        torrentService.stopStream()
    }

    isTorrentStream = false
    currentInfoHash = null
    currentFileIdx = null
}

internal fun PlayerRuntimeController.observeTorrentState() {
    torrentStateObserverJob?.cancel()
    torrentStateObserverJob = scope.launch {
        torrentService.state.collectLatest { torrentState ->
            when (torrentState) {
                is TorrentState.Idle -> Unit
                is TorrentState.Connecting -> onTorrentConnecting(torrentState)
                is TorrentState.Streaming -> onTorrentStreaming(torrentState)
                is TorrentState.Error -> {
                    Log.e(TAG, "Torrent error: ${LogRedaction.text(torrentState.message)}")
                    // Fork (B296): once playing, restart once instead of an error over video that keeps playing.
                    val midStream = hasRenderedFirstFrame
                    when (torrentErrorRecovery.onError(hasRenderedFirstFrame)) {
                        TorrentErrorAction.RETRY -> restartTorrentAtCurrentPosition()
                        TorrentErrorAction.FAIL -> failTorrentPlayback(torrentState.message, stopPlayback = midStream)
                    }
                }
            }
        }
    }
}

/** Fork (B296): the viewer's error card. Mid-stream, playback and the torrent are stopped first. */
private fun PlayerRuntimeController.failTorrentPlayback(message: String, stopPlayback: Boolean) {
    if (stopPlayback) {
        scope.launch {
            // Keep isTorrentStream/currentInfoHash: the Retry button re-opens the torrent from them (B285).
            releasePlayer(flushPlaybackState = true, keepTorrentStream = true)
            torrentStateObserverJob?.cancel()
            torrentStateObserverJob = null
            torrentService.stopStream()
            showTorrentError(message)
        }
    } else {
        showTorrentError(message)
    }
}

private fun PlayerRuntimeController.showTorrentError(message: String) {
    _uiState.update {
        it.copy(
            error = context.getString(R.string.player_error_torrent, message),
            showLoadingOverlay = false,
            torrentBufferingMessage = null
        )
    }
}

/**
 * Fork (B296): restarts the torrent route for the same hash/file at the playback position. The budget is
 * not touched here; only stable progress or the viewer's Retry resets it. Own coroutine: the teardown
 * cancels the state observer this is called from.
 */
internal fun PlayerRuntimeController.restartTorrentAtCurrentPosition() {
    val target = if (isTorrentStream) currentInfoHash?.let { TorrentRetryTarget(it, currentFileIdx) } else null
    if (target == null) {
        failTorrentPlayback(context.getString(R.string.error_unknown), stopPlayback = true)
        return
    }
    val position = (currentPlaybackPositionMs() ?: 0L).coerceAtLeast(0L)
    val sources = currentTorrentSources
        ?: navigationArgs.torrentTrackers.map { "tracker:$it" }.takeIf { it.isNotEmpty() }
    Log.w(TAG, "Torrent error mid-stream: restarting at ${position}ms")
    showRecoveryOverlay()
    scope.launch {
        releasePlayer()
        stopTorrentStream()
        hasRenderedFirstFrame = false
        endDetectionArmed = false
        restartLoadDeadline()
        if (position > 0L) _uiState.update { it.copy(pendingSeekPosition = position) }
        launchTorrentSourceStream(
            stream = Stream(
                name = _uiState.value.currentStreamName,
                title = null,
                description = null,
                url = null,
                ytId = null,
                infoHash = target.infoHash,
                fileIdx = target.fileIdx,
                externalUrl = null,
                sources = sources,
                behaviorHints = null,
                addonName = currentAddonName ?: "",
                addonLogo = currentAddonLogo
            ),
            infoHash = target.infoHash,
            loadSavedProgress = position <= 0L
        )
    }
}

/** Fork (B296): a failed torrent engine after the first frame; the player's own 503s must not show or retry. */
internal fun PlayerRuntimeController.torrentRecoveryOwnsPlayerError(): Boolean =
    isTorrentStream && hasRenderedFirstFrame && torrentService.state.value is TorrentState.Error

private fun PlayerRuntimeController.onTorrentConnecting(torrentState: TorrentState.Connecting) {
    if (hasRenderedFirstFrame) return
    val phaseLabel = context.getString(
        when (torrentState.phase) {
            "add_magnet" -> R.string.player_torrent_fetching_metadata
            "prepare_stream", "attach_route" -> R.string.player_torrent_preparing_stream
            else -> R.string.player_torrent_starting_engine
        }
    )
    val message = if (_uiState.value.hideTorrentStats) {
        phaseLabel
    } else {
        context.getString(
            R.string.player_torrent_connecting_status,
            phaseLabel,
            context.getString(R.string.player_torrent_peer_info, torrentState.seeds, torrentState.peers),
            formatSpeed(context, torrentState.downloadSpeed)
        )
    }
    recordLoadingDiagnosticEvent(
        phase = "torrent_connecting_peers",
        message = message
    )
    _uiState.update {
        it.copy(
            showLoadingOverlay = true,
            loadingMessage = message,
            loadingProgress = null,
            torrentBufferingMessage = null
        )
    }
}

private fun PlayerRuntimeController.onTorrentStreaming(torrentState: TorrentState.Streaming) {
    val speed = formatSpeed(context, torrentState.downloadSpeed)
    val peerInfo = context.getString(R.string.player_torrent_peer_info, torrentState.seeds, torrentState.peers)
    val statsHidden = _uiState.value.hideTorrentStats

    if (!hasRenderedFirstFrame) {
        val bufferedAheadMs = _exoPlayer
            ?.let { player -> (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L) }
            ?: 0L
        val progress = torrentInitialLoadingProgress(
            bufferedAheadMs = bufferedAheadMs,
            downloadedBytes = torrentState.downloadedBytes,
            deliveredBytes = torrentState.deliveredBytes
        )
        val message = if (statsHidden) {
            null
        } else {
            context.getString(
                R.string.player_torrent_loading_status,
                formatMB(context, torrentState.loadedBytes),
                peerInfo,
                speed
            )
        }
        recordLoadingDiagnosticEvent(
            phase = "torrent_preloading",
            message = message,
            progress = progress,
            detail = "${torrentState.seeds}/${torrentState.peers}"
        )
        _uiState.update {
            it.copy(
                showLoadingOverlay = true,
                loadingMessage = message,
                loadingProgress = progress,
                torrentDownloadSpeed = torrentState.downloadSpeed,
                torrentUploadSpeed = torrentState.uploadSpeed,
                torrentPeers = torrentState.peers,
                torrentSeeds = torrentState.seeds,
                torrentBufferProgress = torrentState.bufferProgress,
                torrentTotalProgress = torrentState.totalProgress,
                torrentBufferingMessage = null
            )
        }
    } else {
        val message = if (statsHidden) null else context.getString(R.string.player_torrent_status, peerInfo, speed)
        _uiState.update {
            it.copy(
                loadingProgress = null,
                torrentDownloadSpeed = torrentState.downloadSpeed,
                torrentUploadSpeed = torrentState.uploadSpeed,
                torrentPeers = torrentState.peers,
                torrentSeeds = torrentState.seeds,
                torrentBufferProgress = torrentState.bufferProgress,
                torrentTotalProgress = torrentState.totalProgress,
                torrentBufferingMessage = message
            )
        }
    }
}

internal fun PlayerRuntimeController.launchTorrentSourceStream(
    stream: Stream,
    infoHash: String,
    loadSavedProgress: Boolean
) {
    torrentStreamJob?.cancel()
    torrentStreamJob = scope.launch {
        try {
            observeTorrentState()

            currentTorrentSources = stream.sources
            val trackers = stream.sources
                ?.filter { it.startsWith("tracker:") }
                ?.map { it.removePrefix("tracker:") }
                ?: emptyList()
            val localUrl = startTorrentStream(
                infoHash = infoHash,
                fileIdx = stream.getEffectiveFileIdx(),
                filename = stream.behaviorHints?.filename,
                trackers = trackers
            )

            currentStreamUrl = localUrl
            currentHeaders = emptyMap()
            currentClearKeys = null
            currentStreamMimeType = null
            recordDistinctPluginPlay(
                bingeGroup = stream.behaviorHints?.bingeGroup ?: currentStreamBingeGroup,
                playbackIdentity = infoHash
            )

            preparePlaybackBeforeStart(
                url = localUrl,
                headers = emptyMap(),
                loadSavedProgress = loadSavedProgress
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start torrent stream", e)
            _uiState.update {
                it.copy(
                    error = context.getString(
                        R.string.player_error_failed_start_torrent,
                        e.message ?: context.getString(R.string.error_unknown)
                    ),
                    showLoadingOverlay = false,
                    loadingProgress = null
                )
            }
        }
    }
}

private fun formatSpeed(context: android.content.Context, bytesPerSec: Long): String {
    return when {
        bytesPerSec >= 1_048_576 -> context.getString(R.string.unit_speed_mb_s, String.format("%.1f", bytesPerSec / 1_048_576.0))
        bytesPerSec >= 1_024 -> context.getString(R.string.unit_speed_kb_s, String.format("%.0f", bytesPerSec / 1_024.0))
        else -> context.getString(R.string.unit_speed_b_s, bytesPerSec)
    }
}

private fun formatMB(context: android.content.Context, bytes: Long): String =
    context.getString(R.string.unit_size_mb, String.format("%.1f", bytes / 1_048_576.0))
