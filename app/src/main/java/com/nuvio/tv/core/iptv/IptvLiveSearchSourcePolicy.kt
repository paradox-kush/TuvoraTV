package com.nuvio.tv.core.iptv

/**
 * Where live-channel search reads a playlist's channels from. Pure.
 *
 * Search used to hold every playlist's WHOLE live lineup in RAM (up to 40k channels, ~12 MB, kept for the
 * process lifetime) and scan it per keystroke. Lineups run p50 17k / p90 57k channels, and Java OOMs on
 * 1.3-2 GB TV boxes had the IPTV hub as the last screen. Every lineup is already on disk, so search now
 * asks SQLite for the few rows that match and never builds the list:
 *
 * - M3U (url or file) and Stalker: their lineup lives in IptvContentDb.
 * - Xtream: its lineup lives in the match index (kind LIVE), streamed there by `liveIndexItemsInto`.
 *   While that index has never been built the playlist has no live hits yet: the build is kicked and the
 *   channels fill in on a later search, exactly as Xtream movies and series already do.
 */
object IptvLiveSearchSourcePolicy {

    enum class Source {
        /** M3U: the ingested catalog in IptvContentDb. */
        M3U_CONTENT_DB,
        /** Stalker: the mirrored lineup in IptvContentDb (ensured fresh first, never fetched whole into RAM). */
        STALKER_CONTENT_DB,
        /** Xtream: the live match index. */
        XTREAM_INDEX,
        /** Xtream whose live index does not exist yet: no hits this time, the build is running. */
        XTREAM_INDEX_PENDING,
    }

    fun decide(sourceType: String, isM3uBacked: Boolean, xtreamLiveIndexBuiltAt: Long?): Source = when {
        isM3uBacked -> Source.M3U_CONTENT_DB
        sourceType == XtreamAccount.SOURCE_STALKER -> Source.STALKER_CONTENT_DB
        xtreamLiveIndexBuiltAt != null -> Source.XTREAM_INDEX
        else -> Source.XTREAM_INDEX_PENDING
    }

    /**
     * The one word the database narrows on: the query's longest normalized word (every word must then match,
     * any order, through [IptvChannelSearchPolicy.search]). Falls back to the trimmed query when it has no
     * letters or digits.
     */
    fun probe(query: String): String =
        IptvChannelSearchPolicy.normalize(query).split(' ').filter { it.isNotEmpty() }.maxByOrNull { it.length }
            ?: query.trim()
}
