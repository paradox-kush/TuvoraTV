package com.nuvio.tv.core.iptv.overlay

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import io.github.jan.supabase.postgrest.Postgrest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * B302 (TV): [IptvOverlayDb] is synchronous framework SQLite, so [IptvOverlayRepository.pullForProfile] —
 * a suspend entry point reached from the Realtime participant and the guide, not guaranteed off Main —
 * must hop to the IO dispatcher before touching the DB. The caller here stands in for Main; the injected
 * dispatcher is a named single thread, so the test sees exactly which thread ran the SQL.
 * JUnit order: message, expected, actual.
 */
class IptvOverlayRepositoryThreadingTest {

    private val ioThreadName = "overlay-io-test"
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, ioThreadName) }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun `pullForProfile runs its db work on the injected io dispatcher not the calling thread`() {
        val seen = CopyOnWriteArrayList<String>()
        val db = mockk<IptvOverlayDb>()
        every { db.getCursor(any()) } answers { seen.add(Thread.currentThread().name); 0L }
        val auth = mockk<AuthManager>()
        every { auth.canSync } returns true
        // A non-relaxed Postgrest throws on first use: the pull ends right after the cursor read, which is all we assert on.
        val repo = IptvOverlayRepository(db, mockk<Postgrest>().let { pg -> dagger.Lazy { pg } }, mockk<ProfileManager>(relaxed = true), auth)
        repo.ioDispatcher = executor.asCoroutineDispatcher()

        val callerThread = Thread.currentThread().name
        runBlocking { runCatching { repo.pullForProfile(1) } }

        assertEquals("the cursor read happened exactly once", 1, seen.size)
        assertFalse("the db read must not run on the calling (Main-like) thread", seen.single().substringBefore(" @coroutine") == callerThread.substringBefore(" @coroutine"))
        assertTrue("the db read must run on the injected io dispatcher, ran on ${seen.single()}", seen.single().substringBefore(" @coroutine") == ioThreadName)
    }
}
