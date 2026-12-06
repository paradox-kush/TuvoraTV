package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import org.junit.Assert.assertEquals
import org.junit.Test

/** F100: the inline "IPTV first" switch shows only where the order matters, and re-ordering flips the list. */
class IptvFirstSwitchPolicyTest {

    private fun group(name: String, kind: String?, withStreams: Boolean = true) = AddonStreams(
        addonName = name,
        addonLogo = null,
        streams = if (withStreams) {
            listOf(
                Stream(
                    name = name, title = null, description = null, url = "https://cdn.example/$name.mp4",
                    ytId = null, infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null,
                    addonName = name, addonLogo = null, deviceSourceKind = kind
                )
            )
        } else {
            emptyList()
        }
    )

    private val iptv = group("Provider A", "iptv")
    private val addon = group("Torrentio", "addon")

    @Test
    fun `shows when both iptv and addon sources have streams`() {
        assertEquals("mixed list", true, IptvFirstSwitchPolicy.shouldShow(listOf(addon, iptv)))
    }

    @Test
    fun `hidden when only addon sources`() {
        assertEquals("addons only", false, IptvFirstSwitchPolicy.shouldShow(listOf(addon)))
    }

    @Test
    fun `hidden when only iptv sources`() {
        assertEquals("iptv only", false, IptvFirstSwitchPolicy.shouldShow(listOf(iptv)))
    }

    @Test
    fun `hidden for an empty list`() {
        assertEquals("nothing loaded", false, IptvFirstSwitchPolicy.shouldShow(emptyList()))
    }

    @Test
    fun `an addon that answered with no streams does not count`() {
        assertEquals("empty addon lane", false, IptvFirstSwitchPolicy.shouldShow(listOf(iptv, group("Torrentio", "addon", withStreams = false))))
    }

    @Test
    fun `the same ordering call flips the list when the switch changes`() {
        val order = listOf("Torrentio")
        val off = StreamAutoPlaySelector.orderAddonStreams(listOf(addon, iptv), order, emptySet(), false)
        val on = StreamAutoPlaySelector.orderAddonStreams(off, order, emptySet(), true)
        assertEquals("addons lead when off", listOf("Torrentio", "Provider A"), off.map { it.addonName })
        assertEquals("iptv leads when on", listOf("Provider A", "Torrentio"), on.map { it.addonName })
    }

    @Test
    fun `flat list decision matches the grouped one`() {
        val flat = listOf(addon, iptv).flatMap { it.streams }
        assertEquals("mixed flat list", true, IptvFirstSwitchPolicy.shouldShowForStreams(flat))
        assertEquals("addons only", false, IptvFirstSwitchPolicy.shouldShowForStreams(addon.streams))
        assertEquals("empty", false, IptvFirstSwitchPolicy.shouldShowForStreams(emptyList()))
    }

    @Test
    fun `reorderFlat moves iptv streams to the front and back`() {
        val flat = listOf(addon, iptv).flatMap { it.streams }
        val on = IptvFirstSwitchPolicy.reorderFlat(flat, listOf("Torrentio"), emptySet(), true)
        assertEquals("iptv first when on", listOf("Provider A", "Torrentio"), on.map { it.addonName })
        val off = IptvFirstSwitchPolicy.reorderFlat(on, listOf("Torrentio"), emptySet(), false)
        assertEquals("addons first when off", listOf("Torrentio", "Provider A"), off.map { it.addonName })
    }

    @Test
    fun `episode streams list shows the switch under the same conditions as the source panel`() {
        val mixed = listOf(addon, iptv).flatMap { it.streams }
        assertEquals("mixed episode list", true, IptvFirstSwitchPolicy.shouldShowForStreams(mixed))
        assertEquals("addon-only episode list", false, IptvFirstSwitchPolicy.shouldShowForStreams(addon.streams))
        assertEquals("iptv-only episode list", false, IptvFirstSwitchPolicy.shouldShowForStreams(iptv.streams))
        assertEquals("episode still loading", false, IptvFirstSwitchPolicy.shouldShowForStreams(emptyList()))
    }

    @Test
    fun `toggling in the episode panel re-orders the full list and keeps the chip filter`() {
        val flat = listOf(addon, iptv).flatMap { it.streams }
        val order = listOf("Torrentio")
        val on = IptvFirstSwitchPolicy.reorderWithFilter(flat, null, order, emptySet(), true)
        assertEquals("all view, iptv first", listOf("Provider A", "Torrentio"), on.all.map { it.addonName })
        assertEquals("filtered view equals all with no chip", on.all, on.filtered)
        val off = IptvFirstSwitchPolicy.reorderWithFilter(on.all, "Torrentio", order, emptySet(), false)
        assertEquals("all view, addons first", listOf("Torrentio", "Provider A"), off.all.map { it.addonName })
        assertEquals("filtered view keeps the selected addon", listOf("Torrentio"), off.filtered.map { it.addonName })
    }
}
