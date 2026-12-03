package com.nuvio.tv.core.contracts

/**
 * Neutral seam between the clean live player (upstream-aligned) and the fork's Sports feature, for the player's "Game"
 * control (S1b). The fork implements it in core/radar and binds it in `core/di/LiveGameLookupModule`; the player never
 * names a radar type (ArchitectureTest firewall).
 */
fun interface LiveGameLookup {
    /**
     * The game route id for the Sports game the channel [channelId] / [channelName] is confidently showing at [nowMs],
     * or null (no game, or not sure enough to offer one). May read the channel's guide; never throws for a missing one.
     */
    suspend fun gameIdFor(channelId: String, channelName: String, nowMs: Long): String?
}
