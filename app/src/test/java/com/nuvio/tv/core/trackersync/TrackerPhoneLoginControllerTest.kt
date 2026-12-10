package com.nuvio.tv.core.trackersync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrackerPhoneLoginControllerTest {
    private class Local : TrackerLocalSessions {
        val installs = mutableListOf<Pair<TrackerKind, TrackerSignIn>>()
        override suspend fun current(kind: TrackerKind, profileId: Int): TrackerSignIn? = null
        override suspend fun install(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn) {
            installs += kind to signIn
        }
    }

    private fun TestScope.controller(local: Local, profile: Int? = 1, rpc: (String, JsonObject) -> JsonElement) =
        TrackerPhoneLoginController(
            TrackerSignInPorts(
                local = local,
                rpc = TrackerRpc { name, params -> rpc(name, params) },
                activeProfile = MutableStateFlow(profile),
                webBaseUrl = { "https://tuvora.co" },
                nowEpochMs = { testScheduler.currentTime },
            ),
            backgroundScope,
        )

    /**
     * The controller runs on `backgroundScope`, and `advanceUntilIdle()` stops as soon as only background work
     * is left, so it would never run the sign-in. Advance past the longest wait instead: every flow under test
     * has ended by then (signed in, failed, or expired at [TrackerPhoneLoginPolicy.MAX_WAIT_MS]).
     */
    private fun TestScope.settle() {
        advanceTimeBy(TrackerPhoneLoginPolicy.MAX_WAIT_MS + TrackerPhoneLoginPolicy.CALL_TIMEOUT_MS)
        runCurrent()
    }

    private val started = Json.parseToJsonElement(
        """[{"code":"AB12CD34","web_url":"https://tuvora.co/link/tracker?code=AB12CD34&t=trakt","poll_interval_seconds":3}]""",
    )
    private val pending = Json.parseToJsonElement("""[{"status":"pending","poll_interval_seconds":3}]""")
    private val ready = Json.parseToJsonElement(
        """[{"status":"ready","access_token":"acc","refresh_token":"ref","expires_in":86400,"poll_interval_seconds":3}]""",
    )

    @Test
    fun `phone approval signs the tv in`() = runTest {
        val local = Local()
        var polls = 0
        val c = controller(local) { name, params ->
            when (name) {
                "start_tracker_tv_login_session" -> {
                    assertEquals("https://tuvora.co/link/tracker", params["p_redirect_base_url"].toString().trim('"'))
                    started
                }
                else -> if (++polls < 3) pending else ready
            }
        }
        c.start(TrackerKind.TRAKT)
        runCurrent()
        assertTrue("waiting for the phone", c.state.value is PhoneLoginState.Waiting)
        val waiting = c.state.value as PhoneLoginState.Waiting
        assertEquals("AB12CD34", waiting.code)
        assertEquals("tuvora.co/link/tracker", waiting.shortUrl)
        assertFalse(waiting.url.contains("acc"))
        settle()
        assertEquals(PhoneLoginState.SignedIn(TrackerKind.TRAKT), c.state.value)
        assertEquals("acc", local.installs.single().second.accessToken)
        assertEquals(86_400L, local.installs.single().second.expiresInSec)
    }

    @Test
    fun `waiting ends at the deadline with expired`() = runTest {
        val c = controller(Local()) { name, _ -> if (name.startsWith("start")) started else pending }
        c.start(TrackerKind.SIMKL)
        runCurrent()
        assertTrue("waiting for the phone", c.state.value is PhoneLoginState.Waiting)
        advanceTimeBy(TrackerPhoneLoginPolicy.MAX_WAIT_MS + 10_000)
        assertEquals(PhoneLoginState.Failed(TrackerKind.SIMKL, PhoneLoginFailure.EXPIRED), c.state.value)
    }

    @Test
    fun `server says expired and the wait ends`() = runTest {
        val expired = Json.parseToJsonElement("""[{"status":"expired","poll_interval_seconds":3}]""")
        val c = controller(Local()) { name, _ -> if (name.startsWith("start")) started else expired }
        c.start(TrackerKind.TRAKT)
        settle()
        assertEquals(PhoneLoginState.Failed(TrackerKind.TRAKT, PhoneLoginFailure.EXPIRED), c.state.value)
    }

    @Test
    fun `repeated poll failures end with a network error`() = runTest {
        val c = controller(Local()) { name, _ -> if (name.startsWith("start")) started else throw TrackerRpcError(null) }
        c.start(TrackerKind.TRAKT)
        settle()
        assertEquals(PhoneLoginState.Failed(TrackerKind.TRAKT, PhoneLoginFailure.NETWORK), c.state.value)
    }

    @Test
    fun `too many waiting sign-ins is its own failure`() = runTest {
        val c = controller(Local()) { _, _ -> throw TrackerRpcError("54000") }
        c.start(TrackerKind.TRAKT)
        settle()
        assertEquals(PhoneLoginState.Failed(TrackerKind.TRAKT, PhoneLoginFailure.TOO_MANY), c.state.value)
    }

    @Test
    fun `no account fails at once without a call`() = runTest {
        var called = false
        val c = controller(Local(), profile = null) { _, _ -> called = true; started }
        c.start(TrackerKind.TRAKT)
        settle()
        assertEquals(PhoneLoginState.Failed(TrackerKind.TRAKT, PhoneLoginFailure.NOT_SIGNED_IN), c.state.value)
        assertFalse(called)
    }

    @Test
    fun `leaving the screen stops polling`() = runTest {
        var polls = 0
        val c = controller(Local()) { name, _ -> if (name.startsWith("start")) started else { polls++; pending } }
        c.start(TrackerKind.TRAKT)
        advanceTimeBy(10_000)
        val before = polls
        assertTrue(before > 0)
        c.cancel()
        advanceTimeBy(60_000)
        assertEquals(before, polls)
        assertEquals(PhoneLoginState.Idle, c.state.value)
    }
}
