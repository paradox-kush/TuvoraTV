package com.nuvio.tv.core.trackersync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrackerSignInCoordinatorTest {
    private val nowMs = 1_800_000_000_000L

    /** A server that behaves like put_tracker_sign_in: raises where the RPC raises, soft results elsewhere. */
    private class FakeServer {
        var enabled = false
        val rows = mutableMapOf<TrackerKind, TrackerSignIn>()
        val calls = mutableListOf<Pair<String, JsonObject>>()
        var failAll = false

        fun handle(name: String, params: JsonObject): JsonElement {
            calls += name to params
            if (failAll) throw TrackerRpcError(null)
            fun s(key: String) = params[key]?.let { if (it is JsonPrimitive && it.isString) it.content else null }
            return when (name) {
                "get_tracker_sign_ins" -> {
                    val list = if (!enabled) "" else rows.entries.joinToString(",") { (k, v) ->
                        """{"tracker":"${k.wire}","access_token":"${v.accessToken}","refresh_token":${v.refreshToken?.let { "\"$it\"" } ?: "null"},"issued_at":${v.issuedAtEpochSec},"expires_at":null,"revision":1}"""
                    }
                    kotlinx.serialization.json.Json.parseToJsonElement("""{"enabled":$enabled,"sign_ins":[$list]}""")
                }
                "put_tracker_sign_in" -> {
                    val kind = TrackerKind.fromWire(s("p_tracker"))!!
                    val mode = s("p_mode")
                    val signIn = TrackerSignIn(s("p_access_token")!!, s("p_refresh_token"), params["p_issued_at_epoch"]?.jsonPrimitive?.content?.toLongOrNull(), null)
                    val reason = when {
                        !enabled -> "off"
                        mode == "refresh" && rows[kind] == null -> "absent"
                        mode == "refresh" && rows[kind]?.refreshToken != s("p_previous_refresh_token") -> "stale"
                        mode == "seed" && rows[kind] != null -> "exists"
                        else -> { rows[kind] = signIn; "stored" }
                    }
                    kotlinx.serialization.json.Json.parseToJsonElement("""{"applied":${reason == "stored"},"reason":"$reason","revision":2}""")
                }
                "clear_tracker_tokens" -> { rows.remove(TrackerKind.fromWire(s("p_tracker"))); JsonPrimitive("") }
                "set_tracker_token_storage" -> {
                    enabled = params["p_enabled"]!!.jsonPrimitive.content == "true"
                    if (!enabled) rows.clear()
                    JsonPrimitive(enabled)
                }
                else -> error("unexpected rpc $name")
            }
        }

        fun count(name: String) = calls.count { it.first == name }
    }

    private class FakeLocal : TrackerLocalSessions {
        val sessions = mutableMapOf<TrackerKind, TrackerSignIn>()
        val installs = mutableListOf<Pair<TrackerKind, TrackerSignIn>>()
        override suspend fun current(kind: TrackerKind, profileId: Int): TrackerSignIn? = sessions[kind]
        override suspend fun install(kind: TrackerKind, profileId: Int, signIn: TrackerSignIn) {
            installs += kind to signIn
            sessions[kind] = signIn
        }
    }

    private fun TestScope.coordinator(server: FakeServer, local: FakeLocal, profile: Int? = 1): TrackerSignInCoordinator {
        val ports = TrackerSignInPorts(
            local = local,
            rpc = TrackerRpc { name, params -> server.handle(name, params) },
            activeProfile = MutableStateFlow(profile),
            webBaseUrl = { "https://tuvora.co" },
            nowEpochMs = { nowMs },
        )
        return TrackerSignInCoordinator(ports, backgroundScope).also { it.start() }
    }

    /**
     * The coordinator runs on `backgroundScope` (its profile collector never ends), and `settle()`
     * stops as soon as only background work is left, so it would never run it. Run the queued work directly;
     * the coordinator has no delays, only per-call deadlines that a prompt fake never reaches.
     */
    private fun TestScope.settle() = runCurrent()

    private fun token(a: String, r: String? = "r-$a") = TrackerSignIn(a, r, nowMs / 1000 - 5, 86_400)

    @Test
    fun `setting off by default stores nothing and stops asking after the first answer`() = runTest {
        val server = FakeServer()
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("a"); sessions[TrackerKind.SIMKL] = token("s", null) }
        val c = coordinator(server, local)
        settle()
        c.signedIn(TrackerKind.TRAKT, 1, token("b"))
        settle()
        assertEquals(1, server.count("put_tracker_sign_in"))
        assertTrue(server.rows.isEmpty())
        c.refreshed(TrackerKind.TRAKT, 1, token("c"), previousRefreshToken = "r-b")
        c.signedOut(TrackerKind.TRAKT, 1)
        settle()
        assertEquals("known off: no further uploads", 1, server.count("put_tracker_sign_in"))
        assertEquals("known off: no clear call", 0, server.count("clear_tracker_tokens"))
    }

    @Test
    fun `a device with no local session uses the kept sign-in when its profile becomes active`() = runTest {
        val server = FakeServer().apply { enabled = true; rows[TrackerKind.TRAKT] = token("kept") }
        val local = FakeLocal()
        coordinator(server, local)
        settle()
        assertEquals("kept", local.sessions[TrackerKind.TRAKT]?.accessToken)
        assertEquals(1, server.count("get_tracker_sign_ins"))
    }

    @Test
    fun `a device already signed in to every tracker makes no call at start`() = runTest {
        val server = FakeServer().apply { enabled = true }
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("a"); sessions[TrackerKind.SIMKL] = token("s", null) }
        coordinator(server, local)
        settle()
        assertTrue(server.calls.isEmpty())
    }

    @Test
    fun `no account means no calls at all`() = runTest {
        val server = FakeServer().apply { enabled = true; rows[TrackerKind.TRAKT] = token("kept") }
        val local = FakeLocal()
        val c = coordinator(server, local, profile = null)
        settle()
        c.signedIn(TrackerKind.TRAKT, 1, token("x"))
        settle()
        assertTrue(server.calls.isEmpty())
        assertTrue(local.installs.isEmpty())
    }

    @Test
    fun `a refresh that lost the race adopts the newer kept sign-in`() = runTest {
        val server = FakeServer().apply { enabled = true; rows[TrackerKind.TRAKT] = token("other-device-newer", "r-new") }
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("mine-old", "r-mine") }
        val c = coordinator(server, local)
        settle()
        c.refreshed(TrackerKind.TRAKT, 1, token("mine-refreshed", "r-mine2"), previousRefreshToken = "r-mine")
        settle()
        assertEquals("server unchanged", "other-device-newer", server.rows[TrackerKind.TRAKT]?.accessToken)
        assertEquals("device adopted the winner", "other-device-newer", local.sessions[TrackerKind.TRAKT]?.accessToken)
    }

    @Test
    fun `a refresh after a sign-out elsewhere keeps the device signed in and does not recreate the kept copy`() = runTest {
        val server = FakeServer().apply { enabled = true }
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("mine") ; sessions[TrackerKind.SIMKL] = token("s", null) }
        val c = coordinator(server, local)
        settle()
        c.refreshed(TrackerKind.TRAKT, 1, token("mine2"), previousRefreshToken = "r-mine")
        settle()
        assertNull(server.rows[TrackerKind.TRAKT])
        assertEquals("local session untouched by the coordinator", "mine", local.sessions[TrackerKind.TRAKT]?.accessToken)
        assertTrue(local.installs.isEmpty())
    }

    @Test
    fun `signing out clears the kept copy while the setting is on`() = runTest {
        val server = FakeServer().apply { enabled = true; rows[TrackerKind.SIMKL] = token("s", null) }
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("a") ; sessions[TrackerKind.SIMKL] = token("s", null) }
        val c = coordinator(server, local)
        settle()
        c.signedOut(TrackerKind.SIMKL, 1)
        settle()
        assertNull(server.rows[TrackerKind.SIMKL])
    }

    @Test
    fun `a rejected token is not restored even though the account still holds it`() = runTest {
        val server = FakeServer().apply { enabled = true; rows[TrackerKind.SIMKL] = token("dead", null) }
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("a") }
        val c = coordinator(server, local)
        settle()
        assertEquals("restored once at start", 1, local.installs.size)
        local.sessions.remove(TrackerKind.SIMKL)
        c.rejected(TrackerKind.SIMKL, 1, "dead")
        settle()
        assertEquals("not restored again: no adopt and 401 loop", 1, local.installs.size)
        assertNull(local.sessions[TrackerKind.SIMKL])
    }

    @Test
    fun `a rejected token is replaced by a different kept sign-in`() = runTest {
        val server = FakeServer().apply { enabled = true; rows[TrackerKind.TRAKT] = token("fresh") }
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("dead"); sessions[TrackerKind.SIMKL] = token("s", null) }
        val c = coordinator(server, local)
        settle()
        local.sessions.remove(TrackerKind.TRAKT)
        c.rejected(TrackerKind.TRAKT, 1, "dead")
        settle()
        assertEquals("fresh", local.sessions[TrackerKind.TRAKT]?.accessToken)
    }

    @Test
    fun `turning the setting on keeps this device sign-ins without replacing another device sign-in`() = runTest {
        val server = FakeServer()
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("mine"); sessions[TrackerKind.SIMKL] = token("s", null) }
        val c = coordinator(server, local)
        settle()
        server.rows[TrackerKind.TRAKT] = token("other-device")
        c.setEnabled(true)
        settle()
        assertEquals("seed never replaces", "other-device", server.rows[TrackerKind.TRAKT]?.accessToken)
        assertEquals("empty slot seeded", "s", server.rows[TrackerKind.SIMKL]?.accessToken)
        assertEquals(TrackerKeepStatus.Ready(true), c.view.value.status)
    }

    @Test
    fun `turning the setting off clears the server and leaves local sign-ins alone`() = runTest {
        val server = FakeServer().apply { enabled = true; rows[TrackerKind.TRAKT] = token("a") }
        val local = FakeLocal().apply { sessions[TrackerKind.TRAKT] = token("a"); sessions[TrackerKind.SIMKL] = token("s", null) }
        val c = coordinator(server, local)
        settle()
        c.setEnabled(false)
        settle()
        assertTrue(server.rows.isEmpty())
        assertEquals("a", local.sessions[TrackerKind.TRAKT]?.accessToken)
        assertEquals(TrackerKeepStatus.Ready(false), c.view.value.status)
    }

    @Test
    fun `a failed read shows failed with retry not off`() = runTest {
        val server = FakeServer().apply { failAll = true }
        val local = FakeLocal()
        val c = coordinator(server, local)
        settle()
        c.refresh()
        settle()
        assertEquals(TrackerKeepStatus.Failed(whileSaving = false), c.view.value.status)
        server.failAll = false
        c.refresh()
        settle()
        assertEquals("Retry recovers", TrackerKeepStatus.Ready(false), c.view.value.status)
    }

    @Test
    fun `a failed save says so`() = runTest {
        val server = FakeServer()
        val c = coordinator(server, FakeLocal())
        settle()
        server.failAll = true
        c.setEnabled(true)
        settle()
        assertEquals(TrackerKeepStatus.Failed(whileSaving = true), c.view.value.status)
        assertEquals(false, c.view.value.saving)
    }
}
