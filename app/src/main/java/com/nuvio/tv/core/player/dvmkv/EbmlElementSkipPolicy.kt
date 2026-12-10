package com.nuvio.tv.core.player.dvmkv

/**
 * B295: how [DefaultEbmlReader] steps over an element whose content size is a Long.
 *
 * The reader used to narrow the size with `(int)` before `skipFully`. A size of 2^31 bytes or more (or a
 * garbage size read after resuming at a byte offset that is not an element boundary) became a negative
 * Int, and ExtractorInput.discardPeekBuffer then failed with ArrayIndexOutOfBoundsException
 * (srcPos negative, length its negation) instead of a normal parse failure. Sizes stay Long here; the skip is
 * done in Int-sized steps, and a size that cannot be inside the input is rejected as malformed.
 */
object EbmlElementSkipPolicy {

    /** True when [contentSize] bytes starting at [position] can lie inside an input of [inputLength] (-1 = unknown). */
    @JvmStatic
    fun isSkippable(contentSize: Long, position: Long, inputLength: Long): Boolean {
        if (contentSize < 0L) return false
        if (inputLength < 0L) return true
        return contentSize <= inputLength - position
    }

    /** The next Int-sized step of a skip with [remaining] bytes to go. Never negative for a positive [remaining]. */
    @JvmStatic
    fun nextChunk(remaining: Long): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()

    /** A binary element's content is handed to the processor as an Int length, so it must fit one. */
    @JvmStatic
    fun fitsInt(contentSize: Long): Boolean = contentSize in 0L..Int.MAX_VALUE.toLong()
}
