package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.epg.EpgMirrorRepository
import com.nuvio.tv.core.iptv.content.IptvContentDb
import com.nuvio.tv.core.iptv.epg.XmltvClient
import com.nuvio.tv.core.iptv.match.MatchKind
import com.nuvio.tv.core.iptv.match.XtreamMatchIndex
import com.nuvio.tv.core.recordings.api.ListingInfo
import com.nuvio.tv.core.recordings.api.RecordingChannel
import com.nuvio.tv.core.recordings.api.RecordingRuleGuide
import com.nuvio.tv.core.recordings.api.RuleGuideHit
import com.nuvio.tv.data.local.XtreamAccountStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The stored guide as recording rules read it ([RecordingRuleGuide]) on Android TV. Local reads only — the content
 * DB's guide rows, the Xtream match index's lineup and the content DB's M3U / Stalker lineup — never a panel call:
 * the guide's own ingest decides when it fetches, and its "guide swapped in" generation (plus the EPG mirror's
 * commit) is the event rules are evaluated on.
 *
 * Unlike the grid's reads, a failure here THROWS (never `emptyList()`): a rule evaluated over an unreadable store
 * must say so rather than look satisfied.
 *
 * A keyword hit's channel is snapshotted for a LIVE capture of a future airing ([channel]): name, logo, stream URL
 * and the playlist's User-Agent, no catch-up (rules only schedule airings that have not started). Rules made from a
 * programme sheet carry the sheet's own full snapshot instead.
 */
@Singleton
class IptvRecordingRuleGuide @Inject constructor(
    private val accountStore: XtreamAccountStore,
    private val contentDb: IptvContentDb,
    private val xmltv: XmltvClient,
    private val matchIndex: XtreamMatchIndex,
    epgMirror: EpgMirrorRepository,
) : RecordingRuleGuide {

    override val changes: Flow<Any> = merge(contentDb.epgGeneration, epgMirror.programmesCommitted)

    override suspend fun listings(channelKey: String, fromMs: Long, toMs: Long): List<ListingInfo> {
        val (account, sid) = accountFor(channelKey) ?: return emptyList()
        return xmltv.storedWindow(account, sid, fromMs, toMs)
            .distinctBy { it.startMs }
            .map { ListingInfo(title = it.title, description = it.desc?.takeIf { d -> d.isNotBlank() }, startMs = it.startMs, endMs = it.endMs) }
    }

    override suspend fun search(tokens: List<String>, fromMs: Long, toMs: Long, limit: Int): List<RuleGuideHit> {
        if (tokens.isEmpty()) return emptyList()
        val out = ArrayList<RuleGuideHit>()
        for (account in accountStore.accounts.first().filter { it.availableOnDevice }) {
            if (out.size >= limit) break
            val main = account.id
            val xmltvPartition = xmltv.partitionOf(account)
            // partition -> stored channel id -> stream ids (the guide search's own keying, XtreamLiveGuideViewModel F5).
            val byKey = HashMap<String, HashMap<String, MutableList<Int>>>()
            fun put(partition: String, key: String, sid: Int) {
                byKey.getOrPut(partition) { HashMap() }.getOrPut(key) { ArrayList() }.add(sid)
            }
            for ((sid, key) in xmltv.guideKeysBySid(account)) put(xmltvPartition, key, sid)
            for (sid in lineupSids(account)) {
                put(main, "$EPG_CHANNEL_PREFIX$sid", sid) // per-channel catch-up history rows
                if (account.sourceType == XtreamAccount.SOURCE_STALKER) put(main, sid.toString(), sid) // Stalker bulk guide
            }
            for (partition in listOf(main, xmltvPartition).distinct()) {
                val keys = byKey[partition] ?: continue
                for (row in contentDb.epgTitleSearch(partition, tokens, fromMs, toMs, limit)) {
                    for (sid in keys[row.channelId].orEmpty()) {
                        out += RuleGuideHit(
                            channelKey = XtreamItemRegistry.liveId(account.id, sid),
                            listing = ListingInfo(title = row.title, description = null, startMs = row.startMs, endMs = row.endMs),
                        )
                    }
                }
            }
        }
        return out.take(limit)
    }

    override suspend fun channel(channelKey: String): RecordingChannel? {
        val (account, sid) = accountFor(channelKey) ?: return null
        val headers = account.userAgent?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("User-Agent" to it) } ?: emptyMap()
        if (account.isXtream()) {
            val item = matchIndex.item(account.id, MatchKind.LIVE, sid) ?: return null
            // A channel in a category this playlist switched off is not one the viewer can see.
            if (!account.allowsCategory(XtreamAccount.TYPE_LIVE, item.categoryId)) return null
            val url = xtreamLiveUrl(account, sid) ?: return null
            return RecordingChannel(key = channelKey, sourceId = account.id, name = item.name, logo = item.poster, liveUrl = url, headers = headers)
        }
        val row = contentDb.channelRow(account.id, sid) ?: return null
        if (!account.allowsCategory(XtreamAccount.TYPE_LIVE, row.categoryId)) return null
        // Stalker's link is minted at capture time (create_link); M3U rows carry their own URL.
        val url = if (account.sourceType == XtreamAccount.SOURCE_STALKER) "" else row.url
        return RecordingChannel(key = channelKey, sourceId = account.id, name = row.name, logo = row.logo, liveUrl = url, headers = headers)
    }

    private suspend fun lineupSids(account: XtreamAccount): List<Int> =
        if (account.isXtream()) matchIndex.liveLineup(account.id).map { it.sid }
        else contentDb.liveLineup(account.id).map { it.first }

    private suspend fun accountFor(contentId: String): Pair<XtreamAccount, Int>? {
        val parsed = XtreamItemRegistry.parseId(contentId) ?: return null
        if (parsed.kind != "live") return null
        val sid = parsed.streamId.toIntOrNull() ?: return null
        val account = accountStore.accounts.first().firstOrNull { it.id == parsed.accountId } ?: return null
        return account to sid
    }

    /** The panel's live URL for [sid], built as XtreamClient builds it for the guide (`/live/user/pass/sid.ts`). */
    private fun xtreamLiveUrl(account: XtreamAccount, sid: Int): String? =
        account.baseUrl.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegment("live")?.addPathSegment(account.username)?.addPathSegment(account.password)
            ?.addPathSegment("$sid.ts")?.build()?.toString()

    private companion object {
        /** The stored-channel prefix of per-channel catch-up history rows (XtreamLiveGuideViewModel.EPG_CHANNEL_PREFIX). */
        const val EPG_CHANNEL_PREFIX = "sid:"
    }
}
