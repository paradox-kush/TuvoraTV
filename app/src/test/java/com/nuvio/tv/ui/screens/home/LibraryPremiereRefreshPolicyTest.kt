package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.functionBody
import com.nuvio.tv.ui.screens.player.PlayerSourceWiring.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review finding (sync 19): with "Show premieres in Continue Watching" off, Home still fetched episode
 * schedules for every library show the premiere check considered due. Off means no lookups.
 */
class LibraryPremiereRefreshPolicyTest {
    private val due = setOf("tt1", "tt2", "tmdb:3")

    @Test
    fun `premieres on fetches the due shows`() {
        assertEquals(due, LibraryPremiereRefreshPolicy.idsToFetch(showPremieresInCw = true, dueIds = due))
    }

    @Test
    fun `premieres off fetches nothing`() {
        assertEquals(emptySet<String>(), LibraryPremiereRefreshPolicy.idsToFetch(showPremieresInCw = false, dueIds = due))
    }

    @Test
    fun `both Home refresh paths read the toggle before any calendar refresh`() {
        val source = mainSource("ui/screens/home/HomeLibraryPremieres.kt")
        for (signature in listOf(
            "fun HomeViewModel.observeLibraryPremiereRefresh(",
            "fun HomeViewModel.refreshLibraryPremieresIfStale(",
        )) {
            val body = functionBody(source, signature)
            val toggleAt = body.indexOf("showPremieresInCw")
            val refreshAt = body.indexOf("calendarRepository.refresh(")
            assertTrue("$signature must read showPremieresInCw", toggleAt >= 0)
            assertTrue("$signature must still refresh when on", refreshAt >= 0)
            assertTrue("$signature must gate the refresh on the toggle", toggleAt < refreshAt)
            assertTrue("$signature must go through LibraryPremiereRefreshPolicy", body.contains("LibraryPremiereRefreshPolicy.idsToFetch("))
        }
    }
}
