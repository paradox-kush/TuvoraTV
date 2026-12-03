package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.ChannelCopies
import com.nuvio.tv.core.iptv.DuplicateChannelGrouping
import org.junit.Assert.assertEquals
import org.junit.Test

/** F1 in the guide's channel list. JUnit: (message, expected, actual). Twin of NuvioMobile LiveGuideDuplicateRowsTest. */
class GuideDuplicateRowsTest {

    private fun row(id: String, name: String, guide: String? = null) =
        GuideChannel(contentId = id, name = name, logo = null, streamUrl = "", streamId = 0, guideId = guide)

    @Test
    fun `copies collapse into one row that carries the others`() {
        val rows = groupDuplicateRows(
            listOf(row("a", "BBC One HD", "bbc1.uk"), row("b", "ITV"), row("c", "BBC One FHD", "bbc1.uk")),
            preferredContentId = null,
        )
        assertEquals("one row per channel in the original order", listOf("a", "b"), rows.map { it.contentId })
        assertEquals("the FHD copy rides on the HD row", listOf("c"), rows.first().alternates.map { it.contentId })
    }

    @Test
    fun `the focused channel keeps its row`() {
        val rows = groupDuplicateRows(listOf(row("a", "BBC One HD"), row("c", "BBC One FHD")), preferredContentId = "c")
        assertEquals("the focused copy is the row", "c", rows.single().contentId)
    }

    @Test
    fun `other playlists contribute only real matches`() {
        val target = DuplicateChannelGrouping.Candidate("p1:1", "BBC One HD", "bbc1.uk")
        val matches = ChannelCopies.matching(
            target,
            listOf(
                ChannelCopies.LineupEntry(1, "UK: BBC ONE", "BBC1.UK"),
                ChannelCopies.LineupEntry(2, "BBC One Scotland", "bbc1.uk"),
                ChannelCopies.LineupEntry(3, "BBC Two", "bbc2.uk"),
                ChannelCopies.LineupEntry(4, "BBC One", null),
            ),
        )
        assertEquals("prefixed copy and id-less same name; never the regional feed", listOf(1, 4), matches.map { it.sid })
    }
}
