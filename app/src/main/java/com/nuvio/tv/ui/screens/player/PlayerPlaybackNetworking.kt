package com.nuvio.tv.ui.screens.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.nuvio.tv.core.contracts.PlaybackTlsClass
import com.nuvio.tv.core.contracts.PlaybackTrustHosts
import com.nuvio.tv.core.network.IPv4FirstDns
import com.nuvio.tv.core.network.PlaybackSocketFactory
import com.nuvio.tv.core.player.Http2RetryPolicy
import com.nuvio.tv.core.player.UserAgentFallbackPolicy
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

internal object PlayerPlaybackNetworking {
    private const val LOOPBACK_READ_TIMEOUT_SECONDS = 65L

    private val trustAllManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    // Unverified TLS is only ever used for an IPTV panel host (panels commonly present self-signed or
    // mismatched certificates). The verifier runs on EVERY hop, redirects included, so a panel redirecting
    // to a media server, an add-on or any other host is refused.
    private fun isPermissivePanel(host: String?): Boolean =
        PlaybackTrustHosts.classify(host) == PlaybackTlsClass.PermissivePanel

    private val playbackHostnameVerifier = HostnameVerifier { host, _ -> isPermissivePanel(host) }

    internal const val FALLBACK_USER_AGENT = "TuvoraPlayer/1.0"
    internal val UA_REJECTION_CODES = setOf(428, 403)
    private const val FALLBACK_UA_HOSTS_MAX = 64

    /**
     * Hosts that rejected a browser (Mozilla) User-Agent with 428/403 and accepted
     * [FALLBACK_USER_AGENT]. Kept in memory only (never persisted) so later range/segment
     * requests and MPV loads skip the failing browser-UA attempt. Bounded in size.
     */
    private val fallbackUaHosts: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private object FallbackUserAgentTag

    internal val userAgentFallbackInterceptor: Interceptor = UserAgentFallbackInterceptor()

