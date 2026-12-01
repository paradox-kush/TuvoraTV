package com.nuvio.tv.ui.screens.stream

/**
 * Whether the stream screen's right panel blurs the backdrop behind it (haze).
 *
 * Upstream gates this on API 31 (S): below that, RenderEffect is unavailable and haze falls back to
 * a costly path, so the panel keeps its plain translucent card instead.
 */
object StreamPanelBlurPolicy {
    private const val MIN_SDK_FOR_BLUR = 31

    fun isEnabled(sdkInt: Int): Boolean = sdkInt >= MIN_SDK_FOR_BLUR
}
