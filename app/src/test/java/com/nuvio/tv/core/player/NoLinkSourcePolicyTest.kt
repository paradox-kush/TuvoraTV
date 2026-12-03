package com.nuvio.tv.core.player

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F38: add-ons that answer with no playable links are hidden but named, and auto-play never starts on one. */
class NoLinkSourcePolicyTest {

    private fun stream(
        addonName: String,
        title: String? = null,
        url: String? = null,
        infoHash: String? = null,
        externalUrl: String? = null,
        ytId: String? = null,
        nzbUrl: String? = null,
    ) = Stream(
        name = addonName,
        title = title,
        description = null,
        url = url,
        ytId = ytId,
        infoHash = infoHash,
        fileIdx = null,
        externalUrl = externalUrl,
        behaviorHints = null,
        addonName = addonName,
        addonLogo = null,
        nzbUrl = nzbUrl,
    )

    private val placeholder = stream("StreamFusion", title = "No links available")
    private val playable = stream("Good", title = "Movie.2024.1080p", url = "https://cdn.test/movie.mkv")

    @Test
    fun `placeholder entries are split off and their text kept as the lane note`() {
        val (streams, note) = NoLinkSourcePolicy.split(listOf(placeholder))

        assertTrue("a placeholder is never a stream", streams.isEmpty())
        assertEquals("note comes from the placeholder title", "No links available", note)
    }

    @Test
    fun `a playable answer keeps its streams and no note`() {
        val (streams, note) = NoLinkSourcePolicy.split(listOf(placeholder.copy(addonName = "Good"), playable))

        assertEquals("only the playable entry stays", listOf(playable), streams)
        assertNull("no note when something is playable", note)
    }

    @Test
    fun `placeholder detection reads structure only`() {
        assertTrue(NoLinkSourcePolicy.isPlaceholder(stream("A", title = "1080p WEB", url = " ")))
        assertFalse(NoLinkSourcePolicy.isPlaceholder(stream("A", infoHash = "abc")))
        assertFalse(NoLinkSourcePolicy.isPlaceholder(stream("A", externalUrl = "https://x.test")))
        assertFalse(NoLinkSourcePolicy.isPlaceholder(stream("A", ytId = "dQw4w9WgXcQ")))
        assertFalse(NoLinkSourcePolicy.isPlaceholder(stream("A", nzbUrl = "https://i.test/1.nzb")))
        assertFalse(NoLinkSourcePolicy.isPlaceholder(stream("A", title = "No links available", url = "https://x.test/a.mkv")))
    }

    @Test
    fun `no-link lanes are hidden from the list but named in order`() {
        val groups = listOf(
            AddonStreams("StreamFusion", null, emptyList(), noLinkNote = "No links available"),
            AddonStreams("Good", null, listOf(playable)),
            AddonStreams("Wastream", null, emptyList()),
        )

        assertEquals("only lanes with streams are listed", listOf(groups[1]), NoLinkSourcePolicy.visibleGroups(groups))
        assertEquals(
            "no-link add-ons are named with their notes",
            listOf(NoLinkSource("StreamFusion", "No links available"), NoLinkSource("Wastream", null)),
            NoLinkSourcePolicy.noLinkSources(groups),
        )
    }

    @Test
    fun `visible result removes no-link lanes and passes failures through`() {
        val result = NoLinkSourcePolicy.visibleResult(
            NetworkResult.Success(listOf(AddonStreams("Wastream", null, emptyList())))
        )
        assertEquals("all no-link: an empty list, not a failure", NetworkResult.Success(emptyList<AddonStreams>()), result)

        val failure = NetworkResult.Error("StreamFusion: timeout")
        assertEquals("a failure is never turned into no links", failure, NoLinkSourcePolicy.visibleResult(failure))
    }

    @Test
    fun `auto-play first stream never starts on a no-link add-on`() {
        // StreamFusion first in the user's add-on order; before F38 its placeholder card reached the selector.
        val (sfStreams, _) = NoLinkSourcePolicy.split(listOf(placeholder))
        val picked = StreamAutoPlaySelector.selectAutoPlayStream(
            streams = sfStreams + playable,
            mode = StreamAutoPlayMode.FIRST_STREAM,
            regexPattern = "",
            source = StreamAutoPlaySource.ALL_SOURCES,
            installedAddonNames = setOf("StreamFusion", "Good"),
            selectedAddons = emptySet(),
            selectedPlugins = emptySet(),
        )

        assertEquals("auto-play picks the first add-on that has a link", playable, picked)
    }

    @Test
    fun `auto-play regex has nothing to start when every add-on had no links`() {
        val (streams, _) = NoLinkSourcePolicy.split(listOf(placeholder, stream("Wastream", title = "No results")))
        val picked = StreamAutoPlaySelector.selectAutoPlayStream(
            streams = streams,
            mode = StreamAutoPlayMode.REGEX_MATCH,
            regexPattern = ".*",
            source = StreamAutoPlaySource.ALL_SOURCES,
            installedAddonNames = setOf("StreamFusion", "Wastream"),
            selectedAddons = emptySet(),
            selectedPlugins = emptySet(),
        )

        assertNull("nothing playable, nothing started", picked)
    }

    @Test
    fun `note is one line and prefers title and is capped`() {
        assertEquals("joined", "No links available", NoLinkSourcePolicy.noteOf("SF", "No links\n available", null))
        assertEquals("falls back to description", "from description", NoLinkSourcePolicy.noteOf("SF", " ", "from description"))
        assertEquals("falls back to name", "SF", NoLinkSourcePolicy.noteOf("SF", null, null))
        assertEquals(
            "capped",
            NoLinkSourcePolicy.MAX_NOTE_LENGTH,
            NoLinkSourcePolicy.noteOf(null, "x".repeat(500), null)!!.length,
        )
    }
}
