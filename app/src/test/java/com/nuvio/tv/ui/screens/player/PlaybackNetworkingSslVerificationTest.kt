package com.nuvio.tv.ui.screens.player

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException

class PlaybackNetworkingSslVerificationTest {

    @Test
    fun `verifyPrimaryClientUsesSystemSslAndPreservesSni()`() {
        val primaryClient = PlayerPlaybackNetworking.playbackHttpClient

        // Standard OkHttpClient uses system default SSLSocketFactory
        // rather than an overridden custom SSLContext that breaks SNI and TLS 1.3 on public CDNs.
        assertNotEquals(
            "Primary client must not use custom trust-all HostnameVerifier as default",
            PlayerPlaybackNetworking.trustAllPlaybackHttpClient.hostnameVerifier,
            primaryClient.hostnameVerifier
        )

        // Connection timeouts and retry policies are properly configured
        assertEquals(15_000, primaryClient.connectTimeoutMillis.toLong())
        assertEquals(15_000, primaryClient.readTimeoutMillis.toLong())
        assertTrue(primaryClient.retryOnConnectionFailure)
    }

    @Test
    fun `verifyPrimaryClientSupportsTls13Protocols()`() {
        val defaultContext = SSLContext.getDefault()
        val defaultParams = defaultContext.defaultSSLParameters
        val supportedProtocols = defaultParams.protocols.toList()

        println("Supported JVM SSL Protocols: $supportedProtocols")

        // Verify that TLS 1.3 and TLS 1.2 are supported by the primary SSL context
        assertTrue("SSL context must support TLSv1.3 protocol", supportedProtocols.contains("TLSv1.3"))
        assertTrue("SSL context must support TLSv1.2 protocol", supportedProtocols.contains("TLSv1.2"))
    }

    @Test
    fun `verifyTrustAllClientIsConfiguredForUntrustedLocalFallback()`() {
        val trustAllClient = PlayerPlaybackNetworking.trustAllPlaybackHttpClient

        assertNotNull("Trust-all fallback client must be initialized", trustAllClient)
        assertNotNull("Trust-all client must have custom SSLSocketFactory", trustAllClient.sslSocketFactory)
        assertNotNull("Trust-all client must have custom HostnameVerifier", trustAllClient.hostnameVerifier)

        // Timeouts and retry policies match primary client
        assertEquals(15_000, trustAllClient.connectTimeoutMillis.toLong())
        assertEquals(15_000, trustAllClient.readTimeoutMillis.toLong())
        assertTrue(trustAllClient.retryOnConnectionFailure)
    }

    private val sslMessage = "CertificateNotTrusted: Local self-signed certificate"

    /** Runs the primary client's SSL fallback interceptor over a chain whose request fails TLS. */
    private fun runSslFallback(url: String): Pair<Boolean, Throwable?> {
        var primaryAttempted = false
        val mockChain = object : Interceptor.Chain {
            private val req = Request.Builder().url(url).build()
            override fun request(): Request = req
            override fun proceed(request: Request): Response {
                primaryAttempted = true
                throw SSLException(sslMessage)
            }
            override fun connection(): okhttp3.Connection? = null
            override fun call(): okhttp3.Call = error("Not implemented")
            override fun connectTimeoutMillis(): Int = 15000
            override fun readTimeoutMillis(): Int = 15000
            override fun writeTimeoutMillis(): Int = 15000
            override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit): Interceptor.Chain = this
            override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit): Interceptor.Chain = this
            override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit): Interceptor.Chain = this
        }
        // Find the SSL fallback interceptor in primaryClient (skip the UA fallback interceptor).
        val fallbackInterceptor = PlayerPlaybackNetworking.playbackHttpClient.interceptors
            .firstOrNull { it !is PlayerPlaybackNetworking.UserAgentFallbackInterceptor }
        assertNotNull("Primary client must contain the SSLException fallback interceptor", fallbackInterceptor)
        val caught = runCatching { fallbackInterceptor!!.intercept(mockChain).close() }.exceptionOrNull()
        return primaryAttempted to caught
    }

    @Test
    fun `verifySSLExceptionTriggersAutomaticFallbackToTrustAllClient()`() {
        // Fork: the trust-all retry is for IPTV panel hosts only (76d16ea88), so this upstream case
        // runs against a registered panel host.
        com.nuvio.tv.core.contracts.PlaybackTrustHosts.registerPanelHostPredicate(PANEL_PREDICATE) { it == PANEL_HOST }
        try {
            val (primaryAttempted, caught) = runSslFallback("https://$PANEL_HOST:8443/movie.mp4")
            assertTrue("Primary chain must have been attempted", primaryAttempted)
            assertNotEquals(
                "SSL fallback interceptor must catch the mocked SSLException instead of letting it bubble out",
                sslMessage,
                caught?.message
            )
        } finally {
            com.nuvio.tv.core.contracts.PlaybackTrustHosts.registerPanelHostPredicate(PANEL_PREDICATE) { false }
        }
    }

    @Test
    fun `fork - a non-panel host keeps its SSL failure`() {
        val (primaryAttempted, caught) = runSslFallback("https://local-webdav.server:8443/movie.mp4")
        assertTrue("Primary chain must have been attempted", primaryAttempted)
        assertEquals("no trust-all retry outside IPTV panels", sslMessage, caught?.message)
    }

    private companion object {
        const val PANEL_PREDICATE = "ssl-fallback-panel-test"
        const val PANEL_HOST = "panel.ssl-fallback.test"
    }
}
