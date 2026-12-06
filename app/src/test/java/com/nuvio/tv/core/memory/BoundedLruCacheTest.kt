package com.nuvio.tv.core.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedLruCacheTest {

    @Test
    fun fillingPastTheCapEvictsTheOldest() {
        val cache = BoundedLruCache<String, Int>(maxWeight = 3)
        listOf("a", "b", "c", "d").forEach { cache.put(it, 1) }
        assertNull("oldest entry must be evicted", cache["a"])
        assertEquals("size stays at the cap", 3, cache.size)
        assertEquals("newest survives", 1, cache["d"])
    }

    @Test
    fun readingAnEntryProtectsItFromEviction() {
        val cache = BoundedLruCache<String, Int>(maxWeight = 2)
        cache.put("a", 1); cache.put("b", 1)
        cache["a"]
        cache.put("c", 1)
        assertEquals("recently read a survives", 1, cache["a"])
        assertNull("untouched b is the eldest", cache["b"])
    }

    @Test
    fun aSecondAccountsLineupDoesNotKeepTheFirstForever() {
        val cache = BoundedLruCache<String, List<Int>>(maxWeight = 100) { it.size }
        cache.put("acc1", List(80) { it })
        cache.put("acc2", List(80) { it })
        assertNull("acc1 pushed out by acc2", cache["acc1"])
        assertEquals(80, cache["acc2"]?.size)
        assertEquals("weight tracks channels held", 80, cache.totalWeight)
    }

    @Test
    fun aSingleOversizedEntryStillSurvivesItsOwnInsert() {
        val cache = BoundedLruCache<String, List<Int>>(maxWeight = 10) { it.size }
        cache.put("big", List(50) { it })
        assertEquals("the lineup just loaded must be usable", 50, cache["big"]?.size)
        cache.put("small", List(2) { it })
        assertNull("oversized entry goes first once anything else arrives", cache["big"])
        assertEquals(2, cache["small"]?.size)
    }

    @Test
    fun replacingAKeyDoesNotDoubleCountWeight() {
        val cache = BoundedLruCache<String, List<Int>>(maxWeight = 100) { it.size }
        cache.put("a", List(60) { it })
        cache.put("a", List(70) { it })
        assertEquals(70, cache.totalWeight)
        assertEquals(1, cache.size)
    }

    @Test
    fun removeWhereAndClearReleaseWeight() {
        val cache = BoundedLruCache<String, Int>(maxWeight = 10)
        cache.put("x|1", 1); cache.put("x|2", 1); cache.put("y|1", 1)
        cache.removeWhere { it.startsWith("x|") }
        assertEquals(1, cache.size)
        assertEquals(1, cache.totalWeight)
        cache.clear()
        assertTrue("trim empties the cache", cache.size == 0 && cache.totalWeight == 0)
    }
}
