package com.nuvio.tv.core.contracts

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.Video
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** B340: the tail-episode port, across every registered source. */
class EpisodeTailSourceTest {

    private fun video(s: Int, e: Int) =
        Video(id = "tt1:$s:$e", title = "Episode $e", released = null, thumbnail = null, season = s, episode = e, overview = null)

    private val meta = Meta(id = "tt1", type = ContentType.SERIES, name = "Show", poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList(),
        runtime = null, director = emptyList(), cast = emptyList(), videos = emptyList(), country = null, awards = null,
        language = null, links = emptyList())

    private fun source(vararg eps: Pair<Int, Int>) = object : EpisodeTailSource {
        override suspend fun tailEpisodes(meta: Meta) = eps.map { (s, e) -> video(s, e) }
    }

    private val failing = object : EpisodeTailSource {
        override suspend fun tailEpisodes(meta: Meta): List<Video> = error("panel down")
    }

    @Test
    fun `two sources carrying the same episode list it once and a failing source costs only its own rows`() = runBlocking {
        val tail = CompositeEpisodeTailSource { listOf(source(1 to 141, 1 to 142), failing, source(1 to 142, 1 to 143)) }
            .tailEpisodes(meta)
        assertEquals(listOf(141, 142, 143), tail.map { it.episode })
    }

    @Test
    fun `merging never lists an episode twice`() {
        val merged = EpisodeTailAccess.merged(listOf(video(1, 140)), listOf(video(1, 140), video(1, 141)))
        assertEquals(listOf(140, 141), merged.map { it.episode })
    }
}
