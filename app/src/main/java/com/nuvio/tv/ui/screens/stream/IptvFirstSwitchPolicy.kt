package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream

/**
 * F100 inline switch: "IPTV first" is shown at the top of a title's source list only when the list
 * currently holds both IPTV sources and add-on sources, i.e. where the order actually matters.
 */
object IptvFirstSwitchPolicy {
    fun shouldShow(groups: List<AddonStreams>): Boolean {
        val withStreams = groups.filter { it.streams.isNotEmpty() }
        return with(StreamAutoPlaySelector) {
            withStreams.any { it.isIptvGroup() } && withStreams.any { !it.isIptvGroup() }
        }
    }

    private fun Stream.isIptv() = deviceSourceKind == "iptv"

    /** The in-player source panel keeps a flat stream list; same rule as [shouldShow]. */
    fun shouldShowForStreams(streams: List<Stream>): Boolean =
        streams.any { it.isIptv() } && streams.any { !it.isIptv() }

    /** Result of flipping the switch on a flat stream list: the full list and the add-on-filtered view. */
    data class Reordered(val all: List<Stream>, val filtered: List<Stream>)

    /** Episode-streams panel: re-order the flat list, then apply the selected add-on chip filter. */
    fun reorderWithFilter(
        streams: List<Stream>,
        selectedAddon: String?,
        installedOrder: List<String>,
        preferredNames: Set<String>,
        iptvFirst: Boolean,
        firstAddonName: String? = null
    ): Reordered {
        val all = reorderFlat(streams, installedOrder, preferredNames, iptvFirst, firstAddonName)
        val filtered = if (selectedAddon == null) all else all.filter { it.addonName == selectedAddon }
        return Reordered(all, filtered)
    }

    /**
     * Re-orders a flat list (streams of one source are contiguous) with the same selector the load
     * path uses, so the in-player panel flips without a new request.
     */
    fun reorderFlat(
        streams: List<Stream>,
        installedOrder: List<String>,
        preferredNames: Set<String>,
        iptvFirst: Boolean,
        /** Upstream: the add-on being watched leads (next-episode list only). */
        firstAddonName: String? = null
    ): List<Stream> {
        if (streams.isEmpty()) return streams
        val groups = LinkedHashMap<String, MutableList<Stream>>()
        streams.forEach { groups.getOrPut(it.addonName) { mutableListOf() }.add(it) }
        val grouped = groups.map { (name, list) -> AddonStreams(addonName = name, addonLogo = list.first().addonLogo, streams = list) }
        return StreamAutoPlaySelector.orderAddonStreams(grouped, installedOrder, preferredNames, iptvFirst, firstAddonName).flatMap { it.streams }
    }
}
