package com.nuvio.tv.core.iptv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * F1/F2: every copy of one channel across the viewer's enabled playlists — the sources list and the failover walk
 * ([SourceFailoverSession]) both read it. Hand-ported twin of NuvioMobile `LiveTvData.channelCopies` / `matchingCopies`.
 *
 * Lineups are read from the on-device stores (Xtream: the match index; M3U/Stalker: the content DB) — never fetched
 * from a provider, never on a timer. A playlist whose lineup cannot be read contributes nothing: copies are a bonus
 * over the channel itself, never a precondition for playing it. The tuned row comes first.
 */
class ChannelCopies(
    /** (sid, name, guide id) for one playlist's live lineup, from the local stores. */
    private val lineupOf: suspend (XtreamAccount) -> List<LineupEntry>,
) {
    data class LineupEntry(val sid: Int, val name: String, val guideId: String?)

    data class Copy(
        val contentId: String,
        val channelName: String,
        val playlistId: String?,
        val playlistName: String,
    ) {
        fun asFailoverSource(): SourceFailoverPolicy.Source =
            SourceFailoverPolicy.Source(contentId, playlistId, playlistName, channelName)
    }

    /**
     * Copies of the channel [contentId] named [name] (guide id [guideId]) across [accounts], the tuned one first, then
     * the rest of its own playlist, then other playlists in their order.
     *
     * Runs on [Dispatchers.Default] whoever calls it: the guide calls it from viewModelScope (Main) on every tune, and
     * folding a whole lineup's names there stalled low-memory TVs on GC until the system killed the app for an ANR
     * (Sentry TUVORA-ANDROID-TV-B, 12-18). Mobile's `LiveTvData.channelCopies` already runs on Default.
     */
    suspend fun copiesOf(contentId: String, name: String, guideId: String?, accounts: List<XtreamAccount>): List<Copy> =
        withContext(Dispatchers.Default) { copiesOffMain(contentId, name, guideId, accounts) }

    private suspend fun copiesOffMain(contentId: String, name: String, guideId: String?, accounts: List<XtreamAccount>): List<Copy> {
        val ownPlaylist = XtreamItemRegistry.parseId(contentId)?.accountId
        val target = DuplicateChannelGrouping.Candidate(contentId, name, guideId)
        val first = Copy(contentId, name, ownPlaylist, accounts.firstOrNull { it.id == ownPlaylist }?.name.orEmpty())
        val enabled = accounts.filter { it.enabled }
        val ordered = enabled.filter { it.id == ownPlaylist } + enabled.filter { it.id != ownPlaylist }
        val rest = ordered.flatMap { account ->
            val lineup = runCatching { lineupOf(account) }.getOrNull().orEmpty()
            matching(target, lineup).map { e ->
                Copy(XtreamItemRegistry.liveId(account.id, e.sid), e.name, account.id, account.name)
            }.filter { it.contentId != contentId }
        }
        return listOf(first) + rest.distinctBy { it.contentId }
    }

    companion object {
        /** The entries of [lineup] that are [target] (DuplicateChannelGrouping.sameChannel), with a cheap pre-filter. */
        fun matching(target: DuplicateChannelGrouping.Candidate, lineup: List<LineupEntry>): List<LineupEntry> {
            val targetGuide = DuplicateChannelGrouping.guideKey(target.guideId)
            // Every match ends with the target's last folded word (equal names, or the target behind a prefix).
            val lastWord = DuplicateChannelGrouping.nameKey(target.name).substringAfterLast(' ').takeIf { it.isNotEmpty() }
                ?: return emptyList()
            return lineup.filter { e ->
                val guide = DuplicateChannelGrouping.guideKey(e.guideId)
                val maybe = if (targetGuide != null && guide != null) guide == targetGuide else e.name.contains(lastWord, ignoreCase = true)
                maybe && DuplicateChannelGrouping.sameChannel(target, DuplicateChannelGrouping.Candidate("", e.name, e.guideId))
            }
        }
    }
}
