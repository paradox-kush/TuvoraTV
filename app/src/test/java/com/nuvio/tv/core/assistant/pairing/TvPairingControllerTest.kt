package com.nuvio.tv.core.assistant.pairing

import com.nuvio.tv.core.assistant.api.PairingRelayException
import com.nuvio.tv.core.assistant.api.PairingRelayPort
import com.nuvio.tv.core.assistant.api.PairingTake
import com.nuvio.tv.core.assistant.api.PairingTicket
import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent
import com.nuvio.tv.core.assistant.connection.api.ChatGptConnection
import com.nuvio.tv.core.assistant.connection.api.ChatGptHandoverRecord
import com.nuvio.tv.core.assistant.connection.api.ChatGptModel
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ConnectionResult
import com.nuvio.tv.core.assistant.connection.api.ConnectionStatus
import com.nuvio.tv.core.assistant.connection.api.ResponsesRequest
import com.nuvio.tv.core.assistant.connection.api.SignOutOutcome
import com.nuvio.tv.core.assistant.connection.internal.Base64Url
import com.nuvio.tv.core.assistant.internal.pairing.CreateFailure
import com.nuvio.tv.core.assistant.internal.pairing.EnvelopeResult
import com.nuvio.tv.core.assistant.internal.pairing.PairingCredentialJson
import com.nuvio.tv.core.assistant.internal.pairing.PairingEnvelope
import com.nuvio.tv.core.assistant.internal.pairing.PairingLinks
import com.nuvio.tv.core.assistant.internal.pairing.PairingUi
import com.nuvio.tv.core.assistant.internal.pairing.PairingWaitPolicy
import com.nuvio.tv.core.assistant.internal.pairing.TvPairingController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TvPairingControllerTest {
    private val id = "00112233-4455-6677-8899-aabbccddeeff"

    private class FakeRelay(val id: String) : PairingRelayPort {
        var createError: Exception? = null
        var tvPublicKey: String? = null
        val takes = mutableListOf<Long>()
        val cancelled = mutableListOf<String>()
        /** Answers to `take`, in order; when empty, "waiting". */
        val answers = ArrayDeque<Result<PairingTake>>()
        var clock: () -> Long = { 0L }

        override suspend fun create(tvLabel: String, tvPublicKey: String): Result<PairingTicket> {
            createError?.let { return Result.failure(it) }
            this.tvPublicKey = tvPublicKey
            return Result.success(PairingTicket(id, "4F7K", 0L))
        }

        override suspend fun take(pairingId: String): Result<PairingTake> {
            takes += clock()
            return answers.removeFirstOrNull() ?: Result.success(PairingTake("waiting", null))
        }

        override suspend fun cancel(pairingId: String): Result<Unit> {
            cancelled += pairingId
            return Result.success(Unit)
        }
    }

    private class FakeConnection : ChatGptConnection {
        var accept: ConnectionResult<Unit> = ConnectionResult.Ok(Unit)
        var models: ConnectionResult<List<ChatGptModel>> = ConnectionResult.Ok(emptyList())
        val accepted = mutableListOf<ChatGptHandoverRecord>()
        var signedOut = false
        override suspend fun status(): ConnectionStatus =
            if (accepted.isEmpty() || signedOut) ConnectionStatus.SignedOut else ConnectionStatus.SignedIn("viewer@example.test", "oaiapp_")
        override suspend fun signOut(): SignOutOutcome { signedOut = true; return SignOutOutcome(true) }
        override suspend fun listModels() = models
        override fun respond(request: ResponsesRequest): Flow<AssistantStreamEvent> = emptyFlow()
        override suspend fun acceptHandover(record: ChatGptHandoverRecord): ConnectionResult<Unit> {
            accepted += record
            return accept
        }
    }

    private class Rig(scope: TestScope, id: String) {
        val crypto = FakePairingCrypto()
        val relay = FakeRelay(id)
        val connection = FakeConnection()
        val telemetry = mutableListOf<Pair<String, Long>>()
        val connected = mutableListOf<String?>()
        var needsAccount = 0
        val controller = TvPairingController(
            relay = relay,
            crypto = crypto,
            connection = connection,
            telemetry = { outcome, seconds -> telemetry += outcome to seconds },
            tvLabel = { "Living-room TV" },
            nowMs = { scope.testScheduler.currentTime },
            scope = scope.backgroundScope,
            onConnected = { connected += it },
            onNeedsTuvoraAccount = { needsAccount++ },
        )

        init {
            relay.clock = { scope.testScheduler.currentTime }
        }

        fun envelope(id: String, record: ChatGptHandoverRecord = RECORD): String =
            (PairingEnvelope.seal(crypto, relay.tvPublicKey!!, id, PairingCredentialJson.encode(record)) as EnvelopeResult.Ok).value
    }

    private fun TestScope.started(): Rig {
        val rig = Rig(this, id)
        rig.controller.start()
        backgroundScope.launch { rig.controller.pollWhileVisible() }
        runCurrent()
        return rig
    }

    @Test
    fun `a signed-out create hands over to the sign-in gate and does not offer a Retry that cannot work`() = runTest {
        val rig = Rig(this, id)
        rig.relay.createError = PairingRelayException("not_authenticated")
        rig.controller.start()
        runCurrent()
        assertEquals(PairingUi.CreateFailed(CreateFailure.NOT_SIGNED_IN), rig.controller.state.value)
        assertEquals("the panel is told once", 1, rig.needsAccount)
    }

    @Test
    fun `other create failures do not raise the sign-in gate`() = runTest {
        val rig = Rig(this, id)
        rig.relay.createError = PairingRelayException("too_many_pairings")
        rig.controller.start()
        runCurrent()
        assertEquals(0, rig.needsAccount)
    }

    @Test
    fun `a code shows the QR with the pairing id and this TV's key`() = runTest {
        val rig = started()
        val showing = rig.controller.state.value as PairingUi.Showing
        assertEquals("4F7K", showing.code)
        assertEquals("Living-room TV", showing.tvName)
        assertEquals(PairingLinks.qr(id, rig.relay.tvPublicKey!!), showing.qrUrl)
        assertTrue("the link carries the key", showing.qrUrl.contains("&k=${rig.relay.tvPublicKey}"))
        assertEquals("a 5:00 countdown on this TV's clock", PairingWaitPolicy.TTL_MS, showing.expiresAtLocalMs)
    }

    @Test
    fun `a delivered envelope connects and hands over to the plan notice`() = runTest {
        val rig = started()
        rig.relay.answers += Result.success(PairingTake("waiting", null))
        rig.relay.answers += Result.success(PairingTake("delivered", rig.envelope(id)))
        advanceTimeBy(6_001)
        runCurrent()
        assertEquals("first take after 3 s, then every 3 s", listOf(3_000L, 6_000L), rig.relay.takes)
        assertEquals(PairingUi.Connected("viewer@example.test"), rig.controller.state.value)
        assertEquals("refresh-1", rig.connection.accepted.single().refreshToken)
        assertEquals(listOf<String?>("viewer@example.test"), rig.connected)
        assertEquals("delivered", rig.telemetry.single().first)
        advanceTimeBy(60_000)
        assertEquals("no poll after delivery", 2, rig.relay.takes.size)
    }

    @Test
    fun `no delivery ends at 5 00 with Expired and never polls past it`() = runTest {
        val rig = started()
        advanceTimeBy(PairingWaitPolicy.TTL_MS + 30_000)
        runCurrent()
        assertEquals(PairingUi.Expired, rig.controller.state.value)
        assertTrue("never past expires_at", rig.relay.takes.all { it <= PairingWaitPolicy.TTL_MS })
        assertEquals("3 s in the first minute", 3_000L, rig.relay.takes[1] - rig.relay.takes[0])
        assertEquals("5 s after it", 5_000L, rig.relay.takes.last() - rig.relay.takes[rig.relay.takes.size - 2])
        assertEquals(listOf("expired" to 300L), rig.telemetry)
    }

    @Test
    fun `three failed takes say lost touch and Retry keeps the same code`() = runTest {
        val rig = started()
        repeat(3) { rig.relay.answers += Result.failure(RuntimeException("offline")) }
        advanceTimeBy(9_001)
        runCurrent()
        assertEquals("never shown as waiting", PairingUi.LostTouch, rig.controller.state.value)
        assertEquals(3, rig.relay.takes.size)
        rig.controller.retry()
        runCurrent()
        assertEquals("4F7K", (rig.controller.state.value as PairingUi.Showing).code)
        advanceTimeBy(3_001)
        assertEquals("polling resumed", 4, rig.relay.takes.size)
    }

    @Test
    fun `delivered without an envelope is a failure not a delivery`() = runTest {
        val rig = started()
        repeat(3) { rig.relay.answers += Result.success(PairingTake("delivered", null)) }
        advanceTimeBy(9_001)
        runCurrent()
        assertEquals(PairingUi.LostTouch, rig.controller.state.value)
        assertTrue(rig.connection.accepted.isEmpty())
    }

    @Test
    fun `leaving the screen cancels the pairing on the relay`() = runTest {
        val rig = started()
        rig.controller.leave()
        runCurrent()
        assertEquals(listOf(id), rig.relay.cancelled)
        assertEquals("cancelled", rig.telemetry.single().first)
    }

    @Test
    fun `a new code cancels the old one first`() = runTest {
        val rig = started()
        rig.controller.newCode()
        runCurrent()
        assertEquals(listOf(id), rig.relay.cancelled)
        assertTrue(rig.controller.state.value is PairingUi.Showing)
    }

    @Test
    fun `too many open codes is its own failure with Retry`() = runTest {
        val rig = Rig(this, id)
        rig.relay.createError = PairingRelayException("too_many_pairings")
        rig.controller.start()
        runCurrent()
        assertEquals(PairingUi.CreateFailed(CreateFailure.TOO_MANY), rig.controller.state.value)
    }

    @Test
    fun `an envelope sealed for another pairing is refused and nothing is stored`() = runTest {
        val rig = started()
        rig.relay.answers += Result.success(PairingTake("delivered", rig.envelope("00112233-4455-6677-8899-aabbccddeef0")))
        advanceTimeBy(3_001)
        runCurrent()
        assertEquals(PairingUi.Refused, rig.controller.state.value)
        assertTrue("nothing handed to the connection", rig.connection.accepted.isEmpty())
        assertEquals("failed", rig.telemetry.single().first)
    }

    @Test
    fun `a plan that cannot be used ends with E1 and keeps nothing`() = runTest {
        val rig = started()
        rig.connection.models = ConnectionResult.Err(ConnectionError.NotEligible)
        rig.relay.answers += Result.success(PairingTake("delivered", rig.envelope(id)))
        advanceTimeBy(3_001)
        runCurrent()
        assertEquals(PairingUi.NotEligible, rig.controller.state.value)
        assertTrue("the stored session is signed out again", rig.connection.signedOut)
        assertTrue(rig.connected.isEmpty())
    }

    @Test
    fun `a sign-in that does not verify is refused`() = runTest {
        val rig = started()
        rig.connection.accept = ConnectionResult.Err(ConnectionError.SignIn.SignatureInvalid("signature"))
        rig.relay.answers += Result.success(PairingTake("delivered", rig.envelope(id)))
        advanceTimeBy(3_001)
        runCurrent()
        assertEquals(PairingUi.Refused, rig.controller.state.value)
        assertFalse(rig.connected.isNotEmpty())
    }

    @Test
    fun `the QR link is the contract's`() {
        assertEquals("https://tuvora.co/pair?p=abc&k=KEY", PairingLinks.qr("abc", "KEY"))
        assertEquals("the key is base64url, safe in a URL", Base64Url.encode(byteArrayOf(-5, -1)), "-_8")
    }

    private companion object {
        val RECORD = ChatGptHandoverRecord(
            clientId = "oaiapp_test",
            accessToken = "access-1",
            refreshToken = "refresh-1",
            idToken = "id-1",
            expiresAtEpochSeconds = 1_800_000_000L,
            scopes = listOf("openid", "chatgpt.tokens.use.direct"),
        )
    }
}
