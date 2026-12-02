package com.nuvio.tv.ui.screens.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Fork (ANR rule): after a default-network switch libmpv is reloaded at the playhead. Reading the playhead takes
 * mpv's core lock, and at that moment the core is most likely busy in a stalled read on the old network, so the
 * read runs on the serial mpv lane ([MpvReads]). The reload itself is a write and runs back on the caller's (Main)
 * scope, like every other libmpv write; it is dropped when the player was released or swapped meanwhile
 * ([isCurrent]).
 */
internal object MpvNetworkReload {
    fun launch(
        scope: CoroutineScope,
        readPositionMs: () -> Long,
        isCurrent: () -> Boolean,
        reload: (positionMs: Long) -> Unit,
    ): Job = scope.launch {
        val positionMs = MpvReads.read(readPositionMs).coerceAtLeast(0L)
        if (isCurrent()) reload(positionMs)
    }
}
