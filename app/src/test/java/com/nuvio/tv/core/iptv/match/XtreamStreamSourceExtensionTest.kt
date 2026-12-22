package com.nuvio.tv.core.iptv.match

import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.XtreamClient
import com.nuvio.tv.core.iptv.stalker.StalkerClient
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tmdb.TmdbTitleBundle
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2026-12-19 device pass (QA-lab format_server S1): a movie match replayed from the synced mapping
 * ("cache-synced", no catalog row) was played as `202.mp4`; the panel serves `202.mkv` and 404s on the
 * guess, so the player said "The stream link has expired or been removed".
 */
class XtreamStreamSourceExtensionTest {

    private val client = mockk<XtreamClient>()
    private val resolver = mockk<XtreamTmdbResolver>()
    private val index = mockk<XtreamMatchIndex>()
    private val tmdb = mockk<TmdbService>()
    private val source = XtreamStreamSource(client, mockk<StalkerClient>(), resolver, index, tmdb)
    private val acc = XtreamAccount(id = "http://h|u", name = "P", baseUrl = "http://h", username = "u", password = "p")

    private fun stubSyncedMatch(sid: Int, catalogExt: String?) {
        coEvery { tmdb.ensureTmdbId("tt1", "movie", any()) } returns "603"
        coEvery { tmdb.titleBundle(603, "movie") } returns TmdbTitleBundle("Fixture", "Fixture", emptyList(), 2020)
        coEvery { resolver.resolve(acc, MatchKind.MOVIE, 603, any()) } returns
            XtreamMatch(IndexedItem(sid = sid, name = "Fixture", year = null, tmdb = 603, ext = catalogExt), "cache-synced")
        coEvery { index.byTmdb(acc.id, MatchKind.MOVIE, 603) } returns emptyList()
        coEvery { index.probe(acc.id, MatchKind.MOVIE, any()) } returns emptyList()
        every { client.buildStreamUrl(acc, "movie", any(), any()) } answers { "movie/${thirdArg<Int>()}.${arg<String>(3)}" }
    }

    @Test
    fun `B-S1 a synced movie match plays with the panel's container extension`() = runTest {
        stubSyncedMatch(sid = 202, catalogExt = null)
        coEvery { client.vodContainerExtension(acc, 202) } returns Result.success("mkv")

        val urls = source.streamsFor(acc, "movie", "tt1", null, null).map { it.url }

        assertEquals("built with mkv from get_vod_info, not the mp4 guess", listOf("movie/202.mkv"), urls)
    }

    @Test
    fun `a failed extension lookup still offers the source with the mp4 fallback`() = runTest {
        stubSyncedMatch(sid = 202, catalogExt = null)
        coEvery { client.vodContainerExtension(acc, 202) } returns Result.failure(RuntimeException("panel down"))

        val urls = source.streamsFor(acc, "movie", "tt1", null, null).map { it.url }

        assertEquals("fallback, source kept", listOf("movie/202.mp4"), urls)
    }

    @Test
    fun `a catalog row that knows its extension costs no panel call`() = runTest {
        stubSyncedMatch(sid = 5, catalogExt = "avi")

        val urls = source.streamsFor(acc, "movie", "tt1", null, null).map { it.url }

        assertEquals("catalog extension", listOf("movie/5.avi"), urls)
        coVerify(exactly = 0) { client.vodContainerExtension(any(), any()) }
    }
}
