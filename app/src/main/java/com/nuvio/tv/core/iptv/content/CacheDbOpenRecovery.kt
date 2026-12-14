package com.nuvio.tv.core.iptv.content

import com.posthog.PostHog
import kotlinx.coroutines.CancellationException

/**
 * TUVORA-DESKTOP-4 (TV twin of NuvioMobile/NuvioDesktop `core/db/CacheDbOpenRecovery.kt`): what to do when a
 * REBUILDABLE CACHE database fails to open or initialise.
 *
 * Desktop 1.23.1 crashed the whole app, repeatedly, on `disk I/O error` (1546, SQLITE_IOERR_TRUNCATE) inside the
 * IPTV content store's first open. TV had the same shape: [IptvContentDb]'s lazy `writableDatabase` threw out of
 * every read and write on a damaged file. Every table in that store can be rebuilt (the catalog re-ingests, the
 * guide re-fetches), so a bad file must cost a refresh, never the app. Pure: it reads only the error.
 *
 *  - The FILE is the problem (I/O error, corrupt, not a database, full, cannot open, read-only, permission):
 *    [Action.RESET_AND_RETRY] once, then [Action.FALL_BACK_TO_MEMORY] (the session works; the next launch tries the
 *    file again).
 *  - Another connection HOLDS the file (busy / locked): [Action.FALL_BACK_TO_MEMORY] without deleting it.
 *  - Anything else, above all our own SQL being wrong (SQLITE_ERROR, misuse, constraint) or a non-SQLite
 *    exception: [Action.RETHROW], so a programmer error stays a crash that gets fixed.
 */
internal object CacheDbOpenRecoveryPolicy {

    enum class Action { RESET_AND_RETRY, FALL_BACK_TO_MEMORY, RETHROW }

    // SQLite primary result codes (https://www.sqlite.org/rescode.html). Extended codes carry the primary in the low byte.
    const val SQLITE_PERM = 3
    const val SQLITE_BUSY = 5
    const val SQLITE_LOCKED = 6
    const val SQLITE_READONLY = 8
    const val SQLITE_IOERR = 10
    const val SQLITE_CORRUPT = 11
    const val SQLITE_FULL = 13
    const val SQLITE_CANTOPEN = 14
    const val SQLITE_PROTOCOL = 15
    const val SQLITE_NOLFS = 22
    const val SQLITE_NOTADB = 26

    /** Reported when the code could not be read from the error (closed vocabulary: a number, never text). */
    const val UNKNOWN_CODE = -1

    private val FILE_FAILURES = setOf(
        SQLITE_PERM, SQLITE_READONLY, SQLITE_IOERR, SQLITE_CORRUPT, SQLITE_FULL, SQLITE_CANTOPEN,
        SQLITE_PROTOCOL, SQLITE_NOLFS, SQLITE_NOTADB,
    )
    private val CONTENTION = setOf(SQLITE_BUSY, SQLITE_LOCKED)

    /** androidx.sqlite bundled driver: "Error code: 1546, message: disk I/O error". */
    private val BUNDLED_CODE = Regex("""Error code:\s*(\d+)""")

    /** Android framework SQLite: "disk I/O error (code 1546 SQLITE_IOERR_TRUNCATE)". */
    private val FRAMEWORK_CODE = Regex("""\(code\s+(\d+)""")

    /** sqlite3_errstr() texts, for an error that carries no number. */
    private val MESSAGE_CODES = listOf(
        "disk i/o error" to SQLITE_IOERR,
        "database disk image is malformed" to SQLITE_CORRUPT,
        "file is not a database" to SQLITE_NOTADB,
        "database or disk is full" to SQLITE_FULL,
        "unable to open database file" to SQLITE_CANTOPEN,
        "attempt to write a readonly database" to SQLITE_READONLY,
        "access permission denied" to SQLITE_PERM,
        "database is locked" to SQLITE_BUSY,
        "database table is locked" to SQLITE_LOCKED,
    )

