package com.nuvio.tv.core.iptv.stalker

import android.util.Log
import com.nuvio.tv.core.iptv.PlaylistServerFailover
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.content.ContentSeries
import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.dns.PlaylistDns
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * B294: Stalker Series rows and Series search across portal dialects. The row used to ask ONE source (the
 * `series` module if its categories answered) and sit on a hang until the hub's 20 s deadline; search read
 * 28 shared `vod` rows and so found nothing for a series crowded out by movies.
 */
class StalkerSeriesFallbackTest {

    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Map<String, String>>()

    /** What `get_ordered_list` answers: (type, page, searching) -> body; a throw/hang is modelled by [hangTypes]/[failTypes]. */
    @Volatile private var ordered: (String, Int, Boolean) -> String = { _, _, _ -> EMPTY }
    @Volatile private var hangTypes: Set<String> = emptySet()
    @Volatile private var failTypes: Set<String> = emptySet()
    /** Types whose list request the portal refuses outright (HTTP 500), as a portal that is down answers. */
    @Volatile private var downTypes: Set<String> = emptySet()
    @Volatile private var seriesCategoriesAnswer = true

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.d(any(), any(), any()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        every { Log.isLoggable(any(), any()) } returns false
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val q = request.url.queryParameterNames.associateWith { request.url.queryParameter(it).orEmpty() }
                requests += q
                val type = q["type"].orEmpty()
                val builder = MockResponse.Builder().code(200)
                if (q["action"] == "get_ordered_list") {
                    if (type in hangTypes) builder.headersDelay(3, TimeUnit.SECONDS)
                    if (type in failTypes) return builder.body("""{"js":"nope"}""").build()
                    if (type in downTypes) return MockResponse.Builder().code(500).body("down").build()
                }
                return builder.body(respond(q)).build()
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        unmockkStatic(Log::class)
    }

    private fun respond(q: Map<String, String>): String = when (q["action"]) {
        "handshake" -> """{"js":{"token":"T"}}"""
        "get_profile" -> """{"js":{"id":"1","status":0}}"""
        "get_modules" -> """{"js":{"all_modules":[],"disabled_modules":[]}}"""
        "get_categories" ->
            if (q["type"] == "series" && !seriesCategoriesAnswer) """{"js":[]}"""
            else """{"js":[{"id":"*","title":"All"},{"id":"7","title":"Drama"}]}"""
        "get_ordered_list" -> ordered(q["type"].orEmpty(), q["p"]?.toInt() ?: 1, q.containsKey("search"))
        else -> """{"js":[]}"""
    }

    private val acc by lazy {
        XtreamAccount(
            id = "stalker|fallback", name = "Fallback", baseUrl = "", username = "", password = "",
            sourceType = XtreamAccount.SOURCE_STALKER,
            portalUrl = server.url("/stalker_portal/c/").toString(), macAddress = "00:1A:79:00:00:02",
        )
    }

    private val db = mockk<IptvContentDb>(relaxed = true)

    private fun client() = StalkerClient(
        StalkerSessionManager(OkHttpClient(), PlaylistDns()),
        db,
        PlaylistServerFailover.detached(),
    )

    private fun lists() = requests
        .filter { it["action"] == "get_ordered_list" }
        .map { "${it["type"]}/p${it["p"]}${if (it.containsKey("search")) "/search" else ""}" }

    private fun page(total: Int, rows: List<String>) =
        """{"js":{"total_items":$total,"max_page_items":14,"data":[${rows.joinToString(",")}]}}"""

    private fun movie(id: Int) = """{"id":"$id","name":"Movie $id","is_series":"0","cmd":"c"}"""
    private fun series(id: Int, name: String = "Show $id") = """{"id":"$id","name":"$name","is_series":"1","cmd":"c"}"""
    private fun movies(from: Int) = (from until from + 14).map { movie(it) }

