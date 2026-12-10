package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.match.IndexedItem
import com.nuvio.tv.core.iptv.match.MatchKind
import com.nuvio.tv.core.iptv.match.XtreamMatchIndex
import com.nuvio.tv.core.iptv.match.XtreamTmdbResolver
import com.nuvio.tv.core.iptv.overlay.IptvOverlayRepository
import com.nuvio.tv.core.iptv.overlay.OverlaySnapshot
import com.nuvio.tv.core.iptv.stalker.StalkerClient
import com.nuvio.tv.core.iptv.stalker.StalkerLineupUnavailableException
import com.nuvio.tv.data.local.XtreamAccountStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Live search reads matching rows from SQLite and never builds a playlist's whole lineup in RAM.
 *
 * Regression: search used to call `liveChannels(acc)` (the entire lineup, decoded twice over) and keep the result in
 * a process-lifetime cache of up to 40k channels; Java OOMs on 1.3-2 GB TV boxes had the IPTV hub as the last
 * screen. These tests fail on the old code, which asked `liveChannels` and never the index.
 */
class XtreamSearchIndexLiveFromDbTest {

    private val store = mockk<XtreamAccountStore>()
    private val factory = mockk<IptvClientFactory>()
    private val client = mockk<IptvClient>()
    private val stalker = mockk<StalkerClient>()
    private val xtreamClient = mockk<XtreamClient>()
    private val matchIndex = mockk<XtreamMatchIndex>()
    private val resolver = mockk<XtreamTmdbResolver>()
    private val overlayRepository = mockk<IptvOverlayRepository> {
        coEvery { freshSnapshot() } returns OverlaySnapshot()
    }
    private val registry = XtreamItemRegistry()
    private val index = XtreamSearchIndex(
        store, factory, xtreamClient, registry, matchIndex, resolver, mockk<IptvContentDb>(), overlayRepository,
    )

    private fun account(sourceType: String) = XtreamAccount(
        id = "acc", name = "P", baseUrl = "http://h", username = "u", password = "p",
        sourceType = sourceType,
        contentTypes = setOf(XtreamAccount.TYPE_LIVE),
    )

    private fun xtreamSetup(builtAt: Long?): XtreamAccount {
        val acc = account(XtreamAccount.SOURCE_XTREAM)
        every { store.accounts } returns flowOf(listOf(acc))
        every { factory.clientFor(acc) } returns client
        coEvery { resolver.ensureIndexed(acc, MatchKind.LIVE, any(), any(), any()) } just runs
        coEvery { matchIndex.builtAt("acc", MatchKind.LIVE) } returns builtAt
        every { xtreamClient.buildStreamUrl(acc, "live", any(), any()) } answers { "http://h/live/${thirdArg<Int>()}.ts" }
        return acc
    }

    @Test
    fun `Xtream live hits come from the live index - the whole lineup is never fetched`() = runTest {
        val acc = xtreamSetup(builtAt = 1L)
        coEvery { matchIndex.searchByName("acc", MatchKind.LIVE, "sports", any()) } returns listOf(
            IndexedItem(sid = 7, name = "Sky Sports", year = null, tmdb = null, ext = null, poster = "http://h/logo.png"),
            IndexedItem(sid = 8, name = "#### SPORTS ####", year = null, tmdb = null, ext = null),
        )

        val results = index.search("Sky Sports")

        assertEquals("the matching channel, divider row dropped", listOf("Sky Sports"), results.channels.map { it.name })
        val hit = registry.get(XtreamItemRegistry.liveId("acc", 7))
        assertEquals("the hit plays from its formula URL", "http://h/live/7.ts", hit?.streamUrl)
        coVerify(exactly = 0) { client.liveChannels(acc, any()) }
    }

    @Test
    fun `an Xtream live index still building gives no hits yet and kicks the build - no whole-lineup fallback`() = runTest {
        val acc = xtreamSetup(builtAt = null)

        val first = index.search("Sky")

        assertEquals("nothing to show while the index builds", 0, first.channels.size)
        coVerify(exactly = 1) { resolver.ensureIndexed(acc, MatchKind.LIVE, any(), any(), any()) }
        coVerify(exactly = 0) { client.liveChannels(acc, any()) }

        // The build lands: the next search finds the channel (nothing was cached as "empty").
        coEvery { matchIndex.builtAt("acc", MatchKind.LIVE) } returns 1L
        coEvery { matchIndex.searchByName("acc", MatchKind.LIVE, "sky", any()) } returns listOf(
            IndexedItem(sid = 7, name = "Sky Sports", year = null, tmdb = null, ext = null),
        )
        assertEquals("the built index answers", listOf("Sky Sports"), index.search("Sky").channels.map { it.name })
    }

    @Test
    fun `Stalker live hits come from the stored lineup query - an unavailable portal is retried, not cached as empty`() = runTest {
        val acc = account(XtreamAccount.SOURCE_STALKER)
        every { store.accounts } returns flowOf(listOf(acc))
        every { factory.clientFor(acc) } returns client
        every { factory.stalker() } returns stalker
        coEvery { stalker.searchLiveChannels(acc, "sky", any()) } throws StalkerLineupUnavailableException()

        assertEquals("nothing to show while the portal is down", 0, index.search("Sky").channels.size)

        coEvery { stalker.searchLiveChannels(acc, "sky", any()) } returns listOf(
            XtreamChannel(streamId = 7, name = "Sky Sports", logo = null, epgChannelId = null, categoryId = null, hasArchive = false, streamUrl = ""),
        )
        assertEquals("the recovered portal's channel shows", listOf("Sky Sports"), index.search("Sky").channels.map { it.name })
        coVerify(exactly = 2) { stalker.searchLiveChannels(acc, "sky", any()) }
        coVerify(exactly = 0) { client.liveChannels(acc, any()) }
    }
}
