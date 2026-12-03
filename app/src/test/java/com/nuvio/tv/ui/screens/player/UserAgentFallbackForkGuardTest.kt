package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.contracts.PlaybackTrustHosts
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Fork guard on upstream's 403/428 User-Agent fallback: an IPTV panel host, a single-use link and a playlist
 * with its own resolver never get the second request (UserAgentFallbackPolicy).
 */
class UserAgentFallbackForkGuardTest {

    @Before
    fun setUp() {
        PlayerPlaybackNetworking.clearFallbackUserAgentHostsForTest()
        PlaybackTrustHosts.registerPanelHostPredicate(PANEL_PREDICATE) { it == PANEL_HOST }
    }

    @After
    fun tearDown() {
        PlayerPlaybackNetworking.clearFallbackUserAgentHostsForTest()
        // Replaces the test predicate (same name) with one that matches nothing.
        PlaybackTrustHosts.registerPanelHostPredicate(PANEL_PREDICATE) { false }
    }

    @Test
    fun `a 403 from an IPTV panel host is returned as is with no second request`() {
        val seen = mutableListOf<String?>()
        val client = OkHttpClient.Builder()
            .addInterceptor(PlayerPlaybackNetworking.UserAgentFallbackInterceptor())
            .addInterceptor { chain ->
                seen += chain.request().header("User-Agent")
                fakeResponse(chain.request(), 403)
            }
            .build()

        val request = Request.Builder()
            .url("https://$PANEL_HOST/live/user/pass/1.ts")
            .header("User-Agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
            .build()
        client.newCall(request).execute().use { assertEquals("status", 403, it.code) }

        assertEquals("one request only", listOf(PlayerMediaSourceFactory.DEFAULT_USER_AGENT), seen)
    }

    @Test
    fun `single-use and playlist-DNS clients carry no User-Agent fallback interceptor`() {
        fun hasFallback(client: OkHttpClient) =
            client.interceptors.any { it is PlayerPlaybackNetworking.UserAgentFallbackInterceptor }

        assertEquals("plain add-on client keeps it", true, hasFallback(PlayerPlaybackNetworking.createHttpClient()))
        assertEquals(
            "single-use link",
            false,
            hasFallback(PlayerPlaybackNetworking.createHttpClient(singleUseLink = true))
        )
        assertEquals(
            "playlist DNS",
            false,
            hasFallback(PlayerPlaybackNetworking.createHttpClient(dns = okhttp3.Dns.SYSTEM))
        )
        assertEquals(
            "single-use link with proxy headers",
            false,
            hasFallback(
                PlayerPlaybackNetworking.createHttpClient(
                    defaultHeaders = mapOf("Referer" to "https://addon.example/"),
                    singleUseLink = true
                )
            )
        )
    }

    private fun fakeResponse(request: Request, code: Int): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Rejected")
        .body("no".toResponseBody("text/plain".toMediaType()))
        .build()

    private companion object {
        const val PANEL_PREDICATE = "ua-fallback-fork-guard-test"
        const val PANEL_HOST = "panel.ua-guard.test"
    }
}
