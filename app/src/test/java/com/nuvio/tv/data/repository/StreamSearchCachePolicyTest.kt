package com.nuvio.tv.data.repository

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.mediaserver.ServerPlaybackTarget
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun stream(
    url: String? = "https://cdn.example.test/movie.mkv",
    addonName: String = "Add-on",
    deviceSourceKind: String? = null,
    serverTarget: ServerPlaybackTarget? = null,
) = Stream(
    name = "1080p", title = null, description = null, url = url, ytId = null, infoHash = null, fileIdx = null,
    externalUrl = null, behaviorHints = null, addonName = addonName, addonLogo = null,
    serverTarget = serverTarget, deviceSourceKind = deviceSourceKind,
)

private val ADDON_GROUP = AddonStreams("Add-on", null, listOf(stream()))
private val IPTV_GROUP = AddonStreams(
    "My playlist", null,
    listOf(stream(url = "http://panel.example.test:8080/movie/u/p/1.mkv", addonName = "My playlist", deviceSourceKind = "iptv")),
)

/** Item 12: the guard on upstream's 15-minute shared stream-search cache. */
class StreamSearchCachePolicyTest {
    private val noHost: (String) -> Boolean = { false }

    @Test fun `own-source and catch-up requests never enter the cache`() {
        assertFalse("xtream id", StreamSearchCachePolicy.mayCacheRequest("xtream:acc:vod:1"))
        assertFalse("m3u id", StreamSearchCachePolicy.mayCacheRequest("m3u:acc:42"))
        assertFalse("media-server id", StreamSearchCachePolicy.mayCacheRequest(ServerItemRef("c1", "i1").encode()))
        assertFalse("catch-up", StreamSearchCachePolicy.mayCacheRequest("tt0111161", isCatchUp = true))
        assertTrue("public id", StreamSearchCachePolicy.mayCacheRequest("tt0111161"))
    }

    @Test fun `add-on and debrid results are cacheable`() {
        assertTrue("plain add-on", StreamSearchCachePolicy.mayCacheResult(listOf(ADDON_GROUP), noHost, noHost))
        assertTrue("empty", StreamSearchCachePolicy.mayCacheResult(emptyList(), noHost, noHost))
    }

    @Test fun `one IPTV stream makes the whole result uncacheable`() {
        assertFalse("iptv kind", StreamSearchCachePolicy.mayCacheResult(listOf(ADDON_GROUP, IPTV_GROUP), noHost, noHost))
    }

    @Test fun `single-use and minted links are never cached`() {
        val cases = mapOf(
            "deferred stalker" to stream(url = "stalker-deferred:acc:123"),
            "stalker play token" to stream(url = "http://portal.example.test/play/live.php?stream=1&play_token=abc"),
            "token query" to stream(url = "https://edge.example.test/v.m3u8?token=abc"),
            "own id as url" to stream(url = "xtream:acc:live:9"),
        )
        for ((name, candidate) in cases) {
            assertTrue(name, StreamSearchCachePolicy.isNeverCached(candidate, noHost, noHost))
        }
    }

    @Test fun `panel and media-server hosts are never cached`() {
        val panel = stream(url = "http://panel.example.test/movie/1.mkv")
        assertTrue("panel host", StreamSearchCachePolicy.isNeverCached(panel, { it == "panel.example.test" }, noHost))
        val server = stream(url = "https://media.example.test/Videos/1/stream")
        assertTrue("media server host", StreamSearchCachePolicy.isNeverCached(server, noHost, { it == "media.example.test" }))
    }

    @Test fun `signed-in media-server results are never cached`() {
        val target = ServerPlaybackTarget(ServerItemRef("c1", "i1"), mediaSourceId = null)
        assertTrue("server target", StreamSearchCachePolicy.isNeverCached(stream(url = null, serverTarget = target), noHost, noHost))
        assertTrue("media_server kind", StreamSearchCachePolicy.isNeverCached(stream(deviceSourceKind = "media_server"), noHost, noHost))
    }
}

/** Item 12 regression: an IPTV or single-use result is never served from the shared cache. */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamSearchSessionCacheOwnSourceTest {
    private val key = StreamSearchRequestKey(1, "movie", "tt1", null, null, "configuration")
    private val noHost: (String) -> Boolean = { false }
    private fun policy(groups: List<AddonStreams>) = StreamSearchCachePolicy.mayCacheResult(groups, noHost, noHost)

    @Test fun `a finished IPTV result is searched again, never replayed`() = runTest {
        val cache = StreamSearchSessionCache(backgroundScope, nowMs = { testScheduler.currentTime }, mayRetain = ::policy)
        var calls = 0
        repeat(2) {
            cache.observe(key, false, { flow { calls++; emit(NetworkResult.Success(listOf(ADDON_GROUP, IPTV_GROUP))) } }).toList()
        }
        assertEquals("each viewer gets a fresh search", 2, calls)
        assertNull("nothing to peek", cache.peek(key))
    }

    @Test fun `a single-use link result is never peeked`() = runTest {
        val cache = StreamSearchSessionCache(backgroundScope, nowMs = { testScheduler.currentTime }, mayRetain = ::policy)
        val singleUse = AddonStreams("Add-on", null, listOf(stream(url = "stalker-deferred:acc:7")))
        cache.observe(key, false, { flow { emit(NetworkResult.Success(listOf(singleUse))) } }).toList()
        assertNull("single-use not cached", cache.peek(key))
    }

    @Test fun `a running IPTV search is not peeked either`() = runTest {
        val cache = StreamSearchSessionCache(backgroundScope, nowMs = { testScheduler.currentTime }, mayRetain = ::policy)
        val gate = CompletableDeferred<Unit>()
        val running = async {
            cache.observe(key, false, { flow { emit(NetworkResult.Success(listOf(IPTV_GROUP))); gate.await() } }).toList()
        }
        runCurrent()
        assertNull("in-flight IPTV rows stay private", cache.peek(key))
        gate.complete(Unit)
        running.await()
    }

    @Test fun `an own-source search never joins another viewer's running search`() = runTest {
        val cache = StreamSearchSessionCache(backgroundScope, nowMs = { testScheduler.currentTime }, mayRetain = ::policy)
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val producer = { flow<NetworkResult<List<AddonStreams>>> { calls++; gate.await(); emit(NetworkResult.Success(listOf(ADDON_GROUP))) } }
        val first = async { cache.observe(key, false, shareInFlight = false, producer = producer).toList() }
        runCurrent()
        val second = async { cache.observe(key, false, shareInFlight = false, producer = producer).toList() }
        runCurrent()
        assertEquals("two private searches", 2, calls)
        gate.complete(Unit)
        assertEquals("first answered", listOf(ADDON_GROUP), (first.await().last() as NetworkResult.Success).data)
        assertEquals("second answered", listOf(ADDON_GROUP), (second.await().last() as NetworkResult.Success).data)
    }

    @Test fun `a clean add-on result is still reused for fifteen minutes`() = runTest {
        val cache = StreamSearchSessionCache(backgroundScope, nowMs = { testScheduler.currentTime }, mayRetain = ::policy)
        var calls = 0
        repeat(2) {
            cache.observe(key, false, shareInFlight = false) { flow { calls++; emit(NetworkResult.Success(listOf(ADDON_GROUP))) } }.toList()
        }
        assertEquals("upstream's reuse kept for add-on results", 1, calls)
        assertEquals("peekable", listOf(ADDON_GROUP), cache.peek(key))
    }
}
