package com.nuvio.tv.core.iptv.match

import com.nuvio.tv.core.iptv.XtreamEpisode
import com.nuvio.tv.domain.model.Video

/**
 * B340: a daily soap's metadata (TMDB) stops tracking long before the playlist does - "Dr. Aarambhi" listed 140
 * episodes while the IPTV playlist had 266. A title opened from Home or Search builds its episode list from the
 * metadata alone, so the newer episodes were never listed and so never asked for, although the playlist plays them
 * (the stream lookup matches by season and episode number).
 *
 * This policy decides which of a playlist's episodes to ADD to such a list: only the tail the metadata has not
 * reached yet - later episodes of its last season, and seasons after it. Never a gap inside the known range (a
 * panel numbering a show its own way would otherwise interleave duplicates), never a season before it. Pure, so it
 * tests without a panel. Twin of NuvioMobile's ProviderEpisodeTailPolicy.
 */
object ProviderEpisodeTailPolicy {

    /** One playlist episode at its REAL season (split-season entries carry it in their name). */
    data class Ep(val season: Int, val episode: Int, val title: String?, val still: String?, val plot: String?)

    /** Upper bound on added rows: a broken panel must not flood the screen. */
    const val MAX_TAIL = 1_000

    /**
     * [episodes] of one catalog entry at their real season: a split-season entry ("Show S5 En") IS its named season
     * (its own episodes are flattened to season 1), a whole-series entry keeps its internal numbering.
     */
    fun realEpisodes(editionName: String, episodes: List<XtreamEpisode>): List<Ep> {
        val named = XtreamSeriesEpisodePolicy.seasonInName(editionName)
        return episodes.mapNotNull { ep ->
            val season = named ?: ep.season
            if (season < 1 || ep.episodeNum < 1) null
            else Ep(season, ep.episodeNum, ep.title.takeIf { it.isNotBlank() }, ep.still, ep.plot)
        }
    }

    /** The metadata's last regular episode as (season, episode); null when it lists none (specials don't count). */
    fun lastKnown(known: List<Pair<Int, Int>>): Pair<Int, Int>? {
        val regular = known.filter { it.first >= 1 }
        val season = regular.maxOfOrNull { it.first } ?: return null
        return season to regular.filter { it.first == season }.maxOf { it.second }
    }

    /** The (season, episode) pairs a video list carries. */
    fun knownOf(videos: List<Video>): List<Pair<Int, Int>> =
        videos.mapNotNull { v -> v.season?.let { s -> v.episode?.let { e -> s to e } } }

    /** The playlist episodes past [known]'s last one, de-duplicated across playlists and editions, in order. */
    fun tail(known: List<Pair<Int, Int>>, provider: List<Ep>): List<Ep> {
        val (lastSeason, lastEpisode) = lastKnown(known) ?: return emptyList()
        return provider
            .filter { it.season > lastSeason || (it.season == lastSeason && it.episode > lastEpisode) }
            .distinctBy { it.season to it.episode }
            .sortedWith(compareBy({ it.season }, { it.episode }))
            .take(MAX_TAIL)
    }

    /**
     * The added rows as the detail screen's episodes. Their ids follow the metadata's own episode ids
     * (`<show>:<season>:<episode>`), so watch progress and every stream source key them like the rest.
     */
    fun toVideos(metaId: String, videos: List<Video>, tail: List<Ep>): List<Video> {
        val prefix = videos.firstNotNullOfOrNull { episodeIdPrefix(it.id) } ?: metaId
        return tail.map { ep ->
            Video(
                id = "$prefix:${ep.season}:${ep.episode}",
                title = ep.title ?: "Episode ${ep.episode}",
                released = null,
                thumbnail = ep.still,
                season = ep.season,
                episode = ep.episode,
                overview = ep.plot,
            )
        }
    }

    private val EPISODE_ID = Regex("^(.+):\\d+:\\d+$")

    /** `tt123` for `tt123:1:5`; null for an id that is not shaped `<show>:<season>:<episode>`. */
    fun episodeIdPrefix(videoId: String): String? = EPISODE_ID.find(videoId)?.groupValues?.get(1)
}
