package com.nuvio.tv.ui.screens.player

/**
 * One title shape for a catch-up replay, on screen and in the system now-playing session:
 * "Channel · Programme" while a programme plays, the channel name alone once back on live (UX279).
 * Pure, so the continuation's retitle is tested without the player.
 */
internal object CatchUpTitlePolicy {
    const val SEPARATOR = " · "

    fun title(channelName: String, programmeTitle: String?): String {
        val programme = programmeTitle?.trim().orEmpty()
        return if (programme.isEmpty()) channelName else "$channelName$SEPARATOR$programme"
    }

    /** The channel part of a title this policy (or the launch) produced. */
    fun channelOf(currentTitle: String): String = currentTitle.substringBefore(SEPARATOR)

    /** The title after the continuation moved into [nextProgrammeTitle] (null: back to live). */
    fun retitled(currentTitle: String, nextProgrammeTitle: String?): String =
        title(channelOf(currentTitle), nextProgrammeTitle)

    /** True when the system session must be rebuilt (the visible title changed). */
    fun needsSessionUpdate(oldTitle: String, newTitle: String): Boolean = oldTitle != newTitle
}
