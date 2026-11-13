package com.nuvio.tv.ui.screens.radar

import com.nuvio.tv.ui.screens.radar.SportsHubFocusTarget.BROWSE
import com.nuvio.tv.ui.screens.radar.SportsHubFocusTarget.FEATURED
import com.nuvio.tv.ui.screens.radar.SportsHubFocusTarget.UPCOMING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** B168: Sports Hub opened scrolled to the bottom instead of at Live & Upcoming. */
class SportsHubInitialFocusPolicyTest {

    @Test
    fun `best target prefers featured, then live and upcoming, then browse`() {
        assertEquals("featured first", FEATURED, SportsHubInitialFocusPolicy.best(featured = 1, upcoming = 3, categories = 5))
        assertEquals("upcoming without featured", UPCOMING, SportsHubInitialFocusPolicy.best(featured = 0, upcoming = 3, categories = 5))
        assertEquals("browse as the fallback", BROWSE, SportsHubInitialFocusPolicy.best(featured = 0, upcoming = 0, categories = 5))
        assertNull("nothing to focus yet", SportsHubInitialFocusPolicy.best(featured = 0, upcoming = 0, categories = 0))
    }

    @Test
    fun `first placement goes to the best available row`() {
        assertEquals(
            "nothing placed yet",
            BROWSE,
            SportsHubInitialFocusPolicy.next(placed = null, userMoved = false, best = BROWSE),
        )
    }

    @Test
    fun `focus parked on browse moves up when live and upcoming arrives later`() {
        // The regression: fixtures were not held when the hub first drew, so focus landed on the
        // sport tiles at the bottom and stayed there after the matches loaded.
        assertEquals(
            "upcoming row appeared after a browse fallback",
            UPCOMING,
            SportsHubInitialFocusPolicy.next(placed = BROWSE, userMoved = false, best = UPCOMING),
        )
        assertEquals(
            "featured rail appeared after a browse fallback",
            FEATURED,
            SportsHubInitialFocusPolicy.next(placed = BROWSE, userMoved = false, best = FEATURED),
        )
    }

    @Test
    fun `never moves focus once the user has pressed a key`() {
        assertNull(
            "the user is already navigating",
            SportsHubInitialFocusPolicy.next(placed = BROWSE, userMoved = true, best = UPCOMING),
        )
        assertNull(
            "user moved before anything was placed",
            SportsHubInitialFocusPolicy.next(placed = null, userMoved = true, best = UPCOMING),
        )
    }

    @Test
    fun `does not move down or re-request the same row on a fixture refresh`() {
        assertNull("same row", SportsHubInitialFocusPolicy.next(placed = UPCOMING, userMoved = false, best = UPCOMING))
        assertNull("refresh emptied the top row", SportsHubInitialFocusPolicy.next(placed = UPCOMING, userMoved = false, best = BROWSE))
        assertNull("featured outranks upcoming", SportsHubInitialFocusPolicy.next(placed = FEATURED, userMoved = false, best = UPCOMING))
    }

    @Test
    fun `nothing to focus yet means no request`() {
        assertNull("no target", SportsHubInitialFocusPolicy.next(placed = null, userMoved = false, best = null))
    }

    private val policy = SportsHubInitialFocusPolicy

    /** Drives the policy the way the hub's effect does: ask, then record the placement. */
    private fun SportsHubInitialFocusPolicy.State.arrive(
        best: SportsHubFocusTarget?,
        restoring: Boolean,
    ): Pair<SportsHubInitialFocusPolicy.State, SportsHubFocusTarget?> {
        val target = policy.next(this, best) ?: return this to null
        return policy.onPlaced(this, target, restoring) to target
    }

    @Test
    fun `fresh open with rows arriving late lands on the top row`() {
        var state = SportsHubInitialFocusPolicy.State()
        // Frame 0: nothing loaded yet.
        state.arrive(best = null, restoring = false).let { (s, t) -> state = s; assertNull("nothing yet", t) }
        // Sport tiles load first and take focus.
        state.arrive(best = BROWSE, restoring = false).let { (s, t) -> state = s; assertEquals("browse fallback", BROWSE, t) }
        // Live & Upcoming arrives above: focus moves up to it.
        state.arrive(best = UPCOMING, restoring = false).let { (s, t) -> state = s; assertEquals("moves up", UPCOMING, t) }
        // Featured arrives last: still above, still moves.
        state.arrive(best = FEATURED, restoring = false).let { (s, t) -> state = s; assertEquals("moves to featured", FEATURED, t) }
        // A refresh changing nothing never re-requests.
        state.arrive(best = FEATURED, restoring = false).let { (_, t) -> assertNull("no repeat", t) }
    }

    @Test
    fun `a key press stops the policy from moving focus`() {
        var state = SportsHubInitialFocusPolicy.State()
        state = state.arrive(best = BROWSE, restoring = false).first
        state = policy.onUserKey(state)
        assertNull("user is navigating", policy.next(state, UPCOMING))
        assertEquals("idempotent", state, policy.onUserKey(state))
    }

    @Test
    fun `returning from a game restores the card and no late row steals focus`() {
        var state = SportsHubInitialFocusPolicy.State()
        // Hub placed focus once, the armed game restore takes over from there.
        state.arrive(best = UPCOMING, restoring = true).let { (s, t) -> state = s; assertEquals("placed so restore can run", UPCOMING, t) }
        assertEquals("locked at once", true, state.userMoved)
        assertNull("featured loading late must not pull focus off the restored card", policy.next(state, FEATURED))
    }
}
