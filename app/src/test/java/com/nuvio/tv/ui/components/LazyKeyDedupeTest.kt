package com.nuvio.tv.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class LazyKeyDedupeTest {

    private data class Credit(val id: String, val name: String, val role: String)

    @Test
    fun `a filmography crediting one title for two roles keeps one key`() {
        val credits = listOf(Credit("tt1", "Film", "actor"), Credit("tt2", "Other", "actor"), Credit("tt1", "Film", "producer"))
        val unique = credits.uniqueForLazyKey { it.id + it.name }
        assertEquals("kept", listOf("tt1", "tt2"), unique.map { it.id })
        assertEquals("first role wins", "actor", unique.first().role)
    }

    @Test
    fun `a list without repeats is unchanged`() {
        val list = listOf(1, 2, 3)
        assertEquals("same", list, list.uniqueForLazyKey { it })
    }
}
