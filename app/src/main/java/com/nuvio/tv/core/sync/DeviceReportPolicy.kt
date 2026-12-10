package com.nuvio.tv.core.sync

/**
 * Whether to send `report_device` now. [SyncDeviceReporter] is the device row's only writer on TV
 * (upstream's register_current_device is not wired), and the report bumps `account_devices.last_seen`,
 * which the dashboard and the lifecycle emails read. Sync pushes bump it too, but a TV that stays in
 * memory and only browses pushes nothing, so the app re-reports on resume, at most once per
 * [REFRESH_INTERVAL_MS] (the old registration's cadence).
 *
 * A report skipped for lack of a token records nothing, so the next resume reports at once: that closes
 * the offline-cold-start gap (signed in from disk before the token refresh lands) without a retry loop.
 *
 * KMP twin: `com.nuvio.app.core.sync.DeviceReportPolicy` (NuvioMobile / NuvioDesktop commonMain).
 */
object DeviceReportPolicy {
    const val REFRESH_INTERVAL_MS: Long = 15L * 60L * 1000L

    /** [lastReportedAtMs] is null when this client id has not been reported in this process (or it failed). */
    fun shouldReport(lastReportedAtMs: Long?, nowMs: Long, signedIn: Boolean, hasToken: Boolean): Boolean = when {
        !signedIn || !hasToken -> false
        lastReportedAtMs == null -> true
        // Defensive: callers use a monotonic clock, but a clock that went backwards must not wait out a bogus window.
        nowMs < lastReportedAtMs -> true
        else -> nowMs - lastReportedAtMs >= REFRESH_INTERVAL_MS
    }
}
