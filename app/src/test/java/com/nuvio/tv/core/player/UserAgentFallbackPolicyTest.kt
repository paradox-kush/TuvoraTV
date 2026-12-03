package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Test

class UserAgentFallbackPolicyTest {
    private val panels = setOf("panel.example.com", "cdn.iptv.example.net")
    private val servers = setOf("media.example.org")

    private fun allowed(
        host: String? = "addon.example.com",
        singleUse: Boolean = false,
        playlistDns: Boolean = false,
    ) = UserAgentFallbackPolicy.allowed(host, singleUse, playlistDns, { it in panels }, { it in servers })

    @Test
    fun `an add-on or CDN stream may retry with the fallback agent`() {
        assertEquals("add-on stream", true, allowed())
    }

    @Test
    fun `an IPTV panel host is never retried because its 403 means spent or expired`() {
        assertEquals("panel host", false, allowed(host = "panel.example.com"))
        assertEquals("noted IPTV CDN host, normalized", false, allowed(host = "[CDN.IPTV.example.net.]"))
    }

    @Test
    fun `a media server host is never retried`() {
        assertEquals("media server", false, allowed(host = "media.example.org"))
    }

    @Test
    fun `a single-use link or a playlist with its own resolver is never retried`() {
        assertEquals("single use", false, allowed(singleUse = true))
        assertEquals("playlist dns", false, allowed(playlistDns = true))
        assertEquals("client-level single use", false, allowed(host = null, singleUse = true))
    }

    @Test
    fun `the client-level check with no host decides on the link flags only`() {
        assertEquals("client level", true, allowed(host = null))
    }

    @Test
    fun `a blank host is refused`() {
        assertEquals("blank host", false, allowed(host = " "))
    }
}
