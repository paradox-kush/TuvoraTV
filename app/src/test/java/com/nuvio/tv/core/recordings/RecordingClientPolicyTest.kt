package com.nuvio.tv.core.recordings

import com.nuvio.tv.core.recordings.internal.RecordingClientPolicy
import okhttp3.OkHttpClient
import org.junit.Assert.assertSame
import org.junit.Test

class RecordingClientPolicyTest {
    private val base = OkHttpClient()
    private val doh = OkHttpClient()
    private val providers = mapOf("cf" to "cloudflare", "sys" to "system")
    // Mirrors PlaylistDns.clientFor: System (or unknown) keeps the base client.
    private fun pick(source: String?) = RecordingClientPolicy.pick(
        sourceId = source, base = base, providerFor = { providers[it] },
        dohClientFor = { b, p -> if (p == "cloudflare") doh else b },
    )

    @Test fun `a Cloudflare playlist gets the DoH client`() = assertSame("doh client", doh, pick("cf"))
    @Test fun `a System playlist gets the base client`() = assertSame("base client", base, pick("sys"))
    @Test fun `a deleted playlist gets the base client`() = assertSame("base client", base, pick("gone"))
    @Test fun `a recording with no playlist gets the base client`() = assertSame("base client", base, pick(null))
}
