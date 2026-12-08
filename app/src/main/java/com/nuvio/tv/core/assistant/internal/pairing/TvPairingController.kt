package com.nuvio.tv.core.assistant.internal.pairing

import com.nuvio.tv.core.assistant.api.PairingCrypto
import com.nuvio.tv.core.assistant.api.PairingKeyPair
import com.nuvio.tv.core.assistant.api.PairingRelayException
import com.nuvio.tv.core.assistant.api.PairingRelayPort
import com.nuvio.tv.core.assistant.api.PairingTelemetryPort
import com.nuvio.tv.core.assistant.connection.api.ChatGptConnection
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ConnectionResult
import com.nuvio.tv.core.assistant.connection.api.ConnectionStatus
import com.nuvio.tv.core.assistant.connection.internal.Base64Url
import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.LoadOutcome
import com.nuvio.tv.core.iptv.LoadSurface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** What the Connect ChatGPT screen draws (PATTERN 4.5). Every state but [Showing] and the two working ones is terminal. */
sealed interface PairingUi {
    /** Making the key pair and calling `create` (bounded: [LoadSurface.ASSISTANT_PAIRING]). */
    data object Creating : PairingUi

    /**
     * The QR, the code, the TV's name and the countdown. [expiresAtLocalMs] is on this TV's clock (creation + 5:00),
     * so a TV whose clock is wrong still counts down 5:00; the UI ticks it once a second without any network.
     */
    data class Showing(val code: String, val qrUrl: String, val tvName: String, val expiresAtLocalMs: Long) : PairingUi

    /** The envelope arrived: opening it, checking the sign-in and making the one test request. */
    data object Connecting : PairingUi

    /** "That code ran out. Nothing was connected." + New code (focused). Never a spinner. */
    data object Expired : PairingUi

    /** Three `take` calls failed in a row: lost touch with Tuvora's server + Retry. Never shown as waiting. */
    data object LostTouch : PairingUi

    /** `create` failed. [reason] picks the copy; every one offers Retry. */
    data class CreateFailed(val reason: CreateFailure) : PairingUi

    /** What arrived could not be used (tampered, wrong key, a sign-in that did not verify). + New code. */
    data object Refused : PairingUi

    /** The plan behind the sign-in cannot be used here: error E1 with one button, Back. */
    data object NotEligible : PairingUi

    data class Connected(val email: String?) : PairingUi
}

enum class CreateFailure { TOO_MANY, NOT_SIGNED_IN, FAILED }

/**
 * The TV side of pairing (PAIRING_CONTRACT 1, 3, 5): a fresh P-256 key pair per code, the QR, the `take` poll on
 * [PairingWaitPolicy]'s cadence, then decrypt → re-validate → store → one test request → [onConnected].
 *
 * The poll runs only inside [pollWhileVisible], which the screen calls from `repeatOnLifecycle(RESUMED)`: a hidden
 * screen never polls, and it can never stack two loops (the call is cancelled with the lifecycle). Leaving the screen
 * calls [leave], which cancels the pairing on the relay. The private key lives in memory for one code only.
 *
 * All methods are called on [scope]'s dispatcher (Main in the app, a test dispatcher in tests).
 */
