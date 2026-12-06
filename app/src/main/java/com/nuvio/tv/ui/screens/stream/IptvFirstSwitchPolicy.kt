package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.domain.model.AddonStreams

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
}
