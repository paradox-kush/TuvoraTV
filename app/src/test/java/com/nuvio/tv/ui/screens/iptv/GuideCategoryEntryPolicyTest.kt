package com.nuvio.tv.ui.screens.iptv

import org.junit.Assert.assertEquals
import org.junit.Test

class GuideCategoryEntryPolicyTest {
    private val search = XtreamLiveGuideViewModel.SEARCH_ID

    @Test
    fun `entry is the selected category`() {
        assertEquals("selected", 2, GuideCategoryEntryPolicy.entryIndex(listOf(search, "__fav", "7", "8"), "7"))
    }

    @Test
    fun `entry skips Search when nothing is selected`() {
        assertEquals("first non-search", 1, GuideCategoryEntryPolicy.entryIndex(listOf(search, "__fav", "7"), null))
    }

    @Test
    fun `entry skips Search when the selection is unknown`() {
        assertEquals("first non-search", 1, GuideCategoryEntryPolicy.entryIndex(listOf(search, "__fav"), "gone"))
    }

    @Test
    fun `entry is Search itself when it was explicitly selected`() {
        assertEquals("selected search", 0, GuideCategoryEntryPolicy.entryIndex(listOf(search, "__fav"), search))
    }

    @Test
    fun `entry is zero when only Search or nothing exists`() {
        assertEquals("only search", 0, GuideCategoryEntryPolicy.entryIndex(listOf(search), null))
        assertEquals("empty", 0, GuideCategoryEntryPolicy.entryIndex(emptyList(), null))
    }
}

class GuideEmptyMessagePolicyTest {
    private val search = XtreamLiveGuideViewModel.SEARCH_ID

    private fun kind(away: Boolean, id: String?, empty: Boolean = true) =
        GuideEmptyMessagePolicy.kind(awayFromNow = away, selectedCategoryId = id, channelsEmpty = empty)

    @Test
    fun `empty favorites teaches the gesture`() {
        assertEquals("fav", GuideEmptyMessagePolicy.Kind.FAVORITES_EMPTY, kind(false, "__fav"))
        assertEquals("allfav", GuideEmptyMessagePolicy.Kind.FAVORITES_EMPTY, kind(true, "__allfav"))
    }

    @Test
    fun `away from now says no data for this time`() {
        assertEquals("away", GuideEmptyMessagePolicy.Kind.EMPTY_WINDOW, kind(true, "7"))
    }

    @Test
    fun `search shows a search hint never the EPG text`() {
        assertEquals("search", GuideEmptyMessagePolicy.Kind.SEARCH_HINT, kind(false, search))
    }

    @Test
    fun `default is data unavailable`() {
        assertEquals("default", GuideEmptyMessagePolicy.Kind.DATA_UNAVAILABLE, kind(false, "7"))
        assertEquals("favorites with channels", GuideEmptyMessagePolicy.Kind.DATA_UNAVAILABLE, kind(false, "__fav", empty = false))
    }

    // UX274 --------------------------------------------------------------------------------------------------

    private fun full(
        id: String? = "7",
        away: Boolean = false,
        noChannelFocused: Boolean = false,
        answered: Boolean = true,
        groupNoGuide: Boolean = false,
        queryBlank: Boolean = true,
        empty: Boolean = false,
    ) = GuideEmptyMessagePolicy.kind(
        awayFromNow = away, selectedCategoryId = id, channelsEmpty = empty,
        searchQueryBlank = queryBlank, noChannelFocused = noChannelFocused,
        guideAnswered = answered, groupHasNoGuide = groupNoGuide,
    )

    @Test
    fun `a channel with no programmes in a playlist that has a guide never claims the playlist sent none`() {
        assertEquals(
            "UX274: the playlist has a guide, this channel has a gap",
            GuideEmptyMessagePolicy.Kind.CHANNEL_NO_GUIDE,
            full(answered = true, groupNoGuide = false),
        )
    }

    @Test
    fun `no guide is claimed only when the group verdict says so`() {
        assertEquals("verdict", GuideEmptyMessagePolicy.Kind.DATA_UNAVAILABLE, full(answered = true, groupNoGuide = true))
    }

    @Test
    fun `the group column holding focus says nothing about a channel`() {
        assertEquals(
            "no channel focused",
            GuideEmptyMessagePolicy.Kind.NONE,
            full(noChannelFocused = true, answered = false, groupNoGuide = true),
        )
    }

    @Test
    fun `a guide that has not answered yet reads as loading not as missing`() {
        assertEquals("unanswered", GuideEmptyMessagePolicy.Kind.GUIDE_LOADING, full(answered = false, groupNoGuide = true))
    }

    @Test
    fun `a blank search reads as the hint even while old results are listed`() {
        assertEquals(
            "blank query, results still listed",
            GuideEmptyMessagePolicy.Kind.SEARCH_HINT,
            full(id = search, empty = false, queryBlank = true),
        )
    }

    @Test
    fun `the loading line waits two seconds`() {
        assertEquals("show-after", 2_000L, GuideEmptyMessagePolicy.LOADING_SHOW_AFTER_MS)
    }
}
