package com.nuvio.tv.core.iptv.stalker

/**
 * B294 (reopened 2026-12-18): which Stalker requests may hold a portal slot for a long time.
 *
 * A session sends at most [StalkerSession]'s two requests at once (a real MAG box opens a couple of
 * connections; more gets a portal to ban us). The whole-lineup download (`get_all_channels`, ~13 MB for
 * 23k channels) and the bulk guide (`get_epg_info`, up to ~175 MB) each hold a slot for their entire
 * download. With both running, every browse request - the Movies and Series category lists the IPTV page
 * waits on - queued behind them until its 25 s deadline: "Series never load", and Movies too.
 *
 * So the long downloads share ONE lane: at most [MAX_CONCURRENT_BULK] of them at a time, which always
 * leaves a slot for browsing. The portal still never sees more than two connections; a second download
 * waits for the first (background work, nobody watches it).
 */
internal object StalkerRequestLanes {
    /** Long downloads allowed at once. Must stay below the session's total, or browsing can starve again. */
    const val MAX_CONCURRENT_BULK = 1

    /** Actions whose reply is a whole-catalog download, however they are fetched (streamed or not). */
    private val BULK_ACTIONS = setOf("get_all_channels", "get_epg_info")

    fun isBulk(action: String?): Boolean = action in BULK_ACTIONS
}
