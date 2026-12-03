package com.nuvio.tv.core.downloads.api

/**
 * Which downloads run now. Pure. Oldest first, at most [MAX_CONCURRENT] at once (TV boxes have little
 * bandwidth and I/O to spare, and playback must stay smooth), and at most one per connection group:
 * an IPTV line is commonly sold with one connection, so a second transfer would starve the first.
 * A download in its retry back-off waits until [DownloadItem.notBeforeMs].
 */
object DownloadQueuePolicy {
    const val MAX_CONCURRENT = 2

    data class Plan(val start: List<String>, val stop: List<String>, val nextWakeMs: Long?)

    fun plan(items: List<DownloadItem>, running: Set<String>, nowMs: Long): Plan {
        val byId = items.associateBy { it.id }
        val stop = running.filter { byId[it]?.isWanted != true }.sorted()
        val keep = running - stop.toSet()
        val busyGroups = keep.mapNotNull { byId[it]?.connectionGroup }.toMutableSet()
        var slots = MAX_CONCURRENT - keep.size
        val start = ArrayList<String>()
        var nextWake: Long? = null
        for (item in items.filter { it.isWanted && it.id !in keep }.sortedWith(compareBy<DownloadItem> { it.createdAtMs }.thenBy { it.id })) {
            if (slots <= 0) break
            if (item.notBeforeMs > nowMs) {
                nextWake = minOf(nextWake ?: Long.MAX_VALUE, item.notBeforeMs)
                continue
            }
            val group = item.connectionGroup
            if (group != null && group in busyGroups) continue
            start += item.id
            group?.let(busyGroups::add)
            slots--
        }
        return Plan(start, stop, nextWake)
    }

    /** Nothing left to do: no wanted item at all. */
    fun idle(items: List<DownloadItem>): Boolean = items.none { it.isWanted }
}
