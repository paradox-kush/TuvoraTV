package com.nuvio.tv.core.devices

import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.LoadStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** TV twin of NuvioMobile's SignedInDevicesControllerTest (JUnit argument order: message first). */
class SignedInDevicesControllerTest {
    private class FakeBackend(var rows: List<SignedInSessionRow>) : SignedInDevicesBackend {
        var listCalls = 0
        var listError: Throwable? = null
        var listGate: CompletableDeferred<Unit>? = null
        val revoked = mutableListOf<String>()
        var revokeAnswer: () -> Boolean = { true }

        override suspend fun listSessions(): List<SignedInSessionRow> {
            listCalls++
            listGate?.await()
            listError?.let { throw it }
            return rows
        }

        override suspend fun revokeSession(sessionId: String): Boolean {
            revoked += sessionId
            return revokeAnswer().also { if (it) rows = rows.filterNot { r -> r.sessionId == sessionId } }
        }
    }

    private val me = SignedInSessionRow(sessionId = "me", platform = "mobile", isCurrent = true)
    private val tv = SignedInSessionRow(sessionId = "tv", platform = "tv", deviceName = "Living room")
    private val now = 1_765_000_000_000L

    private val realSink = BoundedLoad.sink

    @Before fun setUp() {
        BoundedLoad.resetReportsForTests()
        BoundedLoad.sink = { _, _ -> }
    }

    @After fun tearDown() { BoundedLoad.sink = realSink }

    @Test
    fun `load shows the devices`() = runTest {
        val backend = FakeBackend(listOf(tv, me))
        val c = SignedInDevicesController(backend, backgroundScope) { now }
        c.load(); runCurrent()
        assertEquals(LoadStatus.Loaded, c.state.value.status)
        assertEquals(listOf("me", "tv"), c.state.value.devices.map { it.sessionId })
    }

    @Test
    fun `a failed load is Failed and never an empty list`() = runTest {
        val backend = FakeBackend(listOf(tv, me)).apply { listError = IllegalStateException("HTTP 500") }
        val c = SignedInDevicesController(backend, backgroundScope) { now }
        c.load(); runCurrent()
        assertEquals(LoadStatus.Failed(timedOut = false), c.state.value.status)
        // Retry is an event: it asks again.
        backend.listError = null
        c.load(); runCurrent()
        assertEquals(LoadStatus.Loaded, c.state.value.status)
        assertEquals(2, backend.listCalls)
    }

    @Test
    fun `a load that never answers ends as timed out`() = runTest {
        val backend = FakeBackend(listOf(me)).apply { listGate = CompletableDeferred() }
        val c = SignedInDevicesController(backend, backgroundScope) { now }
        c.load(); runCurrent()
        assertTrue(c.state.value.status is LoadStatus.Loading)
        advanceTimeBy(BoundedLoad.stallMs(com.nuvio.tv.core.iptv.LoadSurface.SIGNED_IN_DEVICES) * 2 + 1); runCurrent()
        assertEquals(LoadStatus.Failed(timedOut = true), c.state.value.status)
    }

    @Test
    fun `loads are not stacked`() = runTest {
        val backend = FakeBackend(listOf(me)).apply { listGate = CompletableDeferred() }
        val c = SignedInDevicesController(backend, backgroundScope) { now }
        c.load(); c.load(); c.load(); runCurrent()
        assertEquals(1, backend.listCalls)
    }

    @Test
    fun `this device signs out locally and is never revoked remotely`() = runTest {
        val backend = FakeBackend(listOf(me, tv))
        val c = SignedInDevicesController(backend, backgroundScope) { now }
        c.load(); runCurrent()
        var signedOut = 0
        c.select(c.state.value.devices.first { it.isCurrent }) { signedOut++ }
        assertEquals(1, signedOut)
        assertNull(c.state.value.pendingRevoke)
        assertTrue(backend.revoked.isEmpty())
    }

    @Test
    fun `another device asks first and then disappears from the list`() = runTest {
        val backend = FakeBackend(listOf(me, tv))
        val c = SignedInDevicesController(backend, backgroundScope) { now }
        c.load(); runCurrent()
        val target = c.state.value.devices.first { it.sessionId == "tv" }
        c.select(target) { error("not this device") }
        assertEquals(target, c.state.value.pendingRevoke)
        assertTrue("nothing is revoked before the confirm", backend.revoked.isEmpty())
        c.confirmRevoke { error("not this device") }; runCurrent()
        assertEquals(listOf("tv"), backend.revoked)
        assertNull(c.state.value.pendingRevoke)
        assertEquals(listOf("me"), c.state.value.devices.map { it.sessionId })
    }

    @Test
    fun `a failed revoke keeps the confirm open with a message`() = runTest {
        val backend = FakeBackend(listOf(me, tv)).apply { revokeAnswer = { throw IllegalStateException("HTTP 500") } }
        val c = SignedInDevicesController(backend, backgroundScope) { now }
        c.load(); runCurrent()
        c.select(c.state.value.devices.first { it.sessionId == "tv" }) {}
        c.confirmRevoke {}; runCurrent()
        assertEquals("tv", c.state.value.pendingRevoke?.sessionId)
        assertEquals(SignedInDevicesCopy.REVOKE_FAILED, c.state.value.revokeError)
        assertEquals(false, c.state.value.revoking)
    }

    @Test
    fun `the server saying it is this device hands off to sign-out`() = runTest {
        val backend = FakeBackend(listOf(me, tv)).apply { revokeAnswer = { throw IllegalStateException("use_sign_out") } }
        val c = SignedInDevicesController(backend, backgroundScope) { now }
        c.load(); runCurrent()
        var signedOut = 0
        c.select(c.state.value.devices.first { it.sessionId == "tv" }) {}
        c.confirmRevoke { signedOut++ }; runCurrent()
        assertEquals(1, signedOut)
        assertNull(c.state.value.pendingRevoke)
    }
}
