package com.nuvio.tv.core.contracts

/**
 * Coarse peak-memory properties of the current run for `session_health` (numbers and the tier name only). A neutral
 * port so the upstream telemetry service never names the fork's memory and exit-report code.
 */
interface SessionMemoryPeakSource {
    /** Empty when nothing has been sampled this run. */
    fun sessionHealthProperties(): Map<String, Any>
}
