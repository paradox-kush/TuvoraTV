package com.nuvio.tv.core.player

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream

/** An add-on that answered this request without a single playable link (F38). */
data class NoLinkSource(
    val name: String,
    /** What the add-on itself said in its placeholder entry ("No links available"), if it sent one. */
    val note: String?,
)

/**
 * F38: add-ons that answer with no playable links (StreamFusion "No links available", Wastream) are not
 * listed as if they had streams, and auto-play never starts on one. Mirrors NuvioMobile's
 * `NoLinkSourcePolicy` (commonMain); pure, so it tests without the network.
 *
 * - **Streams**: at least one entry carries something to play.
 * - **No links**: the add-on answered with `streams: []` or only placeholder entries. Sent on as a lane with no
 *   streams (and the add-on's own note); hidden from the list and chips but named ("No links from: …").
 * - **Failed**: the request failed. Never shown as "no links" (bounded-load rule).
 *
 * A placeholder is detected by structure only: no `url`, `infoHash`, `externalUrl`, `ytId`, `nzbUrl` or
 * `clientResolve`. Title text is never read.
 */
object NoLinkSourcePolicy {
    /** Longest add-on note kept for display; add-ons sometimes put a whole paragraph in `title`. */
    const val MAX_NOTE_LENGTH = 140

    fun isPlaceholder(stream: Stream): Boolean =
        stream.url.isNullOrBlank() &&
            stream.infoHash.isNullOrBlank() &&
            stream.externalUrl.isNullOrBlank() &&
            stream.ytId.isNullOrBlank() &&
            stream.nzbUrl.isNullOrBlank() &&
            stream.clientResolve == null &&
            stream.serverTarget == null

    /** The playable entries of one add-on answer, and the note of its first placeholder when none is playable. */
    fun split(streams: List<Stream>): Pair<List<Stream>, String?> {
        val (placeholders, playable) = streams.partition(::isPlaceholder)
        val note = if (playable.isEmpty()) {
            placeholders.firstNotNullOfOrNull { noteOf(it.name, it.title, it.description) }
        } else {
            null
        }
        return playable to note
    }

    /** The text to show for a placeholder entry: its title, else description, else name; one line, capped. */
    fun noteOf(name: String?, title: String?, description: String?): String? =
        listOf(title, description, name)
            .firstNotNullOfOrNull { text ->
                text?.lineSequence()
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.joinToString(" ")
                    ?.takeIf { it.isNotEmpty() }
            }
            ?.let { if (it.length > MAX_NOTE_LENGTH) it.take(MAX_NOTE_LENGTH - 1).trimEnd() + "…" else it }

    /** A lane the repository sent with no streams: the add-on answered, with nothing to play. */
    fun isNoLinkLane(group: AddonStreams): Boolean = group.streams.isEmpty()

    /** The add-ons that answered with no links, in list order, each named once. */
    fun noLinkSources(groups: List<AddonStreams>): List<NoLinkSource> =
        groups
            .filter(::isNoLinkLane)
            .distinctBy { it.addonName }
            .map { NoLinkSource(name = it.addonName, note = it.noLinkNote) }

    /** The lanes the list, chips and auto-play see: everything except no-link lanes. */
    fun visibleGroups(groups: List<AddonStreams>): List<AddonStreams> = groups.filterNot(::isNoLinkLane)

    /** [result] as the list, chips and auto-play see it: no-link lanes removed (they are named separately). */
    fun visibleResult(result: NetworkResult<List<AddonStreams>>): NetworkResult<List<AddonStreams>> =
        if (result is NetworkResult.Success) NetworkResult.Success(visibleGroups(result.data)) else result
}
