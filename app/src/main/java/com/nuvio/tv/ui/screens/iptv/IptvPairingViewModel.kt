package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.diagnostics.LogRedaction
import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.iptv.IptvPairingManager
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.match.XtreamTmdbResolver
import com.nuvio.tv.core.iptv.pairingPayloadToXtreamAccount
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.core.sync.XtreamAccountSyncService
import com.nuvio.tv.data.local.XtreamAccountStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import javax.inject.Inject

/** Lifecycle of a pairing session, driving what the pairing screen renders. */
enum class IptvPairingStatus { LOADING, WAITING, SAVING, SUCCESS, EXPIRED, ERROR }

data class IptvPairingUiState(
    val status: IptvPairingStatus = IptvPairingStatus.LOADING,
    val code: String? = null,
    val webUrl: String? = null,
    val qrBitmap: Bitmap? = null,
    val expiresAtMillis: Long? = null,
    /** Name of the just-saved playlist (shown on the success screen). */
    val savedAccountName: String? = null,
    val savedAccountId: String? = null,
    val errorMessage: String? = null
)

/**
 * Drives the P5 "Pair from phone" screen. Mirrors AccountViewModel's QR-login flow (start -> poll at
 * the server interval -> act on the result) but for the anon IPTV pairing RPCs, and instead of a
 * token exchange the terminal action is: map the submitted payload -> [XtreamAccount], persist it,
 * and trigger a sync. Works with NO signed-in session.
 */
