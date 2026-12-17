package com.nuvio.tv.core.iptv.match

import java.util.concurrent.ConcurrentHashMap

/**
 * B336 follow-up: which playlists answered one stream request with "still loading its catalog". The stream
 * screen takes them once the list has finished, waits for those downloads to end (an event, never a timer)
 * and loads the title once more, so it moves on to the streams or to "couldn't load" + Retry instead of
 * "still loading" until the viewer leaves. Taking clears the entry: a request is re-asked at most once.
 */
class PendingCatalogLanes {
    private val byRequest = ConcurrentHashMap<String, MutableSet<String>>()

    fun record(requestKey: String, accountId: String) {
        byRequest.getOrPut(requestKey) { ConcurrentHashMap.newKeySet() }.add(accountId)
    }

    /** The playlists [requestKey] was told were still loading; empty when none. Clears them. */
    fun take(requestKey: String): Set<String> = byRequest.remove(requestKey)?.toSet().orEmpty()

    companion object {
        fun key(type: String, videoId: String, season: Int?, episode: Int?): String = "$type|$videoId|$season|$episode"
    }
}
