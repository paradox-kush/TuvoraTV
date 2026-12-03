package com.nuvio.tv.core.radar

import com.nuvio.tv.core.contracts.LiveGameLookup
import com.nuvio.tv.core.iptv.IptvClientFactory
import com.nuvio.tv.core.iptv.XtreamItemRegistry
import com.nuvio.tv.core.iptv.XtreamProgram
import com.nuvio.tv.data.local.XtreamAccountStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The live player's Game control (S1b): which Sports game the playing channel is confidently showing now, as the game
 * route's id. The decision is [NowShowingGamePolicy] (the same rule as the phone, desktop and Apple TV); this class only
 * feeds it the channel's programme on air and the Sports slate the app already holds.
 *
 * Network: at most ONE short-EPG request per channel per programme ([GuideCache.stale]); the Sports slate is never fetched
 * here beyond the repository's own once-per-process load. The caller asks while the player is resumed only.
 */
@Singleton
class LiveNowShowingGame @Inject constructor(
    private val repository: RadarRepository,
    private val accountStore: XtreamAccountStore,
    private val clientFactory: IptvClientFactory,
) : LiveGameLookup {
    private val mutex = Mutex()
    private val guides = HashMap<String, GuideCache.Entry>()

    override suspend fun gameIdFor(channelId: String, channelName: String, nowMs: Long): String? {
        repository.ensureLoaded()
        val airing = programmeNow(channelId, nowMs)
        val slate = NowShowingGamePolicy.slate(repository.uiState.value)
        val fixture = NowShowingGamePolicy.decide(channelName, airing, slate, nowMs)?.fixture ?: return null
        return RadarCalendarGames.gameId(fixture)
    }

    private suspend fun programmeNow(channelId: String, nowMs: Long): NowShowingGamePolicy.Programme? {
        val cached = mutex.withLock { guides[channelId] }
        val programmes = if (cached != null && !GuideCache.stale(cached, nowMs)) cached.programmes else {
            val fresh = fetch(channelId)
            mutex.withLock {
                if (guides.size >= MAX_CHANNELS) guides.clear()
                guides[channelId] = GuideCache.Entry(nowMs, fresh)
            }
            fresh
        }
        return programmes.firstOrNull { it.startMs <= nowMs && nowMs < it.endMs }
            ?.let { NowShowingGamePolicy.Programme(it.title, it.description, it.startMs, it.endMs) }
    }

    private suspend fun fetch(channelId: String): List<XtreamProgram> {
        val parsed = XtreamItemRegistry.parseId(channelId)?.takeIf { it.kind == "live" } ?: return emptyList()
        val streamId = parsed.streamId.toIntOrNull() ?: return emptyList()
        return try {
            val account = accountStore.accounts.first().firstOrNull { it.id == parsed.accountId } ?: return emptyList()
            withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                clientFactory.clientFor(account).shortEpg(account, streamId, limit = 4).getOrNull()
            }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList() // no guide: the channel-name tier still answers
        }
    }

    private companion object {
        const val FETCH_TIMEOUT_MS = 8_000L
        const val MAX_CHANNELS = 32
    }
}

/** When a channel's cached guide must be asked again: once the programme it held as "on now" ended, or after a while without one. */
object GuideCache {
    data class Entry(val fetchedAtMs: Long, val programmes: List<XtreamProgram>)

    /** With no programme on air in the answer, ask again after this long (a guide-less channel costs one request per 15 min). */
    const val EMPTY_RETRY_MS = 15 * 60_000L

    fun stale(entry: Entry, nowMs: Long): Boolean {
        val onAirAtFetch = entry.programmes.firstOrNull { it.startMs <= entry.fetchedAtMs && entry.fetchedAtMs < it.endMs }
        return if (onAirAtFetch != null) nowMs >= onAirAtFetch.endMs else nowMs - entry.fetchedAtMs >= EMPTY_RETRY_MS
    }
}
