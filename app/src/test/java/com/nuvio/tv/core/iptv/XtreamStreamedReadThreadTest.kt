package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.network.TextCallTimeout
import com.nuvio.tv.data.remote.api.XtreamApi
import com.nuvio.tv.data.remote.dto.FlexIntAdapter
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.util.concurrent.Executors

/**
 * Live guide past window: `get_simple_data_table` is a streamed panel read launched from the ViewModel (Main). After the
 * suspend Retrofit call resumes, the body used to be read by blocking okio ON THE CALLER'S THREAD, which on Android's
 * main thread is a NetworkOnMainThreadException (PostHog `iptv_load` surface=guide_history, error_type
 * NetworkOnMainThreadException: 846 events from ~140 devices in four days, versions 1.25 to 1.29). Every streamed panel
 * read (`streamedPanel`, which `historicalEpgInto` and the index builds share) must parse on IO, never the caller's thread.
 */
class XtreamStreamedReadThreadTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { runCatching { server.close() } }

    @Test
    fun `a streamed panel read parses its body off the caller thread`() {
        server.enqueue(
            MockResponse.Builder()
                .body("""[{"stream_id":1,"name":"One","category_id":"1"},{"stream_id":2,"name":"Two","category_id":"1"}]""")
                .build(),
        )
        val moshi = Moshi.Builder().add(FlexIntAdapter).add(KotlinJsonAdapterFactory()).build()
        val api = Retrofit.Builder()
            .baseUrl("https://placeholder.nuvio.tv/")
            .callFactory(TextCallTimeout.callFactory(OkHttpClient()))
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build().create(XtreamApi::class.java)
        val client = XtreamClient(api, OkHttpClient(), moshi, com.nuvio.tv.core.iptv.dns.PlaylistDns(), PlaylistServerFailover.detached())
        val acc = XtreamAccount(
            id = "main-like", name = "main-like", baseUrl = server.url("/").toString().trimEnd('/'), username = "u", password = "p",
        )

        val callerPool = Executors.newSingleThreadExecutor { Thread(it, CALLER_THREAD) }
        val sinkThreads = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        try {
            val count = runBlocking(callerPool.asCoroutineDispatcher()) {
                client.liveIndexItemsInto(acc, null) { sinkThreads += Thread.currentThread().name }
            }
            assertTrue("the lineup streamed: $count", count.isSuccess)
            assertEquals("both rows reached the sink", 2, count.getOrThrow())
            assertTrue("the sink was called", sinkThreads.isNotEmpty())
            assertNotEquals(
                "the body was parsed on the caller (UI-like) thread",
                setOf(CALLER_THREAD),
                sinkThreads.toSet(),
            )
            assertTrue("no row was parsed on the caller thread: $sinkThreads", CALLER_THREAD !in sinkThreads)
        } finally {
            callerPool.shutdownNow()
        }
    }

    private companion object {
        const val CALLER_THREAD = "guide-history-main-like"
    }
}
