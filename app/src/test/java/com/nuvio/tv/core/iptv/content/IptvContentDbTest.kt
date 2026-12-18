package com.nuvio.tv.core.iptv.content

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Round-trips the M3U content DB: ingest a small sample into real (Robolectric) SQLite, then query
 * it back through every read path. Mirrors XtreamMatchIndex's test approach.
 *
 * @Config: Robolectric supplies a real framework SQLiteOpenHelper; application = plain Application
 * (the @HiltAndroidApp app can't boot here); sdk 35 (SDK 36 sandbox needs Java 21, repo is 17);
 * ConscryptMode OFF (avoid the conscrypt classpath race — no TLS here).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class IptvContentDbTest {

    private val db = IptvContentDb(RuntimeEnvironment.getApplication())
    private val pid = "m3u:http://host/get.php"

    private suspend fun ingestSample() {
        db.ingest(pid) { w ->
            // live: two channels across two categories
            w.addChannel(ContentChannel(1, "BBC One HD", "http://img/bbc.png", "bbc.uk", "UK NEWS", "http://h/live/u/p/1.ts"))
            w.addChannel(ContentChannel(2, "CNN", null, null, "US NEWS", "http://h/live/u/p/2.ts"))
            // vod: two movies, one category
            w.addVod(ContentVod(3, "Alien Romulus (2024)", "http://img/a.jpg", "MOVIES", "http://h/movie/u/p/3.mp4", "mp4"))
            w.addVod(ContentVod(4, "The Accountant (2025)", null, "MOVIES", "http://h/movie/u/p/4.mkv", "mkv"))
            // series: two episodes of one show grouped under a header (created on first sight)
            val tour = ContentSeries(7, "The Grand Tour", null, "SERIES")
            w.addEpisode(tour, ContentEpisode(7, "a1", 1, 1, "The Grand Tour S01E01", null, "http://h/series/u/p/10.mp4", "mp4"))
            w.addEpisode(tour, ContentEpisode(7, "a2", 1, 2, "The Grand Tour S01E02", null, "http://h/series/u/p/11.mp4", "mp4"))
        }
    }

    @Test
    fun `ingest then query back channels vod series and categories`() = runTest {
        ingestSample()

        assertNotNull("meta row written last -> built", db.builtAt(pid))

        val channels = db.channelsFor(pid, null)
        assertEquals(2, channels.size)
        val bbc = channels.first { it.sid == 1 }
        assertEquals("BBC One HD", bbc.name)
        assertEquals("http://h/live/u/p/1.ts", bbc.url)
        assertEquals("bbc.uk", bbc.tvgId)

        // category filter narrows the list
        assertEquals(listOf("BBC One HD"), db.channelsFor(pid, "UK NEWS").map { it.name })

        val vod = db.vodFor(pid, "MOVIES")
        assertEquals(2, vod.size)
        assertEquals("mkv", vod.first { it.sid == 4 }.ext)

        // series header grouped from its two episodes
        val series = db.seriesFor(pid, null)
        assertEquals(1, series.size)
        assertEquals("The Grand Tour", series[0].name)

        val episodes = db.episodesFor(pid, series[0].sid)
        assertEquals(2, episodes.size)
        assertEquals(listOf(1, 2), episodes.map { it.episodeNum })   // ordered by season, episode
        assertEquals("http://h/series/u/p/10.mp4", episodes[0].url)

        // categories per type
        assertEquals(setOf("UK NEWS", "US NEWS"), db.categoriesFor(pid, IptvContentDb.TYPE_LIVE).map { it.id }.toSet())
        assertEquals(listOf("MOVIES"), db.categoriesFor(pid, IptvContentDb.TYPE_VOD).map { it.id })
        assertEquals(listOf("SERIES"), db.categoriesFor(pid, IptvContentDb.TYPE_SERIES).map { it.id })
    }

    @Test
    fun `search matches by substring within each type`() = runTest {
        ingestSample()
        assertEquals(listOf("CNN"), db.searchChannels(pid, "cn", 10).map { it.name })
        assertEquals(listOf("Alien Romulus (2024)"), db.searchVod(pid, "alien", 10).map { it.name })
        assertEquals(listOf("The Grand Tour"), db.searchSeries(pid, "grand", 10).map { it.name })
    }

    @Test
    fun `channel and vod url lookups back the deep-link rebuild path`() = runTest {
        ingestSample()
        assertEquals("http://h/live/u/p/2.ts", db.channelUrl(pid, 2))
        assertEquals("http://h/movie/u/p/3.mp4", db.vodUrl(pid, 3))
        assertNull(db.channelUrl(pid, 999))
    }

    @Test
    fun `re-ingest replaces the previous catalog`() = runTest {
        ingestSample()
        assertEquals(2, db.channelsFor(pid, null).size)
        // second ingest with a single channel: old rows are cleared first
        db.ingest(pid) { w -> w.addChannel(ContentChannel(1, "Only One", null, null, "G", "http://h/live/u/p/1.ts")) }
        assertEquals(1, db.channelsFor(pid, null).size)
        assertEquals("Only One", db.channelsFor(pid, null)[0].name)
        assertTrue(db.vodFor(pid, null).isEmpty())
    }

    @Test
    fun `playlists are isolated by id`() = runTest {
        ingestSample()
        val other = "m3u:http://other/get.php"
        db.ingest(other) { w -> w.addChannel(ContentChannel(1, "Other Channel", null, null, "X", "http://o/live/1.ts")) }
        // each playlist sees only its own rows
        assertEquals(2, db.channelsFor(pid, null).size)
        assertEquals(1, db.channelsFor(other, null).size)
        assertEquals("Other Channel", db.channelsFor(other, null)[0].name)
    }

    // --- EPG (XMLTV) --------------------------------------------------------

    @Test
    fun `ingest captures the url-tvg header and channel tvg-ids`() = runTest {
        db.ingest(pid) { w ->
            w.setTvgUrl("http://epg.example/xmltv.xml.gz")
            w.addChannel(ContentChannel(1, "BBC", null, "BBC.uk", "UK", "http://h/live/1.ts"))
            w.addChannel(ContentChannel(2, "No EPG id", null, null, "UK", "http://h/live/2.ts"))
            w.addChannel(ContentChannel(3, "CNN", null, "cnn.us ", "US", "http://h/live/3.ts"))
        }
        assertEquals("http://epg.example/xmltv.xml.gz", db.tvgUrl(pid))
        // tvg-ids are normalized (trim + lowercase); the null one is excluded.
        assertEquals(setOf("bbc.uk", "cnn.us"), db.channelTvgIds(pid))
        // fresh ingest leaves EPG unbuilt (so it refetches)
        assertNull(db.epgBuiltAt(pid))
    }

    @Test
    fun `replaceEpg stores programmes and stamps epg_built_at last`() = runTest {
        ingestSample()
        db.replaceEpg(pid, builtAtMs = 5_000L) { w ->
            w.add(EpgProgramme("bbc.uk", 1_000L, 2_000L, "Show A", "desc"))
            w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "Show B", null))
        }
        assertEquals(5_000L, db.epgBuiltAt(pid))
    }

    @Test
    fun `replaceEpg stamps freshness for a playlist with no catalog ingest row`() = runTest {
        // Regression (B10, 2026-09-27): an Xtream lineup lives in XtreamMatchIndex, so its playlist has
        // no ingest_meta row. The stamp was an UPDATE of that row, matched nothing, and the playlist read
        // as "never built" forever — every guide entry re-downloaded the whole xmltv.php.
        val xtream = "xtream-acc"
        db.replaceEpg(xtream, builtAtMs = 5_000L) { w -> w.add(EpgProgramme("bbc.uk", 1L, 2L, "P", null)) }
        assertEquals("xtream playlist guide must be stamped", 5_000L, db.epgBuiltAt(xtream))
        assertNull("stamping the guide must not fake a catalog build", db.builtAt(xtream))
    }

    @Test
    fun `a guide swap with programmes bumps the guide generation and an empty one does not`() = runTest {
        ingestSample()
        val before = db.epgGeneration.value
        db.replaceEpg(pid, builtAtMs = 5_000L) { w -> w.add(EpgProgramme("bbc.uk", 1L, 2L, "P", null)) }
        assertEquals("recording rules re-evaluate after a guide landed", before + 1, db.epgGeneration.value)
        db.replaceEpg(pid, builtAtMs = 6_000L) { }
        assertEquals("an empty guide keeps the old rows: nothing to re-evaluate", before + 1, db.epgGeneration.value)
        runCatching { db.replaceEpg(pid, builtAtMs = 7_000L) { w -> w.add(EpgProgramme("bbc.uk", 3L, 4L, "Q", null)); error("killed") } }
        assertEquals("a failed fill never swapped", before + 1, db.epgGeneration.value)
    }

    @Test
    fun `clearing a playlist resets its guide freshness`() = runTest {
        ingestSample()
        db.replaceEpg(pid, builtAtMs = 5_000L) { w -> w.add(EpgProgramme("bbc.uk", 1L, 2L, "P", null)) }
        db.clear(pid)
        assertNull(db.epgBuiltAt(pid))
    }

    @Test
    fun `epgNowNext returns the current programme plus the next`() = runTest {
        ingestSample()
        db.replaceEpg(pid, builtAtMs = 0L) { w ->
            w.add(EpgProgramme("bbc.uk", 1_000L, 2_000L, "Past", null))       // already ended
            w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "Now", "current"))   // spans nowMs=2500
            w.add(EpgProgramme("bbc.uk", 3_000L, 4_000L, "Next", null))
            w.add(EpgProgramme("bbc.uk", 4_000L, 5_000L, "Later", null))
        }
        val nowNext = db.epgNowNext(pid, "bbc.uk", nowMs = 2_500L)
        assertEquals(listOf("Now", "Next"), nowNext.map { it.title })
        assertEquals("current", nowNext[0].desc)
    }

    @Test
    fun `epgNowNext during a gap returns the upcoming programme first`() = runTest {
        ingestSample()
        db.replaceEpg(pid, builtAtMs = 0L) { w ->
            w.add(EpgProgramme("bbc.uk", 1_000L, 2_000L, "Earlier", null))
            w.add(EpgProgramme("bbc.uk", 5_000L, 6_000L, "Upcoming", null))
        }
        // nowMs=3000 falls in a schedule gap -> the next upcoming programme leads.
        val nowNext = db.epgNowNext(pid, "bbc.uk", nowMs = 3_000L)
        assertEquals(listOf("Upcoming"), nowNext.map { it.title })
    }

    @Test
    fun `epgNowNext empty for a channel with no EPG`() = runTest {
        ingestSample()
        assertTrue(db.epgNowNext(pid, "unknown.channel", nowMs = 1_000L).isEmpty())
    }

    @Test
    fun `catalog re-ingest keeps old programmes but marks EPG stale`() = runTest {
        ingestSample()
        db.replaceEpg(pid, builtAtMs = 9_000L) { w -> w.add(EpgProgramme("bbc.uk", 1L, 2L, "P", null)) }
        assertEquals(9_000L, db.epgBuiltAt(pid))
        // A fresh catalog ingest resets epg_built_at (finish writes NULL) so the EPG refetches,
        // but the programmes rows survive until that refetch replaces them (no now/next gap).
        db.ingest(pid) { w -> w.addChannel(ContentChannel(1, "BBC", null, "bbc.uk", "UK", "http://h/live/1.ts")) }
        assertNull(db.epgBuiltAt(pid))
        assertEquals(listOf("P"), db.epgNowNext(pid, "bbc.uk", nowMs = 1L).map { it.title })
    }

    // --- EPG generation swap: a failed/cancelled/empty refresh must not blank the guide ---

    @Test
    fun `a refresh that fails mid-fill keeps the previously stored EPG generation`() = runTest {
        ingestSample()
        // A prior, COMPLETE generation is being served.
        db.replaceEpg(pid, builtAtMs = 1_000L) { w ->
            w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "Prior Now", "p"))
            w.add(EpgProgramme("bbc.uk", 3_000L, 4_000L, "Prior Next", null))
        }
        assertEquals(listOf("Prior Now", "Prior Next"), db.epgNowNext(pid, "bbc.uk", 2_500L).map { it.title })

        // A refresh that throws mid-fill (network drop / disk error) must NOT destroy the prior guide.
        val thrown = runCatching {
            db.replaceEpg(pid, builtAtMs = 9_000L) { w ->
                w.add(EpgProgramme("bbc.uk", 10_000L, 11_000L, "Partial", null))
                throw RuntimeException("network dropped mid-parse")
            }
        }.exceptionOrNull()
        // The failure propagates (coroutine stacktrace recovery may re-wrap it, so match on message).
        assertEquals("network dropped mid-parse", thrown?.message)

        // Prior generation intact; the partial fill never became visible; the throttle wasn't advanced.
        assertEquals(listOf("Prior Now", "Prior Next"), db.epgNowNext(pid, "bbc.uk", 2_500L).map { it.title })
        assertEquals(1_000L, db.epgBuiltAt(pid))
    }

    @Test
    fun `a cancelled refresh keeps the previously stored EPG generation`() = runTest {
        ingestSample()
        db.replaceEpg(pid, builtAtMs = 1_000L) { w -> w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "Prior", null)) }
        // Cooperative cancellation surfaces as a CancellationException out of the fill block, before
        // the swap — exactly the ingest-scope-cancelled case (the 2026-08-18 mirror bug's shape).
        runCatching {
            db.replaceEpg(pid, builtAtMs = 9_000L) { w ->
                w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "New", null))
                throw kotlinx.coroutines.CancellationException("ingest scope cancelled mid-fill")
            }
        }
        assertEquals(listOf("Prior"), db.epgNowNext(pid, "bbc.uk", 2_500L).map { it.title })
    }

    @Test
    fun `a whole-guide refresh keeps the per-channel catch-up history and its fetch stamp`() = runTest {
        val xtream = "xtream-acc"
        // Xtream per-channel history (get_simple_data_table), stored under the sid: namespace (B231).
        db.refillChannelEpg(xtream, "sid:7", listOf(EpgProgramme("sid:7", 1_000L, 2_000L, "Yesterday", null, hasArchive = true)), fetchedAtMs = 500L)
        // The XMLTV ingest owns only its own channel keys.
        db.replaceEpg(xtream, builtAtMs = 9_000L) { w -> w.add(EpgProgramme("bbc.uk", 3_000L, 4_000L, "Xmltv", null)) }
        assertEquals("xmltv rows landed", listOf("Xmltv"), db.epgWindow(xtream, "bbc.uk", 0L, 10_000L).map { it.title })
        assertEquals("history rows survive the swap", listOf("Yesterday"), db.epgWindow(xtream, "sid:7", 0L, 10_000L).map { it.title })
        assertEquals("history stamp survives so no re-download", 500L, db.epgChannelFetchedAt(xtream, "sid:7"))
    }

    @Test
    fun `another playlist's whole-guide swap and prune leave this playlist's catch-up history and stamps alone`() = runTest {
        // Two Xtream panels (same code, different port) both use the sid:N namespace (B231 cross-playlist).
        val a = "http://10.0.2.2:8932|user"
        val b = "http://10.0.2.2:8933|user"
        db.refillChannelEpg(a, "sid:7", listOf(EpgProgramme("sid:7", 1_000L, 2_000L, "A yesterday", null, hasArchive = true)), fetchedAtMs = 500L)
        db.refillChannelEpg(b, "sid:7", listOf(EpgProgramme("sid:7", 1_000L, 2_000L, "B yesterday", null, hasArchive = true)), fetchedAtMs = 600L)
        db.replaceEpg(b, builtAtMs = 9_000L) { w -> w.add(EpgProgramme("bbc.uk", 3_000L, 4_000L, "B xmltv", null)) }
        db.pruneEpg(b, cutoffMs = 1_500L)
        db.resetEpgFetchStamps(b)
        assertEquals("A history rows intact", listOf("A yesterday"), db.epgWindow(a, "sid:7", 0L, 10_000L).map { it.title })
        assertEquals("A history flag intact", true, db.epgWindow(a, "sid:7", 0L, 10_000L).single().hasArchive)
        assertEquals("A stamp intact", 500L, db.epgChannelFetchedAt(a, "sid:7"))
        assertEquals("A got none of B's xmltv rows", emptyList<String>(), db.epgWindow(a, "bbc.uk", 0L, 10_000L).map { it.title })
        assertEquals("A's own guide was never built", null, db.epgBuiltAt(a))
    }

    @Test
    fun `an empty or truncated-to-nothing refresh keeps the prior generation but still throttles`() = runTest {
        ingestSample()
        db.replaceEpg(pid, builtAtMs = 1_000L) { w -> w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "Prior", null)) }
        // A bad fetch that parsed to zero programmes (HTTP 200 but truncated/garbage body).
        db.replaceEpg(pid, builtAtMs = 9_000L) { /* nothing usable parsed */ }
        // A good guide is not blanked by an empty refresh...
        assertEquals(listOf("Prior"), db.epgNowNext(pid, "bbc.uk", 2_500L).map { it.title })
        // ...but the attempt IS throttled so we don't refetch the whole guide on every browse.
        assertEquals(9_000L, db.epgBuiltAt(pid))
    }

    @Test
    fun `a successful refresh swaps the whole generation atomically leaving no old rows`() = runTest {
        ingestSample()
        db.replaceEpg(pid, builtAtMs = 1_000L) { w ->
            w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "Old Now", null))
            w.add(EpgProgramme("cnn.us", 2_000L, 3_000L, "Old CNN", null))
        }
        db.replaceEpg(pid, builtAtMs = 2_000L) { w ->
            w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "New Now", null))
        }
        // The new generation is fully visible and EVERY row of the old one is gone (including the
        // channel the new generation didn't mention) — the shadow must not leak stale rows.
        assertEquals(listOf("New Now"), db.epgNowNext(pid, "bbc.uk", 2_500L).map { it.title })
        assertTrue(db.epgNowNext(pid, "cnn.us", 2_500L).isEmpty())
        assertEquals(2_000L, db.epgBuiltAt(pid))
    }

    @Test
    fun `a fresh install with no prior generation stores the first successful refresh`() = runTest {
        ingestSample()
        // No prior replaceEpg — the shadow/swap path must still populate the very first generation.
        db.replaceEpg(pid, builtAtMs = 3_000L) { w -> w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "First", null)) }
        assertEquals(listOf("First"), db.epgNowNext(pid, "bbc.uk", 2_500L).map { it.title })
        assertEquals(3_000L, db.epgBuiltAt(pid))
    }

    // --- WP1: windowed reads, per-channel refill, prune, has_archive, channel flags ---

    @Test
    fun `epg window truncates descriptions and the full-desc getter returns the whole text`() = runTest {
        val longDesc = "x".repeat(2_000)
        db.refillChannelEpg(pid, "bbc.uk", listOf(EpgProgramme("bbc.uk", 1_000L, 2_000L, "Show", longDesc)), fetchedAtMs = 50L)

        val window = db.epgWindow(pid, "bbc.uk", fromMs = 0L, toMs = 10_000L)
        assertEquals(1, window.size)
        // The projection truncates in SQLite — the heap never sees more than 600 chars.
        assertEquals(600, window[0].desc?.length)
        // The single-programme getter still has the whole text.
        assertEquals(2_000, db.epgFullDesc(pid, "bbc.uk", 1_000L)?.length)
    }

    @Test
    fun `epg window returns only programmes overlapping the range in start order`() = runTest {
        db.refillChannelEpg(
            pid, "cnn.us",
            listOf(
                EpgProgramme("cnn.us", 1_000L, 2_000L, "Before", null),
                EpgProgramme("cnn.us", 2_000L, 3_000L, "SpansFrom", null),
                EpgProgramme("cnn.us", 3_000L, 4_000L, "Inside", null),
                EpgProgramme("cnn.us", 4_000L, 5_000L, "SpansTo", null),
                EpgProgramme("cnn.us", 5_000L, 6_000L, "After", null),
            ),
            fetchedAtMs = 50L,
        )
        val titles = db.epgWindow(pid, "cnn.us", fromMs = 2_500L, toMs = 4_500L).map { it.title }
        assertEquals(listOf("SpansFrom", "Inside", "SpansTo"), titles)
    }

    @Test
    fun `channel refill replaces only that channel and stamps its fetch time`() = runTest {
        db.replaceEpg(pid, builtAtMs = 0L) { w ->
            w.add(EpgProgramme("bbc.uk", 1_000L, 2_000L, "Old A", null))
            w.add(EpgProgramme("cnn.us", 1_000L, 2_000L, "Other channel", null))
        }

        db.refillChannelEpg(pid, "bbc.uk", listOf(EpgProgramme("bbc.uk", 2_000L, 3_000L, "New A", null)), fetchedAtMs = 777L)

        // The refilled channel shows ONLY the new batch; the sibling is untouched.
        assertEquals(listOf("New A"), db.epgWindow(pid, "bbc.uk", 0L, 10_000L).map { it.title })
        assertEquals(listOf("Other channel"), db.epgWindow(pid, "cnn.us", 0L, 10_000L).map { it.title })
        // The lazy-fetch gate: stamped for the refilled channel, absent for the other.
        assertEquals(777L, db.epgChannelFetchedAt(pid, "bbc.uk"))
        assertNull(db.epgChannelFetchedAt(pid, "cnn.us"))
    }

    @Test
    fun `an empty refill clears the channel and still stamps the gate`() = runTest {
        db.refillChannelEpg(pid, "bbc.uk", listOf(EpgProgramme("bbc.uk", 1_000L, 2_000L, "Stale", null)), fetchedAtMs = 1L)
        db.refillChannelEpg(pid, "bbc.uk", emptyList(), fetchedAtMs = 900L)
        assertTrue(db.epgWindow(pid, "bbc.uk", 0L, 10_000L).isEmpty())
        // A provider with no guide for the channel is remembered — the gate stops re-asking.
        assertEquals(900L, db.epgChannelFetchedAt(pid, "bbc.uk"))
    }

    @Test
    fun `a wholesale epg replace keeps the per-channel fetch stamps (B231)`() = runTest {
        db.refillChannelEpg(pid, "bbc.uk", emptyList(), fetchedAtMs = 5L)
        assertEquals(5L, db.epgChannelFetchedAt(pid, "bbc.uk"))
        db.replaceEpg(pid, builtAtMs = 10L) { w -> w.add(EpgProgramme("bbc.uk", 1L, 2L, "P", null)) }
        assertEquals("B231: a stamped channel owns its rows, so its stamp survives the swap", 5L, db.epgChannelFetchedAt(pid, "bbc.uk"))
    }

    @Test
    fun `prune drops programmes that ended before the cutoff`() = runTest {
        db.refillChannelEpg(
            pid, "bbc.uk",
            listOf(
                EpgProgramme("bbc.uk", 0L, 1_000L, "Long gone", null),
                EpgProgramme("bbc.uk", 1_000L, 2_000L, "Just ended", null),
                EpgProgramme("bbc.uk", 2_000L, 3_000L, "Still relevant", null),
            ),
            fetchedAtMs = 1L,
        )
        db.pruneEpg(pid, cutoffMs = 2_500L)
        assertEquals(listOf("Still relevant"), db.epgWindow(pid, "bbc.uk", 0L, 10_000L).map { it.title })
    }

    @Test
    fun `has archive round-trips through the writer and every epg read`() = runTest {
        db.replaceEpg(pid, builtAtMs = 0L) { w ->
            w.add(EpgProgramme("bbc.uk", 1_000L, 2_000L, "Replayable", null, hasArchive = true))
            w.add(EpgProgramme("bbc.uk", 2_000L, 3_000L, "Live only", null))
        }
        assertEquals(listOf(true, false), db.epgWindow(pid, "bbc.uk", 0L, 10_000L).map { it.hasArchive })
        assertEquals(listOf(true, false), db.epgNowNext(pid, "bbc.uk", nowMs = 1_500L).map { it.hasArchive })
    }

    @Test
    fun `xtream channel flags round-trip through ingest and lineup paths`() = runTest {
        db.ingest(pid) { w ->
            w.addChannel(ContentChannel(1, "Flagged", null, null, "g", "http://h/1.ts", useHttpTmpLink = true, useLoadBalancing = true))
            w.addChannel(ContentChannel(2, "Plain", null, null, "g", "http://h/2.ts"))
        }
        val bySid = db.channelRow(pid, 1)
        assertEquals(true, bySid?.useHttpTmpLink)
        assertEquals(true, bySid?.useLoadBalancing)
        assertEquals(false, db.channelRow(pid, 2)?.useHttpTmpLink)

        val paged = db.pageChannels(pid, categoryId = null, offset = 0, limit = 10).associateBy { it.sid }
        assertEquals(true, paged[1]?.useHttpTmpLink)
        assertEquals(false, paged[2]?.useLoadBalancing)

        // The Stalker lineup path persists them too.
        val other = "m3u:http://flags/lineup"
        db.replaceLiveLineup(other, listOf(ContentChannel(9, "LB", null, null, "g", "http://h/9.ts", useLoadBalancing = true)), categories = listOf("g" to "Group"))
        assertEquals(true, db.channelsFor(other, null).single().useLoadBalancing)
    }

    // --- B179: divider rows are STORED (saved ids resolve), but the stored count is what the lists show ---------

    private val b179Lineup = listOf(
        ContentChannel(1, "BG: ################ Bulgaria Channels", null, null, "bg", "http://h/1.ts"),
        ContentChannel(2, "BG: Bnt 2", null, null, "bg", "http://h/2.ts"),
        ContentChannel(3, "*** UK ***", null, null, "bg", "http://h/3.ts"),
        ContentChannel(4, "#0 Sport", null, null, "bg", "http://h/4.ts"),
        ContentChannel(5, "*** PPV ***", null, "ppv.bg", "bg", "http://h/5.ts"),
    )

    @Test
    fun `B179 M3U ingest stores every row and counts only what is shown`() = runTest {
        val id = "m3u:http://b179/ingest"
        db.ingest(id) { w -> b179Lineup.forEach { w.addChannel(it) } }
        assertEquals("nothing deleted", listOf(1, 2, 3, 4, 5), db.channelsFor(id, null).map { it.sid }.sorted())
        assertEquals("paged reads are raw too (the hub filters per window)", 5, db.pageChannels(id, null, 0, 50).size)
        assertNotNull("a saved id still resolves", db.channelRow(id, 1))
        assertEquals("two dividers are not counted", 3, db.liveCount(id))
    }

    @Test
    fun `B179 Stalker lineup replace stores every row and counts only what is shown`() = runTest {
        val id = "m3u:http://b179/lineup"
        db.replaceLiveLineup(id, b179Lineup, categories = listOf("bg" to "Bulgaria"))
        assertEquals("nothing deleted", listOf(1, 2, 3, 4, 5), db.channelsFor(id, null).map { it.sid }.sorted())
        assertEquals(3, db.liveCount(id))
    }

    @Test
    fun `per-channel request headers round-trip through the channel table`() = runTest {
        val headers = M3uChannelHeaders(userAgent = "Agent/1", referer = "https://r.example/", origin = null)
        db.ingest(pid) { w ->
            w.addChannel(ContentChannel(1, "With", null, null, "A", "http://h/1.ts", headers = headers))
            w.addChannel(ContentChannel(2, "Without", null, null, "A", "http://h/2.ts"))
        }
        assertEquals("channelRow", headers, db.channelRow(pid, 1)?.headers)
        assertEquals("channelsFor", headers, db.channelsFor(pid, null).first { it.sid == 1 }.headers)
        assertNull("a channel without headers reads none", db.channelRow(pid, 2)?.headers)
    }

    @Test
    fun `catch-up settings round-trip through the channel table`() = runTest {
        val info = com.nuvio.tv.core.iptv.M3uCatchUpInfo(com.nuvio.tv.core.iptv.M3uCatchUpType.APPEND, "?start={utc}&end={utcend}", 5)
        db.ingest(pid) { w ->
            w.addChannel(ContentChannel(1, "With", null, null, "A", "http://h/1.ts", hasArchive = true, catchUp = info))
            w.addChannel(ContentChannel(2, "Without", null, null, "A", "http://h/2.ts"))
        }
        assertEquals("channelsFor", info, db.channelsFor(pid, null).first { it.sid == 1 }.catchUp)
        assertEquals("pageChannels", info, db.pageChannels(pid, null, 0, 10).first { it.sid == 1 }.catchUp)
        assertEquals("channelRow", info, db.channelRow(pid, 1)?.catchUp)
        assertNull("a channel without catch-up reads none", db.channelRow(pid, 2)?.catchUp)
    }

    @Test
    fun `catch-up days are listed per channel for the guide history depth`() = runTest {
        val info = com.nuvio.tv.core.iptv.M3uCatchUpInfo(com.nuvio.tv.core.iptv.M3uCatchUpType.SHIFT, null, 4)
        db.ingest(pid) { w ->
            w.addChannel(ContentChannel(1, "With", null, null, "A", "http://h/1.ts", hasArchive = true, catchUp = info))
            w.addChannel(ContentChannel(2, "Without", null, null, "A", "http://h/2.ts"))
        }
        assertEquals(mapOf(1 to 4), db.liveCatchUpDays(pid))
    }

    @Test
    fun `a Stalker lineup replace keeps catch-up too`() = runTest {
        val info = com.nuvio.tv.core.iptv.M3uCatchUpInfo(com.nuvio.tv.core.iptv.M3uCatchUpType.SHIFT, null, 1)
        db.replaceLiveLineup(pid, listOf(ContentChannel(9, "X", null, null, "A", "http://h/9.ts", catchUp = info)), emptyList())
        assertEquals(info, db.channelRow(pid, 9)?.catchUp)
    }

    @Test
    fun `a database written before the catch-up columns opens and reads old rows as no catch-up`() = runTest {
        val path = RuntimeEnvironment.getApplication().getDatabasePath("iptv_content_old.db")
        path.parentFile?.mkdirs()
        path.delete()
        // The v5 schema as shipped before catch-up: channels has no catchup_* columns.
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path, null).use { raw ->
            raw.execSQL("CREATE TABLE channels(playlist_id TEXT NOT NULL, generation INTEGER NOT NULL DEFAULT 0, category_id TEXT, sid INTEGER NOT NULL, name TEXT NOT NULL, logo TEXT, tvg_id TEXT, url TEXT NOT NULL, cmd TEXT, tv_archive INTEGER, use_http_tmp_link INTEGER, use_load_balancing INTEGER, PRIMARY KEY(playlist_id, generation, sid)) WITHOUT ROWID")
            raw.execSQL("CREATE TABLE vod(playlist_id TEXT NOT NULL, generation INTEGER NOT NULL DEFAULT 0, category_id TEXT, sid INTEGER NOT NULL, name TEXT NOT NULL, logo TEXT, url TEXT NOT NULL, ext TEXT, cmd TEXT, PRIMARY KEY(playlist_id, generation, sid)) WITHOUT ROWID")
            raw.execSQL("CREATE TABLE series(playlist_id TEXT NOT NULL, generation INTEGER NOT NULL DEFAULT 0, category_id TEXT, sid INTEGER NOT NULL, name TEXT NOT NULL, logo TEXT, PRIMARY KEY(playlist_id, generation, sid)) WITHOUT ROWID")
            raw.execSQL("CREATE TABLE ingest_meta(playlist_id TEXT NOT NULL PRIMARY KEY, built_at INTEGER NOT NULL, live_count INTEGER NOT NULL, vod_count INTEGER NOT NULL, series_count INTEGER NOT NULL, tvg_url TEXT, epg_built_at INTEGER, active_generation INTEGER NOT NULL DEFAULT 0) WITHOUT ROWID")
            raw.execSQL("INSERT INTO channels(playlist_id, generation, category_id, sid, name, url, tv_archive) VALUES('$pid', 0, 'A', 1, 'Old', 'http://h/old.ts', 0)")
            raw.version = 5
        }
        val old = IptvContentDb(RuntimeEnvironment.getApplication(), "iptv_content_old.db")
        val row = old.channelRow(pid, 1)
        assertNotNull("old row still readable", row)
        assertNull("old row has no catch-up", row!!.catchUp)
    }

    @Test
    fun `a stalker programme id round-trips through the writer every read and a per-channel refill`() = runTest {
        db.replaceEpg(pid, builtAtMs = 0L) { w ->
            w.add(EpgProgramme("12", 1_000L, 2_000L, "News", null, hasArchive = true, programmeId = "9001"))
            w.add(EpgProgramme("12", 2_000L, 3_000L, "No id", null))
        }
        assertEquals(listOf("9001", null), db.epgWindow(pid, "12", 0L, 10_000L).map { it.programmeId })
        assertEquals(listOf("9001", null), db.epgNowNext(pid, "12", nowMs = 1_500L).map { it.programmeId })

        db.refillChannelEpg(pid, "12", listOf(EpgProgramme("12", 5_000L, 6_000L, "Later", null, programmeId = "9100")), fetchedAtMs = 1L)
        assertEquals(listOf("9100"), db.epgWindow(pid, "12", 4_000L, 10_000L).map { it.programmeId })
    }

    @Test
    fun `a database written before the programme id column opens and reads old rows as no id`() = runTest {
        val path = RuntimeEnvironment.getApplication().getDatabasePath("iptv_content_old_epg.db")
        path.parentFile?.mkdirs()
        path.delete()
        // epg_programmes and a leftover shadow table exactly as they shipped, with no programme_id.
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(path, null).use { raw ->
            raw.execSQL("CREATE TABLE channels(playlist_id TEXT NOT NULL, generation INTEGER NOT NULL DEFAULT 0, category_id TEXT, sid INTEGER NOT NULL, name TEXT NOT NULL, logo TEXT, tvg_id TEXT, url TEXT NOT NULL, cmd TEXT, tv_archive INTEGER, use_http_tmp_link INTEGER, use_load_balancing INTEGER, PRIMARY KEY(playlist_id, generation, sid)) WITHOUT ROWID")
            raw.execSQL("CREATE TABLE vod(playlist_id TEXT NOT NULL, generation INTEGER NOT NULL DEFAULT 0, category_id TEXT, sid INTEGER NOT NULL, name TEXT NOT NULL, logo TEXT, url TEXT NOT NULL, ext TEXT, cmd TEXT, PRIMARY KEY(playlist_id, generation, sid)) WITHOUT ROWID")
            raw.execSQL("CREATE TABLE series(playlist_id TEXT NOT NULL, generation INTEGER NOT NULL DEFAULT 0, category_id TEXT, sid INTEGER NOT NULL, name TEXT NOT NULL, logo TEXT, PRIMARY KEY(playlist_id, generation, sid)) WITHOUT ROWID")
            raw.execSQL("CREATE TABLE ingest_meta(playlist_id TEXT NOT NULL PRIMARY KEY, built_at INTEGER NOT NULL, live_count INTEGER NOT NULL, vod_count INTEGER NOT NULL, series_count INTEGER NOT NULL, tvg_url TEXT, epg_built_at INTEGER, active_generation INTEGER NOT NULL DEFAULT 0) WITHOUT ROWID")
            raw.execSQL("CREATE TABLE epg_programmes(playlist_id TEXT NOT NULL, channel_id TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, title TEXT NOT NULL, desc TEXT, has_archive INTEGER NOT NULL DEFAULT 0)")
            raw.execSQL("CREATE TABLE epg_programmes_shadow(playlist_id TEXT NOT NULL, channel_id TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, title TEXT NOT NULL, desc TEXT, has_archive INTEGER NOT NULL DEFAULT 0)")
            raw.execSQL("CREATE TABLE epg_channel_fetch(playlist_id TEXT NOT NULL, channel_id TEXT NOT NULL, fetched_at INTEGER NOT NULL, PRIMARY KEY(playlist_id, channel_id)) WITHOUT ROWID")
            raw.execSQL("INSERT INTO epg_programmes(playlist_id, channel_id, start_ms, end_ms, title, desc, has_archive) VALUES('$pid', '12', 1000, 2000, 'Old', NULL, 1)")
            raw.version = 5
        }
        val old = IptvContentDb(RuntimeEnvironment.getApplication(), "iptv_content_old_epg.db")

        val rows = old.epgWindow(pid, "12", 0L, 10_000L)
        assertEquals("the old row is still readable", listOf("Old"), rows.map { it.title })
        assertNull("and has no programme id", rows.single().programmeId)

        // The next refresh writes through the (altered) shadow table and the new column.
        old.replaceEpg(pid, builtAtMs = 1L) { w -> w.add(EpgProgramme("12", 1_000L, 2_000L, "New", null, programmeId = "9001")) }
        assertEquals(listOf("9001"), old.epgWindow(pid, "12", 0L, 10_000L).map { it.programmeId })
    }

    /**
     * Crash on TV 1.28.0, Android 7 boxes only (SQLiteConnection.throwIfStatementForbidden at the first open-time
     * CREATE TABLE IF NOT EXISTS). The SQLite shipped with Android 7 reports an IF NOT EXISTS statement on an existing
     * table as read-only, so with write-ahead logging on, the framework routes it to a read-only pooled connection,
     * where it is refused as a write. Robolectric's newer SQLite can't reproduce that routing, so this pins the guard
     * instead: every open-time schema statement runs inside a write transaction, which holds the primary connection.
     */
    @Test
    fun `open-time schema statements run inside a write transaction on an existing database`() = runTest {
        val name = "iptv_content_reopen_tx.db"
        IptvContentDb(RuntimeEnvironment.getApplication(), name).builtAt(pid) // first open creates every table
        val inTransaction = mutableListOf<Boolean>()
        val reopened = IptvContentDb(RuntimeEnvironment.getApplication(), name, openStatementProbe = { inTransaction += it })

        assertNull(reopened.builtAt(pid)) // reopening (tables already there) still opens and reads

        assertTrue("open-time schema statements ran", inTransaction.isNotEmpty())
        assertTrue("every open-time schema statement in a transaction: $inTransaction", inTransaction.all { it })
    }
}
