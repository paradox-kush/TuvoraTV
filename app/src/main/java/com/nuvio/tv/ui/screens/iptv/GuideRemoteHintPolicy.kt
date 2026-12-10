package com.nuvio.tv.ui.screens.iptv

/**
 * B253: while the category column holds focus, the info panel must not read as if channel row 1 had
 * it. The hint then describes the category column, and the programme block is dimmed.
 * (The panel is covered by the video in fullscreen, so fullscreen is not an input.)
 */
internal object GuideRemoteHintPolicy {
    enum class Hint {
        CATEGORY, CHANNEL, CHANNEL_PLAYING,
        PROGRAMME_REPLAY, PROGRAMME_LIVE_CHOICE, PROGRAMME_LIVE, PROGRAMME_UPCOMING, PROGRAMME_BROWSE,
    }

    /** What OK does on the focused programme cell (derived from [GuideCellIntent]); drives the programme hints. */
    enum class ProgrammeHint { REPLAY, LIVE_CHOICE, LIVE, UPCOMING, BROWSE }

    fun hintFor(categoryFocused: Boolean): Hint =
        if (categoryFocused) Hint.CATEGORY else Hint.CHANNEL

    /** Device pass 2, D5: on the row already in the preview, OK goes straight to full screen; the hint says so. */
    fun hintFor(categoryFocused: Boolean, aimedIsPlaying: Boolean): Hint = when {
        categoryFocused -> Hint.CATEGORY
        aimedIsPlaying -> Hint.CHANNEL_PLAYING
        else -> Hint.CHANNEL
    }

    /**
     * UX271 / DR-63: the hint describes the focused thing and names only keys that act there. In the programme lane
     * MENU and hold-OK do nothing, so a programme never gets the channel hint. [programme] null = focus is not on a
     * programme cell (group column or channel row).
     */
    fun hintFor(categoryFocused: Boolean, aimedIsPlaying: Boolean, programme: ProgrammeHint?): Hint = when {
        categoryFocused -> Hint.CATEGORY
        programme == null -> hintFor(categoryFocused = false, aimedIsPlaying = aimedIsPlaying)
        else -> when (programme) {
            ProgrammeHint.REPLAY -> Hint.PROGRAMME_REPLAY
            ProgrammeHint.LIVE_CHOICE -> Hint.PROGRAMME_LIVE_CHOICE
            ProgrammeHint.LIVE -> Hint.PROGRAMME_LIVE
            ProgrammeHint.UPCOMING -> Hint.PROGRAMME_UPCOMING
            ProgrammeHint.BROWSE -> Hint.PROGRAMME_BROWSE
        }
    }

    /** The programme hint for the cell's OK intent: a sheet is the live choice while airing, else the upcoming options. */
    fun programmeHint(intent: GuideCellIntent.Intent, startMs: Long, endMs: Long, nowMs: Long): ProgrammeHint = when (intent) {
        GuideCellIntent.Intent.REPLAY -> ProgrammeHint.REPLAY
        GuideCellIntent.Intent.PLAY_LIVE -> ProgrammeHint.LIVE
        GuideCellIntent.Intent.OPEN_SHEET -> if (nowMs in startMs until endMs) ProgrammeHint.LIVE_CHOICE else ProgrammeHint.UPCOMING
        GuideCellIntent.Intent.NONE -> ProgrammeHint.BROWSE
    }

    fun dimChannelInfo(categoryFocused: Boolean): Boolean = categoryFocused
}
