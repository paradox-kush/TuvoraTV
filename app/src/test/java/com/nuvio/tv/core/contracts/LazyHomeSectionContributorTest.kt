package com.nuvio.tv.core.contracts

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B322: the Home calendar row registered on Main at first UI, but registering it built CalendarRefresher's graph there
 * (the same DoubleCheck-lock ANR as STARTUP_SYNC). The stand-in registers without building anything on the caller.
 */
class LazyHomeSectionContributorTest {

    private val row = ContributedRowDeclaration("k", "Coming up", "")

    private class Fake(val declared: List<ContributedRowDeclaration>) : HomeSectionContributor {
        val changeEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        override val name = "fake"
        override suspend fun sections(forceRefresh: Boolean): List<ContributedHomeRow> =
            listOf(ContributedHomeRow("k", "src", "l", "t", "", "series", emptyList(), false))
        override fun ownsSource(sourceKey: String) = sourceKey == "src"
        override suspend fun loadSourcePage(sourceKey: String, listId: String, skip: Int?) = ContributedPage(emptyList(), null)
        override fun declaredRows() = declared
        override val changes: Flow<Unit> get() = changeEvents
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun `registering builds nothing on the calling thread`() = runBlocking {
        val caller = Thread.currentThread()
        var builtOn: Thread? = null
        val lazy = LazyHomeSectionContributor("calendar", scope()) { builtOn = Thread.currentThread(); Fake(listOf(row)) }
        assertEquals("calendar", lazy.name)
        assertEquals(1, withTimeout(5_000) { lazy.sections(false) }.size)
        assertNotEquals("built off the caller", caller, builtOn)
    }

    @Test
    fun `declares nothing until built, then the real rows`() = runBlocking {
        val gate = CountDownLatch(1)
        val lazy = LazyHomeSectionContributor("calendar", scope()) { gate.await(5, TimeUnit.SECONDS); Fake(listOf(row)) }
        assertEquals(emptyList<ContributedRowDeclaration>(), lazy.declaredRows())
        assertFalse("owns nothing yet", lazy.ownsSource("src"))
        gate.countDown()
        withTimeout(5_000) { lazy.sections(false) }
        assertEquals(listOf(row), lazy.declaredRows())
        assertTrue(lazy.ownsSource("src"))
    }

    @Test
    fun `changes announce the late arrival once, then forward the real changes`() = runBlocking {
        val gate = CountDownLatch(1)
        val fake = Fake(listOf(row))
        val lazy = LazyHomeSectionContributor("calendar", scope()) { gate.await(5, TimeUnit.SECONDS); fake }
        val got = mutableListOf<Unit>()
        val job = launch(Dispatchers.Default) { lazy.changes.take(2).toList(got) }
        Thread.sleep(300) // Home is already collecting when the build lands
        gate.countDown()
        withTimeout(5_000) { while (fake.changeEvents.subscriptionCount.value == 0) yield() }
        fake.changeEvents.emit(Unit)
        withTimeout(5_000) { job.join() }
        assertEquals("ready signal + one real change", 2, got.size)
    }

    @Test
    fun `a contributor that fails to build contributes nothing`() = runBlocking {
        val lazy = LazyHomeSectionContributor("calendar", scope()) { error("boom") }
        assertEquals(emptyList<ContributedHomeRow>(), withTimeout(5_000) { lazy.sections(true) })
        assertEquals(emptyList<ContributedRowDeclaration>(), lazy.declaredRows())
    }
}
