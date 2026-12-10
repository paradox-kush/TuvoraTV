package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.XtreamCategory
import org.junit.Assert.assertEquals
import org.junit.Test

class HubLazyKeysTest {

    @Test
    fun `a provider listing one category id twice yields unique row keys`() {
        val cats = listOf(XtreamCategory("10", "Action"), XtreamCategory("11", "Drama"), XtreamCategory("10", "Action HD"))
        val unique = cats.uniqueCategories()
        assertEquals("ids", listOf("10", "11"), unique.map { it.id })
        assertEquals("first occurrence wins", "Action", unique.first().name)
        val keys = unique.map { "MOVIES_${it.id}" }
        assertEquals("row keys are unique", keys.size, keys.toSet().size)
    }

    @Test
    fun `a card id repeated inside one list is shown once`() {
        fun card(id: String) = XtreamHubItem(id, id, null, false, id, null)
        val unique = listOf(card("a"), card("b"), card("a")).uniqueCards()
        assertEquals("cards", listOf("a", "b"), unique.map { it.cardId })
    }
}
