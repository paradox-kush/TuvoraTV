package com.nuvio.tv.data.local

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * TV-N (start-up ANR): Main waited on ProfileDataStoreFactory's global lock while another thread held it
 * across createAndCache's disk I/O. A store that is already cached must come back without touching the lock.
 */
class ProfileDataStoreFactoryLockTest {

    @Test
    fun aCachedStoreIsReturnedWhileAnotherThreadHoldsTheLock() {
        val filesDir = Files.createTempDirectory("pdsf-lock").toFile()
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.applicationContext } returns context
        val factory = ProfileDataStoreFactory(context)

        val cached = factory.get(1, "lock_probe")

        val lock = ProfileDataStoreFactory::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(factory)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            synchronized(lock) {
                held.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true; start() }
        assertTrue("the holder thread took the lock", held.await(5, TimeUnit.SECONDS))

        val reader = Executors.newSingleThreadExecutor()
        try {
            val again = try {
                reader.submit<Any> { factory.get(1, "lock_probe") }.get(2, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                throw AssertionError("get() of a cached store waited on the factory lock", e)
            }
            assertSame("the cached instance is returned", cached, again)
        } finally {
            release.countDown()
            holder.join(5_000)
            reader.shutdownNow()
            filesDir.deleteRecursively()
        }
    }
}
