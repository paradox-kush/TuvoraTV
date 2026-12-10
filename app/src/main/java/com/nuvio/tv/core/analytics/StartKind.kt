package com.nuvio.tv.core.analytics

/**
 * Which entry point brought the process up — persisted as the run's `start_kind` so the next `app_exit`
 * can name the job behind a headless low-memory kill. Wire names are stable telemetry values.
 */
enum class StartKind(val wire: String) {
    UI("ui"),
    TV_CHANNEL_JOB("tv_channel_job"),
    IPTV_REFRESH_WORKER("iptv_refresh_worker"),
    DOWNLOADS_JOB("downloads_job"),
    DOWNLOADS_WORKER("downloads_worker"),
}

/** Pure: whether an entry point may claim the run's `start_kind`. */
object StartKindPolicy {

    /** An entry point that arrives within this window of process start is taken to be what started it. */
    const val WINDOW_MS = 15_000L

    /**
     * Only the FIRST claimant, and only within [WINDOW_MS] of process start: a job that runs in a process
     * the user opened an hour ago did not start it, and a UI launch that claims first keeps the run "ui".
     */
    fun shouldRecord(existing: String?, processAgeMs: Long): Boolean =
        existing == null && processAgeMs in 0..WINDOW_MS
}
