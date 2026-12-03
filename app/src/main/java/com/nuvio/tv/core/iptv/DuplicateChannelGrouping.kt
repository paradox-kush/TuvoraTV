package com.nuvio.tv.core.iptv

import com.nuvio.tv.core.iptv.identity.IptvIdentity

/**
 * F1: the same channel offered more than once — "BBC One HD" and "BBC One FHD" in one playlist, or BBC One in two
 * playlists — collapses into ONE entry whose other copies stay reachable as sources (and feed F2's failover,
 * [SourceFailoverPolicy]).
 *
 * Two channels are the same channel when:
 * - both carry a guide id (tvg-id / `epg_channel_id`) and the ids are equal ignoring case and surrounding space, AND
 *   their names agree once quality tags are folded out ([IptvIdentity.nameDisc]): equal, or one is the other with a
 *   leading prefix ("uk bbc one" vs "bbc one"). The name check keeps regional feeds that share one guide id apart
 *   (BBC ONE LONDON / BBC ONE NORTH), exactly as the channel identity does;
 * - otherwise (one or both have no guide id) their folded names are EQUAL. No prefix slack here: without a guide id
 *   to vouch for it, "UK: Discovery" and "US: Discovery" are different feeds.
 * Two DIFFERENT guide ids never join one group, not even through a third channel with no id (no chaining).
 *
 * Wrongly merging two channels is worse than missing a pair (failover would play the wrong channel), so every rule
 * errs towards keeping channels apart. A guide id shared by more than [JUNK_GUIDE_ID_BUCKET] channels is a provider
 * placeholder, not an identity, and is ignored for matching.
 *
 * Hand-ported twin of NuvioMobile `features/iptv/DuplicateChannelGrouping` (same rules, same tests).
 *
 * Pure: no I/O, the input order is the output order (the first copy of a channel is its entry; [preferredKey] lets a
 * caller put the channel being watched in front of its group).
 */
object DuplicateChannelGrouping {

    /** A guide id carried by more channels than this is a placeholder ("none", "0", the provider name). */
    const val JUNK_GUIDE_ID_BUCKET = 32

    data class Candidate(
        /** Stable id of the copy (the contentId). */
        val key: String,
        val name: String,
        val guideId: String?,
    )

    data class Group<T>(
        /** The copy that represents the channel in a list. */
        val primary: T,
        /** Every other copy, in input order. */
        val alternates: List<T>,
    ) {
        val all: List<T> get() = listOf(primary) + alternates
    }

    /** The normalised guide id used for matching; null when absent. */
    fun guideKey(guideId: String?): String? = guideId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** The folded name used for matching: quality tags out, case/accents/separators folded. */
    fun nameKey(name: String): String = IptvIdentity.nameDisc(name)

    /**
     * Same channel? The pairwise rule above, for a caller holding just two channels (the failover backup lookup).
     */
    fun sameChannel(a: Candidate, b: Candidate): Boolean {
        val ga = guideKey(a.guideId)
        val gb = guideKey(b.guideId)
        val na = nameKey(a.name)
        val nb = nameKey(b.name)
        if (na.isEmpty() || nb.isEmpty()) return false
        return if (ga != null && gb != null) ga == gb && namesAgree(na, nb) else na == nb
    }

    /** Equal, or one is the other with extra LEADING tokens (a region/provider prefix). */
    internal fun namesAgree(a: String, b: String): Boolean {
        if (a == b) return true
        val (short, long) = if (a.length <= b.length) a to b else b to a
        return long.endsWith(" $short")
    }

    /**
     * Groups [items] (in order) into channels. [candidate] reads a row; [preferredKey] (the channel being watched)
     * becomes its group's primary wherever it sits.
     */
    fun <T> group(items: List<T>, preferredKey: String? = null, candidate: (T) -> Candidate): List<Group<T>> {
        if (items.size < 2) return items.map { Group(it, emptyList()) }
        val cands = items.map(candidate)
        val n = cands.size
        val names = Array(n) { nameKey(cands[it].name) }
        val guides = arrayOfNulls<String>(n)
        val guideCounts = HashMap<String, Int>()
        for (i in 0 until n) guideKey(cands[i].guideId)?.let { g -> guides[i] = g; guideCounts[g] = (guideCounts[g] ?: 0) + 1 }
        for (i in 0 until n) {
            val g = guides[i] ?: continue
            if ((guideCounts[g] ?: 0) > JUNK_GUIDE_ID_BUCKET) guides[i] = null
        }

        val parent = IntArray(n) { it }
        // The one guide id a set holds (null = none yet); kept on the root.
        val setGuide = arrayOfNulls<String>(n).also { for (i in 0 until n) it[i] = guides[i] }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != r) { val next = parent[c]; parent[c] = r; c = next }
            return r
        }
        fun union(a: Int, b: Int) {
            val ra = find(a); val rb = find(b)
            if (ra == rb) return
            val ga = setGuide[ra]; val gb = setGuide[rb]
            // Never two different guide ids in one channel (blocks chaining through an id-less copy).
            if (ga != null && gb != null && ga != gb) return
            // The earlier index stays root so the group keeps input order.
            val (root, child) = if (ra < rb) ra to rb else rb to ra
            parent[child] = root
            setGuide[root] = ga ?: gb
        }

        // Rule 1: same guide id + agreeing names (pairwise inside a bucket; buckets are small by the junk cap).
        val byGuide = LinkedHashMap<String, MutableList<Int>>()
        for (i in 0 until n) guides[i]?.let { byGuide.getOrPut(it) { mutableListOf() }.add(i) }
        for (bucket in byGuide.values) {
            for (x in bucket.indices) for (y in x + 1 until bucket.size) {
                val i = bucket[x]; val j = bucket[y]
                if (names[i].isNotEmpty() && names[j].isNotEmpty() && namesAgree(names[i], names[j])) union(i, j)
            }
        }
        // Rule 2: equal folded names where at least one side has no guide id.
        val byName = LinkedHashMap<String, MutableList<Int>>()
        for (i in 0 until n) if (names[i].isNotEmpty()) byName.getOrPut(names[i]) { mutableListOf() }.add(i)
        for (bucket in byName.values) {
            if (bucket.size < 2) continue
            for (x in bucket.indices) for (y in x + 1 until bucket.size) {
                val i = bucket[x]; val j = bucket[y]
                if (guides[i] == null || guides[j] == null) union(i, j)
            }
        }

        val members = LinkedHashMap<Int, MutableList<Int>>()
        for (i in 0 until n) members.getOrPut(find(i)) { mutableListOf() }.add(i)
        return members.values.map { idx ->
            val preferred = preferredKey?.let { key -> idx.firstOrNull { cands[it].key == key } }
            val head = preferred ?: idx.first()
            Group(items[head], idx.filter { it != head }.map { items[it] })
        }
    }
}
