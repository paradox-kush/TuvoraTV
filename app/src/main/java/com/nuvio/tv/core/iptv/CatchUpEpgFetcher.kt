package com.nuvio.tv.core.iptv

import kotlinx.coroutines.CompletableDeferred

/**
 * Gates the historical-EPG fetch: at most one in flight per channel, and no fetch at all while the
 * stored copy is fresh.
 *
 * `get_simple_data_table` returns a full week for ONE channel, so this is deliberately lazy and
 * deliberately not prefetched — a screenful of them is how 2 MB becomes 40 MB on a box with a
 * 192 MB heap, which is the same trade [GuideEpgPrefetchPolicy] already makes for now/next.
 *
 * The single-flight matters for a second reason: focus lands, the debounce fires, the viewer steps
 * into the timeline and the strip asks again — three asks before the first answer. Two of the
 * user's three real accounts are `max_connections=1`, and these panels rate-limit.
 *
 * Drive it from one dispatcher; the in-flight map is deliberately unsynchronized, like the walk's.
 */
class CatchUpEpgFetcher(
    private val fetchedAt: suspend (playlistId: String, channelId: String) -> Long?,
    /** Fetches and stores the channel's table; returns false when it made NO request (nothing to ask with). */
    private val refill: suspend (playlistId: String, channelId: String, catchUpDays: Int, nowMs: Long) -> Boolean,
) {
    /** The running fetch's answer for its joiners: its result or failure, or null when its caller left mid-fetch. */
    private val inFlight = HashMap<String, CompletableDeferred<Result<Boolean>?>>()

    /**
     * Makes sure [channelId]'s stored guide is fresh enough to browse, fetching only if the gate
     * opens. A concurrent ask for the same channel joins the fetch already running and gets ITS answer:
     * the owner's failure is rethrown to every joiner (a joiner must never read a failed fetch as the panel
     * answering), and a fetch abandoned by its own caller is taken over by the joiner instead.
     *
     * A failure is not remembered: one transient panel error must not read as "this channel has no
     * history" for the rest of the session. The fetch stamp is written by the refill itself (even
     * for an empty answer), which is what stops us re-asking a channel the provider has no guide
     * for.
     *
     * Returns whether a request was made (or joined): false when the stored copy was fresh, or when the
     * refill could not ask at all (no account, not an Xtream panel), so a caller tracking the panel's health
     * ([GuideHistoryRefusalPolicy]) does not read a request that never happened as the panel answering.
     */
    suspend fun ensure(playlistId: String, channelId: String, catchUpDays: Int, nowMs: Long): Boolean {
        val key = "$playlistId|$channelId"
        while (true) {
            inFlight[key]?.let { running ->
                // Null: the owner's caller left before an answer. Loop: ask again (and own it) if still stale.
                val answer = running.await() ?: return@let
                return answer.getOrThrow()
            }
            if (inFlight[key] != null) continue
            if (!needsFetch(playlistId, channelId, nowMs)) return false

            // Re-check: awaiting the stamp above is a suspension point, so another caller may have
            // started the fetch while this one was reading disk.
            if (inFlight[key] != null) continue

            val gate = CompletableDeferred<Result<Boolean>?>()
            inFlight[key] = gate
            var answer: Result<Boolean>? = null
            try {
                val asked = refill(playlistId, channelId, catchUpDays, nowMs)
                answer = Result.success(asked)
                return asked
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                answer = Result.failure(e)
                throw e
            } finally {
                inFlight.remove(key)
                gate.complete(answer)
            }
        }
    }

    /** Whether [ensure] would ask the panel now (the stored copy is missing or stale). Disk only. */
    suspend fun needsFetch(playlistId: String, channelId: String, nowMs: Long): Boolean =
        CatchUpEpgWindow.shouldFetch(fetchedAt(playlistId, channelId), nowMs)
}
