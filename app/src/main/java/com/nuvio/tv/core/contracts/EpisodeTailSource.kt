package com.nuvio.tv.core.contracts

import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.Video

/**
 * B340 port: episodes an own source carries for a metadata-driven series AFTER its last listed one (a daily soap's
 * metadata stops long before the playlist does). Additive only: empty when the source has none, does not carry the
 * show, or could not be asked - the metadata's own list is already on screen. Plural, duplicate names refused;
 * with none registered nothing is added. Twin of NuvioMobile's `MetaSourceProvider.tailEpisodes`.
 */
interface EpisodeTailSource {
    suspend fun tailEpisodes(meta: Meta): List<Video>
}

object EpisodeTailSourceRegistry {
    private val sources = NamedRegistry<EpisodeTailSource>("EpisodeTailSource")

    fun register(name: String, source: EpisodeTailSource) = sources.register(name, source)

    val all: List<EpisodeTailSource> get() = sources.all

    fun resetForTest() = sources.resetForTest()
}

/** Every source's tail, one row per (season, episode); a source that throws costs only its own rows. */
class CompositeEpisodeTailSource(private val sources: () -> List<EpisodeTailSource>) : EpisodeTailSource {
    override suspend fun tailEpisodes(meta: Meta): List<Video> =
        sources().flatMap { source ->
            try {
                source.tailEpisodes(meta)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (_: Throwable) {
                emptyList()
            }
        }.distinctBy { it.season to it.episode }
}

object EpisodeTailAccess {
    private val composite = CompositeEpisodeTailSource { EpisodeTailSourceRegistry.all }

    suspend fun tailEpisodes(meta: Meta): List<Video> = composite.tailEpisodes(meta)

    /** [videos] plus the [extra] rows whose (season, episode) is not listed yet. */
    fun merged(videos: List<Video>, extra: List<Video>): List<Video> {
        val listed = videos.map { it.season to it.episode }.toSet()
        return videos + extra.filter { (it.season to it.episode) !in listed }
    }
}
