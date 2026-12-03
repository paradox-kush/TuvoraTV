package com.nuvio.tv.core.iptv

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** JUnit argument order: assertEquals(message, expected, actual). Hand-ported twin of the NuvioMobile commonTest. */
class DuplicateChannelGroupingTest {

    private data class Row(val id: String, val name: String, val epg: String? = null)

    private fun group(rows: List<Row>, preferred: String? = null) =
        DuplicateChannelGrouping.group(rows, preferred) { DuplicateChannelGrouping.Candidate(it.id, it.name, it.epg) }
            .map { g -> g.all.map { it.id } }

    @Test
    fun `quality variants of one channel with no guide id collapse into one entry`() {
        val groups = group(listOf(Row("a", "BBC One HD"), Row("b", "Sky News"), Row("c", "BBC ONE FHD")))
        assertEquals("HD and FHD are one channel", listOf(listOf("a", "c"), listOf("b")), groups)
    }

    @Test
    fun `same guide id across playlists groups even with a region prefix`() {
        val groups = group(listOf(Row("p1:1", "UK: BBC One HD", "bbc1.uk"), Row("p2:9", "BBC One", "BBC1.uk ")))
        assertEquals("guide id match ignores case and space; prefix allowed", listOf(listOf("p1:1", "p2:9")), groups)
    }

    @Test
    fun `regional feeds sharing one guide id stay apart`() {
        val groups = group(listOf(Row("a", "BBC One London", "bbc1.uk"), Row("b", "BBC One North", "bbc1.uk")))
        assertEquals("London and North are different feeds", 2, groups.size)
    }

    @Test
    fun `different guide ids never group even with the same name`() {
        val groups = group(listOf(Row("a", "Discovery", "disc.uk"), Row("b", "Discovery", "disc.us")))
        assertEquals("two guide ids are two channels", 2, groups.size)
    }

    @Test
    fun `an id-less copy never chains two different guide ids together`() {
        val groups = group(
            listOf(Row("a", "Discovery", "disc.uk"), Row("b", "Discovery"), Row("c", "Discovery", "disc.us")),
        )
        assertEquals("the id-less copy joins one side only", 2, groups.size)
        assertEquals("it joins the first group in input order", listOf("a", "b"), groups.first())
    }

    @Test
    fun `without a guide id a prefix is not enough`() {
        val groups = group(listOf(Row("a", "UK: Discovery"), Row("b", "US: Discovery")))
        assertEquals("UK and US feeds stay apart without a guide id", 2, groups.size)
    }

    @Test
    fun `timeshift channels are not the live channel`() {
        val groups = group(listOf(Row("a", "Channel 4"), Row("b", "Channel 4 +1")))
        assertEquals("+1 is a different schedule", 2, groups.size)
    }

    @Test
    fun `a placeholder guide id shared by many channels is ignored`() {
        // With a real id the prefix rule would fold "UK BBC News" into "BBC News"; a junk id must not vouch for that.
        val rows = listOf(Row("c0", "BBC News", "none")) +
            (1..DuplicateChannelGrouping.JUNK_GUIDE_ID_BUCKET).map { Row("c$it", "UK BBC News", "none") }
        assertEquals("a junk id falls back to exact names", 2, group(rows).size)
    }

    @Test
    fun `the channel being watched becomes its group's primary`() {
        val groups = group(listOf(Row("a", "BBC One HD"), Row("b", "BBC One FHD")), preferred = "b")
        assertEquals("the preferred copy leads", listOf(listOf("b", "a")), groups)
    }

    @Test
    fun `order of first appearance is kept`() {
        val groups = group(listOf(Row("x", "ESPN"), Row("a", "BBC One"), Row("y", "ESPN HD"), Row("b", "BBC One SD")))
        assertEquals("groups sit where their first copy sat", listOf(listOf("x", "y"), listOf("a", "b")), groups)
    }

    @Test
    fun `an empty name never matches`() {
        assertFalse(
            "names made only of quality tags carry no identity",
            DuplicateChannelGrouping.sameChannel(
                DuplicateChannelGrouping.Candidate("a", "HD", null), DuplicateChannelGrouping.Candidate("b", "FHD", null),
            ),
        )
    }

    @Test
    fun `pairwise check agrees with grouping`() {
        assertTrue(
            "same id with a prefixed name",
            DuplicateChannelGrouping.sameChannel(
                DuplicateChannelGrouping.Candidate("a", "UK | Sky Sports 1 FHD", "skysp1.uk"),
                DuplicateChannelGrouping.Candidate("b", "Sky Sports 1", "skysp1.uk"),
            ),
        )
    }
}
