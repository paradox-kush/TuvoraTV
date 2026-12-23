package com.nuvio.tv.core.iptv.stalker

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * B275: the facts a Stalker live "won't play" report needs and could not tell apart, as closed tokens:
 *  - `stalker_identity`: `mag_fallback` when the stream request carried the MAG identity (the B259 portal-identity
 *    profile), else `neutral`;
 *  - `stalker_link`: `static` (the channel's own `cmd`, no create_link), `minted` (a first create_link), `remint`
 *    (a fresh create_link after a failure);
 *  - `stream_host`: `portal` (same host as the portal), `other` (a different host, e.g. a CDN), `unknown` (no portal
 *    identity yet, or a URL that does not parse).
 *  - `lineup_age` / `lineup_fetch`: see [lineupFacts].
 * Hosts are compared here, in memory; only the token leaves. Never a host, URL, MAC, token or portal name. Pure.
 */
object StalkerFailureFactsPolicy {
    const val IDENTITY_KEY = "stalker_identity"
    const val LINK_KEY = "stalker_link"
    const val HOST_KEY = "stream_host"

    val IDENTITY = setOf("neutral", "mag_fallback")
    val LINK = setOf("static", "minted", "remint")
    val HOST = setOf("portal", "other", "unknown")
    val LINEUP_AGE = setOf("lt1h", "lt6h", "lt24h", "lt72h", "ge72h", "unknown")
    val LINEUP_FETCH = setOf("none", "landed", "failed")

    fun identity(profile: StalkerStreamHeaderPolicy.Profile): String =
        if (profile == StalkerStreamHeaderPolicy.Profile.NEUTRAL_PLAYER) "neutral" else "mag_fallback"

    fun link(staticUrl: Boolean, remint: Boolean): String = when {
        remint -> "remint"
        staticUrl -> "static"
        else -> "minted"
    }

    fun streamHost(portalBase: String?, streamUrl: String?): String {
        val portal = portalBase?.trim()?.toHttpUrlOrNull()?.host ?: return "unknown"
        val stream = streamUrl?.trim()?.toHttpUrlOrNull()?.host ?: return "unknown"
        return if (portal.equals(stream, ignoreCase = true)) "portal" else "other"
    }

    /**
     * How old the stored channel list a link was minted from is, and how its last fetch in this process ended: a stale
     * list (a provider that renumbered its channels) and a dead channel both read as a 404 otherwise.
     */
    fun lineupFacts(builtAtMs: Long?, nowMs: Long, lastFetchLanded: Boolean?): Map<String, String> = linkedMapOf(
        "lineup_age" to lineupAge(builtAtMs, nowMs),
        "lineup_fetch" to when (lastFetchLanded) { null -> "none"; true -> "landed"; false -> "failed" },
    )

    private fun lineupAge(builtAtMs: Long?, nowMs: Long): String {
        if (builtAtMs == null || builtAtMs <= 0L || nowMs < builtAtMs) return "unknown"
        val hours = (nowMs - builtAtMs) / 3_600_000L
        return when {
            hours < 1L -> "lt1h"
            hours < 6L -> "lt6h"
            hours < 24L -> "lt24h"
            hours < 72L -> "lt72h"
            else -> "ge72h"
        }
    }

    fun facts(
        profile: StalkerStreamHeaderPolicy.Profile,
        staticUrl: Boolean,
        remint: Boolean,
        portalBase: String?,
        streamUrl: String?,
    ): Map<String, String> = linkedMapOf(
        IDENTITY_KEY to identity(profile),
        LINK_KEY to link(staticUrl, remint),
        HOST_KEY to streamHost(portalBase, streamUrl),
    )
}

/**
 * The categories of the live Stalker source now playing, written by the clean resolver once per live resolve and read
 * by the playback diagnostics formatter through core/contracts/PlaybackFailureFacts (the firewall port) when a FAILURE event is formatted. A non-Stalker live resolve writes an empty
 * map, so a stale value never rides on another channel's failure. Process-wide (like LiveDisplaySwitchLog); in memory.
 */
object StalkerFailureContext {
    fun set(facts: Map<String, String>) = com.nuvio.tv.core.contracts.PlaybackFailureFacts.set(facts)

    fun properties(): Map<String, Any> = com.nuvio.tv.core.contracts.PlaybackFailureFacts.properties()

    internal fun resetForTest() = com.nuvio.tv.core.contracts.PlaybackFailureFacts.set(emptyMap())
}
