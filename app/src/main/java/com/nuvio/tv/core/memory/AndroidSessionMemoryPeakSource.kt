package com.nuvio.tv.core.memory

import android.content.Context
import com.nuvio.tv.core.analytics.AppExitReporter
import com.nuvio.tv.core.contracts.SessionMemoryPeakSource
import com.nuvio.tv.core.telemetry.SessionMemoryPeakPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** Peaks from the existing 30 s diagnostics sampler, bucketed by [SessionMemoryPeakPolicy]. */
class AndroidSessionMemoryPeakSource @Inject constructor(
    @ApplicationContext private val context: Context,
) : SessionMemoryPeakSource {
    override fun sessionHealthProperties(): Map<String, Any> {
        val (peakPssKb, peakJavaKb) = AppExitReporter.currentRunMemoryPeaks(context)
        return SessionMemoryPeakPolicy.properties(
            peakPssKb = peakPssKb,
            peakJavaKb = peakJavaKb,
            javaMaxKb = Runtime.getRuntime().maxMemory() / 1_024L,
            tier = runCatching { AndroidMemoryTierProbe.tier(context).name }.getOrNull(),
        )
    }
}
