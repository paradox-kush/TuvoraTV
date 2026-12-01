package com.nuvio.tv.ui.screens.search

/**
 * Upstream's backspace fix (dd54bafb8, refined 11-09): on Fire TV, a focus change makes Compose
 * re-emit the text field as "" while the query is still the last thing the viewer typed. That
 * emission must not tear the results down or trigger a fetch, but the text field itself still has
 * to be told the new value, otherwise it reverts and the keyboard focus jumps.
 *
 * Pure decision, extracted from SearchViewModel.onQueryChanged so it tests without the player,
 * the network or a ViewModel.
 */
internal object SearchQueryChangePolicy {
    enum class Change {
        /** The same query again: nothing to do at all. */
        UNCHANGED,

        /** Emptied from the last non-empty query: update the field, keep the results, fetch nothing. */
        RECOMPOSITION_ARTIFACT,

        /** A real edit: update the field and run the search pipeline. */
        EDIT
    }

    fun classify(newQuery: String, currentQuery: String, lastNonEmptyQuery: String): Change = when {
        newQuery == currentQuery -> Change.UNCHANGED
        newQuery.isEmpty() && currentQuery == lastNonEmptyQuery -> Change.RECOMPOSITION_ARTIFACT
        else -> Change.EDIT
    }
}
