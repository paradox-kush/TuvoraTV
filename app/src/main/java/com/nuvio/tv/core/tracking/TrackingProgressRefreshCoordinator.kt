package com.nuvio.tv.core.tracking

import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope

data class TrackingProgressRefreshFailure(
    val providerId: TrackingProviderId,
    val cause: Throwable
)

@Singleton
class TrackingProgressRefreshCoordinator internal constructor(
    private val providers: TrackingProgressProviderRegistry,
    /**
     * Where the connected check and the refreshes run. MainActivity.onResume calls this from lifecycleScope (Main);
     * each provider's isAuthenticated is a per-profile DataStore flow whose first collect enters
     * ProfileDataStoreFactory.get's lock, and TV-N (SHIELD ANR) had Main blocked there behind another thread.
     */
    private val workContext: CoroutineContext,
) {
    @Inject
    constructor(providers: TrackingProgressProviderRegistry) : this(providers, Dispatchers.Default)

    suspend fun refreshConnected(intent: TrackingRefreshIntent): List<TrackingProgressRefreshFailure> =
        withContext(workContext) { refreshConnectedHere(intent) }

    private suspend fun refreshConnectedHere(intent: TrackingRefreshIntent): List<TrackingProgressRefreshFailure> =
        supervisorScope {
            providers.providers()
                .filter { provider -> provider.isAuthenticated.first() }
                .map { provider ->
                    async {
                        try {
                            provider.refresh(intent)
                            null
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            TrackingProgressRefreshFailure(provider.providerId, error)
                        }
                    }
                }
                .mapNotNull { operation -> operation.await() }
        }
}
