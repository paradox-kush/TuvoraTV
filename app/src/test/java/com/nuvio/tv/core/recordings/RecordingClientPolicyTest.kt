package com.nuvio.tv.core.recordings

import com.nuvio.tv.core.recordings.internal.RecordingClientPolicy
import okhttp3.OkHttpClient
import org.junit.Assert.assertSame
import kotlinx.coroutines.runBlocking
import org.junit.Test

class RecordingClientPolicyTest {
    private val base = OkHttpClient()
    private val doh = OkHttpClient()
    private val providers = mapOf("cf" to "cloudflare", "sys" to "system")
    // Mirrors PlaylistDns.clientFor: System (or unknown) keeps the base client.
    private fun pick(source: String?, stored: Map<String, String> = emptyMap(), warm: Boolean = true) = runBlocking {
        RecordingClientPolicy.pick(
            sourceId = source, base = base, providerFor = { if (warm) providers[it] else null },
            loadProviderFor = { stored[it] },
            dohClientFor = { b, p -> if (p == "cloudflare") doh else b },
        )
    }

    @Test fun `a Cloudflare playlist gets the DoH client`() = assertSame("doh client", doh, pick("cf"))
    @Test fun `a System playlist gets the base client`() = assertSame("base client", base, pick("sys"))
    @Test fun `a deleted playlist gets the base client`() = assertSame("base client", base, pick("gone"))
    @Test fun `a recording with no playlist gets the base client`() = assertSame("base client", base, pick(null))

    /** RED before: the alarm cold-starts the app, the in-memory lookup is still empty, and the DoH choice was lost. */
    @Test fun `a cold start reads the playlist's DNS from storage`() =
        assertSame("doh client after a cold start", doh, pick("cf", stored = mapOf("cf" to "cloudflare"), warm = false))

    @Test fun `a cold start with the playlist gone keeps the base client`() =
        assertSame("base client", base, pick("cf", stored = emptyMap(), warm = false))
}
