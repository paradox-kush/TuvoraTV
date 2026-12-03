package com.nuvio.tv.core.downloads.api

/**
 * Is there room? Pure. The same floor recordings keep (500 MB is never used, so the TV itself keeps
 * working), asked before the first byte and again every [CHECK_EVERY_BYTES] while writing.
 */
object DownloadSpacePolicy {
    const val MIN_FREE_BYTES = 500L * 1024 * 1024
    const val CHECK_EVERY_BYTES = 64L * 1024 * 1024

    sealed interface Verdict {
        data object Proceed : Verdict
        data class Refuse(val needBytes: Long?, val freeBytes: Long) : Verdict
    }

    /** [remainingBytes] = what is still to be written (a resume counts only the rest); null when the server did not say. */
    fun beforeStart(freeBytes: Long, remainingBytes: Long?): Verdict {
        val usable = freeBytes - MIN_FREE_BYTES
        return when {
            remainingBytes != null -> if (remainingBytes <= usable) Verdict.Proceed else Verdict.Refuse(remainingBytes, freeBytes)
            usable > 0 -> Verdict.Proceed
            else -> Verdict.Refuse(null, freeBytes)
        }
    }

    /** While writing: stop before the next chunk would eat into the floor. */
    fun whileWriting(freeBytes: Long, nextChunkBytes: Long = CHECK_EVERY_BYTES): Verdict =
        if (freeBytes - MIN_FREE_BYTES >= nextChunkBytes) Verdict.Proceed else Verdict.Refuse(null, freeBytes)
}
