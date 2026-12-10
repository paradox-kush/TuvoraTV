package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.match.MatchKind
import com.nuvio.tv.core.iptv.match.XtreamMatchIndex
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A playlist's STORED live lineup, streamed a row at a time — for whole-lineup work (EPG channel mapping) that
 * used to call `liveChannels(acc)` and hold every channel twice (the decoded DTO list plus the mapped list; a p90
 * lineup is ~57k channels) just to walk it once.
 *
 * Reads only what is on disk: Xtream's live match index (streamed there by `liveIndexItemsInto`), M3U's ingest and
 * Stalker's mirrored lineup (both IptvContentDb). It never fetches: a Stalker refresh must only start from a
 * foreground browse (a handshake evicts the other device on a shared MAC), and an Xtream index is built by the
 * resolver's warm-up. Divider rows are skipped, as `liveChannels` does (B179).
 */
@Singleton
class IptvStoredLineup @Inject constructor(
    private val matchIndex: XtreamMatchIndex,
    private val contentDb: IptvContentDb,
) {
    /**
     * Streams [acc]'s stored live channels to [sink] as (stream id, name, epg channel id). Returns how many were
     * delivered, or null when this device has no stored lineup for the playlist yet (never indexed / never
     * ingested) — "not known yet", which a caller must not read as an empty lineup.
     */
    suspend fun forEach(acc: XtreamAccount, sink: (sid: Int, name: String, epgId: String?) -> Unit): Int? {
        var delivered = 0
        val keep: (Int, String, String?, Boolean) -> Unit = { sid, name, epgId, hasArchive ->
            if (!ChannelSeparatorPolicy.isSeparator(name, epgId, hasArchive)) {
                sink(sid, name, epgId)
                delivered++
            }
        }
        if (acc.isXtream()) {
            matchIndex.builtAt(acc.id, MatchKind.LIVE) ?: return null
            matchIndex.forEachLiveRow(acc.id, keep)
        } else {
            contentDb.builtAt(acc.id) ?: return null
            contentDb.forEachChannelRow(acc.id, keep)
        }
        return delivered
    }
}
