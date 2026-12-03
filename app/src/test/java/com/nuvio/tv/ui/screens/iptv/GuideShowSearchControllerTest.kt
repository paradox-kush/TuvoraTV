package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy
import com.nuvio.tv.core.iptv.LoadStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** TV twin of NuvioMobile's `GuideShowSearchControllerTest`: debounced, newest wins, every search ends. */
@OptIn(ExperimentalCoroutinesApi::class)
class GuideShowSearchControllerTest {
    private val group = GuideProgrammeSearchPolicy.Group("news", "News", emptyList())
    private val realSink = BoundedLoad.sink

    @Before fun setUp() {
        BoundedLoad.resetReportsForTests()
        BoundedLoad.sink = { _, _ -> }
    }

    @After fun tearDown() { BoundedLoad.sink = realSink }

    @Test
    fun `a query too short to search never reads the store`() = runTest {
        val asked = mutableListOf<String>()
        val c = GuideShowSearchController(backgroundScope, { asked += it; listOf(group) })
        c.onQuery("n")
        advanceTimeBy(1_000); runCurrent()
        assertEquals("idle", LoadStatus.Idle, c.state.value.status)
        assertTrue("store never read", asked.isEmpty())
    }

    @Test
    fun `typing searches once for the settled query`() = runTest {
        val asked = mutableListOf<String>()
        val c = GuideShowSearchController(backgroundScope, { asked += it; listOf(group) })
        c.onQuery("ne"); advanceTimeBy(100)
        c.onQuery("new"); advanceTimeBy(100)
        c.onQuery("news"); advanceTimeBy(1_000); runCurrent()
        assertEquals("one read for the settled query", listOf("news"), asked)
        assertEquals("loaded", LoadStatus.Loaded, c.state.value.status)
        assertEquals("the groups", listOf(group), c.state.value.groups)
    }

    @Test
    fun `a store that cannot be read is Failed and not empty and Retry asks again`() = runTest {
        var calls = 0
        val c = GuideShowSearchController(backgroundScope, { calls++; error("store unreadable") })
        c.onQuery("news"); advanceTimeBy(1_000); runCurrent()
        assertTrue("failed, not empty", c.state.value.status is LoadStatus.Failed)
        c.retry(); advanceTimeBy(1_000); runCurrent()
        assertEquals("retry asked again", 2, calls)
    }

    @Test
    fun `no airings is Empty`() = runTest {
        val c = GuideShowSearchController(backgroundScope, { emptyList() })
        c.onQuery("news"); advanceTimeBy(1_000); runCurrent()
        assertEquals("empty", LoadStatus.Empty, c.state.value.status)
    }

    @Test
    fun `a refresh keeps the shown shows until the new answer lands`() = runTest {
        val c = GuideShowSearchController(backgroundScope, { listOf(group) })
        c.onQuery("news"); advanceTimeBy(1_000); runCurrent()
        c.refresh()
        assertTrue("loading again", c.state.value.status is LoadStatus.Loading)
        assertEquals("old groups still shown", listOf(group), c.state.value.groups)
    }
}
