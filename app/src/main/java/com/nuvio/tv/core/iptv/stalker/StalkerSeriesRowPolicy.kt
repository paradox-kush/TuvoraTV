package com.nuvio.tv.core.iptv.stalker

/**
 * B294: where a Stalker portal's Series rows and Series search come from, and how long to look - pure, so the
 * decisions are pinned without a portal. NuvioTV twin of the KMP apps' StalkerSeriesRowPolicy.
 *
 * Portals speak two series dialects ([StalkerSeriesDialect]) and the one the categories probe picked is not
 * always the one the rows answer in: a portal can list `type=series` categories yet hang or reject
 * `type=series` get_ordered_list, while its series sit under `type=vod` with `is_series=1`. The row therefore
 * tries the documented variants IN ORDER, stops on the first one that shows series, and is bounded in both
 * requests and time so it ends Loaded, Empty or Failed inside the hub row's deadline - never a silent 20 s
 * spin (CLAUDE.md: every loading state has a deadline and a terminal outcome).
 */
internal object StalkerSeriesRowPolicy {

    /** Where series rows are read from: the `series` module, or `vod` rows flagged `is_series`. */
    enum class Source(val type: String) { SERIES_MODULE("series"), VOD_FLAGGED("vod") }

    /** How one source answered a first page. */
    enum class Outcome { SHOWED_SERIES, EMPTY, FAILED, TIMED_OUT }

    /** Sources to try, in order. XC portals try their `series` module first, then the vod fallback; Ministra only has vod. */
    fun sources(dialect: StalkerSeriesDialect.Dialect): List<Source> = when (dialect) {
        StalkerSeriesDialect.Dialect.XC -> listOf(Source.SERIES_MODULE, Source.VOD_FLAGGED)
        StalkerSeriesDialect.Dialect.MINISTRA -> listOf(Source.VOD_FLAGGED)
    }

    /**
     * Whether to move on to the next source after [outcome]. Only the FIRST window of a row falls back
     * ([offset] 0): a row already showing series keeps paging the source that worked. An EMPTY answer is not
     * a reason to fall back in the row - the category simply holds none - but a failure or a hang is.
     */
    fun tryNextSource(outcome: Outcome, offset: Int): Boolean =
        offset <= 0 && (outcome == Outcome.FAILED || outcome == Outcome.TIMED_OUT)

    /** The time a source gets before the next variant is tried (only when a next variant exists). Half the 20 s row deadline, so two variants fit. */
    const val SOURCE_BUDGET_MS = 8_000L

    /** Extra raw pages a Ministra row reads when a page holds no series (the vod rows are shared with Movies). */
    const val MAX_EMPTY_WINDOW_PAGES = 4

    /** Wall-clock cap on that scan: past it the row ends Empty rather than racing the hub row's 20 s deadline. */
    const val EMPTY_SCAN_BUDGET_MS = 9_000L

    fun mayReadOnForSeries(extraPagesRead: Int, elapsedMs: Long): Boolean =
        extraPagesRead < MAX_EMPTY_WINDOW_PAGES && elapsedMs < EMPTY_SCAN_BUDGET_MS

    /** Series search on a vod-flagged source reads up to this many pages (14 rows each) - movies share the list. */
    const val SEARCH_VOD_PAGES = 4

    /** Series search on the `series` module (nothing else lives there) needs only two pages. */
    const val SEARCH_SERIES_PAGES = 2

    /** Enough series found: stop paging the search. */
    const val SEARCH_ENOUGH_SERIES = 20

    fun searchPages(source: Source): Int = if (source == Source.VOD_FLAGGED) SEARCH_VOD_PAGES else SEARCH_SERIES_PAGES

    fun searchHasEnough(seriesFound: Int): Boolean = seriesFound >= SEARCH_ENOUGH_SERIES

    /**
     * Whether a search that found nothing on [source] tries the next one: an XC portal whose `series` module
     * answered no hits may still keep its series under vod. Failures were already thrown (or tried next).
     */
    fun searchTryNextOnEmpty(sourceIndex: Int, sourceCount: Int): Boolean = sourceIndex < sourceCount - 1

    /** What the first source's failure is worth once every source has been tried: the FIRST failure, it is the one the user can act on (Retry). */
    fun <T : Throwable> reportedFailure(failures: List<T>): T? = failures.firstOrNull()
}
