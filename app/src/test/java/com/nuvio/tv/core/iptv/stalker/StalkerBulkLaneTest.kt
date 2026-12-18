package com.nuvio.tv.core.iptv.stalker

import android.util.Log
import com.nuvio.tv.core.iptv.XtreamAccount
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * B294 (reopened 12-18): the whole-lineup download (`get_all_channels`) and the bulk guide (`get_epg_info`)
 * each held one of the session's two request slots for their entire download. With both in flight, the
 * Movies and Series category lists queued behind them until the IPTV page's deadline - "Series never
 * load", and Movies too. A long download must never take the last slot ([StalkerRequestLanes]).
 */
class StalkerBulkLaneTest {

    private lateinit var server: MockWebServer
    private val release = CountDownLatch(1)
    private val bulkArrived = CountDownLatch(1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.d(any(), any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.isLoggable(any(), any()) } returns false

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.url.queryParameter("action")) {
                    "handshake" -> """{"js":{"token":"T"}}"""
                    "get_profile" -> """{"js":{"watchdog_timeout":120}}"""
                    "get_categories" -> """{"js":[{"id":"7","title":"Action"}]}"""
                    "get_all_channels", "get_epg_info" -> {
                        // A slow portal still computing a whole-catalog reply.
                        bulkArrived.countDown()
                        release.await(30, TimeUnit.SECONDS)
                        """{"js":[]}"""
                    }
                    else -> """{"js":[]}"""
                }
                return MockResponse.Builder().code(200).body(body).build()
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        release.countDown()
        scope.cancel()
        server.close()
        unmockkStatic(Log::class)
    }

    @Test
    fun `category lists still load while the lineup and the guide are both downloading`() = runBlocking {
        val account = XtreamAccount(
            id = "b294-lanes", name = "portal", baseUrl = "", username = "", password = "",
            sourceType = "stalker",
            portalUrl = server.url("/").toString().trimEnd('/'),
            macAddress = "00:1A:79:58:B3:A7",
        )
        val client = OkHttpClient.Builder()
            .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 64 })
            .build()
        val session = StalkerSession(account, client)
        // Authenticate first, so the bulk calls below are the only traffic in flight.
        session.request(mapOf("type" to "itv", "action" to "get_genres"))

        scope.launch { runCatching { session.request(mapOf("type" to "itv", "action" to "get_all_channels")) } }
        assertTrue("the lineup download should reach the portal", bulkArrived.await(5, TimeUnit.SECONDS))
        scope.launch { runCatching { session.request(mapOf("type" to "itv", "action" to "get_epg_info", "period" to "3")) } }
        Thread.sleep(500)   // give the guide its chance to take the second slot (the old behaviour)

        val movies = withTimeoutOrNull(5_000) { session.request(mapOf("type" to "vod", "action" to "get_categories")) }
        assertNotNull("get_categories must not wait behind two running bulk downloads", movies)
        val series = withTimeoutOrNull(5_000) { session.request(mapOf("type" to "series", "action" to "get_categories")) }
        assertNotNull("a second category list must not wait either", series)
    }
}
