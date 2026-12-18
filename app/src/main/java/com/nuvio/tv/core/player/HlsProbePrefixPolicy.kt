package com.nuvio.tv.core.player

/**
 * How much of an HLS segment the frame-rate probe may buffer when the server ignores Range and it falls back to a
 * plain GET of the file prefix (upstream sync 21). The prefix lands in a ByteArray (plus the output stream's growth
 * copies) while the player is starting, so on a low-RAM tier ([com.nuvio.tv.ui.screens.settings.MemoryBudget])
 * it may cost no more than an honoured Range would (the 8 MiB segment probe); elsewhere upstream's 32 MiB. Past
 * the cap the probe gives up and playback goes on without frame-rate matching for that stream. Pure.
 */
object HlsProbePrefixPolicy {
    const val PLAIN_GET_MAX_BYTES: Long = 32L * 1024 * 1024
    const val LOW_RAM_PLAIN_GET_MAX_BYTES: Long = 8L * 1024 * 1024

    fun plainGetCap(lowRamTier: Boolean): Long = if (lowRamTier) LOW_RAM_PLAIN_GET_MAX_BYTES else PLAIN_GET_MAX_BYTES

    /** Whether a plain GET of `rangeBase + length` bytes may stand in for a Range request. */
    fun allowsPlainGet(rangeBase: Long, length: Long, lowRamTier: Boolean): Boolean {
        if (rangeBase < 0 || length <= 0) return false
        if (rangeBase > Long.MAX_VALUE - length) return false
        val needed = rangeBase + length
        return needed <= plainGetCap(lowRamTier) && needed <= Int.MAX_VALUE
    }
}
