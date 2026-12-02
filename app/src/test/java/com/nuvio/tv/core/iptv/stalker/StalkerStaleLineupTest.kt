package com.nuvio.tv.core.iptv.stalker

import android.util.Log
import com.nuvio.tv.core.iptv.PlaylistServerFailover
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.dns.PlaylistDns
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Port of the phone regression (2026-12-02, a 26k-channel Stalker portal on a slow mobile line): a day-old stored
 * lineup made every Live TV visit wait for the whole lineup download, which outlasted the screen's deadline; and
 * callers queued behind the first refresh judged its fresh stamp against the time they STARTED waiting, so one
 * open downloaded the lineup three times. The portal here holds `get_all_channels` until the test releases it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class StalkerStaleLineupTest {

    private lateinit var server: MockWebServer
    private val context = RuntimeEnvironment.getApplication()
    private val contentDb = IptvContentDb(context)
    private val lineupDownloads = AtomicInteger()
    @Volatile private var lineupGate = CountDownLatch(0)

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
                return MockResponse.Builder().code(200).body(respond(q)).build()
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        lineupGate.countDown()
        server.close()
        unmockkStatic(Log::class)
    }

    private fun respond(q: Map<String, String>): String = when (q["action"]) {
        "handshake" -> """{"js":{"token":"T"}}"""
        "get_profile" -> """{"js":{"id":"1","status":0}}"""
        "get_modules" -> """{"js":{"all_modules":[],"disabled_modules":[]}}"""
        "get_genres" -> """{"js":[{"id":"g1","title":"News"},{"id":"g2","title":"Sports"}]}"""
        "get_all_channels" -> {
            lineupDownloads.incrementAndGet()
            lineupGate.await(20, TimeUnit.SECONDS)
            val data = (1..6).joinToString(",") {
                """{"id":"$it","name":"Ch $it","cmd":"ffrt http://localhost/ch/$it","tv_genre_id":"${if (it <= 3) "g1" else "g2"}"}"""
            }
            """{"js":{"data":[$data]}}"""
        }
        else -> """{"js":[]}"""
    }

    private fun account(id: String) = XtreamAccount(
        id = id, name = "portal", baseUrl = "", username = "", password = "",
        sourceType = XtreamAccount.SOURCE_STALKER,
        portalUrl = server.url("/stalker_portal/c/").toString(), macAddress = "00:1A:79:58:B3:A6",
    )

    private fun client() = StalkerClient(
        StalkerSessionManager(OkHttpClient(), PlaylistDns()),
        contentDb,
        PlaylistServerFailover.detached(),
    )

    @Test
    fun `a day-old lineup is shown at once while the portal is still downloading`() = runBlocking {
        val c = client()
        val acc = account("tv-stale-serve")
        assertEquals(2, c.liveCategories(acc).getOrThrow().size)
        assertEquals("the first visit downloads the lineup", 1, lineupDownloads.get())

        c.clock = { System.currentTimeMillis() + 24 * 3_600_000L }
        lineupGate = CountDownLatch(1)
        val categories = withTimeout(3_000) { c.liveCategories(acc).getOrThrow() }
        assertEquals("the stored lineup is served while the refresh is still downloading", 2, categories.size)
        val channels = withTimeout(3_000) { c.liveChannels(acc, "g1").getOrThrow() }
        assertEquals("the stored channels are served too", 3, channels.size)

        lineupGate.countDown()
        c.backgroundRefreshFor(acc.id)?.join()
        assertEquals("one background refresh, not one per reader", 2, lineupDownloads.get())
    }

    @Test
    fun `callers queued behind a lineup fetch do not download it again`() = runBlocking {
        val c = client()
        val acc = account("tv-stale-race")
        lineupGate = CountDownLatch(1)
        val readers = listOf(
            async(kotlinx.coroutines.Dispatchers.IO) { c.liveCategories(acc).getOrThrow().size },
            async(kotlinx.coroutines.Dispatchers.IO) { c.liveChannels(acc, "g1").getOrThrow().size },
            async(kotlinx.coroutines.Dispatchers.IO) { c.liveChannels(acc, null).getOrThrow().size },
        )
        delay(500)
        lineupGate.countDown()
        assertEquals(listOf(2, 3, 6), readers.awaitAll())
        assertEquals("the lineup is downloaded once for all three readers", 1, lineupDownloads.get())
    }
}
