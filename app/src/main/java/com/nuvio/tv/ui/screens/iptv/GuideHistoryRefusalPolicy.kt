package com.nuvio.tv.ui.screens.iptv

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
 * Pure: no I/O, the clock is injected, one instance per guide ViewModel. Only REAL requests are recorded —
 * an ask the stored-copy gate answered from disk proves nothing about the panel.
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

    companion object {
        const val FAILURE_THRESHOLD = 3
        const val COOLDOWN_MS = 10 * 60_000L
    }
}