    @Test
    fun `a series module that fails falls back to the flagged vod rows`() = runBlocking {
        failTypes = setOf("series")
        ordered = { _, _, _ -> page(2, listOf(movie(1), series(501))) }
        val c = client()
        c.seriesCategories(acc).getOrThrow()
        requests.clear()
        val w = c.seriesWindow(acc, "7", 0)
        assertEquals("only the flagged vod row is a series", listOf(501), w.items.map { it.seriesId })
        assertEquals("series then vod", listOf("series/p1", "vod/p1"), lists())
    }

    @Test
    fun `a portal that served series through vod once keeps asking vod`() = runBlocking {
        failTypes = setOf("series")
        ordered = { _, _, _ -> page(40, listOf(series(501)) + movies(10).take(13)) }
        val c = client()
        c.seriesCategories(acc).getOrThrow()
        c.seriesWindow(acc, "7", 0)
        requests.clear()
        c.seriesWindow(acc, "7", 14)
        assertEquals("the next window goes straight to vod", listOf("vod/p2"), lists())
    }

    @Test
    fun `a series module that hangs is abandoned for the vod rows inside the budget`() = runBlocking {
        hangTypes = setOf("series")
        ordered = { type, _, _ -> if (type == "vod") page(1, listOf(series(777))) else EMPTY }
        val c = client()
        c.sourceBudgetMs = 300
        c.seriesCategories(acc).getOrThrow()
        val w = c.seriesWindow(acc, "7", 0)
        assertEquals("vod answered", listOf(777), w.items.map { it.seriesId })
    }

    @Test
    fun `a hang with nothing behind it fails instead of reading empty`() = runBlocking {
        hangTypes = setOf("series")
        ordered = { _, _, _ -> EMPTY }
        val c = client()
        c.sourceBudgetMs = 300
        c.seriesCategories(acc).getOrThrow()
        val failure = runCatching { c.seriesWindow(acc, "7", 0) }.exceptionOrNull()
        assertNotNull("the series module hung - Failed + Retry, not an empty row", failure)
    }

    @Test
    fun `an empty series category does not spend a vod request`() = runBlocking {
        val c = client()
        c.seriesCategories(acc).getOrThrow()
        requests.clear()
        val w = c.seriesWindow(acc, "7", 0)
        assertEquals("no items", 0, w.items.size)
        assertEquals("series only", listOf("series/p1"), lists())
    }

    @Test
    fun `a ministra series search reads past the movies that crowd the first pages`() = runBlocking {
        seriesCategoriesAnswer = false
        ordered = { _, p, _ ->
            when (p) {
                1 -> page(30, movies(100))
                2 -> page(30, movies(200))
                else -> page(30, listOf(series(901, "Alpha Show"), series(902, "Alpha Two")))
            }
        }
        val c = client()
        val hits = c.searchSeriesOrThrow(acc, "alpha")
        assertEquals("both series", listOf(901, 902), hits.map { it.seriesId })
        assertEquals("three vod search pages", listOf("vod/p1/search", "vod/p2/search", "vod/p3/search"), lists())
    }

    @Test
    fun `an XC series search with no hits asks the flagged vod rows too`() = runBlocking {
        ordered = { type, _, search -> if (type == "vod" && search) page(1, listOf(series(930, "Beta"))) else EMPTY }
        val hits = client().searchSeriesOrThrow(acc, "beta")
        assertEquals(listOf(930), hits.map { it.seriesId })
    }

    @Test
    fun `a failing series search throws instead of reading as no matches`() = runBlocking {
        downTypes = setOf("series", "vod")
        val failure = runCatching { client().searchSeriesOrThrow(acc, "alpha") }.exceptionOrNull()
        assertTrue("a failure is never no matches", failure != null)
    }

    @Test
    fun `a portal whose search finds nothing still finds series browsed on this device`() = runBlocking {
        coEvery { db.searchSeries(any(), any(), any()) } returns listOf(ContentSeries(960, "Gamma Chronicles", null, "7"))
        val hits = client().searchSeriesOrThrow(acc, "gamma")
        assertEquals(listOf(960), hits.map { it.seriesId })
    }

    private companion object {
        const val EMPTY = """{"js":{"total_items":0,"max_page_items":14,"data":[]}}"""
    }
}
