package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.GuideLayoutPreset

/**
 * Change 15 of the IPTV redesign (2026-11-15, A9 + A4): Guide options, a right-side panel of its own. The guide's
 * size left the channel's options for it, and the opt-in "resume the last channel on open" lives here, off by
 * default. Pure.
 */
internal object GuideOptionsPolicy {
    /** A4 default: opening the guide never tunes by itself (a Stalker single-use link would be spent per visit). */
    const val RESUME_ON_OPEN_DEFAULT = false

    sealed interface Row {
        data class Size(val preset: GuideLayoutPreset) : Row
        data object ResumeOnOpen : Row

        /** F32: how channels are ordered (Playlist order / A–Z / Custom). */
        data class ChannelSort(val mode: com.nuvio.tv.core.iptv.overlay.ChannelSortMode) : Row

        /** F32: how the category column is ordered. */
        data class CategorySort(val mode: com.nuvio.tv.core.iptv.overlay.ChannelSortMode) : Row

        /** F3: a quick filter, toggled in place. */
        data class Filter(val filter: com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter) : Row
    }

    fun rows(): List<Row> = GuideLayoutPreset.entries.map { Row.Size(it) } + Row.ResumeOnOpen

    /**
     * F32 + F3: the sort and filter rows that follow [rows] — channel sort, category sort, then only the filters this
     * playlist can honour ([offeredFilters], from ChannelOrderPolicy.offeredFilters: no "Has guide" without a stored
     * guide). OK applies at once and the panel stays open, like the sizes.
     */
    fun listRows(offeredFilters: List<com.nuvio.tv.core.iptv.overlay.ChannelQuickFilter>): List<Row> =
        com.nuvio.tv.core.iptv.overlay.ChannelSortMode.entries.map { Row.ChannelSort(it) } +
            com.nuvio.tv.core.iptv.overlay.ChannelSortMode.entries.map { Row.CategorySort(it) } +
            offeredFilters.map { Row.Filter(it) }

    /** The row whose state is "on": the sort in use, or an active filter. */
    fun isOn(row: Row, prefs: com.nuvio.tv.core.iptv.overlay.LiveListPrefs): Boolean = when (row) {
        is Row.ChannelSort -> row.mode == prefs.channelSort
        is Row.CategorySort -> row.mode == prefs.categorySort
        is Row.Filter -> row.filter in prefs.filters
        else -> false
    }

    /** Entry focus: the size in use (01 "Guide options: the size in use"). */
    fun entryRow(current: GuideLayoutPreset): Row = Row.Size(current)

    /**
     * A4: whether opening the guide tunes the last-watched channel. Only with the switch on, only on the first entry,
     * only when there is such a channel in the list, and never when something already plays.
     */
    fun resumeOnEntry(resumeOn: Boolean, firstEntry: Boolean, lastWatchedListed: Boolean, somethingPlaying: Boolean): Boolean =
        resumeOn && firstEntry && lastWatchedListed && !somethingPlaying

    /** Device pass 2, D3: the size in use says "Current", focused or not (the soft fill alone vanished under the ring). */
    fun isCurrent(row: Row, current: GuideLayoutPreset): Boolean = row is Row.Size && row.preset == current
}
