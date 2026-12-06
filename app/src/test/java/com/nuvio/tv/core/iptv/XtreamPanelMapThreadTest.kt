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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * B322: mapping a whole Xtream lineup (stream URLs, separator filtering) must not run on the caller's
 * thread. Two ANRs had the MAIN thread inside the `liveChannels` mapping lambda.
 */
class XtreamPanelMapThreadTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { runCatching { server.close() } }

    @Test
    fun `liveChannels maps the lineup on the map dispatcher and not on the caller thread`() {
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

        val mapPool = Executors.newSingleThreadExecutor { Thread(it, "b322-map") }
        val callerPool = Executors.newSingleThreadExecutor { Thread(it, "b322-main-like") }
        val mapThreads = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val delegate = mapPool.asCoroutineDispatcher()
        val dispatches = AtomicInteger()
        client.mapDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                dispatches.incrementAndGet()
                delegate.dispatch(context, Runnable { mapThreads += Thread.currentThread().name; block.run() })
            }
        }
        val acc = XtreamAccount(
            id = "b322", name = "b322", baseUrl = server.url("/").toString().trimEnd('/'), username = "u", password = "p",
        )

        try {
            val result = runBlocking(callerPool.asCoroutineDispatcher()) { client.liveChannels(acc, null) }
            assertTrue("the lineup loaded: $result", result.isSuccess)
            assertEquals("both rows mapped", 2, result.getOrThrow().size)
            assertTrue("the mapping went through the map dispatcher", dispatches.get() > 0)
            assertEquals("the mapping ran only on the map thread, not the caller's", setOf("b322-map"), mapThreads.toSet())
        } finally {
            mapPool.shutdownNow(); callerPool.shutdownNow()
        }
    }
}
