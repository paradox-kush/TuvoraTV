package com.nuvio.tv.core.iptv.overlay

/**
 * F32 sort modes + F3 quick filters for the Live TV channel list and its categories ("folders").
 *
 * Pure: no DB, no network, no Compose, so every decision here unit-tests in isolation (house pattern:
 * [IptvChannelOverlayPolicy], `RadarLiveRefreshPolicy`). Twins: NuvioMobile + NuvioDesktop
 * `features/iptv/overlay/ChannelOrderPolicy.kt` (Apple TV through tvosCore). Same rules, same tests
 * (this repo's in JUnit argument order).
 *
 * The choice is stored as ONE overlay row of kind [SORT_KIND] (okey [LIVE_SCOPE], no playlist), so it
 * syncs through the existing `sync_push_iptv_overlay` / delta pull with no schema change: older builds
 * and the website skip a kind they don't know (the F14 `epg` kind set that precedent).
 */
enum class ChannelSortMode(val wire: String) {
    /** The provider's own order: manual positions are kept but not applied. */
    PLAYLIST("playlist"),

    /** By the name the user sees (rename applied), case-insensitive, numbers compared as numbers. */
    ALPHABETICAL("az"),

    /** Manual positions (in-app Move up/down, the website's drag reorder), else provider order. */
    CUSTOM("custom"),
    ;

    companion object {
        /** An unknown or missing value (a newer build's mode) reads as the default, never a crash. */
        fun fromWire(wire: String?): ChannelSortMode? = entries.firstOrNull { it.wire == wire }
    }
}

/** F3 quick filters. Each narrows only what the list shows; zapping keeps the whole lineup. */
enum class ChannelQuickFilter(val wire: String) {
    FAVOURITES("favourites"),

    /** Only channels the stored guide matched. Offered only when the playlist has guide data at all. */
    HAS_GUIDE("has_guide"),

    /** Only channels with a replay archive (`tv_archive`). */
    CATCH_UP("catch_up"),
    ;

    companion object {
        fun fromWire(wire: String?): ChannelQuickFilter? = entries.firstOrNull { it.wire == wire }
    }
}

/** The user's Live TV list preferences for one profile. [DEFAULT] behaves exactly like builds before F32. */
data class LiveListPrefs(
    val channelSort: ChannelSortMode = ChannelSortMode.CUSTOM,
    val categorySort: ChannelSortMode = ChannelSortMode.CUSTOM,
    val filters: Set<ChannelQuickFilter> = emptySet(),
) {
    val isDefault: Boolean get() = this == DEFAULT

    companion object {
        val DEFAULT = LiveListPrefs()
    }
}

object ChannelOrderPolicy {

    const val SORT_KIND = "sort"
    const val LIVE_SCOPE = "live"

    /**
     * The order rule shared by channels and categories:
     *
     *  1. pinned rows first, in their own pin order (position ?: provider order) in EVERY mode, so the
     *     pinned Move up/down keeps meaning the same thing whatever the sort;
     *  2. then the rest by [mode]: [ChannelSortMode.PLAYLIST] provider order, [ChannelSortMode.ALPHABETICAL]
     *     by [nameOf], [ChannelSortMode.CUSTOM] position ?: provider order (an explicitly positioned
     *     row wins a tie against a provider-order row at the same slot);
     *  3. provider order breaks every remaining tie, so the result is stable.
     */
    fun <K> comparator(
        mode: ChannelSortMode,
        pinnedOf: (K) -> Boolean,
        positionOf: (K) -> Int?,
        providerIndexOf: (K) -> Int,
        nameOf: (K) -> String,
    ): Comparator<K> {
        val customKey: (K) -> Int = { positionOf(it) ?: providerIndexOf(it) }
        val positionedFirst: (K) -> Int = { if (positionOf(it) != null) 0 else 1 }
        return Comparator { a, b ->
            val pa = pinnedOf(a)
            val pb = pinnedOf(b)
            if (pa != pb) return@Comparator if (pa) -1 else 1
            val byMode = when {
                pa || mode == ChannelSortMode.CUSTOM ->
                    customKey(a).compareTo(customKey(b)).takeIf { it != 0 }
                        ?: positionedFirst(a).compareTo(positionedFirst(b))
                mode == ChannelSortMode.ALPHABETICAL -> compareNames(nameOf(a), nameOf(b))
                else -> 0
            }
            if (byMode != 0) byMode else providerIndexOf(a).compareTo(providerIndexOf(b))
        }
    }

    /**
     * Case-insensitive name order with digit runs compared by value ("Sky Sports 2" before
     * "Sky Sports 10"), ignoring leading punctuation providers prefix names with ("| ABC",
     * "# ESPN") so A–Z reads the way a viewer scans.
     */
    fun compareNames(a: String, b: String): Int {
        val x = sortKey(a)
        val y = sortKey(b)
        var i = 0
        var j = 0
        while (i < x.length && j < y.length) {
            val cx = x[i]
            val cy = y[j]
            if (cx.isDigit() && cy.isDigit()) {
                val si = i
                val sj = j
                while (i < x.length && x[i].isDigit()) i++
                while (j < y.length && y[j].isDigit()) j++
                val nx = x.substring(si, i).trimStart('0')
                val ny = y.substring(sj, j).trimStart('0')
                if (nx.length != ny.length) return nx.length.compareTo(ny.length)
                val c = nx.compareTo(ny)
                if (c != 0) return c
            } else {
                if (cx != cy) return cx.compareTo(cy)
                i++
                j++
            }
        }
        return (x.length - i).compareTo(y.length - j)
    }

    internal fun sortKey(name: String): String =
        name.trim().dropWhile { !it.isLetterOrDigit() }.lowercase()

