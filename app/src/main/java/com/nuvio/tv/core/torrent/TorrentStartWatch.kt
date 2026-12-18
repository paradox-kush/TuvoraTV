package com.nuvio.tv.core.torrent

/**
 * Fork: a torrent start always ends. In-app reports (TV 1.30.4, Onn 4K Pro, 6 reports from 4 devices) sat in
 * `torrent_preloading` with nothing delivered for ~50 s, three attempts in ten minutes, until the viewer gave up:
 * a torrent nobody is sharing never sends a byte, and nothing ended the wait (the player's load deadline skips
 * torrents, which legitimately take long).
 *
 * So the deadline is on PROGRESS, not on time (a stall deadline, not a wall):
 *  - no peer connected and no bytes arriving for [NO_PEERS_MS] → [Verdict.NO_PEERS];
 *  - peers connected but no bytes arriving for [STALL_MS] → [Verdict.STALLED];
 *  - bytes arriving (at least [PROGRESS_STEP_BYTES] since the last mark) re-arm both windows, so a slow but
 *    alive torrent keeps loading for as long as it takes.
 *
 * [activeMs] is the caller's active-time clock (background and paused time not counted). It going backwards
 * means a new attempt's clock: the watch starts over. Pure: tested without the engine or the player.
 */
internal class TorrentStartWatch {
    enum class Verdict { WAIT, NO_PEERS, STALLED }

    /** One engine sample: connected peers, seeds, and the bytes the stream has so far (0 before the route exists). */
    data class Sample(val peers: Int, val seeds: Int, val loadedBytes: Long) {
        val hasPeers: Boolean get() = peers > 0 || seeds > 0

        companion object {
            val NONE = Sample(0, 0, 0L)

            fun of(state: TorrentState): Sample = when (state) {
                is TorrentState.Connecting -> Sample(state.peers, state.seeds, 0L)
                is TorrentState.Streaming -> Sample(state.peers, state.seeds, state.loadedBytes)
                else -> NONE
            }
        }
    }

    private var started = false
    private var lastActiveMs = 0L
    private var progressMarkBytes = 0L
    private var lastProgressAtMs = 0L
    private var lastPeerAtMs = 0L

    fun onSample(activeMs: Long, sample: Sample): Verdict {
        if (!started || activeMs < lastActiveMs) {
            started = true
            progressMarkBytes = sample.loadedBytes
            lastProgressAtMs = activeMs
            lastPeerAtMs = if (sample.hasPeers) activeMs else Long.MIN_VALUE
        }
        lastActiveMs = activeMs
        if (sample.loadedBytes - progressMarkBytes >= PROGRESS_STEP_BYTES) {
            progressMarkBytes = sample.loadedBytes
            lastProgressAtMs = activeMs
        }
        if (sample.hasPeers) lastPeerAtMs = activeMs
        val sinceProgress = activeMs - lastProgressAtMs
        // "Nobody sharing" counts from the later of the last progress and the last peer seen.
        val sinceLife = activeMs - maxOf(lastProgressAtMs, lastPeerAtMs)
        return when {
            !sample.hasPeers && sinceLife >= NO_PEERS_MS -> Verdict.NO_PEERS
            sinceProgress >= STALL_MS -> Verdict.STALLED
            else -> Verdict.WAIT
        }
    }

    companion object {
        /** Zero peers and zero bytes this long: nobody is sharing it (DHT and trackers find live swarms well inside). */
        const val NO_PEERS_MS = 40_000L

        /** Peers connected but nothing arriving this long: they are not sending. */
        const val STALL_MS = 90_000L

        /** Less than this since the last mark is a trickle, not a start. */
        const val PROGRESS_STEP_BYTES = 64L * 1024L

        const val TICK_MS = 1_000L

        /** Telemetry: outcome `loaded` (counted), `no_peers` / `stalled` (sent). */
        const val EVENT = "torrent_start"
        const val OUTCOME_LOADED = "loaded"

        fun outcomeOf(verdict: Verdict): String? = when (verdict) {
            Verdict.WAIT -> null
            Verdict.NO_PEERS -> "no_peers"
            Verdict.STALLED -> "stalled"
        }

        /** Closed fields only: never a host, an infohash, a file name or a title. */
        fun reportProperties(outcome: String, durationMs: Long, sample: Sample): Map<String, Any> = mapOf(
            "outcome" to outcome,
            "duration_ms" to durationMs.coerceAtLeast(0L),
            "peers" to sample.peers.coerceAtLeast(0),
            "seeds" to sample.seeds.coerceAtLeast(0),
            "had_bytes" to (sample.loadedBytes > 0L),
        )
    }
}