class TvPairingController(
    private val relay: PairingRelayPort,
    private val crypto: PairingCrypto,
    private val connection: ChatGptConnection,
    private val telemetry: PairingTelemetryPort,
    private val tvLabel: () -> String,
    private val nowMs: () -> Long,
    private val scope: CoroutineScope,
    private val onConnected: (email: String?) -> Unit,
    /** `create` answered "not signed in to Tuvora" (a 401): the panel shows its sign-in gate instead of a Retry that cannot work. */
    private val onNeedsTuvoraAccount: () -> Unit = {},
) {
    private val _state = MutableStateFlow<PairingUi>(PairingUi.Creating)
    val state: StateFlow<PairingUi> = _state.asStateFlow()

    private var keyPair: PairingKeyPair? = null
    private var pairingId: String? = null
    private var createdAtLocalMs: Long = 0L
    private var lastTake: TakeStatus? = null
    private var failures = 0
    private var startJob: Job? = null
    private var finishJob: Job? = null
    /** True once this pairing has ended (reported); a second end of the same code is not reported again. */
    private var reported = false

    /** Opens the screen: a new code. */
    fun start() = newCode()

    /** "New code": cancels the old pairing on the relay (best effort) and makes a fresh key pair and code. */
    fun newCode() {
        abandon(reportAs = null)
        _state.value = PairingUi.Creating
        startJob?.cancel()
        startJob = scope.launch {
            val pair = crypto.generateKeyPair()
            val publicKey = Base64Url.encode(pair.publicKey)
            val outcome = BoundedLoad.run(LoadSurface.ASSISTANT_PAIRING) {
                relay.create(tvLabel().trim().take(MAX_LABEL).ifBlank { FALLBACK_LABEL }, publicKey).getOrThrow()
            }
            when (outcome) {
                is LoadOutcome.Loaded -> {
                    val ticket = outcome.value
                    keyPair = pair
                    pairingId = ticket.id
                    createdAtLocalMs = nowMs()
                    lastTake = null
                    failures = 0
                    reported = false
                    _state.value = PairingUi.Showing(
                        code = ticket.code,
                        qrUrl = PairingLinks.qr(ticket.id, publicKey),
                        tvName = tvLabel().trim().take(MAX_LABEL).ifBlank { FALLBACK_LABEL },
                        expiresAtLocalMs = createdAtLocalMs + PairingWaitPolicy.TTL_MS,
                    )
                }
                is LoadOutcome.Empty -> _state.value = PairingUi.CreateFailed(CreateFailure.FAILED)
                is LoadOutcome.Failed -> {
                    val reason = createFailure((outcome.error as? PairingRelayException)?.code)
                    _state.value = PairingUi.CreateFailed(reason)
                    if (reason == CreateFailure.NOT_SIGNED_IN) onNeedsTuvoraAccount()
                }
            }
        }
    }

    /**
     * Retry after [PairingUi.LostTouch]: the same code keeps waiting while it has time left, otherwise a new one.
     * After [PairingUi.CreateFailed]: a new code.
     */
    fun retry() {
        val stillValid = pairingId != null && nowMs() - createdAtLocalMs < PairingWaitPolicy.TTL_MS
        val showing = lastShowing
        if (_state.value == PairingUi.LostTouch && stillValid && showing != null) {
            failures = 0
            lastTake = null
            reported = false
            _state.value = showing
        } else {
            newCode()
        }
    }

    /**
     * The poll. Suspends while the screen is visible and returns only when cancelled; each time the screen shows a
     * code it polls `take` until the code is delivered, runs out, or the server stops answering.
     */
    suspend fun pollWhileVisible() {
        _state.collectLatest { ui -> if (ui is PairingUi.Showing) pollUntilEnd(ui) }
    }

    /** The screen went away (Back, or the panel closed): cancel the pairing so the relay forgets it. */
    fun leave() {
        startJob?.cancel()
        abandon(reportAs = OUTCOME_CANCELLED)
    }

    private val lastShowing: PairingUi.Showing?
        get() = (_state.value as? PairingUi.Showing) ?: shownBefore

    private var shownBefore: PairingUi.Showing? = null

    private suspend fun pollUntilEnd(showing: PairingUi.Showing) {
        shownBefore = showing
        val id = pairingId ?: return
        while (true) {
            val decision = PairingWaitPolicy.next(nowMs() - createdAtLocalMs, lastTake, failures)
            when (decision) {
                is PairingWaitDecision.PollAfter -> {
                    delay(decision.delayMs)
                    val outcome = BoundedLoad.run(LoadSurface.ASSISTANT_PAIRING) { relay.take(id).getOrThrow() }
                    val take = (outcome as? LoadOutcome.Loaded)?.value
                    lastTake = take?.let { TakeStatus.parse(it.status) } ?: TakeStatus.FAILED
                    if (lastTake == TakeStatus.DELIVERED) {
                        val envelope = take?.envelope
                        if (envelope != null) {
                            finish(id, envelope)
                            return
                        }
                        // "delivered" without the envelope is a broken answer, not a delivery: it counts as a
                        // failure in a row (not a reset then +1, which never reached the limit and polled to expiry).
                        lastTake = TakeStatus.FAILED
                    }
                    failures = if (lastTake == TakeStatus.FAILED) failures + 1 else 0
                }
                PairingWaitDecision.Delivered -> return
                PairingWaitDecision.Expired -> {
                    end(PairingUi.Expired, OUTCOME_EXPIRED)
                    return
                }
                PairingWaitDecision.LostTouch -> {
                    _state.value = PairingUi.LostTouch
                    report(OUTCOME_FAILED)
                    return
                }
            }
        }
    }

    /** The row was deleted by `take` in the same statement: nothing to cancel from here on. */
    private fun finish(id: String, envelope: String) {
        val key = keyPair
        pairingId = null
        keyPair = null
        _state.value = PairingUi.Connecting
        finishJob = scope.launch {
            val result = BoundedLoad.run(LoadSurface.ASSISTANT_PAIRING, cancelOnTimeout = true) { connect(key, id, envelope) }
            val next = (result as? LoadOutcome.Loaded)?.value ?: PairingUi.Refused
            end(next, if (next is PairingUi.Connected) OUTCOME_DELIVERED else OUTCOME_FAILED)
            if (next is PairingUi.Connected) onConnected(next.email)
        }
    }

    private suspend fun connect(key: PairingKeyPair?, id: String, envelope: String): PairingUi {
        if (key == null) return PairingUi.Refused
        val plain = (PairingEnvelope.open(crypto, key, id, envelope) as? EnvelopeResult.Ok)?.value ?: return PairingUi.Refused
        val record = PairingCredentialJson.decode(plain) ?: return PairingUi.Refused
        when (val accepted = connection.acceptHandover(record)) {
            is ConnectionResult.Err -> return if (accepted.error.isNotEligible()) PairingUi.NotEligible else PairingUi.Refused
            is ConnectionResult.Ok -> Unit
        }
        // The one test request (PAIRING_CONTRACT 1.5). Only "this plan cannot be used" undoes the connection; a dropped
        // network here leaves it connected, and the first turn says what went wrong.
        val test = connection.listModels()
        if (test is ConnectionResult.Err && test.error.isNotEligible()) {
            connection.signOut()
            return PairingUi.NotEligible
        }
        return PairingUi.Connected((connection.status() as? ConnectionStatus.SignedIn)?.email)
    }

    private fun ConnectionError.isNotEligible(): Boolean =
        this == ConnectionError.NotEligible || this == ConnectionError.SignIn.PlanScopeMissing

    private fun end(ui: PairingUi, outcome: String) {
        _state.value = ui
        report(outcome)
    }

    private fun report(outcome: String) {
        if (reported) return
        reported = true
        telemetry.pairingEnded(outcome, ((nowMs() - createdAtLocalMs).coerceAtLeast(0L)) / 1000L)
    }

    /** Forget the current code: cancel it on the relay (when one is open) and drop the private key. */
    private fun abandon(reportAs: String?) {
        val id = pairingId
        pairingId = null
        keyPair = null
        shownBefore = null
        if (id != null) {
            if (reportAs != null) report(reportAs)
            scope.launch { relay.cancel(id) }
        }
    }

    companion object {
        fun createFailure(code: String?): CreateFailure = when (code) {
            "too_many_pairings" -> CreateFailure.TOO_MANY
            "not_authenticated" -> CreateFailure.NOT_SIGNED_IN
            else -> CreateFailure.FAILED
        }

        /** `tv_label` is 1–60 characters on the relay. */
        const val MAX_LABEL = 60
        const val FALLBACK_LABEL = "Android TV"

        const val OUTCOME_DELIVERED = "delivered"
        const val OUTCOME_EXPIRED = "expired"
        const val OUTCOME_CANCELLED = "cancelled"
        const val OUTCOME_FAILED = "failed"
    }
}

/** The QR link (PAIRING_CONTRACT 4): the pairing id and the TV's public key, so the signer can check the key. */
object PairingLinks {
    const val PAIR_URL = "https://tuvora.co/pair"

    fun qr(pairingId: String, tvPublicKey: String): String = "$PAIR_URL?p=$pairingId&k=$tvPublicKey"
}
