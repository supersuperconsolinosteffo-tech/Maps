package com.maps.navigator.core

/**
 * Thread-safe LRU cache with a maximum entry count and per-entry time-to-live.
 * Expired entries are never returned and are evicted lazily on access, so memory
 * stays bounded regardless of how long the application runs.
 */
class BoundedTtlCache<K, V>(
    private val maxEntries: Int,
    private val ttlMs: () -> Long,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private class Entry<V>(val value: V, val storedAtMs: Long)

    private val map = object : LinkedHashMap<K, Entry<V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>?): Boolean {
            return size > maxEntries
        }
    }

    @Synchronized
    fun get(key: K): V? {
        val entry = map[key] ?: return null
        if (clock() - entry.storedAtMs > ttlMs()) {
            map.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun put(key: K, value: V) {
        map[key] = Entry(value, clock())
    }

    @Synchronized
    fun contains(key: K): Boolean = get(key) != null

    @Synchronized
    fun size(): Int = map.size

    @Synchronized
    fun clear() {
        map.clear()
    }
}
