package com.nuvio.tv.core.iptv.content

import com.nuvio.tv.core.iptv.content.CacheDbOpenRecoveryPolicy.Action
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * TUVORA-DESKTOP-4 (TV twin of NuvioMobile/NuvioDesktop CacheDbOpenRecoveryTest): a rebuildable cache database that
 * will not open is reset, then moved to memory, and only a programmer error still throws. Pure JVM, JUnit argument
 * order (message, expected, actual).
 */
class CacheDbOpenRecoveryPolicyTest {

    /** A driver error with the texts the SQLite drivers really produce. */
    private class DriverFailure(message: String) : RuntimeException(message)

    /** Named like the framework class; its message carries no code, so only the class name can be read. */
    private class SQLiteDiskIOException : RuntimeException("boom")

    private fun framework(code: Int, name: String, text: String) = DriverFailure("$text (code $code $name)")

    @Test
    fun `the Sentry disk I-O error resets the file first`() {
        val error = framework(1546, "SQLITE_IOERR_TRUNCATE", "disk I/O error")
        assertEquals("extended code read from the framework message", 1546, CacheDbOpenRecoveryPolicy.resultCode(error))
        assertEquals("first failure", Action.RESET_AND_RETRY, CacheDbOpenRecoveryPolicy.decide(error, resetAttempted = false))
        assertEquals("after the reset", Action.FALL_BACK_TO_MEMORY, CacheDbOpenRecoveryPolicy.decide(error, resetAttempted = true))
    }

    @Test
    fun `every file-level failure is reset then moved to memory`() {
        val fileFailures = listOf(
            DriverFailure("Error code: 1546, message: disk I/O error"), // the bundled-driver shape Desktop sent
            framework(11, "SQLITE_CORRUPT", "database disk image is malformed"),
            framework(26, "SQLITE_NOTADB", "file is not a database"),
            framework(13, "SQLITE_FULL", "database or disk is full"),
            framework(14, "SQLITE_CANTOPEN", "unable to open database file"),
            framework(8, "SQLITE_READONLY", "attempt to write a readonly database"),
            framework(3, "SQLITE_PERM", "access permission denied"),
            DriverFailure("disk I/O error"), // text only, no number
        )
        for (error in fileFailures) {
            assertEquals(error.message, Action.RESET_AND_RETRY, CacheDbOpenRecoveryPolicy.decide(error, resetAttempted = false))
            assertEquals(error.message, Action.FALL_BACK_TO_MEMORY, CacheDbOpenRecoveryPolicy.decide(error, resetAttempted = true))
        }
    }

    @Test
    fun `a framework exception class is read when the message has no code`() {
        assertEquals("class name", CacheDbOpenRecoveryPolicy.SQLITE_IOERR, CacheDbOpenRecoveryPolicy.resultCode(SQLiteDiskIOException()))
        val wrapped = IllegalStateException("store failed", framework(1546, "SQLITE_IOERR_TRUNCATE", "disk I/O error"))
        assertEquals("read from the cause", Action.RESET_AND_RETRY, CacheDbOpenRecoveryPolicy.decide(wrapped, resetAttempted = false))
    }

    @Test
    fun `a file another connection holds is never deleted`() {
        assertEquals("busy", Action.FALL_BACK_TO_MEMORY, CacheDbOpenRecoveryPolicy.decide(framework(5, "SQLITE_BUSY", "database is locked"), resetAttempted = false))
        assertEquals("locked", Action.FALL_BACK_TO_MEMORY, CacheDbOpenRecoveryPolicy.decide(framework(6, "SQLITE_LOCKED", "database table is locked"), resetAttempted = false))
    }

    @Test
    fun `a programmer error still throws`() {
        val ownSql = listOf(
            framework(1, "SQLITE_ERROR", "near \"CREAT\": syntax error"),
            framework(1, "SQLITE_ERROR", "no such table: channelz"),
            framework(21, "SQLITE_MISUSE", "bad parameter or other API misuse"),
            framework(1555, "SQLITE_CONSTRAINT_PRIMARYKEY", "UNIQUE constraint failed"),
            IllegalStateException("not SQLite"),
            CancellationException("left"),
        )
        for (error in ownSql) {
            assertEquals(error.message, Action.RETHROW, CacheDbOpenRecoveryPolicy.decide(error, resetAttempted = false))
        }
        assertNull("no code in a non-SQLite error", CacheDbOpenRecoveryPolicy.resultCode(IllegalStateException("not SQLite")))
    }

    // --- the opener -------------------------------------------------------------------------------

    private val events = mutableListOf<String>()
    private val reports = mutableListOf<Pair<CacheDbOpenOutcome, Int>>()

    private fun open(vararg fileOpens: () -> String): String {
        val queue = fileOpens.toMutableList()
        return openCacheDbRecovering(
            openFile = { events += "open"; queue.removeAt(0)() },
            deleteFiles = { events += "delete" },
            openInMemory = { events += "memory"; "memory" },
            report = { outcome, code -> reports += outcome to code },
        )
    }

    private val ioError = { throw framework(1546, "SQLITE_IOERR_TRUNCATE", "disk I/O error") }

    @Test
    fun `a healthy file opens with no reset and no report`() {
        assertEquals("the file", "file", open({ "file" }))
        assertEquals("one open", listOf("open"), events)
        assertTrue("nothing reported", reports.isEmpty())
    }

    @Test
    fun `an I-O error resets once and reports reset_ok`() {
        assertEquals("the fresh file", "fresh", open(ioError, { "fresh" }))
        assertEquals("open then reset then reopen", listOf("open", "delete", "open"), events)
        assertEquals("one report with the code", listOf(CacheDbOpenOutcome.RESET_OK to 1546), reports)
    }

    @Test
    fun `a file still broken after the reset falls back to memory`() {
        assertEquals("in memory", "memory", open(ioError, ioError))
        assertEquals("one reset only", listOf("open", "delete", "open", "memory"), events)
        assertEquals("one report", listOf(CacheDbOpenOutcome.MEMORY_FALLBACK to 1546), reports)
    }

    @Test
    fun `a busy file goes to memory without deleting`() {
        assertEquals("in memory", "memory", open({ throw framework(5, "SQLITE_BUSY", "database is locked") }))
        assertEquals("no delete", listOf("open", "memory"), events)
        assertEquals("reported", listOf(CacheDbOpenOutcome.MEMORY_FALLBACK to 5), reports)
    }

    @Test
    fun `our own SQL error is rethrown with no reset`() {
        val syntax = framework(1, "SQLITE_ERROR", "near \"CREAT\": syntax error")
        try {
            open({ throw syntax })
            fail("a programmer error must throw")
        } catch (t: DriverFailure) {
            assertSame("the original error", syntax, t)
        }
        assertEquals("no delete and no memory fallback", listOf("open"), events)
        assertTrue("not reported as a recovery", reports.isEmpty())
    }
}