    /**
     * F3: the rows the filters keep. An empty [filters] set keeps everything. [HAS_GUIDE] is dropped
     * when [guideKnown] is false (no guide data for the playlist): "unknown" must never empty the list.
     * [keep] rows (the channel playing now) always stay so the list can still show what is on screen.
     */
    fun <T> filter(
        rows: List<T>,
        filters: Set<ChannelQuickFilter>,
        isFavourite: (T) -> Boolean,
        hasGuide: (T) -> Boolean,
        hasCatchUp: (T) -> Boolean,
        guideKnown: Boolean,
        keep: (T) -> Boolean = { false },
    ): List<T> {
        val active = activeFilters(filters, guideKnown)
        if (active.isEmpty()) return rows
        return rows.filter { row ->
            keep(row) || active.all { f ->
                when (f) {
                    ChannelQuickFilter.FAVOURITES -> isFavourite(row)
                    ChannelQuickFilter.HAS_GUIDE -> hasGuide(row)
                    ChannelQuickFilter.CATCH_UP -> hasCatchUp(row)
                }
            }
        }
    }

    /** The filters that actually apply (and whose tags the list shows). */
    fun activeFilters(filters: Set<ChannelQuickFilter>, guideKnown: Boolean): List<ChannelQuickFilter> =
        ChannelQuickFilter.entries.filter { it in filters && (it != ChannelQuickFilter.HAS_GUIDE || guideKnown) }

    /** The filters the options sheet offers. Has-guide is left out where the playlist has no guide at all. */
    fun offeredFilters(guideKnown: Boolean, anyCatchUp: Boolean): List<ChannelQuickFilter> =
        ChannelQuickFilter.entries.filter {
            when (it) {
                ChannelQuickFilter.FAVOURITES -> true
                ChannelQuickFilter.HAS_GUIDE -> guideKnown
                ChannelQuickFilter.CATCH_UP -> anyCatchUp
            }
        }

    /** Filters are on but nothing matched: the list shows "No channels match" with Clear filters. */
    fun emptyBecauseFiltered(totalRows: Int, shownRows: Int, active: List<ChannelQuickFilter>): Boolean =
        totalRows > 0 && shownRows == 0 && active.isNotEmpty()

    /**
     * CUSTOM-mode Move up/down for an UNPINNED channel within its category. [ordered] is the category's
     * displayed order; each entry carries its current sort key (position ?: provider index), its
     * provider index and whether it is pinned.
     *
     * Swapping the two neighbours' keys reorders them without touching any other row, so a move is
     * two overlay writes, not a renumber of a 500-channel category (write amplification). Only when
     * the keys tie (the swap would change nothing) is the whole unpinned run renumbered from its first
     * key. Returns entity -> new position, empty when the move is not possible (an edge, a pinned
     * neighbour: pins move among themselves via `PinnedChannelOrder`).
     */
    data class Slot(val entityId: String, val key: Int, val pinned: Boolean)

    fun customMove(ordered: List<Slot>, entityId: String, delta: Int): Map<String, Int> {
        val from = ordered.indexOfFirst { it.entityId == entityId }
        if (from < 0 || delta == 0) return emptyMap()
        val me = ordered[from]
        if (me.pinned || me.entityId.isBlank()) return emptyMap()
        val to = from + delta.coerceIn(-1, 1)
        val other = ordered.getOrNull(to) ?: return emptyMap()
        if (other.pinned || other.entityId.isBlank()) return emptyMap()
        if (me.key != other.key) return mapOf(me.entityId to other.key, other.entityId to me.key)
        val run = ordered.filter { !it.pinned && it.entityId.isNotBlank() }.toMutableList()
        val i = run.indexOfFirst { it.entityId == entityId }
        val j = run.indexOfFirst { it.entityId == other.entityId }
        run[i] = other
        run[j] = me
        val base = run.minOf { it.key }
        return run.withIndex().associate { (n, s) -> s.entityId to base + n }
    }

    // ---- wire format of the synced "sort" row --------------------------------------------------

    /** `{"channels":"az","categories":"custom","filters":["favourites"]}` — the overlay row's value. */
    fun encode(prefs: LiveListPrefs): String = buildString {
        append("{\"channels\":\"").append(prefs.channelSort.wire).append('"')
        append(",\"categories\":\"").append(prefs.categorySort.wire).append('"')
        append(",\"filters\":[")
        append(ChannelQuickFilter.entries.filter { it in prefs.filters }.joinToString(",") { "\"${it.wire}\"" })
        append("]}")
    }

    /**
     * Tolerant decode: an unknown mode reads as the default, an unknown filter is dropped (a newer
     * build may add one), and malformed input yields [LiveListPrefs.DEFAULT] — never a throw on pull.
     */
    fun decode(channels: String?, categories: String?, filters: List<String>?): LiveListPrefs = LiveListPrefs(
        channelSort = ChannelSortMode.fromWire(channels) ?: ChannelSortMode.CUSTOM,
        categorySort = ChannelSortMode.fromWire(categories) ?: ChannelSortMode.CUSTOM,
        filters = filters.orEmpty().mapNotNull(ChannelQuickFilter::fromWire).toSet(),
    )

    /** Decode the stored JSON text without a JSON library (the store keeps the pushed value verbatim). */
    fun decodeJson(json: String?): LiveListPrefs {
        if (json.isNullOrBlank()) return LiveListPrefs.DEFAULT
        fun str(key: String): String? =
            Regex("\"$key\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)
        val filters = Regex("\"filters\"\\s*:\\s*\\[([^\\]]*)]").find(json)?.groupValues?.get(1)
            ?.let { body -> Regex("\"([^\"]*)\"").findAll(body).map { it.groupValues[1] }.toList() }
        return decode(str("channels"), str("categories"), filters)
    }
}
