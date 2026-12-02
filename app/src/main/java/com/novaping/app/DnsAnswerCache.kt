package com.novaping.app

import android.os.SystemClock
import java.util.LinkedHashMap

/** Bounded in-memory positive-answer LRU cache. It never caches failures or empty answers. */
internal class DnsAnswerCache(
    private val maxTtlSeconds: Long = 86_400,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val elapsedRealtimeMillis: () -> Long = ::monotonicElapsedRealtimeMillis
) {
    private data class Key(val hostname: String, val type: DnsRecordType)
    private data class Entry(val answers: List<DnsAnswer>, val expiresAtMillis: Long)

    // accessOrder=true moves successful reads and writes to the most-recently-used end.
    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)

    init {
        require(maxTtlSeconds in 1..604_800)
        require(maxEntries in 1..MAX_ALLOWED_ENTRIES)
    }

    @Synchronized
    fun put(hostname: String, type: DnsRecordType, answers: List<DnsAnswer>) {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return
        if (answers.isEmpty() || answers.any { it.type != type }) return
        val ttl = minOf(maxTtlSeconds, answers.minOf { it.ttlSeconds })
        if (ttl <= 0) return
        val now = elapsedRealtimeMillis()
        val ttlMillis = ttl.coerceAtMost(Long.MAX_VALUE / 1000) * 1000
        val expiry = if (Long.MAX_VALUE - now < ttlMillis) Long.MAX_VALUE else now + ttlMillis
        val safeAnswers = answers.map { it.copy(addressBytes = it.addressBytes.copyOf()) }
        entries[Key(normalized, type)] = Entry(safeAnswers, expiry)
        trimToCapacity()
    }

    @Synchronized
    fun get(hostname: String, type: DnsRecordType): List<DnsAnswer>? {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return null
        val key = Key(normalized, type)
        val entry = entries[key] ?: return null
        if (elapsedRealtimeMillis() >= entry.expiresAtMillis) {
            entries.remove(key)
            return null
        }
        return entry.answers.map { it.copy(addressBytes = it.addressBytes.copyOf()) }
    }

    @Synchronized
    fun remove(hostname: String, type: DnsRecordType) {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return
        entries.remove(Key(normalized, type))
    }

    @Synchronized
    fun removeHostname(hostname: String) {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return
        entries.keys.removeAll { it.hostname == normalized }
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size

    /** Removes least-recently-used entries until the hard capacity invariant holds. */
    private fun trimToCapacity() {
        while (entries.size > maxEntries) {
            val eldest = entries.entries.iterator()
            if (!eldest.hasNext()) return
            eldest.next()
            eldest.remove()
        }
    }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 512
        const val MAX_ALLOWED_ENTRIES = 65_536
    }
}

/**
 * Uses Android elapsed realtime in production (including deep sleep). The JVM fallback
 * exists only because Android's mocked SystemClock methods throw in local unit tests.
 */
private fun monotonicElapsedRealtimeMillis(): Long = try {
    SystemClock.elapsedRealtime()
} catch (_: RuntimeException) {
    System.nanoTime() / 1_000_000L
}
