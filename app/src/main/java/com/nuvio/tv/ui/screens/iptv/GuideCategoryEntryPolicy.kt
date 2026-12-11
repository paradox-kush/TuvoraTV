package com.nuvio.tv.ui.screens.iptv

/**
 * Where D-pad focus lands in the category column when the viewer enters it with no remembered row
 * (re-entering the Live TV tab). Focus-follows-selection means whichever row takes focus becomes the
 * shown category, so landing on row 0 silently selected Search (B238).
 */
internal object GuideCategoryEntryPolicy {
    /** The selected category; else the first non-Search one; else 0. */
    fun entryIndex(categoryIds: List<String>, selectedId: String?): Int {
        val selected = categoryIds.indexOf(selectedId)
        if (selectedId != null && selected >= 0) return selected
        val firstReal = categoryIds.indexOfFirst { it != XtreamLiveGuideViewModel.SEARCH_ID }
        return if (firstReal >= 0) firstReal else 0
    }
}

/**
 * Which message the preview pane shows when it has no programme to describe (UX274, DR-18: a claim about the
 * playlist needs proof). "This playlist sent no guide" is only said once enough rows answered empty; a channel that
 * simply has no listing in a playlist that has a guide says so about the channel; a guide still being asked says
 * Loading (after [LOADING_SHOW_AFTER_MS]); the group column holding focus says nothing about any channel.
 */
internal object GuideEmptyMessagePolicy {
    enum class Kind {
        FAVORITES_EMPTY, SEARCH_HINT, EMPTY_WINDOW, DATA_UNAVAILABLE, HISTORY_LOADING, HISTORY_FAILED,
        NONE, GUIDE_LOADING, CHANNEL_NO_GUIDE,
    }

    /** "Loading guide…" is drawn only after this long, so a fast answer never flashes it. */
    const val LOADING_SHOW_AFTER_MS = 2_000L

    /**
     * Order of the rules is the spec's (UX274). [noChannelFocused]: the group column has focus.
     * [guideAnswered]: the focused channel's stream id is in `epg` or `epgEmpty`. [groupHasNoGuide]:
     * [GuideNoGuidePolicy.groupHasNoGuide] for the shown group.
     */
    fun kind(
        awayFromNow: Boolean,
        selectedCategoryId: String?,
        channelsEmpty: Boolean,
        history: GuideHistoryStatusPolicy.View = GuideHistoryStatusPolicy.View.NONE,
        searchQueryBlank: Boolean = true,
        noChannelFocused: Boolean = false,
        guideAnswered: Boolean = true,
        groupHasNoGuide: Boolean = true,
    ): Kind = when {
        channelsEmpty && (selectedCategoryId == "__fav" || selectedCategoryId == "__allfav") -> Kind.FAVORITES_EMPTY
        // A blank query reads as the hint whether or not old results are still listed.
        selectedCategoryId == XtreamLiveGuideViewModel.SEARCH_ID && (channelsEmpty || searchQueryBlank) -> Kind.SEARCH_HINT
        history == GuideHistoryStatusPolicy.View.LOADING -> Kind.HISTORY_LOADING
        history == GuideHistoryStatusPolicy.View.FAILED -> Kind.HISTORY_FAILED
        awayFromNow -> Kind.EMPTY_WINDOW
        noChannelFocused -> Kind.NONE
        !guideAnswered -> Kind.GUIDE_LOADING
        groupHasNoGuide -> Kind.DATA_UNAVAILABLE
        else -> Kind.CHANNEL_NO_GUIDE
    }
}
