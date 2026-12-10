package com.nuvio.tv.core.trackersync

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * TV side of "Sign in from your phone": start a relay session, show its code / QR, poll until the phone has finished
 * the tracker's sign-in on tuvora.co, then install the tokens like any sign-in. The wait is bounded by
 * [TrackerPhoneLoginPolicy] (deadline + terminal outcome); it runs only while the screen holds it (the screen calls
 * [cancel] when it closes) and a failure is re-asked only by the viewer's Retry.
 */
internal class TrackerPhoneLoginController(
    private val ports: TrackerSignInPorts,
    private val scope: CoroutineScope,
    private val random: Random = Random.Default,
) : TrackerPhoneLogin {
    private val _state = MutableStateFlow<PhoneLoginState>(PhoneLoginState.Idle)
    override val state: StateFlow<PhoneLoginState> = _state.asStateFlow()
    private var job: Job? = null

    override fun start(kind: TrackerKind) {
        job?.cancel()
        val profileId = ports.activeProfile.value
        if (profileId == null) {
            _state.value = PhoneLoginState.Failed(kind, PhoneLoginFailure.NOT_SIGNED_IN)
            return
        }
        _state.value = PhoneLoginState.Starting(kind)
        job = scope.launch { run(kind, profileId) }
    }

    override fun cancel() {
        job?.cancel()
        job = null
        _state.value = PhoneLoginState.Idle
    }

    private suspend fun run(kind: TrackerKind, profileId: Int) {
        val startedAt = ports.nowEpochMs()
        val nonce = TrackerPhoneLoginPolicy.nonce(random.nextBytes(16))
        val approvePage = TrackerPhoneLoginPolicy.approvePage(ports.webBaseUrl())
        val start = try {
            // Each call has its own deadline, so "Starting" and a stuck poll always end.
            withTimeoutOrNull(TrackerPhoneLoginPolicy.CALL_TIMEOUT_MS) {
                ports.rpc.call(TrackerSignInWire.START_PHONE, TrackerSignInWire.startPhoneParams(kind, nonce, approvePage))
            }?.let(TrackerSignInWire::decodeStartPhone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TrackerRpcError) {
            _state.value = PhoneLoginState.Failed(kind, TrackerPhoneLoginPolicy.startFailure(e.sqlState))
            return
        } catch (e: Throwable) {
            _state.value = PhoneLoginState.Failed(kind, PhoneLoginFailure.NETWORK)
            return
        }
        if (start == null) {
            _state.value = PhoneLoginState.Failed(kind, PhoneLoginFailure.NETWORK)
            return
        }
        val deadline = TrackerPhoneLoginPolicy.deadline(startedAt, serverExpiresAtEpochSec = null)
        _state.value = PhoneLoginState.Waiting(
            kind = kind,
            code = start.code,
            url = start.url,
            shortUrl = TrackerPhoneLoginPolicy.shortUrl(start.url),
            deadlineEpochMs = deadline,
        )
        var interval = TrackerPhoneLoginPolicy.intervalMs(start.intervalSeconds)
        var failures = 0
        while (true) {
            delay(interval)
            val poll = try {
                withTimeoutOrNull(TrackerPhoneLoginPolicy.CALL_TIMEOUT_MS) {
                    ports.rpc.call(TrackerSignInWire.POLL_PHONE, TrackerSignInWire.pollPhoneParams(kind, start.code, nonce))
                }?.let(TrackerSignInWire::decodePollPhone)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
            failures = if (poll == null) failures + 1 else 0
            poll?.intervalSeconds?.let { interval = TrackerPhoneLoginPolicy.intervalMs(it) }
            when (val step = TrackerPhoneLoginPolicy.onPoll(poll?.status, ports.nowEpochMs(), deadline, failures, interval)) {
                PhonePollStep.SignIn -> {
                    val signIn = poll?.signIn
                    if (signIn == null) {
                        _state.value = PhoneLoginState.Failed(kind, PhoneLoginFailure.EXPIRED)
                    } else {
                        finish(kind, profileId, signIn)
                    }
                    return
                }
                is PhonePollStep.Continue -> interval = step.delayMs.coerceAtLeast(TrackerPhoneLoginPolicy.MIN_INTERVAL_MS)
                is PhonePollStep.Fail -> {
                    Log.i(PHONE_TAG, "Phone sign-in for ${kind.wire} ended: ${step.reason}")
                    _state.value = PhoneLoginState.Failed(kind, step.reason)
                    return
                }
            }
        }
    }

    private suspend fun finish(kind: TrackerKind, profileId: Int, received: TrackerSignIn) {
        // The relay has no tracker clock: the tokens were issued moments ago.
        val signIn = TrackerSignIn(
            accessToken = received.accessToken,
            refreshToken = received.refreshToken,
            issuedAtEpochSec = ports.nowEpochMs() / 1_000L,
            expiresInSec = received.expiresInSec,
            userId = received.userId,
            username = received.username,
        )
        ports.local.install(kind, profileId, signIn)
        // A sign-in like any other: kept in the account if this profile keeps sign-ins.
        TrackerSignInEventsAccess.current().signedIn(kind, profileId, signIn)
        _state.value = PhoneLoginState.SignedIn(kind)
    }
}

private const val PHONE_TAG = "TrackerPhoneLogin"
