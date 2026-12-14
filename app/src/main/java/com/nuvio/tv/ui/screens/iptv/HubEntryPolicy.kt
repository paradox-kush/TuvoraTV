package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.LoadStatus

/**
 * UX389: where the IPTV hub opens. It used to open on MOVIES by default and restored a remembered tab without
 * asking whether it had anything, so a playlist with no series opened on "Nothing here". Pure, so it tests
 * without Android (house pattern: [GuideFocusRestorePolicy]).
 */
internal object HubEntrySectionPolicy {
    /** Tab order, Live TV first. */
    private val ORDER = listOf(XtreamSection.LIVE, XtreamSection.MOVIES, XtreamSection.SERIES)

    /**
     * The tab a fresh entry opens on: the remembered one while it is enabled and not known to be empty, else the
     * first enabled tab not known to be empty, else the first enabled tab (every tab empty is the viewer's call).
     * [knownEmpty] holds only positive evidence (a portal that reported no series), never "not loaded yet".
     */
    fun initial(remembered: XtreamSection?, enabled: Set<XtreamSection>, knownEmpty: Set<XtreamSection>): XtreamSection {
        remembered?.takeIf { it in enabled && it !in knownEmpty }?.let { return it }
        return ORDER.firstOrNull { it in enabled && it !in knownEmpty }
            ?: ORDER.firstOrNull { it in enabled }
            ?: XtreamSection.LIVE
    }

    /**
     * UX273 (DR-62): the tab after the viewer picks another playlist. Same rule as entry: the current tab stays
     * while the new playlist has it enabled and it is not known to be empty, else the first tab with content.
     */
    fun afterSwitch(current: XtreamSection, enabled: Set<XtreamSection>, knownEmpty: Set<XtreamSection>): XtreamSection =
        initial(remembered = current, enabled = enabled, knownEmpty = knownEmpty)

    /** The tab to hand over to when the entry tab [current] proved empty; null once every enabled tab was [tried]. */
    fun advanceFrom(current: XtreamSection, enabled: Set<XtreamSection>, tried: Set<XtreamSection>): XtreamSection? =
        ORDER.firstOrNull { it in enabled && it != current && it !in tried }

    /** How a Movies/Series tab's load ended, for the entry and after-switch hand-over. */
    enum class EntryOutcome { PENDING, CONTENT, EMPTY, FAILED }

    /**
     * UX273 (DR-62), device pass 2026-12-11: a tab is empty when the viewer would see nothing, not only when the
     * category LIST came back empty. A portal can list series categories that each hold nothing; every row then
     * loads empty and collapses, the page went blank, and the hand-over never ran. A row still loading keeps the
     * decision PENDING; one row with items is CONTENT; a failed list or row is FAILED (its Retry shows; no hand-over).
     * [itemsByCategory] holds only rows that finished loading (absent = not loaded yet).
     */
    fun entryOutcome(
        categoriesLoad: LoadStatus,
        categoryIds: List<String>,
        itemsByCategory: Map<String, List<*>>,
        rowLoads: Map<String, LoadStatus>,
    ): EntryOutcome = when (categoriesLoad) {
        is LoadStatus.Empty -> EntryOutcome.EMPTY
        is LoadStatus.Failed -> EntryOutcome.FAILED
        is LoadStatus.Loaded -> when {
            categoryIds.any { !itemsByCategory[it].isNullOrEmpty() } -> EntryOutcome.CONTENT
            categoryIds.any { rowLoads[it] is LoadStatus.Failed } -> EntryOutcome.FAILED
            categoryIds.all { itemsByCategory.containsKey(it) } -> EntryOutcome.EMPTY
            else -> EntryOutcome.PENDING
        }
        else -> EntryOutcome.PENDING
    }

    /** Every listed row loaded with nothing (all collapse): show the empty state, never a blank page. */
    fun allRowsEmpty(categoryIds: List<String>, itemsByCategory: Map<String, List<*>>): Boolean =
        categoryIds.isNotEmpty() && categoryIds.all { itemsByCategory.containsKey(it) && itemsByCategory[it].isNullOrEmpty() }
}

/**
 * UX389: entry focus goes into the channel list, never onto the tab row. The target is the most recently watched
 * channel that is in this list, else row 1. Focus only: entry never tunes (a Stalker single-use link is spent by
 * a tune, and browsing must cost no provider connection).
 */
internal object GuideEntryFocusPolicy {
    /** [recentIds] newest first. */
    fun target(recentIds: List<String>, visibleIds: List<String>): String? {
        if (visibleIds.isEmpty()) return null
        val visible = visibleIds.toHashSet()
        return recentIds.firstOrNull { it in visible } ?: visibleIds.first()
    }

    /** One shot: when the list has landed, and only while the viewer has not already moved focus into the guide. */
    fun due(pending: Boolean, listLanded: Boolean, focusAlreadyInGuide: Boolean): Boolean =
        pending && listLanded && !focusAlreadyInGuide
}
