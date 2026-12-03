package com.nuvio.tv.core.player

import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import org.junit.Assert.assertEquals
import org.junit.Test

/** F100: "Show IPTV sources first" ordering and the autoplay pick that follows it. */
class StreamAutoPlaySelectorIptvFirstTest {

    private val torrentio = group("Torrentio", "addon", "https://t.example/1.m3u8")
    private val otherAddon = group("OtherAddon", "addon", "https://o.example/1.m3u8")
    private val plugin = group("SomePlugin", null, "https://p.example/1.m3u8")
    private val server = group("Jellyfin", "media_server", "https://j.example/1.m3u8")
    private val xtream = group("My Xtream", "iptv", "https://x.example/1.mp4")
    private val stalker = group("My Stalker", "iptv", "stalker-deferred:abc")
    private val installed = listOf("Torrentio", "OtherAddon")

    @Test
    fun `iptv groups come first when the setting is on`() {
        val ordered = StreamAutoPlaySelector.orderAddonStreams(
            streams = listOf(torrentio, otherAddon, plugin, xtream),
            installedOrder = installed,
            iptvFirst = true
        )
        assertEquals("IPTV leads, then today's order", listOf(xtream, torrentio, otherAddon, plugin), ordered)
    }

    @Test
    fun `order is unchanged when the setting is off`() {
        val input = listOf(xtream, plugin, otherAddon, torrentio, server)
        val off = StreamAutoPlaySelector.orderAddonStreams(input, installed)
        assertEquals(
            "today's order: installed addons by rank, then everything else in arrival order",
            listOf(torrentio, otherAddon, xtream, plugin, server),
            off
        )
        assertEquals("explicit false equals default", off,
            StreamAutoPlaySelector.orderAddonStreams(input, installed, iptvFirst = false))
    }

    @Test
    fun `iptv groups keep their relative order and beat preferred media servers`() {
        val ordered = StreamAutoPlaySelector.orderAddonStreams(
            streams = listOf(torrentio, stalker, server, xtream),
            installedOrder = installed,
            preferredNames = setOf("Jellyfin"),
            iptvFirst = true
        )
        assertEquals(
            "stalker then xtream as they arrived, then preferred server, then addons",
            listOf(stalker, xtream, server, torrentio),
            ordered
        )
    }

    @Test
    fun `media servers are not treated as iptv`() {
        val ordered = StreamAutoPlaySelector.orderAddonStreams(
            streams = listOf(server, torrentio, xtream),
            installedOrder = installed,
            iptvFirst = true
        )
        assertEquals(listOf(xtream, torrentio, server), ordered)
    }

    @Test
    fun `autoplay picks the iptv stream first when on and the addon stream when off`() {
        val groups = listOf(torrentio, xtream)
        fun pick(iptvFirst: Boolean): Stream? = StreamAutoPlaySelector.selectAutoPlayStream(
            streams = StreamAutoPlaySelector.orderAddonStreams(groups, installed, iptvFirst = iptvFirst)
                .flatMap { it.streams },
            mode = StreamAutoPlayMode.FIRST_STREAM,
            regexPattern = "",
            source = StreamAutoPlaySource.ALL_SOURCES,
            installedAddonNames = installed.toSet(),
            selectedAddons = emptySet(),
            selectedPlugins = emptySet()
        )
        assertEquals("on: IPTV copy autoplays", xtream.streams.first(), pick(true))
        assertEquals("off: add-on copy autoplays", torrentio.streams.first(), pick(false))
    }

    private fun group(name: String, kind: String?, url: String) = AddonStreams(
        addonName = name,
        addonLogo = null,
        streams = listOf(
            Stream(
                name = name,
                title = null,
                description = null,
                url = url,
                ytId = null,
                infoHash = null,
                fileIdx = null,
                externalUrl = null,
                behaviorHints = null,
                addonName = name,
                addonLogo = null,
                deviceSourceKind = kind
            )
        )
    )
}
