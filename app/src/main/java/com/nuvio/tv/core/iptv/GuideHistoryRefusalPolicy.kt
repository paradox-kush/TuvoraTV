package com.nuvio.tv.core.iptv

/**
 * Remembers that a playlist's panel refuses `get_simple_data_table`, so the guide stops asking it.
 *
 * Why: history is fetched for every FOCUSED channel, and a failure stamps nothing. On a panel that refuses
 * the endpoint (PostHog, 14 days: ~36 TV devices), every D-pad step asked again — one device logged 10
 * failures in ~4 s. The refusal is the panel's, not the channel's, so it is remembered per playlist:
 *
 *  - [FAILURE_THRESHOLD] consecutive failed fetches for one playlist (any channels) start a cooldown of
 *    [COOLDOWN_MS] during which no history request is made for it ([mayRequest] is false).
 *  - A successful fetch resets the count and ends any cooldown.
 *  - When the cooldown expires one request is allowed again; if that fails the cooldown re-arms at once
 *    (the count is still at the threshold), if it succeeds everything resets.
 *  - The viewer's Retry ([mayRequest] with `userRetry = true`) always asks, cooldown or not — once per
 *    press; its outcome is recorded like any other.
 *
 * Pure: no I/O, the clock is injected. Only REAL requests are recorded — an ask the stored-copy gate answered
 * from disk, or one that could not be made at all, proves nothing about the panel.
 *
 * The guide uses ONE process-wide instance, [shared] (as Mobile's `CatchUpEpgRepository.refusals`): a refusal is
 * the panel's, so it must outlive the guide screen — a per-ViewModel copy let a refusing panel take three fresh
 * failed requests every time the guide was opened. A playlist's state is dropped with [forget] when it is removed
 * ([IptvAccountPurge]) or its guide offset changes.
 */
class GuideHistoryRefusalPolicy(private val clock: () -> Long) {

    private class State(var consecutiveFailures: Int = 0, var refusedUntilMs: Long = 0L)

    private val states = HashMap<String, State>()

    /** Whether a history request may go to [playlistId]'s panel now. */
    @Synchronized
    fun mayRequest(playlistId: String, userRetry: Boolean = false): Boolean {
        if (userRetry) return true
        val state = states[playlistId] ?: return true
        return clock() >= state.refusedUntilMs
    }

    @Synchronized
    fun onSuccess(playlistId: String) {
        states.remove(playlistId)
    }

    @Synchronized
    fun onFailure(playlistId: String) {
        val state = states.getOrPut(playlistId) { State() }
        state.consecutiveFailures++
        if (state.consecutiveFailures >= FAILURE_THRESHOLD) state.refusedUntilMs = clock() + COOLDOWN_MS
    }

    /** Drops everything remembered for [playlistId]. */
    @Synchronized
    fun forget(playlistId: String) {
        states.remove(playlistId)
    }

    companion object {
        /** The process-wide instance the guide asks: refusal memory survives the guide screen. */
        val shared: GuideHistoryRefusalPolicy = GuideHistoryRefusalPolicy { System.currentTimeMillis() }

        const val FAILURE_THRESHOLD = 3
        const val COOLDOWN_MS = 10 * 60_000L
    }
}
