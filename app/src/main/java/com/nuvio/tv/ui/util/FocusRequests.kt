package com.nuvio.tv.ui.util

import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester

/**
 * Requests focus and says whether it landed. Neutral twin of the IPTV guide's helper, for screens
 * outside the fork features (Streams, Downloads).
 *
 * `FocusRequester.requestFocus()` does not throw when no node is attached (current Compose UI logs a
 * "not initialized" warning and returns), so a `runCatching { requestFocus() }.isFailure` fallback never
 * fires. The Boolean overload reports the outcome; runCatching only guards the Default/Cancel sentinels.
 */
fun FocusRequester.requestFocusLanded(): Boolean =
    runCatching { requestFocus(FocusDirection.Enter) }.getOrDefault(false)

/**
 * Asks for focus once per frame until it lands and has been asked at least [minimumAsks] times (a target
 * attached late, or a restorer that redirects the first ask), giving up after [maxFrames]. Says whether it landed.
 */
object FocusRequestLoop {
    suspend fun requestUntilLanded(
        maxFrames: Int = 90,
        minimumAsks: Int = 3,
        awaitFrame: suspend () -> Unit = { withFrameNanos { } },
        request: () -> Boolean,
    ): Boolean {
        var landed = false
        for (ask in 1..maxFrames) {
            awaitFrame()
            if (request()) landed = true
            if (landed && ask >= minimumAsks) return true
        }
        return landed
    }
}
