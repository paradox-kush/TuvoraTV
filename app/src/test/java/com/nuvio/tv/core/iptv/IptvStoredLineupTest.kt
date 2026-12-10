package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.match.MatchKind
import com.nuvio.tv.core.iptv.match.XtreamMatchIndex
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The stored lineup is streamed row by row from SQLite (no whole list) and never fetched from the panel; a playlist
 * with nothing stored yet answers null ("not known"), never an empty lineup.
 */
class IptvStoredLineupTest {

    private val matchIndex = mockk<XtreamMatchIndex>()
    private val contentDb = mockk<IptvContentDb>()
    private val lineup = IptvStoredLineup(matchIndex, contentDb)

    private fun account(sourceType: String) = XtreamAccount(
        id = "acc", name = "P", baseUrl = "http://h", username = "u", password = "p", sourceType = sourceType,
    )

    private val rows: (sink: (Int, String, String?, Boolean) -> Unit) -> Int = { sink ->
        sink(1, "BBC One", "bbc1.uk", false)
        sink(2, "==== UK ====", null, false)
        sink(3, "ITV", null, false)
        3
    }

    @Test
    fun `Xtream streams the live index rows and skips divider rows`() = runTest {
        coEvery { matchIndex.builtAt("acc", MatchKind.LIVE) } returns 1L
        coEvery { matchIndex.forEachLiveRow("acc", any()) } answers { rows(secondArg()) }
        val seen = ArrayList<String>()

        val n = lineup.forEach(account(XtreamAccount.SOURCE_XTREAM)) { _, name, _ -> seen += name }

        assertEquals("channels delivered", 2, n)
        assertEquals("divider dropped, order kept", listOf("BBC One", "ITV"), seen)
    }

    @Test
    fun `Stalker and M3U stream the content db rows`() = runTest {
        coEvery { contentDb.builtAt("acc") } returns 1L
        coEvery { contentDb.forEachChannelRow("acc", any()) } answers { rows(secondArg()) }
        val seen = ArrayList<Int>()

        val n = lineup.forEach(account(XtreamAccount.SOURCE_STALKER)) { sid, _, _ -> seen += sid }

        assertEquals("channels delivered", 2, n)
        assertEquals(listOf(1, 3), seen)
    }

    @Test
    fun `nothing stored yet is null - not an empty lineup - and nothing is read`() = runTest {
        coEvery { matchIndex.builtAt("acc", MatchKind.LIVE) } returns null
        coEvery { contentDb.builtAt("acc") } returns null

        assertNull("Xtream never indexed", lineup.forEach(account(XtreamAccount.SOURCE_XTREAM)) { _, _, _ -> })
        assertNull("Stalker never mirrored", lineup.forEach(account(XtreamAccount.SOURCE_STALKER)) { _, _, _ -> })
        coVerify(exactly = 0) { matchIndex.forEachLiveRow(any(), any()) }
        coVerify(exactly = 0) { contentDb.forEachChannelRow(any(), any()) }
    }
}
