package com.nuvio.tv.core.iptv.stalker

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * B275: the three facts a Stalker live "won't play" report needs and could not tell apart, as closed tokens:
 *  - `stalker_identity`: `mag_fallback` when the stream request carried the MAG identity (the B259 portal-identity
 *    profile), else `neutral`;
 *  - `stalker_link`: `static` (the channel's own `cmd`, no create_link), `minted` (a first create_link), `remint`
 *    (a fresh create_link after a failure);
 *  - `stream_host`: `portal` (same host as the portal), `other` (a different host, e.g. a CDN), `unknown` (no portal
 *    identity yet, or a URL that does not parse).
 * Hosts are compared here, in memory; only the token leaves. Never a host, URL, MAC, token or portal name. Pure.
 */
object StalkerFailureFactsPolicy {
    const val IDENTITY_KEY = "stalker_identity"
    const val LINK_KEY = "stalker_link"
    const val HOST_KEY = "stream_host"

    val IDENTITY = setOf("neutral", "mag_fallback")
    val LINK = setOf("static", "minted", "remint")
    val HOST = setOf("portal", "other", "unknown")

    fun identity(profile: StalkerStreamHeaderPolicy.Profile): String =
        if (profile == StalkerStreamHeaderPolicy.Profile.PORTAL_IDENTITY) "mag_fallback" else "neutral"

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
