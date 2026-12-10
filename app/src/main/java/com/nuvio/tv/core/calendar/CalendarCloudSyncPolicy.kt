package com.nuvio.tv.core.calendar

/**
 * Fork: whether upstream's episode-calendar cache syncs through the backend
 * (`sync_pull_calendar_series` / `sync_push_calendar_series`).
 *
 * On since nuvio-backend `20261210130000_calendar_series_sync.sql` (NuvioMedia/self-host has no calendar surface,
 * so the RPCs were written there from this client contract). That migration must be live before a build with this
 * flag ships: without it every signed-in refresh fails its pull and re-posts the pending batch. Builds released
 * before the flip keep it off and never call the RPCs. A push only sends ids [CalendarIdPolicy] allows.
 */
internal object CalendarCloudSyncPolicy {
    const val BACKEND_HAS_CALENDAR_RPCS = true

    fun syncsRemote(signedInAccount: Boolean, backendHasRpcs: Boolean = BACKEND_HAS_CALENDAR_RPCS): Boolean =
        signedInAccount && backendHasRpcs
}
