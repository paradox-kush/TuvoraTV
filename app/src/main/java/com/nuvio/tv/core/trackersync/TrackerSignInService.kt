package com.nuvio.tv.core.trackersync

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.network.SyncBackendDefaults
import com.nuvio.tv.core.network.SyncBackendSupabaseProvider
import com.nuvio.tv.core.network.hasSameConnectionIdentity
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.TraktAuthDataStore
import com.nuvio.tv.data.repository.TraktAuthService
import com.nuvio.tv.data.simkl.SimklAuthRepository
import com.nuvio.tv.data.simkl.SimklSyncRepository
import com.nuvio.tv.data.trakt.TraktSyncRepository
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import dagger.Lazy
import io.github.jan.supabase.postgrest.exception.PostgrestRestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Composition root of "Keep tracker sign-ins in my Tuvora account" on TV: adapts the Trakt / Simkl stores, one RPC on
 * the selected Supabase client, and "which profile is active while a real account is signed in to Tuvora's hosted
 * backend" (the RPCs exist only there) into [TrackerSignInPorts], and owns the coordinator.
 *
 * Process start registers only a lazy events proxy ([registerEvents], every process: a headless Trakt refresh must
 * still be reported, or the kept copy falls behind the device). The coordinator — and its network calls — are built on
 * the first event or at the first UI start ([start]).
 */
@Singleton
class TrackerSignInService @Inject constructor(
    private val provider: SyncBackendSupabaseProvider,
    private val authManager: AuthManager,
    private val profileManager: ProfileManager,
    private val traktAuthDataStore: TraktAuthDataStore,
    private val traktAuthService: TraktAuthService,
    private val traktSyncRepository: TraktSyncRepository,
    private val simklAuthRepository: SimklAuthRepository,
    private val simklSyncRepository: SimklSyncRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun hosted(): Boolean = SyncBackendDefaults.hosted().hasSameConnectionIdentity(provider.selectedBackend)

    private fun accountProfile(auth: AuthState, profileId: Int): Int? =
        if (auth is AuthState.FullAccount && hosted()) profileId else null

    // Seeded synchronously: the graph may be built BY an event, whose profile check must not see a not-yet-collected null.
    private val activeProfile: StateFlow<Int?> =
        combine(authManager.authState, profileManager.activeProfileId, ::accountProfile)
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, accountProfile(authManager.authState.value, profileManager.activeProfileId.value))

    private val local = object : TrackerLocalSessions {
        override suspend fun current(kind: TrackerKind, profileId: Int): TrackerSignIn? = when (kind) {
            TrackerKind.TRAKT -> traktAuthDataStore.getCurrentState(profileId).toTrackerSignIn()
            // Simkl's store is scoped to the active profile.
            TrackerKind.SIMKL ->
                if (profileId == profileManager.activeProfileId.value) simklAuthRepository.currentSignIn() else null
        }

        override suspend fun install(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn) {
            if (profileId != profileManager.activeProfileId.value) return
            when (kind) {
                TrackerKind.TRAKT -> {
                    val refresh = signIn.refreshToken?.takeIf { it.isNotBlank() } ?: return
                    traktAuthDataStore.saveRestoredToken(
                        profileId = profileId,
                        accessToken = signIn.accessToken,
                        refreshToken = refresh,
                        // No tracker clock (phone relay): treat as issued now; refresh runs when it nears expiry.
                        createdAt = signIn.issuedAtEpochSec ?: (System.currentTimeMillis() / 1_000L),
                        expiresIn = (signIn.expiresInSec ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                        username = signIn.username,
                        userSlug = signIn.userId,
                    )
                    runCatching { traktAuthService.fetchUserSettings() }
                        .onFailure { if (it is CancellationException) throw it }
                    traktSyncRepository.clearCurrentProfile()
                    traktSyncRepository.refreshAsync(TrackingRefreshIntent.INVALIDATED)
                }
                TrackerKind.SIMKL -> {
                    if (simklAuthRepository.installSignIn(profileId, signIn.accessToken)) {
                        simklSyncRepository.refreshAsync(TrackingRefreshIntent.INVALIDATED)
                    }
                }
            }
        }
    }

    private val rpc = TrackerRpc { name, params ->
        try {
            try {
                parseBody(provider.postgrest.rpc(name, params).data)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!authManager.refreshSessionIfJwtExpired(e)) throw e
                parseBody(provider.postgrest.rpc(name, params).data)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PostgrestRestException) {
            throw TrackerRpcError(e.code, e)
        } catch (e: Throwable) {
            throw TrackerRpcError(null, e)
        }
    }

    // A void RPC (clear_tracker_tokens) answers with an empty body.
    private fun parseBody(body: String): JsonElement =
        if (body.isBlank()) JsonNull else Json.parseToJsonElement(body)

    val ports: TrackerSignInPorts = TrackerSignInPorts(
        local = local,
        rpc = rpc,
        activeProfile = activeProfile,
        webBaseUrl = { WEB_BASE_URL },
        nowEpochMs = System::currentTimeMillis,
    )

    internal val coordinator: TrackerSignInCoordinator by lazy { TrackerSignInCoordinator(ports, scope) }

    val settings: TrackerSignInSettings get() = coordinator

    /** Builds a phone-login controller owned by the caller's scope (the screen's ViewModel): it dies with the screen. */
    fun phoneLogin(ownerScope: CoroutineScope): TrackerPhoneLogin = TrackerPhoneLoginController(ports, ownerScope)

    private var started = false

    /** First UI start: restore a kept sign-in when the active profile has none (one small call, event-driven). */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        coordinator.start()
    }

    companion object {
        const val WEB_BASE_URL = "https://tuvora.co"

        /**
         * Every process: route the auth code's events to the coordinator, building it on the first event only. The
         * Hilt graph is not touched here (headless-start ANR rule, B322).
         */
        fun registerEvents(service: Lazy<TrackerSignInService>) {
            TrackerSignInEventsAccess.register(object : TrackerSignInEvents {
                override fun signedIn(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn) =
                    service.get().coordinator.signedIn(kind, profileId, signIn)

                override fun refreshed(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn, previousRefreshToken: String) =
                    service.get().coordinator.refreshed(kind, profileId, signIn, previousRefreshToken)

                override fun signedOut(kind: TrackerKind, profileId: Int) =
                    service.get().coordinator.signedOut(kind, profileId)

                override fun rejected(kind: TrackerKind, profileId: Int, rejectedAccessToken: String) =
                    service.get().coordinator.rejected(kind, profileId, rejectedAccessToken)
            })
        }
    }
}
