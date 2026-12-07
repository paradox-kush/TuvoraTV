package com.nuvio.tv.playback.core

/** The three same-engine re-opens a live Media3 start may try before an engine hand-off. */
enum class LiveFormatStep {
    /** Xtream-style `.../N.m3u8` that is not a playlist: ask for the sibling `.../N.ts` as raw MPEG-TS. */
    SIBLING_TS_URL,

    /** The same URL, but treat the bytes as raw MPEG-TS (forced `video/mp2t`). */
    FORCE_RAW_TS,

    /** The same URL, but treat the bytes as HLS (forced `application/x-mpegURL`). */
    FORCE_HLS,
}

/**
 * B262: a live stream whose URL or declared type lies about its container (an `.m3u8` that is raw
 * TS or an HTML error page, an extension-less HLS playlist) used to fail Media3 and go straight to
 * the libmpv hand-off, or to a terminal "unreadable stream format" when mpv could not read it
 * either. A stock ExoPlayer app re-opens the same player once with a forced MIME type. This is the
 * pure decision for that: no I/O, no URL ever leaves this object's return values.
 *
 * Contract (every line is a test):
 *  - live only, Media3 only (the ladder re-opens the SAME engine; libmpv sniffs for itself);
 *  - a single-use link (Stalker) runs the ladder too, but never on the spent URL: the caller mints a
 *    fresh link first ([requiresFreshLink]) and applies the step to that (lab S7a-c, B297, B298 —
 *    until 2026-12-07 these were excluded and every Stalker format mismatch ended on "cannot play");
 *  - each step at most once per channel (the caller keeps [Input.tried] by stream identity,
 *    never by URL); once nothing is left the caller falls through to today's hand-off.
 */
object LiveFormatLadderPolicy {

    data class Input(
        val contentType: ContentType,
        val engine: EngineType,
        val failure: PlaybackFailure,
        val delivery: EvidenceFact<DeliveryType>?,
        val url: String,
        val singleUse: Boolean,
        val tried: Set<LiveFormatStep>,
    )

    fun next(input: Input): LiveFormatStep? {
        if (input.contentType != ContentType.LIVE) return null
        if (input.engine != EngineType.MEDIA3) return null
        if (input.failure.retryability != Retryability.HANDOFF_ELIGIBLE) return null
        val delivery = input.delivery
        return when {
            input.failure.code == FailureCode.MANIFEST_INVALID &&
                input.failure.domain == FailureDomain.MANIFEST &&
                delivery?.value == DeliveryType.HLS -> when {
                LiveFormatStep.SIBLING_TS_URL !in input.tried && siblingTsUrl(input.url, input.singleUse) != null ->
                    LiveFormatStep.SIBLING_TS_URL
                LiveFormatStep.FORCE_RAW_TS !in input.tried -> LiveFormatStep.FORCE_RAW_TS
                else -> null
            }
            input.failure.code == FailureCode.DEMUX_FAILED &&
                input.failure.domain == FailureDomain.DEMUX &&
                !isDeclared(delivery) &&
                LiveFormatStep.FORCE_HLS !in input.tried -> LiveFormatStep.FORCE_HLS
            else -> null
        }
    }

    /** Steps that are spent once [step] is taken: the sibling-.ts re-open already plays as raw TS. */
    fun spentBy(step: LiveFormatStep): Set<LiveFormatStep> = when (step) {
        LiveFormatStep.SIBLING_TS_URL -> setOf(LiveFormatStep.SIBLING_TS_URL, LiveFormatStep.FORCE_RAW_TS)
        else -> setOf(step)
    }

    /** A spent single-use link is never re-requested: the re-open needs a freshly minted one. */
    fun requiresFreshLink(input: Input): Boolean = input.singleUse

    /**
     * The `.ts` form of a live `.m3u8` link, query kept (a play token rides it, as in the reference
     * player's `tsLinkFor`); null when there is none to guess.
     *  - Any link: the Xtream shape `http://host/[live/]user/pass/123.m3u8[?q]`.
     *  - A single-use (minted) link also: any path ending `.m3u8`, or an `extension=m3u8` parameter
     *    (Ministra play URLs). It is minted per open by the same portal that serves both forms; a
     *    reusable non-Xtream URL is never guessed at, because that guess costs a request on a host
     *    that never offered a `.ts`.
     */
    fun siblingTsUrl(url: String, singleUse: Boolean = false): String? {
        val base = url.substringBefore('?')
        val query = url.substring(base.length)
        if (XTREAM_LIVE_M3U8.matches(base)) return base.dropLast(M3U8.length) + ".ts" + query
        if (!singleUse) return null
        if (base.endsWith(M3U8, ignoreCase = true) && base.substringAfter("://").contains('/')) {
            return base.dropLast(M3U8.length) + ".ts" + query
        }
        if (EXTENSION_M3U8.containsMatchIn(query)) {
            return base + EXTENSION_M3U8.replace(query) { it.groupValues[1] + "ts" }
        }
        return null
    }

    /** The evidence the re-open presents to the engine; the forced fact is tagged as ladder-made. */
    fun evidenceFor(step: LiveFormatStep, current: StreamEvidence): StreamEvidence = when (step) {
        LiveFormatStep.SIBLING_TS_URL,
        LiveFormatStep.FORCE_RAW_TS,
        -> current.copy(
            delivery = EvidenceFact(DeliveryType.RAW_TRANSPORT_STREAM, EvidenceProvenance.LADDER_FORCED),
            container = EvidenceFact(ContainerType.MPEG_TS, EvidenceProvenance.LADDER_FORCED),
        )
        LiveFormatStep.FORCE_HLS -> current.copy(
            delivery = EvidenceFact(DeliveryType.HLS, EvidenceProvenance.LADDER_FORCED),
            container = null,
        )
    }

    /** "No declared delivery": nothing, unknown, or only guessed from the URL. */
    private fun isDeclared(delivery: EvidenceFact<DeliveryType>?): Boolean =
        delivery != null &&
            delivery.value != DeliveryType.UNKNOWN &&
            delivery.provenance != EvidenceProvenance.URL_INFERRED &&
            delivery.provenance != EvidenceProvenance.UNKNOWN

    private const val M3U8 = ".m3u8"
    private val EXTENSION_M3U8 = Regex("([?&]extension=)m3u8(?=&|$)", RegexOption.IGNORE_CASE)
    private val XTREAM_LIVE_M3U8 =
        Regex("^https?://[^/?#]+(/live)?/[^/?#]+/[^/?#]+/\\d+\\.m3u8$", RegexOption.IGNORE_CASE)
}
