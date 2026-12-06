package com.nuvio.tv.ui.screens.iptv

/**
 * F2 (design QA 2026-12-04): the Live TV header ran out of room and the playlist chip, measured last
 * because it sits last, was squeezed to "Play…" — the one chip that says whose channels are on screen.
 *
 * The right-hand cluster now hands out width in priority order: the playlist chip first (capped, so a long
 * playlist name ellipsizes itself rather than crowding out the others), then the other chips left to right
 * from what remains. When everything fits, every chip gets exactly what it asked for. Pure: the header's
 * Layout feeds it the chips' natural widths.
 */
internal object HubHeaderWidthPolicy {

    /**
     * @param natural each chip's natural width in px, in display order; the LAST is the playlist chip.
     * @param available the cluster's width in px.
     * @param gap px between chips.
     * @param switcherCap the most the playlist chip may take, in px.
     * @return the width each chip may use, in display order.
     */
    fun allot(natural: List<Int>, available: Int, gap: Int, switcherCap: Int): List<Int> {
        if (natural.isEmpty()) return emptyList()
        val switcher = minOf(natural.last(), switcherCap, maxOf(0, available))
        var remaining = available - switcher
        val others = natural.dropLast(1).map { want ->
            val room = maxOf(0, remaining - gap)
            val got = minOf(want, room)
            remaining -= got + gap
            got
        }
        return others + switcher
    }
}
