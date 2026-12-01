package com.nuvio.tv.core.iptv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression (PostHog, guide_history): a panel that refuses get_simple_data_table was asked again for every
 * focused channel — one device logged 10 failures in ~4 s — because a failure stamped nothing and nothing
 * remembered it. Three in a row now cool the playlist down for ten minutes.
 */
class GuideHistoryRefusalPolicyTest {
    private var now = 1_000_000L
    private val policy = GuideHistoryRefusalPolicy { now }
    private val playlist = "http://panel.invalid|u"

    @Test
    fun `three consecutive failures stop the requests for that playlist`() {
        repeat(2) { policy.onFailure(playlist) }
        assertTrue("two failures still ask", policy.mayRequest(playlist))

        policy.onFailure(playlist)

        assertFalse("the third failure stops asking", policy.mayRequest(playlist))
        now += GuideHistoryRefusalPolicy.COOLDOWN_MS - 1
        assertFalse("for the whole cooldown", policy.mayRequest(playlist))
    }

    @Test
    fun `a success resets the count`() {
        repeat(2) { policy.onFailure(playlist) }
        policy.onSuccess(playlist)
        repeat(2) { policy.onFailure(playlist) }

        assertTrue("2 + 2 failures split by a success never reach three in a row", policy.mayRequest(playlist))
    }

    @Test
    fun `the cooldown expires after ten minutes and one more failure re-arms it`() {
        repeat(3) { policy.onFailure(playlist) }

        now += GuideHistoryRefusalPolicy.COOLDOWN_MS
        assertTrue("asks again once ten minutes have passed", policy.mayRequest(playlist))

        policy.onFailure(playlist)
        assertFalse("still refusing: the cooldown starts over at once", policy.mayRequest(playlist))
    }

    @Test
    fun `a success after the cooldown clears everything`() {
        repeat(3) { policy.onFailure(playlist) }
        now += GuideHistoryRefusalPolicy.COOLDOWN_MS
        policy.onSuccess(playlist)

        repeat(2) { policy.onFailure(playlist) }
        assertTrue("the count started from zero", policy.mayRequest(playlist))
    }

    @Test
    fun `the viewer's retry asks even during the cooldown`() {
        repeat(3) { policy.onFailure(playlist) }

        assertTrue("Retry bypasses the cooldown", policy.mayRequest(playlist, userRetry = true))
        assertFalse("but only that press: focus still does not ask", policy.mayRequest(playlist))
    }

    @Test
    fun `one playlist's refusal does not silence another`() {
        val other = "http://other.invalid|u"
        repeat(3) { policy.onFailure(playlist) }

        assertFalse(policy.mayRequest(playlist))
        assertTrue("a different playlist keeps asking", policy.mayRequest(other))
        policy.onFailure(other)
        assertTrue("and keeps its own count", policy.mayRequest(other))
    }

    @Test
    fun `forget clears a playlist's refusals`() {
        repeat(3) { policy.onFailure(playlist) }

        policy.forget(playlist)

        assertTrue("a removed or re-configured playlist starts clean", policy.mayRequest(playlist))
    }
}