    private val sslContext: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
        }
    }

    /**
     * Fallback OkHttpClient with unverified certificates, for IPTV panel hosts only
     * ([PlaybackTrustHosts]); its hostname verifier refuses every other host.
     */
    internal val trustAllPlaybackHttpClient: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(IPv4FirstDns())
            .socketFactory(PlaybackSocketFactory)
            .eventListenerFactory(PlaybackConnectionEvents)
            .sslSocketFactory(sslContext.socketFactory, trustAllManager)
            .hostnameVerifier(playbackHostnameVerifier)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Primary OkHttpClient using standard system SSL certificates and full SNI support.
     * Falls back to [trustAllPlaybackHttpClient] after an [SSLException] only when the host is an
     * IPTV panel; every other host (media servers, add-ons, CDNs, unknown) keeps its SSL failure.
     */
    internal val playbackHttpClient: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        val http1Client = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .dns(IPv4FirstDns())
            .socketFactory(PlaybackSocketFactory)
            .eventListenerFactory(PlaybackConnectionEvents)
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .addInterceptor(userAgentFallbackInterceptor)
            .addInterceptor { chain ->
                val request = chain.request()
                try {
                    chain.proceed(request)
                } catch (e: SSLException) {
                    if (!isPermissivePanel(request.url.host)) throw e
                    trustAllPlaybackHttpClient.newCall(request).execute()
                }
            }
            // Innermost application interceptor: notes the final answer's classes (12-13, PlaybackResponseLedger).
            .addInterceptor(PlaybackResponseSniffer)
            .build()
        withHttp2Fallback(
            http1Client = http1Client,
            retryCodes = HTTP2_UPGRADE_ONLY_CODES
        )
    }

    internal fun isBrowserUserAgent(userAgent: String?): Boolean =
        userAgent?.trim()?.startsWith("Mozilla/", ignoreCase = true) == true

    internal fun effectiveUserAgent(headers: Map<String, String>): String =
        headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) && it.value.isNotBlank() }
            ?.value
            ?.trim()
            ?: PlayerMediaSourceFactory.DEFAULT_USER_AGENT

    internal fun withFallbackUserAgent(headers: Map<String, String>): Map<String, String> {
        val updated = LinkedHashMap<String, String>(headers.size + 1)
        headers.forEach { (key, value) ->
            if (!key.equals("User-Agent", ignoreCase = true)) {
                updated[key] = value
            }
        }
        updated["User-Agent"] = FALLBACK_USER_AGENT
        return updated
    }

    internal fun shouldRetryWithFallbackUserAgent(
        httpStatus: Int?,
        headers: Map<String, String>,
        alreadyRetried: Boolean
    ): Boolean = !alreadyRetried &&
        httpStatus in UA_REJECTION_CODES &&
        isBrowserUserAgent(effectiveUserAgent(headers))

    internal fun resolvePlaybackHeadersForUrl(
        url: String,
        headers: Map<String, String>
    ): Map<String, String> {
        if (!isFallbackUserAgentHost(url)) return headers
        if (!isBrowserUserAgent(effectiveUserAgent(headers))) return headers
        return withFallbackUserAgent(headers)
    }

    internal fun isFallbackUserAgentHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
        return host in fallbackUaHosts
    }

    internal fun rememberFallbackUserAgentHost(url: String) {
        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return
        rememberFallbackUserAgentHostName(host)
    }

    private fun rememberFallbackUserAgentHostName(host: String) {
        if (isLoopbackHost(host)) return
        if (fallbackUaHosts.size >= FALLBACK_UA_HOSTS_MAX) fallbackUaHosts.clear()
        fallbackUaHosts.add(host)
    }

    internal fun clearFallbackUserAgentHostsForTest() {
        fallbackUaHosts.clear()
    }

    private fun withFallbackUserAgent(request: Request): Request =
        request.newBuilder()
            .header("User-Agent", FALLBACK_USER_AGENT)
            .tag(FallbackUserAgentTag::class.java, FallbackUserAgentTag)
            .build()

    internal class UserAgentFallbackInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            // Fork: an IPTV panel or media-server request is never repeated with another agent (a 403 there is
            // "spent" or an auth answer, and a repeat is one more request on a possibly single-use URL).
            if (!UserAgentFallbackPolicy.allowed(
                    host = request.url.host,
                    singleUseLink = false,
                    playlistDnsInUse = false,
                    isPanelHost = PlaybackTrustHosts::isPanelHost,
                    isMediaServerHost = PlaybackTrustHosts::isMediaServerHost,
                )
            ) {
                return chain.proceed(request)
            }
            val initialUa = request.header("User-Agent")
            val initialHost = request.url.host.lowercase(Locale.ROOT)
            if (isBrowserUserAgent(initialUa) && initialHost in fallbackUaHosts) {
                val cachedResponse = chain.proceed(withFallbackUserAgent(request))
                if (cachedResponse.code !in UA_REJECTION_CODES) {
                    return cachedResponse
                }
                fallbackUaHosts.remove(initialHost)
                cachedResponse.close()
                return chain.proceed(request)
            }

            val response = chain.proceed(request)
            val sentUa = initialUa ?: response.networkResponse?.request?.header("User-Agent")
            if (response.code !in UA_REJECTION_CODES || !isBrowserUserAgent(sentUa)) {
                return response
            }

            val rejectedHost = response.request.url.host.lowercase(Locale.ROOT)
            response.close()
            val retry = chain.proceed(withFallbackUserAgent(request))
            if (retry.isSuccessful) {
                rememberFallbackUserAgentHostName(rejectedHost)
            }
            return retry
        }
    }

    /**
     * Hosts that rejected an HTTP/1.1 request with 403 or 426 (Upgrade Required) but accepted
     * the same request over HTTP/2. Kept in memory only (never persisted) so later requests to
     * that host skip the failing HTTP/1.1 attempt. Bounded so it can never grow without limit.
     */
    private val http2Hosts: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private const val HTTP2_HOSTS_MAX = 64
    private val HTTP2_UPGRADE_ONLY_CODES = setOf(426)
    private val HTTP2_PROXY_FALLBACK_CODES = setOf(403, 426)

    private object Http2DelegatedTag

    internal fun clearHttp2HostsForTest() {
        http2Hosts.clear()
    }

    /**
     * Playback stays on HTTP/1.1 by default. If an HTTPS request gets a protocol-upgrade refusal
     * (426 Upgrade Required on any playback client, or 403 on streams carrying addon proxyHeaders),
     * it is repeated once over HTTP/2 (ALPN, falling back to HTTP/1.1). A successful retry marks
     * the host so subsequent requests go straight to HTTP/2. Cleartext URLs never negotiate HTTP/2
     * and are left alone. If the retry also fails, the original response is returned unchanged.
     */
    private class Http2FallbackInterceptor(
        private val http2Client: OkHttpClient,
        private val retryCodes: Set<Int>,
        private val singleUseLink: Boolean,
        private val playlistDnsInUse: Boolean,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (request.tag(Http2DelegatedTag::class.java) != null) {
                return chain.proceed(request)
            }
            // Fork: an IPTV / Stalker / own-source / single-use link is never repeated (a 403/426 there
            // is "spent", and the repeat is another request on a single-use URL). See Http2RetryPolicy.
            val host = request.url.host
            if (!Http2RetryPolicy.allowed(
                    isHttps = request.url.isHttps,
                    host = host,
                    singleUseLink = singleUseLink,
                    playlistDnsInUse = playlistDnsInUse,
                    isPanelHost = PlaybackTrustHosts::isPanelHost,
                    isMediaServerHost = PlaybackTrustHosts::isMediaServerHost,
                )
            ) {
                // Tagged, so an inner (base-client) fallback cannot repeat it either.
                return chain.proceed(
                    request.newBuilder().tag(Http2DelegatedTag::class.java, Http2DelegatedTag).build()
                )
            }
            if (host in http2Hosts) return http2Client.newCall(request).execute()

            val forwarded = request.newBuilder()
                .tag(Http2DelegatedTag::class.java, Http2DelegatedTag)
                .build()
            val response = chain.proceed(forwarded)
            if (response.code !in retryCodes) return response

            val retry = try {
                http2Client.newCall(request).execute()
            } catch (e: IOException) {
                return response
            }
            return if (retry.isSuccessful) {
                if (http2Hosts.size >= HTTP2_HOSTS_MAX) http2Hosts.clear()
                http2Hosts.add(host)
                response.close()
                retry
            } else {
                retry.close()
                response
            }
        }
    }

    /**
     * The default network changed ([com.nuvio.tv.core.network.PlaybackNetworkSwitchPolicy]): close pooled idle
     * connections so the next request opens on the new network. VOD clients are `newBuilder()`s of
     * [playbackHttpClient] on [NuvioExoPlayerPerformanceHelper.sharedConnectionPool]; panels use the trust-all client.
     */
    internal fun releaseIdleConnections() {
        runCatching { NuvioExoPlayerPerformanceHelper.sharedConnectionPool.evictAll() }
        runCatching { playbackHttpClient.connectionPool.evictAll() }
        runCatching { trustAllPlaybackHttpClient.connectionPool.evictAll() }
    }

    /**
     * Abort the VOD reads in flight so Media3's load retry (and the parallel-range chunk retry) re-opens them on the
     * new network. Every VOD client shares these two dispatchers. Loopback reads (local relays) are on no network.
     */
    internal fun cancelInFlightCalls() {
        listOf(playbackHttpClient.dispatcher, trustAllPlaybackHttpClient.dispatcher).forEach { dispatcher ->
            dispatcher.runningCalls()
                .filterNot { isLoopbackHost(it.request().url.host) }
                .forEach { it.cancel() }
        }
    }

    private fun isLoopbackHost(host: String): Boolean = when (host.trim('[', ']').lowercase()) {
        "127.0.0.1", "localhost", "::1" -> true
        else -> false
    }

    private fun withHttp2Fallback(
        http1Client: OkHttpClient,
        retryCodes: Set<Int>,
        singleUseLink: Boolean = false,
        playlistDnsInUse: Boolean = false,
    ): OkHttpClient {
        // Same client (same pool, dispatcher, SSL fallback, cookieJar and network interceptors)
        // but allowed to negotiate HTTP/2. It does not contain Http2FallbackInterceptor (so it
        // cannot loop) or UserAgentFallbackInterceptor (so a UA rejection cannot falsely mark a
        // host as HTTP/2).
        val http2Client = http1Client.newBuilder()
            .apply {
                interceptors().removeAll {
                    it is UserAgentFallbackInterceptor || it is Http2FallbackInterceptor
                }
            }
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .build()
        val builder = http1Client.newBuilder()
        val interceptor = Http2FallbackInterceptor(http2Client, retryCodes, singleUseLink, playlistDnsInUse)
        val existingIndex = builder.interceptors().indexOfFirst { it is Http2FallbackInterceptor }
        if (existingIndex >= 0) {
            // Place caller-scoped fallback before the base interceptor so the caller's http2Client
            // (which includes proxyHeaders / custom socketFactory / cookieJar) owns both the
            // http2Hosts fast path and the retry, while Http2DelegatedTag makes inner ones no-ops.
            builder.interceptors().add(existingIndex, interceptor)
        } else {
            builder.addInterceptor(interceptor)
        }
        return builder.build()
    }

    /** True when any HTTP/2 fallback (base or caller-scoped) rides on [client]. For the wiring tests. */
    internal fun hasHttp2Fallback(client: OkHttpClient): Boolean =
        client.interceptors.any { it is Http2FallbackInterceptor }

    /**
     * [client] resolving through an IPTV playlist's own [dns] (the parallel-chunk client). Its HTTP/2 fallbacks are
     * stripped: their retry clients resolve with the default DNS, so a retry would bypass the playlist's resolver.
     */
    internal fun withPlaylistDns(client: OkHttpClient, dns: okhttp3.Dns): OkHttpClient =
        client.newBuilder().dns(dns).withoutHttp2Fallback().build()

    private fun OkHttpClient.Builder.withoutHttp2Fallback(): OkHttpClient.Builder = apply {
        interceptors().removeAll { it is Http2FallbackInterceptor }
    }

    internal fun withHttp2On403Fallback(
        http1Client: OkHttpClient,
        singleUseLink: Boolean = false,
        playlistDnsInUse: Boolean = false,
    ): OkHttpClient = withHttp2Fallback(http1Client, HTTP2_PROXY_FALLBACK_CODES, singleUseLink, playlistDnsInUse)

    internal fun withHttp2On426Fallback(
        http1Client: OkHttpClient,
        singleUseLink: Boolean = false,
        playlistDnsInUse: Boolean = false,
    ): OkHttpClient = withHttp2Fallback(http1Client, HTTP2_UPGRADE_ONLY_CODES, singleUseLink, playlistDnsInUse)

    /**
     * [dns]: the IPTV playlist's own resolver (DNS-over-HTTPS) for its VOD; null keeps the default
     * IPv4-first system DNS.
     */
    fun createHttpClient(
        defaultHeaders: Map<String, String> = emptyMap(),
        useLongReadTimeout: Boolean = false,
        dns: okhttp3.Dns? = null,
        singleUseLink: Boolean = false
    ): OkHttpClient {
        val builder = playbackHttpClient.newBuilder()
        if (dns != null) builder.dns(dns)
        // Fork: a single-use link or a playlist-DNS (IPTV) stream never gets the second-agent retry.
        if (!UserAgentFallbackPolicy.allowed(
                host = null,
                singleUseLink = singleUseLink,
                playlistDnsInUse = dns != null,
                isPanelHost = { false },
                isMediaServerHost = { false },
            )
        ) {
            builder.interceptors().removeAll { it is UserAgentFallbackInterceptor }
        }
        // Fork (sync 21): the shared client's base HTTP/2 fallback is built unguarded (singleUseLink=false,
        // playlistDnsInUse=false). Its retry repeats the request (a second use of a single-use link) through a
        // client on the system DNS (bypassing the playlist's DoH). Such a stream gets no HTTP/2 fallback at all.
        val mayCarryHttp2Fallback = Http2RetryPolicy.clientMayCarryFallback(singleUseLink = singleUseLink, playlistDnsInUse = dns != null)
        if (!mayCarryHttp2Fallback) builder.withoutHttp2Fallback()
        if (useLongReadTimeout) {
            builder.readTimeout(LOOPBACK_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
        val proxyHeaders = defaultHeaders.filterKeys { key ->
            !key.equals("Range", ignoreCase = true)
        }
        if (proxyHeaders.isNotEmpty()) {
            builder.addNetworkInterceptor { chain ->
                val request = chain.request()
                val next = request.newBuilder()
                val usingFallbackUa = request.tag(FallbackUserAgentTag::class.java) != null
                for ((key, value) in proxyHeaders) {
                    if (usingFallbackUa && key.equals("User-Agent", ignoreCase = true)) continue
                    next.header(key, value)
                }
                chain.proceed(next.build())
            }
        }
        val http1Client = builder
            .let { NuvioExoPlayerPerformanceHelper.applyNetworkOptimizations(it) }
            .build()
        if (proxyHeaders.isEmpty() || !mayCarryHttp2Fallback) return http1Client

        return withHttp2On403Fallback(http1Client, singleUseLink, playlistDnsInUse = dns != null)
    }

    @UnstableApi
    fun createHttpDataSourceFactory(
        defaultHeaders: Map<String, String> = emptyMap(),
        useLongReadTimeout: Boolean = false,
        dns: okhttp3.Dns? = null,
        singleUseLink: Boolean = false
    ): DataSource.Factory {
        val requestHeaders = defaultHeaders.mapNotNull { (rawKey, rawValue) ->
            val key = rawKey.trim()
            val value = rawValue.trim()
            if (key.isEmpty() || value.isEmpty() || key.equals("Range", ignoreCase = true)) {
                null
            } else {
                key to value
            }
        }.toMap()
        val client = createHttpClient(requestHeaders, useLongReadTimeout, dns, singleUseLink)
        val httpFactory = OkHttpDataSource.Factory(client).apply {
            setDefaultRequestProperties(requestHeaders)
            if (requestHeaders.none { it.key.equals("User-Agent", ignoreCase = true) }) {
                setUserAgent(PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
            }
        }
        return LoggingDataSourceFactory(httpFactory, "HTTP")
    }

    @UnstableApi
    fun createDataSourceFactory(
        context: android.content.Context,
        defaultHeaders: Map<String, String> = emptyMap(),
        dns: okhttp3.Dns? = null,
        singleUseLink: Boolean = false
    ): DataSource.Factory {
        return DefaultDataSource.Factory(context, createHttpDataSourceFactory(defaultHeaders, dns = dns, singleUseLink = singleUseLink))
    }

    fun openConnection(
        url: String,
        headers: Map<String, String>,
        method: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        range: String? = null
    ): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = method
            setRequestProperty("User-Agent", headers["User-Agent"] ?: PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
            headers.forEach { (key, value) ->
                if (key.equals("Range", ignoreCase = true)) return@forEach
                if (key.equals("User-Agent", ignoreCase = true)) return@forEach
                setRequestProperty(key, value)
            }
            range?.let { setRequestProperty("Range", it) }
        }
    }
}
