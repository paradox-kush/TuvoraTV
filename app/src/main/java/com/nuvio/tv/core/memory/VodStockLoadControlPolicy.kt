package com.nuvio.tv.core.memory

/**
 * Pure policy for the stock (non-performance-mode) VOD ExoPlayer load control (B319).
 *
 * Media3's stock DefaultLoadControl targets (2000 video + 200 audio segments) x 64 KB = 137.5 MB.
 * With native allocation off that is `byte[]` on the Java heap, which a 128/192/256 MB heap cannot
 * hold (OutOfMemoryError ~60 s into a stream). The byte target is only a ceiling while
 * [Plan.prioritizeTimeOverSizeThresholds] is false, so it must always be set.
 *
 * No Android and no player here, so the decision tests without a device.
 */
object VodStockLoadControlPolicy {
    /** media3 1.11 DefaultLoadControl.DEFAULT_MIN_BUFFER_MS (verified against androidx/media 1.11.0). */
    const val MIN_BUFFER_MS = 50_000
    /** media3 1.11 DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS. */
    const val BUFFER_FOR_PLAYBACK_MS = 1_000
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 5_000
    const val MAX_BUFFER_MS_LOW = 45_000
    const val MAX_BUFFER_MS_DEFAULT = 70_000
    /** Upstream's 1.5 s back buffer, so a 1 s rewind does not clear the buffer. */
    const val BACK_BUFFER_MS = 1_500

    /** media3's own default byte target (2200 x 64 KB); a plan must never reach it. */
    const val MEDIA3_DEFAULT_TARGET_BYTES = 2200 * 64 * 1024

    data class Plan(
        val targetBufferBytes: Int,
        val minBufferMs: Int,
        val maxBufferMs: Int,
        val bufferForPlaybackMs: Int,
        val bufferForPlaybackAfterRebufferMs: Int,
        val backBufferMs: Int,
        val retainBackBufferFromKeyframe: Boolean,
        val prioritizeTimeOverSizeThresholds: Boolean,
    )

    fun plan(lowMemoryTier: Boolean, targetBufferBytes: Int): Plan {
        val maxBufferMs = if (lowMemoryTier) MAX_BUFFER_MS_LOW else MAX_BUFFER_MS_DEFAULT
        // DefaultLoadControl rejects max < min, and media3's default min (50 s) exceeds the low max.
        return planOf(targetBufferBytes, minOf(MIN_BUFFER_MS, maxBufferMs), maxBufferMs)
    }

    private fun planOf(targetBufferBytes: Int, minBufferMs: Int, maxBufferMs: Int): Plan = Plan(
        targetBufferBytes = targetBufferBytes,
        minBufferMs = minBufferMs,
        maxBufferMs = maxBufferMs,
        bufferForPlaybackMs = BUFFER_FOR_PLAYBACK_MS,
        bufferForPlaybackAfterRebufferMs = BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
        backBufferMs = BACK_BUFFER_MS,
        retainBackBufferFromKeyframe = true,
        prioritizeTimeOverSizeThresholds = false,
    )

    /** Heap-only target when no budget port is wired (tests, labs): heap/4 clamped 40..100 MB. */
    fun fallbackTargetBytes(maxHeapBytes: Long): Int =
        (maxHeapBytes / 4).coerceIn(40L * 1024 * 1024, 100L * 1024 * 1024).toInt()

    /** Tier + heap -> plan, via the same mapping the [com.nuvio.tv.core.contracts.PlayerMemoryBudget] port uses. */
    fun planFor(tier: MemoryTier, maxHeapBytes: Long): Plan =
        plan(tier == MemoryTier.LOW, exoTargetBufferBytesFor(tier, maxHeapBytes))
}
