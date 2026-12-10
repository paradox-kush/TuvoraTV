package com.nuvio.tv.core.trackersync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class TrackerSignInWireTest {
    private fun parse(s: String) = Json.parseToJsonElement(s)

    @Test
    fun `put params name every argument the rpc declares`() {
        val p = TrackerSignInWire.putParams(
            profileId = 2,
            kind = TrackerKind.TRAKT,
            mode = PutMode.REFRESH,
            signIn = TrackerSignIn("acc", "ref", 1_700_000_000L, 86_400L, "slug", "name"),
            previousRefreshToken = "old",
        )
        assertEquals(setOf(
                "p_profile_id", "p_tracker", "p_mode", "p_access_token", "p_refresh_token", "p_expires_in_seconds",
                "p_issued_at_epoch", "p_previous_refresh_token", "p_tracker_user_id", "p_username",
            ), p.keys)
        assertEquals(JsonPrimitive("refresh"), p["p_mode"])
        assertEquals(JsonPrimitive("trakt"), p["p_tracker"])
        assertEquals(JsonPrimitive(86_400), p["p_expires_in_seconds"])
    }

    @Test
    fun `a simkl sign-in sends nulls not missing keys`() {
        val p = TrackerSignInWire.putParams(1, TrackerKind.SIMKL, PutMode.SIGN_IN, TrackerSignIn("acc", null, null, null), null)
        assertEquals(JsonNull, p["p_refresh_token"])
        assertEquals(JsonNull, p["p_issued_at_epoch"])
        assertEquals(JsonNull, p["p_previous_refresh_token"])
    }

    @Test
    fun `get decodes rows and turns expires_at into a duration from the tracker issue time`() {
        val remote = TrackerSignInWire.decodeGet(
            parse(
                """{"enabled":true,"sign_ins":[
                  {"tracker":"trakt","access_token":"a","refresh_token":"r","issued_at":1000,"expires_at":87400,"revision":5,"tracker_user_id":"slug","username":"n"},
                  {"tracker":"simkl","access_token":"s","refresh_token":null,"issued_at":2000,"expires_at":null,"revision":1,"tracker_user_id":null,"username":null},
                  {"tracker":"kitsu","access_token":"k","issued_at":1,"revision":1},
                  {"tracker":"trakt","access_token":"","issued_at":1,"revision":1}
                ]}""",
            ),
        )
        assertTrue(remote.enabled)
        assertEquals("unknown trackers and empty tokens are skipped", 2, remote.signIns.size)
        val trakt = remote.of(TrackerKind.TRAKT)!!
        assertEquals(86_400L, trakt.signIn.expiresInSec)
        assertEquals(1000L, trakt.signIn.issuedAtEpochSec)
        assertEquals(5L, trakt.revision)
        assertNull(remote.of(TrackerKind.SIMKL)!!.signIn.refreshToken)
        assertNull(remote.of(TrackerKind.SIMKL)!!.signIn.expiresInSec)
    }

    @Test
    fun `get tolerates an unexpected shape as off and empty`() {
        val remote = TrackerSignInWire.decodeGet(parse("[]"))
        assertFalse(remote.enabled)
        assertTrue(remote.signIns.isEmpty())
    }

    @Test
    fun `put outcomes decode from the server reasons`() {
        assertEquals(PutOutcome.Stored(7), TrackerSignInWire.decodePut(parse("""{"applied":true,"reason":"stored","revision":7}""")))
        assertEquals(PutOutcome.Off, TrackerSignInWire.decodePut(parse("""{"applied":false,"reason":"off"}""")))
        assertEquals(PutOutcome.Stale, TrackerSignInWire.decodePut(parse("""{"applied":false,"reason":"stale","revision":3}""")))
        assertEquals(PutOutcome.Absent, TrackerSignInWire.decodePut(parse("""{"applied":false,"reason":"absent"}""")))
        assertEquals(PutOutcome.Exists, TrackerSignInWire.decodePut(parse("""{"applied":false,"reason":"exists"}""")))
        assertEquals(PutOutcome.Failed, TrackerSignInWire.decodePut(parse("""{"applied":false,"reason":"new-reason"}""")))
    }

    @Test
    fun `phone start and poll decode table rows`() {
        val start = TrackerSignInWire.decodeStartPhone(
            parse("""[{"code":"AB12CD34","web_url":"https://tuvora.co/link/tracker?code=AB12CD34&t=trakt","expires_at":"2026-12-10T10:00:00Z","poll_interval_seconds":3}]"""),
        )!!
        assertEquals("AB12CD34", start.code)
        assertEquals(3, start.intervalSeconds)
        assertNull("https only", TrackerSignInWire.decodeStartPhone(parse("""[{"code":"X","web_url":"http://evil"}]""")))

        val pending = TrackerSignInWire.decodePollPhone(parse("""[{"status":"pending","poll_interval_seconds":3}]"""))!!
        assertEquals("pending", pending.status)
        assertNull(pending.signIn)
        val ready = TrackerSignInWire.decodePollPhone(
            parse("""[{"status":"ready","access_token":"a","refresh_token":"r","expires_in":7776000,"user_id":null,"username":null,"poll_interval_seconds":3}]"""),
        )!!
        assertEquals("a", ready.signIn!!.accessToken)
        assertEquals(7_776_000L, ready.signIn!!.expiresInSec)
        val broken = TrackerSignInWire.decodePollPhone(parse("""[{"status":"ready","access_token":null}]"""))!!
        assertEquals("ready without a token ends the wait instead of hanging", "expired", broken.status)
    }

    @Test
    fun `a sign-in never prints its tokens`() {
        val text = TrackerSignIn("secret-access", "secret-refresh", 1L, 2L).toString()
        assertFalse(text, text.contains("secret"))
    }
}
