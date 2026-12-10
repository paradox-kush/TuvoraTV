package com.nuvio.tv.core.trackersync

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Orchestrates the opt-in. Every network call here happens on an EVENT (a sign-in, refresh, sign-out, rejection,
 * profile becoming active, the settings row opening, the switch) — never on a timer. One mutex serialises all of it
 * so an upload and a restore for the same profile cannot interleave.
 *
 * Logs carry tracker names and outcomes only, never a token.
 */
internal class TrackerSignInCoordinator(
    private val ports: TrackerSignInPorts,
    private val scope: CoroutineScope,
) : TrackerSignInEvents, TrackerSignInSettings {
    private val mutex = Mutex()

    /**
     * What this process knows about each profile's setting (absent = not asked). Memory only. Immutable snapshots
     * swapped atomically: these are read outside the mutex from several threads (no shared HashMap on Kotlin/Native).
     */
    private val enabledByProfile = MutableStateFlow<Map<Int, Boolean>>(emptyMap())

    /** Access tokens the tracker rejected on this device; never restored again (no adopt/401 loop). Memory only. */
    private val rejectedTokens = MutableStateFlow<Set<String>>(emptySet())

    private fun enabled(profileId: Int): Boolean? = enabledByProfile.value[profileId]
    private fun remember(profileId: Int, enabled: Boolean) = enabledByProfile.update { it + (profileId to enabled) }
    private fun forget(profileId: Int) = enabledByProfile.update { it - profileId }

    private val _view = MutableStateFlow(TrackerKeepView())
    override val view: StateFlow<TrackerKeepView> = _view.asStateFlow()

    fun start() {
        scope.launch {
            ports.activeProfile.distinctUntilChanged().collect { profileId ->
                if (profileId == null) {
                    _view.value = TrackerKeepView(accountSignedIn = false)
                } else {
                    restoreMissing(profileId)
                }
            }
        }
    }

    // --- events from the tracker auth code ---------------------------------------------------------------

    override fun signedIn(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn) {
        rejectedTokens.update { it - signIn.accessToken }
        upload(kind, profileId, signIn, PutMode.SIGN_IN, previousRefreshToken = null)
    }

    override fun refreshed(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn, previousRefreshToken: String) {
        upload(kind, profileId, signIn, PutMode.REFRESH, previousRefreshToken)
    }

    override fun signedOut(kind: TrackerKind, profileId: Int) {
        if (!accountReadyFor(profileId)) return
        if (!TrackerSignInPolicy.shouldClearOnSignOut(enabled(profileId))) return
        scope.launch {
            mutex.withLock {
                runRpc { ports.rpc.call(TrackerSignInWire.CLEAR, TrackerSignInWire.clearParams(profileId, kind)) }
                    ?: Log.w(TAG, "Could not clear the kept ${kind.wire} sign-in")
            }
        }
    }

    override fun rejected(kind: TrackerKind, profileId: Int, rejectedAccessToken: String) {
        rejectedTokens.update { it + rejectedAccessToken }
        scope.launch { restoreMissing(profileId) }
    }

    // --- settings row --------------------------------------------------------------------------------------

    override fun refresh() {
        val profileId = ports.activeProfile.value
        if (profileId == null) {
            _view.value = TrackerKeepView(accountSignedIn = false)
            return
        }
        _view.value = _view.value.copy(accountSignedIn = true, status = TrackerKeepStatus.Loading)
        scope.launch {
            // Opening the row is also the moment to pick up a sign-in another device kept.
            forget(profileId)
            restoreMissing(profileId, publish = true)
        }
    }

    override fun setEnabled(enabled: Boolean) {
        val profileId = ports.activeProfile.value ?: return
        if (_view.value.saving) return
        _view.value = _view.value.copy(saving = true)
        scope.launch {
            mutex.withLock {
                val ok = runRpc {
                    ports.rpc.call(TrackerSignInWire.SET_STORAGE, TrackerSignInWire.setStorageParams(profileId, enabled))
                } != null
                if (!ok) {
                    _view.value = _view.value.copy(saving = false, status = TrackerKeepStatus.Failed(whileSaving = true))
                    return@withLock
                }
                remember(profileId, enabled)
                if (enabled) {
                    // Keep what this device already has; never replace another device's kept sign-in.
                    TrackerKind.entries.forEach { kind ->
                        ports.local.current(kind, profileId)?.let { putLocked(kind, profileId, it, PutMode.SEED, null) }
                    }
                }
                _view.value = _view.value.copy(saving = false, status = TrackerKeepStatus.Ready(enabled))
            }
            if (enabled) restoreMissing(profileId)
        }
    }

    // --- internals -----------------------------------------------------------------------------------------

    private fun accountReadyFor(profileId: Int): Boolean = ports.activeProfile.value == profileId

    private fun upload(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn, mode: PutMode, previousRefreshToken: String?) {
        if (!accountReadyFor(profileId)) return
        if (!TrackerSignInPolicy.shouldUpload(enabled(profileId))) return
        scope.launch { mutex.withLock { putLocked(kind, profileId, signIn, mode, previousRefreshToken) } }
    }

    private suspend fun putLocked(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn, mode: PutMode, previousRefreshToken: String?) {
        val outcome = runRpc {
            ports.rpc.call(TrackerSignInWire.PUT, TrackerSignInWire.putParams(profileId, kind, mode, signIn, previousRefreshToken))
        }?.let(TrackerSignInWire::decodePut) ?: PutOutcome.Failed
        Log.i(TAG, "Kept ${kind.wire} sign-in (${mode.wire}): ${outcome::class.simpleName}")
        when (TrackerSignInPolicy.afterPut(outcome)) {
            PutFollowUp.NONE -> remember(profileId, true)
            PutFollowUp.REMEMBER_OFF -> remember(profileId, false)
            PutFollowUp.KEEP_LOCAL -> Unit
            PutFollowUp.ADOPT_SERVER -> {
                val remote = fetchLocked(profileId) ?: return
                val stored = remote.of(kind)
                if (TrackerSignInPolicy.shouldAdoptAfterStale(ports.local.current(kind, profileId), stored, rejectedTokens.value, nowSec())) {
                    ports.local.install(kind, profileId, stored!!.signIn)
                }
            }
        }
    }

    private suspend fun restoreMissing(profileId: Int, publish: Boolean = false) {
        mutex.withLock {
            if (!accountReadyFor(profileId)) return@withLock
            val missing = TrackerKind.entries.filter { ports.local.current(it, profileId) == null }.toSet()
            val shouldAsk = publish || TrackerSignInPolicy.shouldCheckServer(
                accountReady = true,
                missing = missing,
                enabled = enabled(profileId),
            )
            if (!shouldAsk) {
                if (publish) publishReady(profileId)
                return@withLock
            }
            val remote = fetchLocked(profileId)
            if (remote == null) {
                if (publish) _view.value = TrackerKeepView(accountSignedIn = true, status = TrackerKeepStatus.Failed(whileSaving = false))
                return@withLock
            }
            missing.forEach { kind ->
                val stored = remote.of(kind)
                if (TrackerSignInPolicy.shouldRestore(ports.local.current(kind, profileId), stored, rejectedTokens.value, nowSec())) {
                    Log.i(TAG, "Using the ${kind.wire} sign-in kept in the account")
                    ports.local.install(kind, profileId, stored!!.signIn)
                }
            }
            if (publish || _view.value.status !is TrackerKeepStatus.Failed) publishReady(profileId)
        }
    }

    private fun publishReady(profileId: Int) {
        val enabled = enabled(profileId) ?: return
        _view.value = TrackerKeepView(accountSignedIn = true, status = TrackerKeepStatus.Ready(enabled))
    }

    private suspend fun fetchLocked(profileId: Int): RemoteSignIns? {
        val remote = runRpc {
            ports.rpc.call(TrackerSignInWire.GET, TrackerSignInWire.getParams(profileId))
        }?.let(TrackerSignInWire::decodeGet) ?: return null
        remember(profileId, remote.enabled)
        return remote
    }

    /** Every call has a deadline, so "Checking…" always ends in Ready or Failed (null = failed or timed out). */
    private suspend fun <T> runRpc(block: suspend () -> T): T? = try {
        withTimeoutOrNull(TrackerPhoneLoginPolicy.CALL_TIMEOUT_MS) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: TrackerRpcError) {
        Log.w(TAG, "Tracker sign-in call failed (${e.sqlState ?: "no code"})")
        null
    } catch (e: Throwable) {
        Log.w(TAG, "Tracker sign-in call failed (${e::class.simpleName})")
        null
    }

    private fun nowSec(): Long = ports.nowEpochMs() / 1_000L
}

private const val TAG = "TrackerSignInSync"
