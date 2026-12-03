package com.nuvio.tv.core.iptv

/**
 * F60: the IPTV hub's "Recently added" row for Movies and Series. Pure: no clock, no DB, no network. Twin of NuvioMobile's `features/iptv/IptvRecentlyAddedPolicy`.
 *
 * What "recently added" is honestly based on — the row is only ever built on a provider's own timestamp:
 * - Xtream movies: `added` on each `get_vod_streams` entry (epoch seconds; when the panel put the title in).
 * - Xtream series: `last_modified` on each `get_series` entry. Xtream panels have no per-series `added`, and
 *   `last_modified` moves when the panel adds the series OR a new episode, so the Series row is titled
 *   "Recently updated" — it never claims a new episode is a new series.
 * - M3U: no row. An M3U carries no timestamp, and a "first seen by us" stamp is not honest there: many panels
 *   rotate tokens in the stream URLs, which re-keys every entry, and the first import has no baseline — either
 *   would fill the row with titles that were always there.
 * - Stalker: the portal sends `added` per VOD item, but this app stores a Stalker catalog one browsed page at a
 *   time, so a row from it would only cover pages the viewer already opened. Not shown until a full read exists.
 *
 * A signal that cannot be true is dropped rather than shown: a timestamp in the future (beyond a day of clock
 * slack), one before [MIN_PLAUSIBLE_MS], and a catalog-wide restamp — a panel migration that gives most of the
 * catalog the same recent date ([isRestamp]) — which would otherwise present the whole library as "new".
 */
object IptvRecentlyAddedPolicy {

    /** The synthetic hub row's id. Never a provider category id (those are digits or M3U group names). */
    const val ROW_ID = "__recently_added__"

    const val WINDOW_DAYS = 30
    const val WINDOW_MS = WINDOW_DAYS * 24L * 60 * 60 * 1000
    const val CAP = 40

    /** Clock slack for a panel a little ahead of the device; anything further ahead is a bad stamp. */
    const val FUTURE_GRACE_MS = 24L * 60 * 60 * 1000

    /** 2010-01-01T00:00:00Z. Xtream panels did not exist before this; an older stamp is a placeholder. */
    const val MIN_PLAUSIBLE_MS = 1_262_304_000_000L

    /** At or above this, an epoch number is already in milliseconds (same threshold iptvnator uses). */
    private const val MS_THRESHOLD = 10_000_000_000L

    /** A restamp is only judged on a catalog big enough for the ratio to mean anything. */
    const val RESTAMP_MIN_CATALOG = 200

    /**
     * The provider's raw timestamp field to epoch ms, or null when it is absent or not a plain epoch number.
     * Panels send it as a quoted string ("1733011200"), a bare number, seconds or (rarely) milliseconds.
     * A date string ("2024-12-01 10:00:00") is not parsed: Xtream never sends one here, and guessing its zone
     * would make the order a guess.
     */
    fun parseTimestampMs(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.length > 15 || !s.all { it in '0'..'9' }) return null
        val n = s.toLongOrNull() ?: return null
        if (n <= 0L) return null
        return if (n >= MS_THRESHOLD) n else n * 1000L
    }

    /** The query window: rows stamped in `[from, to]` are candidates. */
    data class Window(val fromMs: Long, val toMs: Long)

    fun window(nowMs: Long): Window = Window(maxOf(MIN_PLAUSIBLE_MS, nowMs - WINDOW_MS), nowMs + FUTURE_GRACE_MS)

    /**
     * True when "new" rows are most of the catalog — a panel migration or re-import that restamped
     * everything, not titles the provider added. Showing the row then would call the whole library new.
     */
    fun isRestamp(catalogSize: Int, inWindowCount: Int): Boolean =
        catalogSize >= RESTAMP_MIN_CATALOG && inWindowCount * 2L > catalogSize

    /** Whether the hub offers the row at all for a section with [inWindowCount] stamped rows. */
    fun offersRow(catalogSize: Int, inWindowCount: Int): Boolean =
        inWindowCount > 0 && !isRestamp(catalogSize, inWindowCount)

    /** One stamped catalog row as read back for the row. */
    data class Candidate(val sid: Int, val addedAtMs: Long, val categoryId: String?, val adult: Boolean)

    /**
     * The row's contents, newest first (ties: higher sid first, the panel's later insert), at most [cap].
     *
     * Leaves out: adult titles (panels flag them `is_adult`; this row is a shared surface the viewer did not
     * navigate into), titles in a category the viewer hid ([hiddenCategoryIds]) or that the playlist's in-app
     * category selection excludes ([allowedBySelection], which carries the unknown-category rule), stamps outside
     * the window, and duplicate sids. Filtering happens BEFORE the cap, so hidden titles never crowd out shown ones.
     */
    fun select(
        candidates: List<Candidate>,
        nowMs: Long,
        hiddenCategoryIds: Set<String>,
        allowedBySelection: (String?) -> Boolean,
        cap: Int = CAP,
    ): List<Candidate> {
        val w = window(nowMs)
        val seen = HashSet<Int>()
        return candidates
            .asSequence()
            .filter { it.addedAtMs in w.fromMs..w.toMs }
            .filter { !it.adult }
            .filter { it.categoryId == null || it.categoryId !in hiddenCategoryIds }
            .filter { allowedBySelection(it.categoryId) }
            .sortedWith(compareByDescending<Candidate> { it.addedAtMs }.thenByDescending { it.sid })
            .filter { seen.add(it.sid) }
            .take(cap)
            .toList()
    }

    /** How many rows the DB read should return so filtering still leaves [CAP] to show. */
    const val SCAN_LIMIT = CAP * 10
}
