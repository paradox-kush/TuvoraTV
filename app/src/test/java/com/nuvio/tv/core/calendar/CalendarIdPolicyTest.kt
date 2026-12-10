package com.nuvio.tv.core.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarIdPolicyTest {

    private fun mayFetch(id: String?, own: Boolean = false, server: Boolean = false) =
        CalendarIdPolicy.mayFetchSchedule(id, isOwnContentId = { own }, isServerId = { server })

    @Test
    fun `add-on ids may fetch a schedule`() {
        assertTrue(mayFetch("tt0903747"))
        assertTrue(mayFetch("tmdb:1396"))
    }

    @Test
    fun `IPTV ids never fetch even before the IPTV predicate is registered`() {
        assertFalse(mayFetch("xtream:acct:series:42"))
        assertFalse(mayFetch("XTREAM:acct:series:42"))
    }

    @Test
    fun `own-source media-server and blank ids never fetch`() {
        assertFalse(mayFetch("m3u:abc", own = true))
        assertFalse(mayFetch("srv1:conn:item", server = true))
        assertFalse(mayFetch(""))
        assertFalse(mayFetch("   "))
        assertFalse(mayFetch(null))
    }

    @Test
    fun `premieres are tracked only while the toggle is on`() {
        assertEquals("toggle off tracks none", emptyList<String>(), CalendarPremiereTrackingPolicy.premieresToTrack(false, listOf("tt1", "tt2")))
        assertEquals("toggle on tracks all", listOf("tt1", "tt2"), CalendarPremiereTrackingPolicy.premieresToTrack(true, listOf("tt1", "tt2")))
    }
}
