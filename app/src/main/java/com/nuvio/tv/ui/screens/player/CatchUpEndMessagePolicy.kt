package com.nuvio.tv.ui.screens.player

/**
 * UX463 (device pass 2026-12-11): what a replay that cannot start says, the same on every attempt. A replay whose
 * archive answered 404 first waited out the startup budget and blamed a timeout ("didn't start this replay in
 * time"), and its Retry then showed upstream's raw "HTTP 404 Not Found [ERROR_CODE_IO_BAD_HTTP_STATUS]".
 * A not-found answer is known at once and means one thing to the viewer: there is no recording. Pure, so it tests
 * without the player.
 */
internal object CatchUpEndMessagePolicy {
    enum class Kind { NO_RECORDING, NO_ANSWER }

    /** HTTP answers that mean the archive has nothing for this programme. */
    private val NOT_FOUND = setOf(404, 410)

    fun isNotFound(httpStatus: Int?): Boolean = httpStatus in NOT_FOUND

    /** Any link of this attempt said "not found" -> no recording; otherwise the provider never answered in time. */
    fun kind(notFoundSeen: Boolean): Kind = if (notFoundSeen) Kind.NO_RECORDING else Kind.NO_ANSWER
}
