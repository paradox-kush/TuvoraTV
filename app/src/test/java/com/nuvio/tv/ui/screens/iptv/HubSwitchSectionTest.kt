package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.LoadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * UX273 (DR-62): after a playlist switch the hub keeps the current tab only if the new playlist has it and it is
 * not known empty; otherwise Live TV. The old rule only checked that the tab was switched on.
 */
class HubSwitchSectionTest {
    private val live = XtreamSection.LIVE
    private val movies = XtreamSection.MOVIES
    private val series = XtreamSection.SERIES
    private val all = setOf(live, movies, series)

    @Test
    fun `from Live TV to a playlist with live stays on Live TV`() {
        assertEquals("Live stays Live", live, HubEntrySectionPolicy.afterSwitch(live, all, emptySet()))
    }

    @Test
    fun `from Series to a playlist known to have no series lands on Live TV`() {
        assertEquals("no series, so Live TV", live, HubEntrySectionPolicy.afterSwitch(series, all, setOf(series)))
    }

    @Test
    fun `from Movies to a playlist with movies keeps Movies`() {
        assertEquals("tab kept", movies, HubEntrySectionPolicy.afterSwitch(movies, all, emptySet()))
    }

    @Test
    fun `from Series to a playlist with series switched off lands on the first enabled tab`() {
        assertEquals("series disabled", live, HubEntrySectionPolicy.afterSwitch(series, setOf(live, movies), emptySet()))
    }

    @Test
    fun `a kept tab that loads empty hands over once and never loops`() {
        val tried = mutableSetOf<XtreamSection>()
        tried += movies
        assertEquals("first hand-over goes to Live TV", live, HubEntrySectionPolicy.advanceFrom(movies, all, tried))
        tried += live
        assertEquals("then the remaining tab", series, HubEntrySectionPolicy.advanceFrom(live, all, tried))
        tried += series
        assertNull("every tab tried: stop", HubEntrySectionPolicy.advanceFrom(series, all, tried))
    }

    // UX273 device pass 2026-12-11: series categories listed, every row empty; the page went blank and stayed on Series.
    private val ids = listOf("1", "2", "3")
    private fun loaded(vararg withItems: String) = ids.associateWith { if (it in withItems) listOf("x") else emptyList() }

    @Test
    fun `categories whose rows all loaded empty count as an empty tab`() {
        assertEquals("hand over", HubEntrySectionPolicy.EntryOutcome.EMPTY,
            HubEntrySectionPolicy.entryOutcome(LoadStatus.Loaded, ids, loaded(), emptyMap()))
        assertTrue("show the empty state, not a blank page", HubEntrySectionPolicy.allRowsEmpty(ids, loaded()))
    }

    @Test
    fun `an empty category list is an empty tab as before`() {
        assertEquals("list empty", HubEntrySectionPolicy.EntryOutcome.EMPTY,
            HubEntrySectionPolicy.entryOutcome(LoadStatus.Empty, emptyList(), emptyMap(), emptyMap()))
    }

    @Test
    fun `one row with items is content and rows still loading keep the decision pending`() {
        assertEquals("content", HubEntrySectionPolicy.EntryOutcome.CONTENT,
            HubEntrySectionPolicy.entryOutcome(LoadStatus.Loaded, ids, loaded("2"), emptyMap()))
        assertFalse("rows with items are not an empty page", HubEntrySectionPolicy.allRowsEmpty(ids, loaded("2")))
        val partial = mapOf("1" to emptyList<String>())
        assertEquals("not decided yet", HubEntrySectionPolicy.EntryOutcome.PENDING,
            HubEntrySectionPolicy.entryOutcome(LoadStatus.Loaded, ids, partial, emptyMap()))
        assertFalse("still loading is not empty", HubEntrySectionPolicy.allRowsEmpty(ids, partial))
        assertEquals("list not loaded", HubEntrySectionPolicy.EntryOutcome.PENDING,
            HubEntrySectionPolicy.entryOutcome(LoadStatus.Idle, emptyList(), emptyMap(), emptyMap()))
    }

    @Test
    fun `a failed list or row never hands over`() {
        assertEquals("list failed", HubEntrySectionPolicy.EntryOutcome.FAILED,
            HubEntrySectionPolicy.entryOutcome(LoadStatus.Failed(timedOut = false), emptyList(), emptyMap(), emptyMap()))
        assertEquals("row failed shows Retry", HubEntrySectionPolicy.EntryOutcome.FAILED,
            HubEntrySectionPolicy.entryOutcome(LoadStatus.Loaded, ids, mapOf("1" to emptyList<String>()), mapOf("2" to LoadStatus.Failed(timedOut = true))))
    }
}

