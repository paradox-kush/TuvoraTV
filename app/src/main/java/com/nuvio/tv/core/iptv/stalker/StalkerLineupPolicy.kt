package com.nuvio.tv.core.iptv.stalker

import com.nuvio.tv.core.iptv.IptvCatalogFreshness

/**
 * What a Live TV browse does with the stored Stalker lineup: serve it, serve it and refresh it in the
 * background, or wait for a fetch.
 *
 * Port of the phone fix. The 2026-12-02 report (phone, 26k-channel portal, a slow mobile line abroad): a lineup a day old made
 * every Live TV visit re-download the whole lineup BEFORE showing anything. On that line the download
 * outlasted the page's 25 s deadline, so the page showed an error while a complete lineup sat on disk,
 * and leaving the page cancelled the download, so the next visit started over. A stored, non-empty
 * lineup is always shown; age only decides whether a background refresh is due. Only a missing (or
 * stored-empty) lineup, or an explicit refresh, makes the caller wait.
 */
internal object StalkerLineupPolicy {

    enum class Action {
        /** Stored and fresh: read it. */
        SERVE_STORED,
        /** Stored but due: read it now, refresh in the background (the page reloads when it lands). */
        SERVE_STORED_AND_REFRESH,
        /** Nothing usable stored, or the user asked for a refresh: the caller waits for the fetch. */
        FETCH,
    }

    /** Same interval as before: the playlist's own refresh hours, 12 when it has none. */
    const val FALLBACK_REFRESH_HOURS = 12

    fun decide(builtAtMs: Long?, liveCount: Int?, refreshHours: Int, nowMs: Long, force: Boolean): Action {
        if (force || builtAtMs == null) return Action.FETCH
        if (!IptvCatalogFreshness.stale(builtAtMs, refreshHours, nowMs, fallbackHours = FALLBACK_REFRESH_HOURS)) {
            return Action.SERVE_STORED
        }
        return if ((liveCount ?: 0) > 0) Action.SERVE_STORED_AND_REFRESH else Action.FETCH
    }
}
