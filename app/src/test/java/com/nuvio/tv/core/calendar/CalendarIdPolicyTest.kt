package com.nuvio.tv.core.calendar

import com.nuvio.tv.data.local.CalendarSnapshot
import com.nuvio.tv.domain.model.CalendarSeries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fork guards on upstream's calendar: what may be tracked (schedule lookups) and what a cloud push may carry. */
class CalendarIdPolicyTest {
    private val none: (String) -> Boolean = { false }

    @Test
    fun `cloud sync is on for signed-in accounts only`() {
        // nuvio-backend 20261210130000_calendar_series_sync.sql ships the RPCs.
        assertTrue("backend has the calendar RPCs", CalendarCloudSyncPolicy.BACKEND_HAS_CALENDAR_RPCS)
        assertTrue(CalendarCloudSyncPolicy.syncsRemote(signedInAccount = true))
        assertFalse(CalendarCloudSyncPolicy.syncsRemote(signedInAccount = false))
        assertFalse(CalendarCloudSyncPolicy.syncsRemote(signedInAccount = true, backendHasRpcs = false))
    }

    @Test
    fun `public ids may be tracked`() {
        assertTrue(CalendarIdPolicy.mayTrack("tt0944947", none, none))
        assertTrue(CalendarIdPolicy.mayTrack("tmdb:1399", none, none))
    }

    @Test
    fun `iptv ids are refused even without the own-source registry`() {
        assertFalse(CalendarIdPolicy.mayTrack("xtream:http://panel.example:8080|user:series:42", none, none))
        assertFalse(CalendarIdPolicy.mayTrack("XTREAM:acct:series:1", none, none))
        assertFalse(CalendarIdPolicy.mayTrack("  xtream:acct:series:1", none, none))
        assertFalse(CalendarIdPolicy.mayTrack("m3u:playlist:7", none, none))
    }

    @Test
    fun `own-source media-server and blank ids are refused`() {
        assertFalse(CalendarIdPolicy.mayTrack("ms:server:user:item", isOwnContentId = { it.startsWith("ms:") }, isServerId = none))
        assertFalse(CalendarIdPolicy.mayTrack("srv1:conn:item", isOwnContentId = none, isServerId = { it.startsWith("srv1:") }))
        assertFalse(CalendarIdPolicy.mayTrack("srv1:conn:item"))
        assertFalse(CalendarIdPolicy.mayTrack("   ", none, none))
        assertFalse(CalendarIdPolicy.mayTrack(null, none, none))
    }

    @Test
    fun `a push sends only pending series whose ids may sync`() {
        val snapshot = CalendarSnapshot(
            series = listOf(
                series("tt0944947"),
                series("xtream:http://panel.example:8080|user:series:42"),
                series("m3u:playlist:7"),
                series("srv1:conn:item"),
                series("tmdb:1399")
            ),
            pending = setOf("tt0944947", "xtream:http://panel.example:8080|user:series:42", "m3u:playlist:7", "srv1:conn:item")
        )

        assertEquals(listOf("tt0944947"), snapshot.pushRows().map { it.contentId })
    }

    private fun series(id: String) = CalendarSeries(contentId = id, contentType = "series", fetchedAt = 1L, nextRefreshAt = 2L)

    @Test
    fun `premieres are tracked only while the toggle is on`() {
        assertEquals("toggle off tracks none", emptyList<String>(), CalendarPremiereTrackingPolicy.premieresToTrack(false, listOf("tt1", "tt2")))
        assertEquals("toggle on tracks all", listOf("tt1", "tt2"), CalendarPremiereTrackingPolicy.premieresToTrack(true, listOf("tt1", "tt2")))
    }
}
