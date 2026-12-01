package com.nuvio.tv.ui.screens.search

import com.nuvio.tv.ui.screens.search.SearchQueryChangePolicy.Change
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regression for upstream dd54bafb8: deleting the last character of the query (Fire TV re-emits
 * the field as "") must still update the field but must neither blank the results nor refetch.
 */
class SearchQueryChangePolicyTest {

    @Test
    fun `emptying the field right after the last typed query is an artifact, not an edit`() {
        assertEquals(
            "must keep results and skip fetches, while still updating the field",
            Change.RECOMPOSITION_ARTIFACT,
            SearchQueryChangePolicy.classify(newQuery = "", currentQuery = "H", lastNonEmptyQuery = "H")
        )
    }

    @Test
    fun `the same query again is ignored entirely`() {
        assertEquals("no state update, no fetch", Change.UNCHANGED,
            SearchQueryChangePolicy.classify(newQuery = "wolf", currentQuery = "wolf", lastNonEmptyQuery = "wolf"))
        assertEquals("empty to empty", Change.UNCHANGED,
            SearchQueryChangePolicy.classify(newQuery = "", currentQuery = "", lastNonEmptyQuery = "wolf"))
    }

    @Test
    fun `typing or deleting a letter mid-word is a real edit`() {
        assertEquals("typing", Change.EDIT,
            SearchQueryChangePolicy.classify(newQuery = "wolf", currentQuery = "wol", lastNonEmptyQuery = "wol"))
        assertEquals("backspace that leaves text", Change.EDIT,
            SearchQueryChangePolicy.classify(newQuery = "wol", currentQuery = "wolf", lastNonEmptyQuery = "wolf"))
    }

    @Test
    fun `emptying a field that is not the last typed query is a real edit`() {
        assertEquals("field was set from elsewhere (recent search), so clearing it is deliberate", Change.EDIT,
            SearchQueryChangePolicy.classify(newQuery = "", currentQuery = "dune", lastNonEmptyQuery = "wolf"))
    }
}