@HiltViewModel
class IptvPairingViewModel @Inject constructor(
    private val pairingManager: IptvPairingManager,
    private val accountStore: XtreamAccountStore,
    private val syncService: XtreamAccountSyncService,
    private val resolver: XtreamTmdbResolver,
    private val managedRefresher: com.nuvio.tv.core.iptv.ManagedInfoRefresher,
    private val profileManager: com.nuvio.tv.core.profile.ProfileManager,
) : ViewModel() {

    private val _uiState = MutableStateFlow(IptvPairingUiState())
    val uiState: StateFlow<IptvPairingUiState> = _uiState.asStateFlow()

    private var secret: String? = null
    private var pollIntervalSeconds: Int = 3
    private var pollJob: Job? = null

    init {
        startPairing()
    }

    /** (Re)start a pairing session — used on first show and from the "Try again" retry button. */
    fun startPairing() {
        cancelPolling()
        secret = null
        _uiState.value = IptvPairingUiState(status = IptvPairingStatus.LOADING)
        viewModelScope.launch {
            // Bounded (BoundedLoad, SETTINGS): a backend that never answers ends as ERROR + "Try again",
            // not a code screen that spins forever.
            val created = com.nuvio.tv.core.iptv.BoundedLoad.run(
                surface = com.nuvio.tv.core.iptv.LoadSurface.SETTINGS,
                report = mapOf("row" to "phone_pairing"),
            ) { pairingManager.createPairing(BuildConfig.IPTV_PAIRING_WEB_BASE_URL) }
            val result = when (created) {
                is com.nuvio.tv.core.iptv.LoadOutcome.Failed -> Result.failure(created.error ?: IllegalStateException("pairing failed"))
                else -> created.valueOrNull() ?: Result.failure(IllegalStateException("pairing failed"))
            }
            result.fold(
                onSuccess = { pairing ->
                    secret = pairing.secret
                    pollIntervalSeconds = pairing.pollIntervalSeconds
                    val expiresAt = pairing.expiresAtIso?.let {
                        runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
                    }
                    val qr = runCatching { QrCodeGenerator.generate(pairing.webUrl, 420, margin = 1) }.getOrNull()
                    _uiState.update {
                        it.copy(
                            status = IptvPairingStatus.WAITING,
                            code = pairing.code,
                            webUrl = pairing.webUrl,
                            qrBitmap = qr,
                            expiresAtMillis = expiresAt,
                            errorMessage = null
                        )
                    }
                    startPolling()
                },
                onFailure = { e ->
                    _uiState.update {
                        it.copy(status = IptvPairingStatus.ERROR, errorMessage = friendlyError(e))
                    }
                }
            )
        }
    }

    private fun startPolling() {
        cancelPolling()
        pollJob = viewModelScope.launch {
            while (isActive) {
                delay(pollIntervalSeconds.coerceAtLeast(2) * 1000L)
                pollOnce()
                // pollOnce may cancel this job (success/expired); the isActive check guards the loop.
            }
        }
    }

    private suspend fun pollOnce() {
        val code = _uiState.value.code ?: return
        val secret = this.secret ?: return
        pairingManager.pollOnce(code, secret).fold(
            onSuccess = { result ->
                val expiresAt = result.expiresAt?.let {
                    runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
                }
                result.pollIntervalSeconds?.let { pollIntervalSeconds = it.coerceAtLeast(2) }
                if (expiresAt != null) _uiState.update { it.copy(expiresAtMillis = expiresAt) }

                when (result.status.lowercase()) {
                    "consumed" -> {
                        // The payload is present exactly once (when it first flips to consumed).
                        // A null payload here means we lost the single-use race / a stale re-poll —
                        // treat it as expired so the user can retry rather than hang.
                        val account = pairingPayloadToXtreamAccount(result.payload)
                        if (account != null) {
                            // Save on viewModelScope, NOT here: this runs inside the poll job, and
                            // cancelPolling() below cancels it — savePairedAccount's suspending
                            // DataStore write would then throw CancellationException on its first
                            // suspension and the playlist would never persist. The independent
                            // coroutine survives the poll-loop cancellation.
                            viewModelScope.launch { savePairedAccount(account) }
                        } else {
                            _uiState.update { it.copy(status = IptvPairingStatus.EXPIRED) }
                        }
                        cancelPolling()
                    }
                    "expired" -> {
                        cancelPolling()
                        _uiState.update { it.copy(status = IptvPairingStatus.EXPIRED) }
                    }
                    // "pending" -> keep waiting.
                    else -> Unit
                }
            },
            onFailure = { e ->
                // A wrong-secret / network error: surface it but keep the session (the loop retries
                // on the next tick unless it's clearly fatal — here we just log and keep waiting).
                Log.w("IptvPairingViewModel", "poll failed, will retry", e)
            }
        )
    }

    internal suspend fun savePairedAccount(account: XtreamAccount) {
        _uiState.update { it.copy(status = IptvPairingStatus.SAVING) }
        runCatching {
            // Step 2: pairing the provider's own server+login again must not rewrite a managed playlist.
            val existing = accountStore.accounts.first().firstOrNull { it.id == account.id }
            val managed = com.nuvio.tv.core.iptv.ManagedPlaylistPolicy.isManaged(
                account.id, managedRefresher.infosNow(profileManager.activeProfileId.value),
            )
            accountStore.upsert(
                if (existing != null) com.nuvio.tv.core.iptv.ManagedEditPolicy.applyEdit(existing, account, managed) else account
            )
            // Start the catalog index now, not on first play — minutes on budget boxes.
            resolver.warmUp(listOf(account))
            syncService.triggerRemoteSync()
        }.onSuccess {
            _uiState.update {
                it.copy(status = IptvPairingStatus.SUCCESS, savedAccountName = account.name, savedAccountId = account.id)
            }
        }.onFailure { e ->
            Log.e("IptvPairingViewModel", LogRedaction.text("savePairedAccount failed for ${account.id}"), e)
            _uiState.update {
                it.copy(status = IptvPairingStatus.ERROR, errorMessage = friendlyError(e))
            }
        }
    }

    private fun cancelPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun friendlyError(e: Throwable): String {
        val message = e.message.orEmpty().lowercase()
        return when {
            message.contains("unable to resolve host") || message.contains("no address associated") ->
                "No internet connection. Check your network and try again."
            message.contains("timeout") || message.contains("timed out") ->
                "The connection timed out. Try again."
            message.contains("in use") -> "That code is already in use. Try again to get a new one."
            else -> "Something went wrong. Try again."
        }
    }

    override fun onCleared() {
        cancelPolling()
        super.onCleared()
    }
}
