package com.nuvio.tv.core.iptv.match

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F60: the provider's `added` stamp is stored with each catalog row, back-filled onto rows indexed before the app
 * read it (without re-indexing them), and read back newest-first for the hub's Recently-added row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class XtreamMatchIndexAddedStampTest {

    private val index = XtreamMatchIndex(RuntimeEnvironment.getApplication())

    private fun row(sid: Int, added: Long? = null, adult: Boolean = false) =
        IndexedItem(sid = sid, name = "Movie $sid", year = 2020, tmdb = null, ext = "mp4", categoryId = "1", addedAtMs = added, adult = adult)

    @Test
    fun `a rebuild stores stamps and reads them newest first`() = runTest {
        index.rebuild("p-rebuild", MatchKind.MOVIE, listOf(row(1, 1_000), row(2, 3_000), row(3, null), row(4, 2_000, adult = true)))
        val rows = index.addedBetween("p-rebuild", MatchKind.MOVIE, 0, 10_000, 10)
        assertEquals(listOf(2, 4, 1), rows.map { it.sid })
        assertTrue(rows.first { it.sid == 4 }.adult)
        assertEquals(2, index.addedCountBetween("p-rebuild", MatchKind.MOVIE, 1_500, 10_000))
    }

    @Test
    fun `a sync backfills stamps onto unchanged rows without re-indexing them`() = runTest {
        index.rebuild("p-sync", MatchKind.MOVIE, (1..10).map { row(it) })
        val stats = index.sync("p-sync", MatchKind.MOVIE, (1..10).map { row(it, added = it * 100L) })
        assertEquals(0, stats.changed)
        assertEquals(10, index.addedCountBetween("p-sync", MatchKind.MOVIE, 0, 10_000))
        assertEquals(10, index.addedBetween("p-sync", MatchKind.MOVIE, 0, 10_000, 1).single().sid)
    }

    @Test
    fun `a streamed sync backfills stamps too`() = runTest {
        index.rebuild("p-stream", MatchKind.SERIES, (1..3).map { row(it) })
        val session = index.beginSync("p-stream", MatchKind.SERIES)
        (1..3).forEach { session.accept(row(it, added = 5_000L + it)) }
        assertEquals(0, session.finish().changed)
        assertEquals(listOf(3, 2, 1), index.addedBetween("p-stream", MatchKind.SERIES, 0, 10_000, 10).map { it.sid })
    }

    @Test
    fun `a v7 store gains the columns in place and keeps its rows`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val path = app.getDatabasePath("xtream_match.db")
        app.deleteDatabase("xtream_match.db")
        path.parentFile?.mkdirs()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE items(provider TEXT NOT NULL, kind TEXT NOT NULL, sid INTEGER NOT NULL, name TEXT NOT NULL, year INTEGER, tmdb INTEGER, ext TEXT, poster TEXT, category_id TEXT, epg_id TEXT, tv_archive INTEGER NOT NULL DEFAULT 0, pos INTEGER NOT NULL DEFAULT 0, entity_id TEXT, PRIMARY KEY(provider, kind, sid)) WITHOUT ROWID")
            db.execSQL("CREATE TABLE idx_meta(provider TEXT NOT NULL, kind TEXT NOT NULL, built_at INTEGER NOT NULL, item_count INTEGER NOT NULL, last_added_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(provider, kind)) WITHOUT ROWID")
            db.execSQL("CREATE TABLE tmdb_map(provider TEXT NOT NULL, kind TEXT NOT NULL, tmdb INTEGER NOT NULL, sid INTEGER, matched_name TEXT, updated_at INTEGER NOT NULL, synced INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(provider, kind, tmdb)) WITHOUT ROWID")
            db.execSQL("INSERT INTO items(provider, kind, sid, name) VALUES('p-v7', 'movie', 1, 'Kept')")
            db.version = 7
        }
        val upgraded = XtreamMatchIndex(app)
        assertEquals("Kept", upgraded.item("p-v7", MatchKind.MOVIE, 1)?.name)
        assertEquals(0, upgraded.addedCountBetween("p-v7", MatchKind.MOVIE, 0, Long.MAX_VALUE))
    }

    @Test
    fun `items by sid keep the requested order`() = runTest {
        index.rebuild("p-bysid", MatchKind.MOVIE, (1..5).map { row(it) })
        assertEquals(listOf(4, 1, 3), index.itemsBySid("p-bysid", MatchKind.MOVIE, listOf(4, 99, 1, 3)).map { it.sid })
    }
}
