package com.nuvio.tv.core.iptv.quality

import com.nuvio.tv.core.iptv.XtreamAccount.Companion.SOURCE_FILE
import com.nuvio.tv.core.iptv.XtreamAccount.Companion.SOURCE_STALKER
import com.nuvio.tv.core.iptv.XtreamAccount.Companion.SOURCE_URL
import com.nuvio.tv.core.iptv.XtreamAccount.Companion.SOURCE_XTREAM

/**
 * Whether a user-asked "Recheck quality" may contact the provider, or must wait for the channel to play.
 * Port of TuvoraMobile features/livetv/StreamQualityProbePolicy.kt (TV source-type names; keep in step).
 *
 * There is NO background probing: a badge is learned from playback for free ([StreamQualityTuneLearner]),
 * and the only request this feature ever makes is one the user asked for, for one channel. Even that is
 * refused whenever it could cost the user something (CLAUDE.md recurring-network rule; the `.ts→HLS`
 * lesson: never probe a single-use source):
 * - **Stalker**: every play URL is a single-use `create_link` token — a probe spends the link the next
 *   play needs.
 * - **Xtream**: panels count every open as a connection; on a `max_connections=1` line a probe can kick
 *   the user's other screen or be refused. Any panel-shaped URL inside an M3U is treated the same.
 * - **Not an HLS playlist**: a raw `.ts`/progressive stream states its size only inside the video; reading
 *   it means opening (and holding) a stream connection.
 * - **Playing now**: the player is already measuring it.
 * - **Too soon**: one probe per channel per [CHANNEL_COOLDOWN_MS], and at most [GLOBAL_MAX] in any
 *   [GLOBAL_WINDOW_MS] — a user mashing Recheck down a list is not a scan.
 * What is left — the text of an M3U's own `.m3u8` master playlist, a few KB — is the cheap, reusable case.
 */
object StreamQualityProbePolicy {
    const val CHANNEL_COOLDOWN_MS: Long = 10 * 60 * 1000L
    const val GLOBAL_WINDOW_MS: Long = 60 * 1000L
    const val GLOBAL_MAX: Int = 3

    /** Most of a master playlist we read; a ladder is a few hundred bytes, a huge one a few KB. */
    const val MAX_MANIFEST_BYTES: Int = 64 * 1024

    enum class Refusal { SINGLE_USE_SOURCE, CONNECTION_LIMITED_SOURCE, NOT_A_PLAYLIST, PLAYING_NOW, TOO_SOON, UNKNOWN_SOURCE }

    sealed interface Decision {
        /** Fetch the master playlist at this URL. */
        data object Probe : Decision

        /** No request: the badge updates the next time the channel plays. */
        data class LearnOnPlay(val refusal: Refusal) : Decision
    }

    /**
     * The gate before anything is resolved. Resolving a Stalker channel would itself mint a link, so the
     * source type is judged first; null means "resolve the URL locally and ask [forUrl]".
     */
    fun beforeResolve(
        sourceType: String,
        isPlayingNow: Boolean,
        lastChannelProbeAtMs: Long?,
        recentProbesAtMs: List<Long>,
        nowMs: Long,
    ): Decision? {
        if (isPlayingNow) return Decision.LearnOnPlay(Refusal.PLAYING_NOW)
        when (sourceType) {
            SOURCE_STALKER -> return Decision.LearnOnPlay(Refusal.SINGLE_USE_SOURCE)
            SOURCE_XTREAM -> return Decision.LearnOnPlay(Refusal.CONNECTION_LIMITED_SOURCE)
            SOURCE_URL, SOURCE_FILE -> Unit
            else -> return Decision.LearnOnPlay(Refusal.UNKNOWN_SOURCE)
        }
        if (lastChannelProbeAtMs != null && nowMs - lastChannelProbeAtMs in 0 until CHANNEL_COOLDOWN_MS) {
            return Decision.LearnOnPlay(Refusal.TOO_SOON)
        }
        if (recentProbesAtMs.count { nowMs - it in 0 until GLOBAL_WINDOW_MS } >= GLOBAL_MAX) {
            return Decision.LearnOnPlay(Refusal.TOO_SOON)
        }
        return null
    }

    /** The gate on the resolved URL of an M3U channel. */
    fun forUrl(url: String, singleUseLink: Boolean): Decision {
        if (singleUseLink) return Decision.LearnOnPlay(Refusal.SINGLE_USE_SOURCE)
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        if (!path.startsWith("http://") && !path.startsWith("https://")) return Decision.LearnOnPlay(Refusal.NOT_A_PLAYLIST)
        if (PANEL_PATH.containsMatchIn(path)) return Decision.LearnOnPlay(Refusal.CONNECTION_LIMITED_SOURCE)
        if (!path.endsWith(".m3u8")) return Decision.LearnOnPlay(Refusal.NOT_A_PLAYLIST)
        return Decision.Probe
    }

    /** Xtream-style `/live/<user>/<pass>/<id>.<ext>` (or without `/live`), and Stalker `/ch/<id>_` play paths. */
    private val PANEL_PATH = Regex("""(/live/[^/]+/[^/]+/\d+\.[a-z0-9]+$)|(^https?://[^/]+/[^/]+/[^/]+/\d+\.(ts|m3u8)$)|(/ch/\d+_)""")
}

/**
 * The in-memory record of recent Recheck requests, for [StreamQualityProbePolicy]'s rate limit. Not
 * persisted: a restart forgetting it is harmless, and persisting it would be one more write per tap.
 */
class StreamQualityProbeLedger {
    // Guarded by the caller (StreamQualityBadgeStore synchronises every access).
    private val perChannel = HashMap<String, Long>()
    private val recent = ArrayList<Long>()

    fun lastProbeAt(contentId: String): Long? = perChannel[contentId]

    fun recent(nowMs: Long): List<Long> {
        recent.removeAll { nowMs - it !in 0 until StreamQualityProbePolicy.GLOBAL_WINDOW_MS }
        return recent.toList()
    }

    fun note(contentId: String, nowMs: Long) {
        perChannel[contentId] = nowMs
        recent += nowMs
        if (perChannel.size > 200) perChannel.entries.minByOrNull { it.value }?.let { perChannel.remove(it.key) }
    }
}
