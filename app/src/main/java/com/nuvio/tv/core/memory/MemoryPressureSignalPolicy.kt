package com.nuvio.tv.core.memory

/**
 * Decides whether the OS is telling us about memory pressure RIGHT NOW, from whichever honest
 * Android signal the running API level actually delivers, and debounces it so the registry is
 * never walked more than once per [MIN_PRESSURE_INTERVAL_MS].
 *
 * Verified 2026-12-10 against developer.android.com/reference/android/content/ComponentCallbacks2:
 * TRIM_MEMORY_RUNNING_MODERATE (5) / RUNNING_LOW (10) / RUNNING_CRITICAL (15) are documented
 * "Apps are not notified of this level since API level 34". So:
 *  - API < 34: the OS's own RUNNING_* trim is the pressure source (it arrives seconds before a
 *    low-memory kill; field data 12-10 saw it 1–34 s ahead of 7 user-visible kills). The 30 s
 *    MemoryInfo sample only supplies the all-clear there — feeding pressure from both would let one
 *    real event count twice toward the governor's 2-consecutive escalation.
 *  - API >= 34: no trim arrives while on screen; the honest signal is ActivityManager.getMemoryInfo()
 *    (`lowMemory`, `availMem` vs `threshold`), read from the existing 30 s diagnostics sampler.
 *
 * Pure (Android constants are mirrored as ints) so it tests without a device.
 */
internal object MemoryPressureSignalPolicy {

    /** First API level that no longer delivers RUNNING_* trims to apps. */
    const val API_NO_RUNNING_TRIM = 34

    // Mirrors android.content.ComponentCallbacks2 (values are API-stable; docs say compare ranges).
    const val TRIM_MEMORY_RUNNING_MODERATE = 5
    const val TRIM_MEMORY_RUNNING_LOW = 10
    const val TRIM_MEMORY_RUNNING_CRITICAL = 15

    /** Never walk the registry for pressure more often than this (the sampler ticks every 30 s). */
    const val MIN_PRESSURE_INTERVAL_MS = 10_000L

    enum class Signal { PRESSURE, RELAX, NONE }

    /** One ActivityManager.MemoryInfo reading, in bytes. */
    data class SystemMemory(
        val lowMemory: Boolean,
        val availBytes: Long,
        val thresholdBytes: Long,
        val totalBytes: Long,
    )

    /** An Application.onTrimMemory level. UI_HIDDEN/BACKGROUND are "left the screen", not pressure. */
    fun fromTrimLevel(level: Int, apiLevel: Int): Signal =
        if (apiLevel < API_NO_RUNNING_TRIM && level in TRIM_MEMORY_RUNNING_MODERATE..TRIM_MEMORY_RUNNING_CRITICAL) {
            Signal.PRESSURE
        } else {
            Signal.NONE
        }

    /**
     * A MemoryInfo sample. Pressure (API 34+ only) when the system says low memory, or available
     * memory is within 25% of the kill threshold — the sampler is 30 s apart, so waiting for the
     * threshold itself would be too late. All-clear (any API) once available memory is at least
     * twice the threshold; the band between is hysteresis and says nothing.
     */
    fun fromSystemMemory(sample: SystemMemory, apiLevel: Int): Signal {
        if (sample.thresholdBytes <= 0L || sample.totalBytes <= 0L || sample.availBytes < 0L ||
            sample.availBytes > sample.totalBytes
        ) {
            return Signal.NONE // a reading we cannot trust is no signal, never a guess
        }
        val pressured = sample.lowMemory || sample.availBytes <= sample.thresholdBytes + sample.thresholdBytes / 4
        return when {
            pressured -> if (apiLevel >= API_NO_RUNNING_TRIM) Signal.PRESSURE else Signal.NONE
            sample.availBytes >= sample.thresholdBytes * 2 -> Signal.RELAX
            else -> Signal.NONE
        }
    }

    /**
     * Admits at most one PRESSURE per [minIntervalMs]; RELAX and NONE pass through. Not
     * thread-safe on its own — the owner (AppMemory) calls it under its lock.
     */
    class Debouncer(private val minIntervalMs: Long = MIN_PRESSURE_INTERVAL_MS) {
        private var lastPressureAtMs: Long? = null

        fun admit(signal: Signal, nowMs: Long): Signal {
            if (signal != Signal.PRESSURE) return signal
            val last = lastPressureAtMs
            if (last != null && nowMs - last < minIntervalMs) return Signal.NONE
            lastPressureAtMs = nowMs
            return Signal.PRESSURE
        }
    }
}
