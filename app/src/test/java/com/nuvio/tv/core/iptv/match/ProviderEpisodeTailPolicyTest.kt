package com.nuvio.tv.core.iptv.match

import com.nuvio.tv.core.iptv.XtreamEpisode
import com.nuvio.tv.domain.model.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B340: a daily soap's playlist runs past its metadata (TMDB had 140 episodes, the playlist 266). */
class ProviderEpisodeTailPolicyTest {

    private fun ep(season: Int, n: Int, title: String = "") =
        XtreamEpisode(episodeId = "$season-$n", season = season, episodeNum = n, title = title, plot = null, still = null, streamUrl = "u")

    private fun known(season: Int, count: Int) = (1..count).map { season to it }

    private fun video(id: String, s: Int, e: Int) =
        Video(id = id, title = "Ep $e", released = null, thumbnail = null, season = s, episode = e, overview = null)

    @Test
    fun `the playlist episodes past the metadata's last one are added - Dr Aarambhi 140 of 266`() {
        val provider = ProviderEpisodeTailPolicy.realEpisodes("Dr. Aarambhi", (1..266).map { ep(1, it) })
        val tail = ProviderEpisodeTailPolicy.tail(known(1, 140), provider)
        assertEquals("episodes 141..266", 126, tail.size)
        assertEquals(1 to 141, tail.first().season to tail.first().episode)
        assertEquals(1 to 266, tail.last().season to tail.last().episode)
    }

    @Test
    fun `nothing is added when the metadata is up to date`() {
        val provider = ProviderEpisodeTailPolicy.realEpisodes("Show", (1..10).map { ep(1, it) })
        assertTrue(ProviderEpisodeTailPolicy.tail(known(1, 10), provider).isEmpty())
    }

    @Test
    fun `a gap inside the known range and an earlier season are never filled`() {
        val meta = known(1, 10) + known(2, 5).filterNot { it.second == 3 }
        val provider = ProviderEpisodeTailPolicy.realEpisodes("Show", listOf(ep(1, 11), ep(2, 3), ep(2, 6), ep(3, 1)))
        val tail = ProviderEpisodeTailPolicy.tail(meta, provider).map { it.season to it.episode }
        assertEquals("only the tail of the last season and later seasons", listOf(2 to 6, 3 to 1), tail)
    }

    @Test
    fun `a split-season entry counts at the season its name carries`() {
        val provider = ProviderEpisodeTailPolicy.realEpisodes("Show S2 En", listOf(ep(1, 6), ep(1, 7)))
        val tail = ProviderEpisodeTailPolicy.tail(known(1, 10) + known(2, 5), provider).map { it.season to it.episode }
        assertEquals(listOf(2 to 6, 2 to 7), tail)
    }

    @Test
    fun `two playlists carrying the same episode add it once`() {
        val a = ProviderEpisodeTailPolicy.realEpisodes("Show", listOf(ep(1, 11)))
        val b = ProviderEpisodeTailPolicy.realEpisodes("Show (Hindi)", listOf(ep(1, 11), ep(1, 12)))
        assertEquals(listOf(11, 12), ProviderEpisodeTailPolicy.tail(known(1, 10), a + b).map { it.episode })
    }

    @Test
    fun `metadata with no regular episodes adds nothing - specials alone are no anchor`() {
        val provider = ProviderEpisodeTailPolicy.realEpisodes("Show", listOf(ep(1, 1)))
        assertNull(ProviderEpisodeTailPolicy.lastKnown(listOf(0 to 1)))
        assertTrue(ProviderEpisodeTailPolicy.tail(listOf(0 to 1), provider).isEmpty())
    }

    @Test
    fun `added rows reuse the metadata's episode id shape and fall back to Episode N`() {
        val listed = listOf(video("tt1234567:1:140", 1, 140))
        val videos = ProviderEpisodeTailPolicy.toVideos(
            "tt1234567", listed,
            listOf(ProviderEpisodeTailPolicy.Ep(1, 141, title = null, still = null, plot = null),
                ProviderEpisodeTailPolicy.Ep(1, 142, title = "Episode 142 - A wedding", still = "s.jpg", plot = null)),
        )
        assertEquals(listOf("tt1234567:1:141", "tt1234567:1:142"), videos.map { it.id })
        assertEquals("Episode 141", videos[0].title)
        assertEquals("Episode 142 - A wedding", videos[1].title)
    }

    @Test
    fun `the tail is capped so a broken panel cannot flood the screen`() {
        val provider = ProviderEpisodeTailPolicy.realEpisodes("Show", (1..5_000).map { ep(1, it) })
        assertEquals(ProviderEpisodeTailPolicy.MAX_TAIL, ProviderEpisodeTailPolicy.tail(known(1, 1), provider).size)
    }
}
