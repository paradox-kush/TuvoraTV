package com.nuvio.tv.core.contracts

/**
 * Closed-category facts the live source now playing attaches to a playback FAILURE event (B275: Stalker identity,
 * link and stream-host tokens). A fork source writes them once per resolve (an empty map for any other source, so a
 * stale value never rides on another channel's failure); the playback diagnostics formatter reads them. Values are
 * closed tokens only — never a host, URL, MAC, token or portal name. Process-wide and in memory.
 */
object PlaybackFailureFacts {
    @Volatile
    private var current: Map<String, String> = emptyMap()

    fun set(facts: Map<String, String>) {
        current = facts
    }

    fun properties(): Map<String, Any> = current
}
