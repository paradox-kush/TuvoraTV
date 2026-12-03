package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.iptv.IptvRecentlyAddedPolicy.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F60: what the IPTV hub's Recently-added row may show (JUnit twin of NuvioMobile's IptvRecentlyAddedPolicyTest). */
class IptvRecentlyAddedPolicyTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_764_547_200_000L // 2025-12-01T00:00:00Z
    private val all: (String?) -> Boolean = { true }

    private fun c(sid: Int, daysAgo: Long, cat: String? = "1", adult: Boolean = false) =
        Candidate(sid, now - daysAgo * day, cat, adult)

    @Test
    fun `parses epoch seconds quoted or bare and keeps milliseconds`() {
        assertEquals(1_733_011_200_000L, IptvRecentlyAddedPolicy.parseTimestampMs("1733011200"))
        assertEquals(1_733_011_200_000L, IptvRecentlyAddedPolicy.parseTimestampMs(" 1733011200 "))
        assertEquals(1_733_011_200_000L, IptvRecentlyAddedPolicy.parseTimestampMs("1733011200000"))
    }

    @Test
    fun `rejects missing zero negative and non-numeric stamps`() {
        listOf(null, "", "0", "-5", "2024-12-01 10:00:00", "null").forEach {
            assertNull("stamp '$it'", IptvRecentlyAddedPolicy.parseTimestampMs(it))
        }
    }

    @Test
    fun `orders newest first and ties by higher sid`() {
        val out = IptvRecentlyAddedPolicy.select(listOf(c(1, 5), c(2, 1), c(3, 1), c(4, 10)), now, emptySet(), all)
        assertEquals(listOf(3, 2, 1, 4), out.map { it.sid })
    }

    @Test
    fun `drops stamps outside the window and far-future stamps`() {
        val future = Candidate(9, now + 3 * day, "1", false)
        val slightlyAhead = Candidate(8, now + day / 2, "1", false)
        val out = IptvRecentlyAddedPolicy.select(listOf(c(1, 31), c(2, 29), future, slightlyAhead), now, emptySet(), all)
        assertEquals(listOf(8, 2), out.map { it.sid })
    }

    @Test
    fun `leaves out adult titles hidden groups and categories the selection excludes`() {
        val candidates = listOf(c(1, 1, "hidden"), c(2, 1, "off"), c(3, 1, "on"), c(4, 1, null), c(5, 0, "on", adult = true))
        val out = IptvRecentlyAddedPolicy.select(candidates, now, setOf("hidden"), allowedBySelection = { it == "on" || it == "hidden" })
        assertEquals(listOf(3), out.map { it.sid })
    }

    @Test
    fun `filters before the cap so hidden titles never crowd out shown ones`() {
        val hidden = (1..50).map { c(1000 + it, 0, "hidden") }
        val shown = (1..5).map { c(it, 3, "on") }
        val out = IptvRecentlyAddedPolicy.select(hidden + shown, now, setOf("hidden"), all, cap = 5)
        assertEquals(5, out.size)
        assertTrue(out.all { it.categoryId == "on" })
    }

    @Test
    fun `caps and dedupes sids`() {
        val out = IptvRecentlyAddedPolicy.select((1..100).map { c(it, (it % 20).toLong()) } + c(1, 0), now, emptySet(), all)
        assertEquals(IptvRecentlyAddedPolicy.CAP, out.size)
        assertEquals(out.size, out.map { it.sid }.toSet().size)
        // Ties on the newest stamp (sids 20/40/60/80/100 and the duplicate sid 1) go to the higher sid first.
        assertEquals("tie-break", 100, out.first().sid)
        // The duplicate sid is kept once, as its newest copy.
        assertEquals("sid 1 once", 1, out.count { it.sid == 1 })
        assertEquals("newest copy kept", now, out.single { it.sid == 1 }.addedAtMs)
    }

    @Test
    fun `no stamped title or a catalog-wide restamp means no row`() {
        assertFalse(IptvRecentlyAddedPolicy.offersRow(catalogSize = 5000, inWindowCount = 0))
        assertTrue(IptvRecentlyAddedPolicy.offersRow(catalogSize = 5000, inWindowCount = 120))
        assertFalse(IptvRecentlyAddedPolicy.offersRow(catalogSize = 10_000, inWindowCount = 9_800))
        assertTrue(IptvRecentlyAddedPolicy.offersRow(catalogSize = 50, inWindowCount = 50))
    }
}