    /** Framework exception classes (android.database.sqlite), by simple name so the policy stays pure JVM. */
    private val CLASS_CODES = mapOf(
        "SQLiteDiskIOException" to SQLITE_IOERR,
        "SQLiteDatabaseCorruptException" to SQLITE_CORRUPT,
        "SQLiteFullException" to SQLITE_FULL,
        "SQLiteCantOpenDatabaseException" to SQLITE_CANTOPEN,
        "SQLiteReadOnlyDatabaseException" to SQLITE_READONLY,
        "SQLiteAccessPermException" to SQLITE_PERM,
        "SQLiteDatabaseLockedException" to SQLITE_BUSY,
        "SQLiteTableLockedException" to SQLITE_LOCKED,
    )

    /** The SQLite result code the error (or one of its causes) names; null when nothing in it is SQLite's. */
    fun resultCode(error: Throwable): Int? {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 4) {
            codeOf(current)?.let { return it }
            current = current.cause
            depth++
        }
        return null
    }

    private fun codeOf(error: Throwable): Int? {
        val message = error.message.orEmpty()
        (BUNDLED_CODE.find(message) ?: FRAMEWORK_CODE.find(message))?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        CLASS_CODES[error.javaClass.simpleName]?.let { return it }
        val lower = message.lowercase()
        return MESSAGE_CODES.firstOrNull { (text, _) -> text in lower }?.second
    }

    /** [resetAttempted] = the file was already deleted and re-opened once in this open. */
    fun decide(error: Throwable, resetAttempted: Boolean): Action {
        if (error is CancellationException) return Action.RETHROW
        val primary = resultCode(error)?.and(0xFF) ?: return Action.RETHROW
        return when (primary) {
            in FILE_FAILURES -> if (resetAttempted) Action.FALL_BACK_TO_MEMORY else Action.RESET_AND_RETRY
            in CONTENTION -> Action.FALL_BACK_TO_MEMORY
            else -> Action.RETHROW
        }
    }
}

/** The closed vocabulary `db_open_recovered` reports. */
internal enum class CacheDbOpenOutcome(val wire: String) {
    RESET_OK("reset_ok"),
    MEMORY_FALLBACK("memory_fallback"),
}

/**
 * Opens a rebuildable-cache database recovering per [CacheDbOpenRecoveryPolicy] instead of throwing. [openFile] and
 * [openInMemory] open AND initialise, closing what they opened if initialising fails. A programmer error, or an
 * in-memory open that fails too, still throws.
 */
internal fun <C> openCacheDbRecovering(
    openFile: () -> C,
    deleteFiles: () -> Unit,
    openInMemory: () -> C,
    report: (CacheDbOpenOutcome, Int) -> Unit,
): C {
    val firstError = try {
        return openFile()
    } catch (t: Throwable) {
        t
    }
    val code = CacheDbOpenRecoveryPolicy.resultCode(firstError) ?: CacheDbOpenRecoveryPolicy.UNKNOWN_CODE
    var action = CacheDbOpenRecoveryPolicy.decide(firstError, resetAttempted = false)
    if (action == CacheDbOpenRecoveryPolicy.Action.RESET_AND_RETRY) {
        val retryError = try {
            runCatching(deleteFiles)
            val fresh = openFile()
            runCatching { report(CacheDbOpenOutcome.RESET_OK, code) }
            return fresh
        } catch (t: Throwable) {
            t
        }
        action = CacheDbOpenRecoveryPolicy.decide(retryError, resetAttempted = true)
        if (action == CacheDbOpenRecoveryPolicy.Action.RETHROW) throw retryError
    }
    if (action == CacheDbOpenRecoveryPolicy.Action.FALL_BACK_TO_MEMORY) {
        val memory = openInMemory()
        runCatching { report(CacheDbOpenOutcome.MEMORY_FALLBACK, code) }
        return memory
    }
    throw firstError
}

/**
 * `db_open_recovered`: store name, outcome (reset_ok | memory_fallback) and the SQLite result code only, never a
 * path or a message. TV's analytics path is PostHog directly (see BoundedLoad / EpgTelemetry).
 */
internal fun reportCacheDbOpenRecovered(store: String, outcome: CacheDbOpenOutcome, sqliteCode: Int) {
    runCatching {
        PostHog.capture(
            event = "db_open_recovered",
            properties = mapOf("store" to store, "outcome" to outcome.wire, "sqlite_code" to sqliteCode),
        )
    }
}
