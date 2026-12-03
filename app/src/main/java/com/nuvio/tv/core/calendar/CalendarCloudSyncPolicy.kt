package com.nuvio.tv.core.calendar

/**
 * Fork: whether upstream's episode-calendar cache syncs through the backend
 * (`sync_pull_calendar_series` / `sync_push_calendar_series`).
 *
 * Those RPCs exist only on Nuvio's cloud: neither Tuvora's backend nor `NuvioMedia/self-host` has them, so
 * every signed-in refresh would make a failing pull and, with a never-cleared pending set, re-post the whole
 * pending batch each time (the recurring-network-work rule). Off until the migration is ported to
 * nuvio-backend; the calendar cache stays per device, filled from the add-ons' schedules.
 */
internal object CalendarCloudSyncPolicy {
    const val BACKEND_HAS_CALENDAR_RPCS = false

    fun syncsRemote(signedInAccount: Boolean, backendHasRpcs: Boolean = BACKEND_HAS_CALENDAR_RPCS): Boolean =
        signedInAccount && backendHasRpcs
}
