package com.nuvio.tv.ui.screens.downloads

import androidx.lifecycle.ViewModel
import com.nuvio.tv.core.downloads.api.DownloadItem
import com.nuvio.tv.core.downloads.api.DownloadsPort
import com.nuvio.tv.core.downloads.api.DownloadsSnapshot
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Thin: the port owns state and I/O; the screen only reads [snapshot] and forwards the viewer's choices. */
@HiltViewModel
class DownloadsViewModel @Inject constructor(private val port: DownloadsPort) : ViewModel() {
    val snapshot: StateFlow<DownloadsSnapshot> = port.snapshot

    private val _attemptStartedAt = MutableStateFlow(System.currentTimeMillis())
    val attemptStartedAt: StateFlow<Long> = _attemptStartedAt.asStateFlow()

    fun onVisible() {
        port.refreshVolumes()
        port.kick()
    }

    fun reload() {
        _attemptStartedAt.value = System.currentTimeMillis()
        onVisible()
    }

    fun pause(item: DownloadItem) = port.pause(item.id)
    fun resume(item: DownloadItem) = port.resume(item.id)
    fun retry(item: DownloadItem) = port.retry(item.id)
    fun delete(item: DownloadItem) = port.delete(item.id)
    fun pauseAll() = port.pauseAll()
    fun resumeAll() = port.resumeAll()
    fun selectVolume(id: String) = port.selectVolume(id)
    fun playableUri(item: DownloadItem): String? = port.playableUri(item.id)
}
