package com.nuvio.tv.core.memory

/**
 * Thread-safe, access-ordered LRU bounded by total WEIGHT (not entry count), so one policy
 * serves "N items" (weight 1 each) and "N channels across account lineups" (weight = list size).
 *
 * Pure: no Android, no I/O, so eviction is unit-tested directly. The most recently written
 * entry is never evicted by its own insert, even when it alone exceeds [maxWeight] — a single
 * oversized lineup must still be usable by the call that just loaded it; it is simply the
 * first to go when anything else arrives.
 */
internal class BoundedLruCache<K : Any, V : Any>(
    private val maxWeight: Int,
    private val weigher: (V) -> Int = { 1 },
) {
    private val lock = Any()
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private var weight = 0

    operator fun get(key: K): V? = synchronized(lock) { map[key] }

    fun containsKey(key: K): Boolean = synchronized(lock) { map.containsKey(key) }

    fun put(key: K, value: V) = synchronized(lock) {
        map.put(key, value)?.let { weight -= weigher(it) }
        weight += weigher(value)
        val it = map.entries.iterator()
        while (weight > maxWeight && map.size > 1 && it.hasNext()) {
            val eldest = it.next()
            if (eldest.key == key) continue
            weight -= weigher(eldest.value)
            it.remove()
        }
    }

    fun remove(key: K): V? = synchronized(lock) { map.remove(key)?.also { weight -= weigher(it) } }

    fun removeWhere(predicate: (K) -> Boolean) = synchronized(lock) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (predicate(e.key)) { weight -= weigher(e.value); it.remove() }
        }
    }

    fun clear() = synchronized(lock) { map.clear(); weight = 0 }

    val size: Int get() = synchronized(lock) { map.size }
    val totalWeight: Int get() = synchronized(lock) { weight }
}
