package com.nuvio.tv.core.iptv

import com.nuvio.tv.playback.core.FailureCode

/**
 * F2: automatic backup failover. When the source being watched ends in a TERMINAL failure — it failed to open after
 * the open retries, or the clean session spent its reconnect cap (`LIVE_RECONNECT_EXHAUSTED`)
 * — the player switches to the next copy of the same channel ([DuplicateChannelGrouping])
 * instead of showing the error, and says which source is now playing.
 *
 * Hand-ported twin of NuvioMobile `features/livetv/SourceFailoverPolicy`. It never fires on a first hiccup: the clean
 * live session's own recovery (in-place recovery, one hand-off, the 3-attempt reconnect cap, the tune deadline) runs
 * in full on every source first; only its terminal FAILED outcome ([com.nuvio.tv.playback.live.LivePlaybackOutcomePolicy]) reaches here. Rules:
 * - never during a replay (the dialect walk owns replay failure) and never offline (every source would fail the same
 *   way: the pill says "No network connection" instead);
 * - each copy is tried at most once per tune, and at most [MAX_SWITCHES] switches per tune — a channel whose every
 *   copy is dead ends in the ordinary error + Retry, never a loop;
 * - copies on ANOTHER playlist go first (a different provider is the likelier to work);
 * - a failure that blames the whole playlist ([Input.playlistWide]: connection cap, provider down/unreachable, the
 *   provider's firewall) skips the other copies on that same playlist — they would meet the same wall, and on a
 *   one-connection line each try costs the viewer time.
 *
 * Pure; the screen owns the per-tune state through [SourceFailoverSession].
 */
object SourceFailoverPolicy {

    const val MAX_SWITCHES = 3

    data class Source(
        val contentId: String,
        /** The playlist the copy belongs to (null = unknown: treated as its own playlist). */
        val playlistId: String?,
        /** The playlist's name as the viewer knows it, for "Playing from …". */
        val playlistName: String,
        /** The copy's own channel name ("BBC One FHD"). */
        val channelName: String = "",
    )

    data class Input(
        /** Every copy of the channel, the primary first. */
        val sources: List<Source>,
        val failedContentId: String,
        val tried: Set<String>,
        val switches: Int,
        val offline: Boolean = false,
        val replay: Boolean = false,
        val playlistWide: Boolean = false,
    )

    sealed class Decision {
        data class SwitchTo(val source: Source) : Decision()

        /** Nothing left to try: show the ordinary error + Retry. */
        data object ShowError : Decision()
    }

    /** Failure codes that blame the playlist (its line, server or reachability), not the one channel. */
    fun isPlaylistWide(code: FailureCode?): Boolean = when (code) {
        FailureCode.PROVIDER_CONNECTION_LIMIT,
        FailureCode.AUTHORIZATION_REJECTED,
        FailureCode.NETWORK_UNREACHABLE,
        FailureCode.NETWORK_TIMEOUT,
        FailureCode.TLS_HANDSHAKE_FAILED,
        -> true
        else -> false
    }

    /** The copies still worth trying after [Input.failedContentId] failed, best first. */
    fun remaining(input: Input): List<Source> {
        val failed = input.sources.firstOrNull { it.contentId == input.failedContentId }
        val failedPlaylist = failed?.playlistId
        val open = input.sources.filter { it.contentId != input.failedContentId && it.contentId !in input.tried }
            .filterNot { input.playlistWide && failedPlaylist != null && it.playlistId == failedPlaylist }
        val (otherPlaylist, samePlaylist) = open.partition { failedPlaylist == null || it.playlistId != failedPlaylist }
        return otherPlaylist + samePlaylist
    }

    fun next(input: Input): Decision {
        if (input.replay || input.offline) return Decision.ShowError
        if (input.switches >= MAX_SWITCHES) return Decision.ShowError
        val best = remaining(input).firstOrNull() ?: return Decision.ShowError
        return Decision.SwitchTo(best)
    }
}

/**
 * The per-tune failover state for one channel: its copies, which were tried, how many switches. A tune the VIEWER
 * makes (a zap, a pick from the sources list, Retry) starts a new session; a failover switch continues it.
 */
class SourceFailoverSession {
    var sources: List<SourceFailoverPolicy.Source> = emptyList()
        private set

    /** The copy the viewer tuned (a zap or a pick from the sources list). */
    var pickedContentId: String? = null
        private set
    private val tried = LinkedHashSet<String>()
    private var switches = 0

    /** A tune the viewer made: [contentId] is what they picked; [sources] are its copies (primary first). */
    fun start(contentId: String, sources: List<SourceFailoverPolicy.Source>) {
        pickedContentId = contentId
        this.sources = sources
        tried.clear()
        tried += contentId
        switches = 0
    }

    /** Copies resolved later (the cross-playlist lookup) join the session without resetting what was tried. */
    fun addSources(more: List<SourceFailoverPolicy.Source>) {
        val known = sources.mapTo(HashSet()) { it.contentId }
        sources = sources + more.filter { known.add(it.contentId) }
    }

    /** [failedContentId] ended in a terminal failure: the source to switch to, or null for the error + Retry. */
    fun onTerminalFailure(
        failedContentId: String,
        offline: Boolean,
        replay: Boolean,
        playlistWide: Boolean,
    ): SourceFailoverPolicy.Source? {
        val decision = SourceFailoverPolicy.next(
            SourceFailoverPolicy.Input(
                sources = sources, failedContentId = failedContentId, tried = tried, switches = switches,
                offline = offline, replay = replay, playlistWide = playlistWide,
            ),
        )
        tried += failedContentId
        val target = (decision as? SourceFailoverPolicy.Decision.SwitchTo)?.source ?: return null
        tried += target.contentId
        switches++
        return target
    }

    /** The source on screen when it is NOT the one the viewer picked (shown as "Backup: …"); null otherwise. */
    fun backupShown(playingContentId: String): SourceFailoverPolicy.Source? =
        if (switches > 0 && playingContentId != pickedContentId) sources.firstOrNull { it.contentId == playingContentId } else null
}
