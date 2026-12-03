package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.match.XtreamMatchIndex
import com.nuvio.tv.core.iptv.match.XtreamTmdbResolver
import com.nuvio.tv.core.iptv.overlay.IptvOverlayRepository
import com.nuvio.tv.core.iptv.overlay.OverlaySnapshot
import com.nuvio.tv.data.local.XtreamAccountStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Design-system lane T1 (failure never drawn as empty): a failed live-lineup fetch used to be cached as an EMPTY
 * lineup, so that playlist's channels never showed in search again until the app restarted. Only a lineup that
 * loaded is cached; the next search asks the panel again.
 */
class XtreamSearchIndexLiveFailureTest {

    private val store = mockk<XtreamAccountStore>()
    private val factory = mockk<IptvClientFactory>()
    private val client = mockk<IptvClient>()
    private val overlayRepository = mockk<IptvOverlayRepository> {
        coEvery { freshSnapshot() } returns OverlaySnapshot()
    }
    private val index = XtreamSearchIndex(
        store, factory, mockk<XtreamClient>(), XtreamItemRegistry(), mockk<XtreamMatchIndex>(),
        mockk<XtreamTmdbResolver>(), mockk<IptvContentDb>(), overlayRepository,
    )

    private val account = XtreamAccount(
        id = "acc", name = "P", baseUrl = "http://h", username = "u", password = "p",
        sourceType = XtreamAccount.SOURCE_XTREAM,
        contentTypes = setOf(XtreamAccount.TYPE_LIVE),
    )

    private val sports = XtreamChannel(
        streamId = 7, name = "Sky Sports", logo = null, epgChannelId = null, categoryId = null,
        hasArchive = false, streamUrl = "http://h/live/7.ts",
    )

    @Test
    fun `a failed live lineup is not cached as empty - the next search asks again and finds the channel`() = runTest {
        every { store.accounts } returns flowOf(listOf(account))
        every { factory.clientFor(account) } returns client
        coEvery { client.liveChannels(account, any()) } returns Result.failure(java.io.IOException("panel down"))

        val first = index.search("Sky")
        assertEquals("nothing to show while the panel is down", 0, first.channels.size)

        coEvery { client.liveChannels(account, any()) } returns Result.success(listOf(sports))
        val second = index.search("Sky")

        assertEquals("the recovered panel's channel shows", listOf("Sky Sports"), second.channels.map { it.name })
        coVerify(exactly = 2) { client.liveChannels(account, any()) }
    }

    @Test
    fun `a lineup that loaded is cached for the session`() = runTest {
        every { store.accounts } returns flowOf(listOf(account))
        every { factory.clientFor(account) } returns client
        coEvery { client.liveChannels(account, any()) } returns Result.success(listOf(sports))

        index.search("Sky")
        index.search("Sports")

        coVerify(exactly = 1) { client.liveChannels(account, any()) }
    }
}
