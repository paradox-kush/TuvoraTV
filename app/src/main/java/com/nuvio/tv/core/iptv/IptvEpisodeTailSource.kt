package com.nuvio.tv.core.iptv

import android.util.Log
import com.nuvio.tv.core.contracts.EpisodeTailSource
import com.nuvio.tv.core.iptv.match.ProviderEpisodeTailPolicy
import com.nuvio.tv.core.iptv.match.XtreamStreamSource
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.isSeriesLikeType
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * B340: the playlist episodes past a metadata-driven series' last listed one - asked of exactly the playlists the
 * stream lookup asks (enabled Xtream and Stalker), so every added row is one that plays. A native IPTV detail
 * already lists the playlist's own episodes and is left alone.
 */
class IptvEpisodeTailSource @Inject constructor(
    private val accountStore: com.nuvio.tv.data.local.XtreamAccountStore,
    private val streamSource: XtreamStreamSource,
) : EpisodeTailSource {

    override suspend fun tailEpisodes(meta: Meta): List<Video> {
        if (OWN_PREFIXES.any { meta.id.startsWith(it) } || !isSeriesLikeType(meta.apiType, includeAnime = false)) return emptyList()
        val known = ProviderEpisodeTailPolicy.knownOf(meta.videos)
        val (lastSeason, _) = ProviderEpisodeTailPolicy.lastKnown(known) ?: return emptyList()
        val targets = accountStore.accounts.first().filter {
            it.availableOnDevice && (it.isXtream() || it.sourceType == XtreamAccount.SOURCE_STALKER)
        }
        if (targets.isEmpty()) return emptyList()
        val provider = targets.flatMap { acc ->
            try {
                streamSource.episodesFrom(acc, meta.id, "series", lastSeason)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                // Additive rows: a playlist that cannot be asked adds none; the metadata's list is already shown.
                Log.w(TAG, "tailEpisodes: ${acc.sourceType} playlist skipped: ${t.javaClass.simpleName}")
                emptyList()
            }
        }
        return ProviderEpisodeTailPolicy.toVideos(meta.id, meta.videos, ProviderEpisodeTailPolicy.tail(known, provider))
    }

    private companion object {
        const val TAG = "IptvEpisodeTail"
        val OWN_PREFIXES = listOf("xtream:", "m3u:")
    }
}

/** Registers [IptvEpisodeTailSource] without building its graph in `Application.onCreate`. */
class LazyEpisodeTailSource(create: () -> EpisodeTailSource) : EpisodeTailSource {
    private val delegate by lazy(LazyThreadSafetyMode.SYNCHRONIZED, create)
    override suspend fun tailEpisodes(meta: Meta): List<Video> = delegate.tailEpisodes(meta)
}
