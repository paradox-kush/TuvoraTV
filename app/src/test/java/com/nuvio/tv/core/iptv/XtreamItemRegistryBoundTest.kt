package com.nuvio.tv.core.iptv

import com.nuvio.tv.domain.model.ContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class XtreamItemRegistryBoundTest {

    private fun item(n: Int) = XtreamResolvedItem(
        id = XtreamItemRegistry.vodId("acc", n), type = ContentType.MOVIE, name = "m$n",
        poster = null, streamUrl = "", accountId = "acc", streamId = n,
    )

    @Test
    fun registryIsBoundedAndEvictsTheOldestItem() {
        val registry = XtreamItemRegistry()
        val total = XtreamItemRegistry.MAX_ITEMS + 10
        for (i in 1..total) registry.register(item(i))
        assertNull("oldest registered item is evicted past the cap", registry.get(XtreamItemRegistry.vodId("acc", 1)))
        assertNotNull("newest item is held", registry.get(XtreamItemRegistry.vodId("acc", total)))
    }

    @Test
    fun anItemThatIsBeingReadSurvivesEviction() {
        val registry = XtreamItemRegistry()
        val pinned = XtreamItemRegistry.vodId("acc", 1)
        registry.register(item(1))
        for (i in 2..XtreamItemRegistry.MAX_ITEMS + 10) {
            registry.get(pinned)
            registry.register(item(i))
        }
        assertEquals("the item the user keeps looking at stays", "m1", registry.get(pinned)?.name)
    }

    @Test
    fun clearDropsEverything() {
        val registry = XtreamItemRegistry()
        registry.register(item(1))
        registry.clear()
        assertNull(registry.get(XtreamItemRegistry.vodId("acc", 1)))
    }
}
