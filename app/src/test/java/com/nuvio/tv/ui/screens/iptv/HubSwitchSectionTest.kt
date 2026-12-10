package com.nuvio.tv.ui.screens.iptv

import org.junit.Assert.assertEquals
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
}
