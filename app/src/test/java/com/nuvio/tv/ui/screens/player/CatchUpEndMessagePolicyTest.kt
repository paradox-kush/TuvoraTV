package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** UX463: a replay that cannot start says the same thing on every attempt, and a 404 means "no recording". */
class CatchUpEndMessagePolicyTest {
    @Test
    fun `404 and 410 mean the archive has nothing`() {
        assertTrue("404", CatchUpEndMessagePolicy.isNotFound(404))
        assertTrue("410", CatchUpEndMessagePolicy.isNotFound(410))
        assertFalse("403 is not a missing recording", CatchUpEndMessagePolicy.isNotFound(403))
        assertFalse("no HTTP answer", CatchUpEndMessagePolicy.isNotFound(null))
    }

    @Test
    fun `a not found answer says no recording and silence says no answer`() {
        assertEquals("404 seen", CatchUpEndMessagePolicy.Kind.NO_RECORDING, CatchUpEndMessagePolicy.kind(notFoundSeen = true))
        assertEquals("never answered", CatchUpEndMessagePolicy.Kind.NO_ANSWER, CatchUpEndMessagePolicy.kind(notFoundSeen = false))
    }

    @Test
    fun `the adapter remembers a not found link until Retry starts a fresh attempt`() {
        val adapter = CatchUpReplayAdapter(isCatchUp = true, programmeStartMs = 0L, programmeEndMs = 1_800_000L)
        adapter.onLinkFailed(500)
        assertFalse("a 500 is not a missing recording", adapter.notFoundSeen)
        adapter.onLinkFailed(404)
        assertTrue("first attempt saw 404", adapter.notFoundSeen)
        adapter.resetStartupBudget()
        assertFalse("Retry is a fresh attempt", adapter.notFoundSeen)
    }
}
