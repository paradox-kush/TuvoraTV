package com.nuvio.tv.core.memory

import android.app.ActivityManager
import android.content.Context

/**
 * TV's honest self-measurement: ActivityManager's isLowRamDevice + memoryClass — the OS's
 * own words for "how much heap should you want" (twin of mobile's androidMain probe) — plus
 * total RAM since 12-10: a 2 GB box with heap class 256 is still a 2 GB box (graphics and
 * native buffers live outside the Java heap the class describes). Cached after the first read and mirrored
 * into [AppMemory] as the base tier.
 */
internal object AndroidMemoryTierProbe {

    /** Total RAM in MB, or 0 when the OS does not say (never degrades a device). */
    private fun totalRamMb(am: ActivityManager): Long = runCatching {
        ActivityManager.MemoryInfo().also(am::getMemoryInfo).totalMem / (1024L * 1024L)
    }.getOrDefault(0L).coerceAtLeast(0L)

    @Volatile
    private var cached: MemoryTier? = null

    fun tier(context: Context): MemoryTier = cached ?: run {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        // A null ActivityManager never happens in practice; not-low is the existing
        // default (the old raw check also fell to the bigger cache on null).
        val tier = if (am == null) MemoryTier.HIGH
        else MemoryTierPolicy.androidTier(am.isLowRamDevice, am.memoryClass, totalRamMb(am))
        cached = tier
        AppMemory.setBaseTier(tier)
        tier
    }
}
