package com.nuvio.tv.core.iptv.content

import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * TUVORA-DESKTOP-4 (Desktop 1.23.1, fatal): `disk I/O error` (1546, SQLITE_IOERR_TRUNCATE) in the content store's first
 * open crashed the app. On TV the lazy `writableDatabase` threw the same way out of every read and write. The open now
 * resets the file once, or runs the session in memory; only our own SQL being wrong still throws. Before the fix the
 * first two cases threw out of `builtAt`.
 *
 * Real (Robolectric) SQLite; the refusing disk is simulated by [IptvContentDb]'s `fileOpenFault` seam.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class IptvContentDbOpenRecoveryTest {

    private val app = RuntimeEnvironment.getApplication()
    private val pid = "m3u:http://host/get.php"
    private val reports = mutableListOf<Pair<CacheDbOpenOutcome, Int>>()

    private fun ioError() = SQLiteDiskIOException("disk I/O error (code 1546 SQLITE_IOERR_TRUNCATE)")

    private fun store(name: String, fault: ((Int) -> Unit)?) = IptvContentDb(
        app, name,
        fileOpenFault = fault,
        reportOpenRecovery = { outcome, code -> reports += outcome to code },
    )

    private suspend fun ingestOne(db: IptvContentDb) {
        db.ingest(pid) { w -> w.addChannel(ContentChannel(1, "Ch 1", null, null, "NEWS", "http://h/1.ts")) }
    }

    @Test
    fun `a disk I-O error on open deletes the damaged file and the store works`() = runTest {
        val name = "iptv_content_recovery_reset.db"
        // A catalog already on disk: after the reset it must be gone (the file really was deleted).
        ingestOne(store(name, fault = null))
        reports.clear()

        val db = store(name, fault = { attempt -> if (attempt == 0) throw ioError() })
        assertNull("a reset cache reads as never ingested, so the catalog re-ingests", db.builtAt(pid))
        assertEquals("one closed-vocabulary report", listOf(CacheDbOpenOutcome.RESET_OK to 1546), reports)

        ingestOne(db)
        assertNotNull("the fresh file takes the re-ingest", db.builtAt(pid))
    }

    @Test
    fun `a disk that keeps refusing runs the session in memory`() = runTest {
        val db = store("iptv_content_recovery_memory.db", fault = { throw ioError() })
        assertNull("no crash: an empty in-memory cache", db.builtAt(pid))
        assertEquals("reported as the memory fallback", listOf(CacheDbOpenOutcome.MEMORY_FALLBACK to 1546), reports)

        ingestOne(db)
        assertNotNull("the session still ingests and browses", db.builtAt(pid))
        assertEquals("and reads back", listOf("Ch 1"), db.channelsFor(pid, null).map { it.name })
    }

    @Test
    fun `our own broken SQL still throws`() = runTest {
        val db = store("iptv_content_recovery_bug.db", fault = { throw SQLiteException("near \"CREAT\": syntax error (code 1 SQLITE_ERROR)") })
        try {
            db.builtAt(pid)
            fail("a programmer error must not be hidden behind an empty cache")
        } catch (e: SQLiteException) {
            assertTrue("the original error", e.message.orEmpty().contains("syntax error"))
        }
        assertTrue("not reported as a recovery", reports.isEmpty())
    }
}
