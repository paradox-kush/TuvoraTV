package com.nuvio.tv.core.telemetry

/**
 * Coarse, privacy-safe peak-memory properties for the `session_health` event, built from the samples the
 * diagnostics sampler already takes (no new sampler). Gives a baseline for sessions that SURVIVED, so a 300 MB
 * peak can be judged against a 2 GB box. Buckets only; never a raw byte count.
 */
object SessionMemoryPeakPolicy {
    /** Bucket label of the peak process PSS, e.g. `lt100`, `100_200`, `600p`. Null when no sample exists. */
    fun pssBucket(peakPssKb: Long): String? {
        if (peakPssKb <= 0L) return null
        val mb = peakPssKb / 1_024L
        return when {
            mb < 100 -> "lt100"
            mb < 200 -> "100_200"
            mb < 300 -> "200_300"
            mb < 400 -> "300_400"
            mb < 600 -> "400_600"
            else -> "600p"
        }
    }

    /** Peak java used / max as a percentage rounded DOWN to tens (0..100). Null when either side is unknown. */
    fun javaPctBucket(peakJavaKb: Long, javaMaxKb: Long): Int? {
        if (peakJavaKb <= 0L || javaMaxKb <= 0L) return null
        val pct = (peakJavaKb * 100L / javaMaxKb).coerceIn(0L, 100L).toInt()
        return pct / 10 * 10
    }

    /** The properties to add to `session_health`; empty when there is nothing sampled. */
    fun properties(peakPssKb: Long, peakJavaKb: Long, javaMaxKb: Long, tier: String?): Map<String, Any> = buildMap {
        pssBucket(peakPssKb)?.let { put("mem_peak_pss_mb_bucket", it) }
        javaPctBucket(peakJavaKb, javaMaxKb)?.let { put("mem_peak_java_pct", it) }
        if (isNotEmpty() && !tier.isNullOrBlank()) put("mem_tier", tier)
    }
}
