package com.nuvio.tv.core.iptv.overlay

import com.nuvio.tv.core.iptv.overlay.ChannelOrderPolicy.Slot
import com.nuvio.tv.core.iptv.overlay.IptvCategoryOverlayPolicy.TaggedCategory
import com.nuvio.tv.core.iptv.overlay.IptvChannelOverlayPolicy.Tagged
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F32 sort modes + F3 quick filters. Twin of NuvioMobile/NuvioDesktop commonTest ChannelOrderPolicyTest.
 * JUnit arg order: assertEquals(message, expected, actual).
 */
class ChannelOrderPolicyTest {

    private data class Row(val id: String, val name: String, val fav: Boolean = false, val guide: Boolean = false, val archive: Boolean = false)

    // provider order: Zulu, alpha, Bravo 10, Bravo 2
    private val rows = listOf(
        Tagged("z", 0, Row("z", "Zulu")),
        Tagged("a", 1, Row("a", "alpha")),
        Tagged("b10", 2, Row("b10", "Bravo 10")),
        Tagged("b2", 3, Row("b2", "Bravo 2")),
    )

    private fun ids(sort: ChannelSortMode, overlay: Map<String, ChannelOverlay> = emptyMap()) =
        IptvChannelOverlayPolicy.displayed(rows, overlay, sort = sort, nameOf = { it.name }).map { it.id }

    @Test
    fun `alphabetical sorts case-insensitively with numbers by value`() {
        assertEquals("A-Z", listOf("a", "b2", "b10", "z"), ids(ChannelSortMode.ALPHABETICAL))
    }

    @Test
    fun `alphabetical reads the renamed name`() {
        val overlay = mapOf("z" to ChannelOverlay(rename = "Aardvark"))
        assertEquals("a rename sorts by the name the viewer sees", listOf("z", "a", "b2", "b10"), ids(ChannelSortMode.ALPHABETICAL, overlay))
    }

    @Test
    fun `playlist order ignores manual positions`() {
        val overlay = mapOf("b2" to ChannelOverlay(position = 0))
        assertEquals("playlist", listOf("z", "a", "b10", "b2"), ids(ChannelSortMode.PLAYLIST, overlay))
        assertEquals("custom applies the same position", listOf("b2", "z", "a", "b10"), ids(ChannelSortMode.CUSTOM, overlay))
    }

    @Test
    fun `custom without edits is provider order - the pre-F32 default`() {
        assertEquals("custom", listOf("z", "a", "b10", "b2"), ids(ChannelSortMode.CUSTOM))
        assertEquals("default channel sort", ChannelSortMode.CUSTOM, LiveListPrefs.DEFAULT.channelSort)
        assertEquals("default category sort", ChannelSortMode.CUSTOM, LiveListPrefs.DEFAULT.categorySort)
    }

    @Test
    fun `pins lead in every mode in their own pin order`() {
        val overlay = mapOf(
            "z" to ChannelOverlay(pinned = true, position = 1),
            "b10" to ChannelOverlay(pinned = true, position = 0),
        )
        for (mode in ChannelSortMode.entries) {
            assertEquals("pins first in $mode", listOf("b10", "z"), ids(mode, overlay).take(2))
        }
        assertEquals("A-Z after the pins", listOf("b10", "z", "a", "b2"), ids(ChannelSortMode.ALPHABETICAL, overlay))
    }

    @Test
    fun `hidden rows stay hidden whatever the sort`() {
        val overlay = mapOf("a" to ChannelOverlay(hidden = true))
        assertEquals("hidden", listOf("b2", "b10", "z"), ids(ChannelSortMode.ALPHABETICAL, overlay))
    }

    @Test
    fun `category sort orders provider categories and keeps custom groups on top`() {
        val provider = listOf(
            TaggedCategory("k-news", 0, "1", "News"),
            TaggedCategory("k-ent", 1, "2", "entertainment"),
            TaggedCategory("k-sport", 2, "3", "Sport"),
        )
        val groups = listOf(CustomGroup("g", "live", null, "Mine", 0, listOf("x")))
        val az = IptvCategoryOverlayPolicy.displayed(provider, emptyMap(), groups, ChannelSortMode.ALPHABETICAL).map { it.name }
        assertEquals("A-Z categories", listOf("Mine", "entertainment", "News", "Sport"), az)
        val custom = IptvCategoryOverlayPolicy.displayed(provider, mapOf("k-sport" to CategoryOverlay(position = 0)), groups).map { it.name }
        assertEquals("custom categories", listOf("Mine", "Sport", "News", "entertainment"), custom)
    }

    @Test
    fun `compareNames ignores leading provider punctuation`() {
        assertTrue(ChannelOrderPolicy.compareNames("| ABC", "BBC") < 0)
        assertTrue(ChannelOrderPolicy.compareNames("Sky Sports 2", "Sky Sports 10") < 0)
        assertEquals("case", 0, ChannelOrderPolicy.compareNames("ESPN", "espn"))
    }

    // ---- F3 quick filters ----------------------------------------------------------------------

    private val lineup = listOf(
        Row("1", "One", fav = true, guide = true),
        Row("2", "Two", guide = true, archive = true),
        Row("3", "Three", fav = true),
    )

    private fun filtered(filters: Set<ChannelQuickFilter>, guideKnown: Boolean = true) =
        ChannelOrderPolicy.filter(lineup, filters, { it.fav }, { it.guide }, { it.archive }, guideKnown).map { it.id }

