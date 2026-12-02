package com.novaping.app

import android.os.SystemClock
import java.util.LinkedHashMap

/**
 * Bounded RFC 2308 negative cache.
 * NXDOMAIN is name-wide; NODATA is scoped to the queried RR type.
 * Entries without a validated SOA-derived TTL are never stored.
 */
internal class DnsNegativeCache(
    private val maxTtlSeconds: Long = 86_400,
    private val maxEntries: Int = 512,
    private val elapsedRealtimeMillis: () -> Long = ::negativeCacheElapsedRealtimeMillis
) {
    private data class Key(val hostname: String, val type: DnsRecordType?)
    private data class Entry(val result: DnsWireResult, val expiresAtMillis: Long)

    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)

    init {
        require(maxTtlSeconds in 1..604_800)
        require(maxEntries in 1..65_536)
    }

    @Synchronized
    fun putNxDomain(hostname: String, ttlSeconds: Long?) {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return
        entries.keys.removeAll { it.hostname == normalized }
        put(normalized, null, DnsWireResult.NxDomain(ttlSeconds), ttlSeconds)
    }

    @Synchronized
    fun putNoData(hostname: String, type: DnsRecordType, ttlSeconds: Long?) {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return
        entries.remove(Key(normalized, null))
        put(normalized, type, DnsWireResult.NoData(ttlSeconds), ttlSeconds)
    }

    /** A positive RRset disproves NXDOMAIN and NODATA for this RR type. */
    @Synchronized
    fun invalidateForPositive(hostname: String, type: DnsRecordType) {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return
        entries.remove(Key(normalized, null))
        entries.remove(Key(normalized, type))
    }

    @Synchronized
    fun get(hostname: String, type: DnsRecordType): DnsWireResult? {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return null
        val now = elapsedRealtimeMillis()
        val nameKey = Key(normalized, null)
        getLive(nameKey, now)?.let { return it }
        return getLive(Key(normalized, type), now)
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size

    private fun put(hostname: String, type: DnsRecordType?, result: DnsWireResult, ttlSeconds: Long?) {
        val normalized = runCatching { DnsWireCodec.normalizeHostname(hostname) }.getOrNull() ?: return
        val ttl = ttlSeconds?.let { minOf(it, maxTtlSeconds) } ?: return
        if (ttl <= 0) return
        val now = elapsedRealtimeMillis()
        val ttlMillis = ttl * 1_000L
        val expiry = if (Long.MAX_VALUE - now < ttlMillis) Long.MAX_VALUE else now + ttlMillis
        entries[Key(normalized, type)] = Entry(result, expiry)
        while (entries.size > maxEntries) {
            val iterator = entries.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private fun getLive(key: Key, now: Long): DnsWireResult? {
        val entry = entries[key] ?: return null
        if (now >= entry.expiresAtMillis) {
            entries.remove(key)
            return null
        }
        return entry.result
    }
}

private fun negativeCacheElapsedRealtimeMillis(): Long = try {
    SystemClock.elapsedRealtime()
} catch (_: RuntimeException) {
    System.nanoTime() / 1_000_000L
}
