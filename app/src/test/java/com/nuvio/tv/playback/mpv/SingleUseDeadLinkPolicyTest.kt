package com.nuvio.tv.playback.mpv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B299: a dead single-use link is declared dead after a few refusals, not after 52-156 requests. */
class SingleUseDeadLinkPolicyTest {
    @Test
    fun `provider refusals count and the third one declares the link dead`() {
        var decision = SingleUseDeadLinkPolicy.Decision(0, false)
        val verdicts = (1..SingleUseDeadLinkPolicy.MAX_REFUSED_REQUESTS).map {
            decision = SingleUseDeadLinkPolicy.onHttpStatus(decision.refusedRequests, 403)
            decision.linkDead
        }
        assertEquals("only the last refusal kills the link", listOf(false, false, true), verdicts)
    }

    @Test
    fun `a refused connection limit and a firewall refusal are link refusals`() {
        listOf(401, 403, 429, 456, 458, 509).forEach {
            assertTrue("$it", SingleUseDeadLinkPolicy.isRefusal(it))
        }
    }

    @Test
    fun `statuses that are not refusals never kill the link`() {
        listOf(200, 404, 500, 503).forEach {
            assertFalse("$it", SingleUseDeadLinkPolicy.isRefusal(it))
            assertEquals("count unchanged for $it", 0, SingleUseDeadLinkPolicy.onHttpStatus(0, it).refusedRequests)
            assertFalse("$it", SingleUseDeadLinkPolicy.onHttpStatus(0, it).linkDead)
        }
    }
}