    @Test
    fun `no filter keeps every row`() {
        assertEquals("no filter", listOf("1", "2", "3"), filtered(emptySet()))
    }

    @Test
    fun `filters combine with AND`() {
        assertEquals("favourites", listOf("1", "3"), filtered(setOf(ChannelQuickFilter.FAVOURITES)))
        assertEquals("favourites AND guide", listOf("1"), filtered(setOf(ChannelQuickFilter.FAVOURITES, ChannelQuickFilter.HAS_GUIDE)))
        assertEquals("catch-up", listOf("2"), filtered(setOf(ChannelQuickFilter.CATCH_UP)))
    }

    @Test
    fun `has-guide is ignored when the playlist has no stored guide - unknown never empties the list`() {
        assertEquals("unknown guide keeps all", listOf("1", "2", "3"), filtered(setOf(ChannelQuickFilter.HAS_GUIDE), guideKnown = false))
        assertEquals("not active", emptyList<ChannelQuickFilter>(), ChannelOrderPolicy.activeFilters(setOf(ChannelQuickFilter.HAS_GUIDE), guideKnown = false))
        assertEquals("not offered", listOf(ChannelQuickFilter.FAVOURITES), ChannelOrderPolicy.offeredFilters(guideKnown = false, anyCatchUp = false))
    }

    @Test
    fun `keep rows survive the filter`() {
        val out = ChannelOrderPolicy.filter(lineup, setOf(ChannelQuickFilter.CATCH_UP), { it.fav }, { it.guide }, { it.archive }, true, keep = { it.id == "3" })
        assertEquals("the playing channel stays", listOf("2", "3"), out.map { it.id })
    }

    @Test
    fun `an empty result is reported as filtered only when filters are on`() {
        assertTrue(ChannelOrderPolicy.emptyBecauseFiltered(5, 0, listOf(ChannelQuickFilter.FAVOURITES)))
        assertTrue(!ChannelOrderPolicy.emptyBecauseFiltered(5, 0, emptyList()))
        assertTrue("an empty lineup is not a filter problem", !ChannelOrderPolicy.emptyBecauseFiltered(0, 0, listOf(ChannelQuickFilter.FAVOURITES)))
    }

    // ---- custom move -----------------------------------------------------------------------------

    @Test
    fun `custom move swaps two neighbours keys - two writes not a renumber`() {
        val slots = listOf(Slot("p", 0, pinned = true), Slot("a", 10, false), Slot("b", 11, false), Slot("c", 12, false))
        assertEquals("up", mapOf("b" to 10, "a" to 11), ChannelOrderPolicy.customMove(slots, "b", -1))
        assertEquals("down", mapOf("b" to 12, "c" to 11), ChannelOrderPolicy.customMove(slots, "b", +1))
    }

    @Test
    fun `custom move never crosses a pin or an edge`() {
        val slots = listOf(Slot("p", 0, pinned = true), Slot("a", 10, false), Slot("b", 11, false))
        assertEquals("a pinned neighbour", emptyMap<String, Int>(), ChannelOrderPolicy.customMove(slots, "a", -1))
        assertEquals("the bottom edge", emptyMap<String, Int>(), ChannelOrderPolicy.customMove(slots, "b", +1))
        assertEquals("pins move via PinnedChannelOrder", emptyMap<String, Int>(), ChannelOrderPolicy.customMove(slots, "p", +1))
    }

    @Test
    fun `custom move renumbers the run when keys tie`() {
        val slots = listOf(Slot("a", 5, false), Slot("b", 5, false), Slot("c", 7, false))
        assertEquals("renumbered", mapOf("b" to 5, "a" to 6, "c" to 7), ChannelOrderPolicy.customMove(slots, "b", -1))
    }

    @Test
    fun `a custom move then sorts as asked`() {
        val writes = ChannelOrderPolicy.customMove(
            listOf(Slot("z", 0, false), Slot("a", 1, false), Slot("b10", 2, false), Slot("b2", 3, false)), "b2", -1,
        )
        val overlay = writes.mapValues { ChannelOverlay(position = it.value) }
        assertEquals("b2 above b10", listOf("z", "a", "b2", "b10"), ids(ChannelSortMode.CUSTOM, overlay))
    }

    // ---- synced value ----------------------------------------------------------------------------

    @Test
    fun `prefs round-trip through the synced value`() {
        val prefs = LiveListPrefs(ChannelSortMode.ALPHABETICAL, ChannelSortMode.PLAYLIST, setOf(ChannelQuickFilter.HAS_GUIDE, ChannelQuickFilter.FAVOURITES))
        val json = ChannelOrderPolicy.encode(prefs)
        assertEquals("wire", """{"channels":"az","categories":"playlist","filters":["favourites","has_guide"]}""", json)
        assertEquals("round-trip", prefs, ChannelOrderPolicy.decodeJson(json))
    }

    @Test
    fun `decode tolerates unknown and malformed values`() {
        assertEquals("null", LiveListPrefs.DEFAULT, ChannelOrderPolicy.decodeJson(null))
        assertEquals("not json", LiveListPrefs.DEFAULT, ChannelOrderPolicy.decodeJson("not json"))
        assertEquals(
            "a newer build's mode reads as the default; an unknown filter is dropped",
            LiveListPrefs(ChannelSortMode.CUSTOM, ChannelSortMode.ALPHABETICAL, setOf(ChannelQuickFilter.CATCH_UP)),
            ChannelOrderPolicy.decodeJson("""{"channels":"by_rating","categories":"az","filters":["catch_up","language"]}"""),
        )
    }
}
