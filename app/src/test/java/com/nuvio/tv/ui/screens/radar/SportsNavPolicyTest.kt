package com.nuvio.tv.ui.screens.radar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SportsNavPolicyTest {
    @Test
    fun `back from a league page opened from a category returns to that category`() {
        val s = SportsNavState(categoryOpen = true, leaguePageOpen = true)
        assertEquals(
            "Back from a league page returns to the list that opened it",
            SportsNavState(categoryOpen = true),
            SportsNavPolicy.onBack(s),
        )
    }

    @Test
    fun `back from a league page opened from the root returns to the root`() {
        assertEquals(
            "Back from a root-opened league page lands on the Sports root",
            SportsNavPolicy.root,
            SportsNavPolicy.onBack(SportsNavState(leaguePageOpen = true)),
        )
    }

    @Test
    fun `back from a fixtures page returns to the root`() {
        assertEquals(
            "Back from a fixtures page lands on the Sports root",
            SportsNavPolicy.root,
            SportsNavPolicy.onBack(SportsNavState(fixturesPageOpen = true)),
        )
    }

    @Test
    fun `back from fixtures opened over a league page returns to the league page`() {
        assertEquals(
            "Back pops one level: fixtures -> league",
            SportsNavState(leaguePageOpen = true),
            SportsNavPolicy.onBack(SportsNavState(leaguePageOpen = true, fixturesPageOpen = true)),
        )
    }

    @Test
    fun `back from a category list returns to the root`() {
        assertEquals(
            "Closing the category list lands on the root",
            SportsNavPolicy.root,
            SportsNavPolicy.onBack(SportsNavState(categoryOpen = true)),
        )
    }

    @Test
    fun `back at the root is not ours so Home takes it`() {
        assertNull("At the root Back belongs to the shell", SportsNavPolicy.onBack(SportsNavPolicy.root))
    }
}
