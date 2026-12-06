package com.nuvio.tv.ui.screens.radar

/** Rows the Sports Hub can open on, top of the screen first. */
enum class SportsHubFocusTarget { FEATURED, UPCOMING, BROWSE }

/**
 * Where the Sports Hub puts focus when it opens (B168).
 *
 * The hub draws before its fixtures arrive, so the first usable row is often the sport tiles at
 * the bottom. Focus used to be placed once and never moved, which left the hub scrolled to the
 * bottom after Live & Upcoming loaded above it. Now focus may move UP to a row that arrived late,
 * but only until the user presses a key inside the hub, never down, and never twice to one row.
 */
object SportsHubInitialFocusPolicy {

    /** The highest row that currently has something to focus, or null while nothing does. */
    fun best(featured: Int, upcoming: Int, categories: Int): SportsHubFocusTarget? = when {
        featured > 0 -> SportsHubFocusTarget.FEATURED
        upcoming > 0 -> SportsHubFocusTarget.UPCOMING
        categories > 0 -> SportsHubFocusTarget.BROWSE
        else -> null
    }

    /**
     * The row to focus now, or null to leave focus alone.
     *
     * @param placed the row the hub last placed focus on, null if it has not placed any yet
     * @param userMoved true once the user pressed a key inside the hub (or a game card is restoring)
     */
    fun next(placed: SportsHubFocusTarget?, userMoved: Boolean, best: SportsHubFocusTarget?): SportsHubFocusTarget? {
        if (userMoved || best == null) return null
        if (placed == null) return best
        // Enum order is screen order: a smaller ordinal is higher on the screen.
        return if (best.ordinal < placed.ordinal) best else null
    }

    /** Where the hub's opening focus stands: the row it last placed focus on, and whether the user has taken over. */
    data class State(val placed: SportsHubFocusTarget? = null, val userMoved: Boolean = false)

    /** The row to focus now for [state] given the best available row, or null to leave focus alone. */
    fun next(state: State, best: SportsHubFocusTarget?): SportsHubFocusTarget? = next(state.placed, state.userMoved, best)

    /**
     * Focus was placed on [target]. When the hub is being re-entered from a game screen
     * ([restoringGameCard]) the card's own restore moves focus right after, so the policy locks at once
     * and no late-loading row can pull focus off the restored card.
     */
    fun onPlaced(state: State, target: SportsHubFocusTarget, restoringGameCard: Boolean): State =
        State(placed = target, userMoved = state.userMoved || restoringGameCard)

    /** The user pressed a key inside the hub: the policy never moves focus again. */
    fun onUserKey(state: State): State = if (state.userMoved) state else state.copy(userMoved = true)
}
