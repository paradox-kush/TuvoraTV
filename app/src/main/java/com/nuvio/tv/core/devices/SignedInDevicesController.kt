package com.nuvio.tv.core.devices

import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.LoadOutcome
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.LoadSurface
import com.nuvio.tv.core.network.SyncBackendSupabaseProvider
import io.github.jan.supabase.postgrest.rpc
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The two RPCs, behind a port so the controller tests without the network. */
interface SignedInDevicesBackend {
    suspend fun listSessions(): List<SignedInSessionRow>

    /** true = ended, false = not found / not this account's. Throws on a refusal (e.g. `use_sign_out`). */
    suspend fun revokeSession(sessionId: String): Boolean
}

@Singleton
class SupabaseSignedInDevicesBackend @Inject constructor(
    private val supabaseProvider: SyncBackendSupabaseProvider,
) : SignedInDevicesBackend {
    override suspend fun listSessions(): List<SignedInSessionRow> =
        supabaseProvider.postgrest.rpc("list_my_sessions").decodeList<SignedInSessionRow>()

    override suspend fun revokeSession(sessionId: String): Boolean =
        supabaseProvider.postgrest
            .rpc("revoke_my_session", buildJsonObject { put("p_session_id", sessionId) })
            .decodeAs<Boolean>()
}

data class SignedInDevicesUiState(
    val status: LoadStatus = LoadStatus.Idle,
    val devices: List<SignedInDevice> = emptyList(),
    /** Non-null while the "Sign out <name>?" confirm (E2) is open. */
    val pendingRevoke: SignedInDevice? = null,
    val revoking: Boolean = false,
    /** Shown inside the open confirm; it stays open so the viewer can retry (E1 failed state). */
    val revokeError: String? = null,
)

/**
 * State holder for Settings › Account › Signed-in devices (TV twin of NuvioMobile's SignedInDevicesController).
 * Loads when the section appears and again only on Retry or after a sign-out (an event, never a timer). The load is
 * bounded (BoundedLoad: Loaded / Empty / Failed within 20 s); a failure is never drawn as an empty list.
 * The current device is never revoked remotely: its row hands off to the Account screen's own sign-out.
 */
@Singleton
class SignedInDevicesController(
    private val backend: SignedInDevicesBackend,
    private val scope: CoroutineScope,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
) {
    @Inject
    constructor(backend: SupabaseSignedInDevicesBackend) :
        this(backend, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    private val _state = MutableStateFlow(SignedInDevicesUiState())
    val state: StateFlow<SignedInDevicesUiState> = _state.asStateFlow()

    private var loadJob: Job? = null

    /** Show the list (first appearance or Retry). A load already in flight is not stacked. */
    fun load() {
        if (loadJob?.isActive == true) return
        _state.update { it.copy(status = BoundedLoad.begin(LoadSurface.SIGNED_IN_DEVICES)) }
        loadJob = scope.launch {
            val outcome = BoundedLoad.run(
                LoadSurface.SIGNED_IN_DEVICES,
                isEmpty = { rows: List<SignedInSessionRow> -> rows.isEmpty() },
            ) { backend.listSessions() }
            _state.update { s ->
                when (outcome) {
                    is LoadOutcome.Failed -> s.copy(status = outcome.status)
                    else -> s.copy(
                        status = outcome.status,
                        devices = SignedInDevicesPolicy.toDevices(outcome.valueOrNull().orEmpty(), nowEpochMs()),
                    )
                }
            }
        }
    }

    /** A row was chosen. This device signs out locally; any other asks first (E2: it cannot be undone). */
    fun select(device: SignedInDevice, onSignOutThisDevice: () -> Unit) {
        if (device.isCurrent) {
            onSignOutThisDevice()
            return
        }
        _state.update { it.copy(pendingRevoke = device, revokeError = null) }
    }

    fun cancelRevoke() {
        if (_state.value.revoking) return
        _state.update { it.copy(pendingRevoke = null, revokeError = null) }
    }

    fun confirmRevoke(onSignOutThisDevice: () -> Unit) {
        val device = _state.value.pendingRevoke ?: return
        if (_state.value.revoking) return
        _state.update { it.copy(revoking = true, revokeError = null) }
        scope.launch {
            val outcome = try {
                SignedInDevicesPolicy.revokeOutcome(backend.revokeSession(device.sessionId), null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                SignedInDevicesPolicy.revokeOutcome(null, e.message)
            }
            when (outcome) {
                RevokeOutcome.SIGNED_OUT, RevokeOutcome.ALREADY_GONE -> {
                    _state.update { s ->
                        s.copy(
                            revoking = false,
                            pendingRevoke = null,
                            devices = s.devices.filterNot { it.sessionId == device.sessionId },
                        )
                    }
                    load()
                }
                RevokeOutcome.IS_THIS_DEVICE -> {
                    _state.update { it.copy(revoking = false, pendingRevoke = null) }
                    onSignOutThisDevice()
                }
                null -> _state.update { it.copy(revoking = false, revokeError = SignedInDevicesCopy.REVOKE_FAILED) }
            }
        }
    }
}
