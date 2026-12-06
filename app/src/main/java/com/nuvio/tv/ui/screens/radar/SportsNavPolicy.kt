package com.nuvio.tv.ui.screens.radar

/** Which Sports sub-pages are open. Booleans, so the decision tests without the UI. */
internal data class SportsNavState(
    val categoryOpen: Boolean = false,
    val leaguePageOpen: Boolean = false,
    val fixturesPageOpen: Boolean = false,
) {
    val atRoot: Boolean get() = !categoryOpen && !leaguePageOpen && !fixturesPageOpen
}

/**
 * DR-38: Back goes one level. A fixtures page pops to the league page under it (if any); a league or
 * fixtures page returns to the category list that opened it, otherwise the Sports root; the category list
 * returns to the root; at the root Back is not ours (Home).
 */
internal object SportsNavPolicy {
    val root = SportsNavState()

    /** Null = already at the root. */
    fun onBack(state: SportsNavState): SportsNavState? = when {
        state.atRoot -> null
        state.fixturesPageOpen && state.leaguePageOpen -> state.copy(fixturesPageOpen = false)
        state.fixturesPageOpen || state.leaguePageOpen ->
            state.copy(leaguePageOpen = false, fixturesPageOpen = false)
        else -> root
    }
}
