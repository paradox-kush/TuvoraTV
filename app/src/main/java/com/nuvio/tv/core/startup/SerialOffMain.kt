package com.nuvio.tv.core.startup

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Fire-and-forget calls into a service whose first lookup can build a large Hilt graph, run off Main and in the order
 * they were posted (start-before-stop stays true). Never cancelled with an Activity: a stop posted from onStop must
 * still run after the Activity is destroyed.
 *
 * Why: MainActivity injected StartupSyncService (every sync service, the Supabase client) on Main while the FIRST_UI
 * STARTUP_SYNC task built the same singleton off Main, so Main waited in Dagger's DoubleCheck lock (B322 pattern;
 * TV-E's ANR trace has that worker mid-build at the moment MainActivity was injecting).
 */
class SerialOffMain(
    @Suppress("OPT_IN_USAGE") context: CoroutineContext = Dispatchers.Default.limitedParallelism(1),
) {
    private val scope = CoroutineScope(SupervisorJob() + context)

    fun post(block: () -> Unit) {
        scope.launch { block() }
    }
}
