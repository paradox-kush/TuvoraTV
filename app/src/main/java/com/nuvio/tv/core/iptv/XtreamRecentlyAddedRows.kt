package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.iptv.match.IndexedItem
import com.nuvio.tv.core.iptv.match.IptvSourceCategoryPolicy
import com.nuvio.tv.core.iptv.match.MatchKind
import com.nuvio.tv.core.iptv.match.XtreamMatchIndex
import com.nuvio.tv.core.iptv.overlay.IptvHiddenItemsPolicy
import com.nuvio.tv.core.iptv.overlay.IptvOverlayRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * F60: the IPTV hub's Recently-added row on TV — the I/O around [IptvRecentlyAddedPolicy] (which decides).
 * Local index reads only: the stamps arrive with the catalog sync the app already runs, so the row costs no request.
 * Twin of the row logic in NuvioMobile's `XtreamHubRepository` (recentlyAddedRowFor / recentlyAddedWindow).
 */
@Singleton
class XtreamRecentlyAddedRows @Inject constructor(
    private val matchIndex: XtreamMatchIndex,
    private val overlayRepository: IptvOverlayRepository,
) {
    /**
     * Whether [acc]'s [kind] section gets the row: Xtream only (M3U has no stamps; Stalker is stored page by page),
     * a section the playlist offers, at least one stamped title in the window, and not a catalog-wide restamp.
     */
    suspend fun offers(acc: XtreamAccount, kind: MatchKind, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!acc.isXtream() || kind == MatchKind.LIVE) return false
        if (!IptvSourceCategoryPolicy.offers(acc, IptvSourceCategoryPolicy.typeOf(kind))) return false
        val w = IptvRecentlyAddedPolicy.window(nowMs)
        val inWindow = matchIndex.addedCountBetween(acc.id, kind, w.fromMs, w.toMs)
        return IptvRecentlyAddedPolicy.offersRow(matchIndex.indexedCount(acc.id, kind) ?: 0, inWindow)
    }

    /** The row's titles, newest first, without adult titles, hidden groups or categories the playlist excludes. */
    suspend fun rows(acc: XtreamAccount, kind: MatchKind, nowMs: Long = System.currentTimeMillis()): List<IndexedItem> {
        if (!acc.isXtream() || kind == MatchKind.LIVE) return emptyList()
        val type = IptvSourceCategoryPolicy.typeOf(kind)
        val w = IptvRecentlyAddedPolicy.window(nowMs)
        val candidates = matchIndex.addedBetween(acc.id, kind, w.fromMs, w.toMs, IptvRecentlyAddedPolicy.SCAN_LIMIT)
            .map { IptvRecentlyAddedPolicy.Candidate(it.sid, it.addedAtMs, it.categoryId, it.adult) }
        val overlay = overlayRepository.freshSnapshot().categories
        val hidden = if (overlay.values.none { it.hidden }) emptySet() else {
            val names = matchIndex.categoriesFor(acc.id, kind).map { (id, name) -> IptvHiddenItemsPolicy.NamedCategory(id, name) }
            IptvHiddenItemsPolicy.hiddenCategoryIds(acc.id, type, names, overlay)
        }
        val chosen = IptvRecentlyAddedPolicy.select(candidates, nowMs, hidden, allowedBySelection = { acc.allowsCategory(type, it) })
        return matchIndex.itemsBySid(acc.id, kind, chosen.map { it.sid })
    }
}
