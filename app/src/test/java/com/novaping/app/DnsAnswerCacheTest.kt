package com.novaping.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class DnsAnswerCacheTest {
    @Test
    fun cachesUntilTtlExpiresAndNormalizesHostname() {
        var now = 1_000L
        val cache = DnsAnswerCache(maxTtlSeconds = 60) { now }
        val answer = DnsAnswer(DnsRecordType.A, byteArrayOf(9, 9, 9, 9), 10)
        cache.put("Example.COM.", DnsRecordType.A, listOf(answer))
        assertNotNull(cache.get("example.com", DnsRecordType.A))
        now += 9_999
        assertNotNull(cache.get("example.com", DnsRecordType.A))
        now += 1
        assertNull(cache.get("example.com", DnsRecordType.A))
        assertEquals(0, cache.size())
    }

    @Test
    fun doesNotCacheZeroTtlEmptyOrWrongTypeAnswers() {
        val cache = DnsAnswerCache { 5_000L }
        cache.put("example.com", DnsRecordType.A, emptyList())
        cache.put("example.com", DnsRecordType.A, listOf(DnsAnswer(DnsRecordType.A, byteArrayOf(1, 2, 3, 4), 0)))
        cache.put("example.com", DnsRecordType.A, listOf(DnsAnswer(DnsRecordType.AAAA, ByteArray(16), 30)))
        assertEquals(0, cache.size())
    }

    @Test
    fun capsTtlAndReturnsDefensiveAddressCopies() {
        val cache = DnsAnswerCache(maxTtlSeconds = 2) { 0L }
        val original = byteArrayOf(1, 1, 1, 1)
        cache.put("example.com", DnsRecordType.A, listOf(DnsAnswer(DnsRecordType.A, original, 500_000)))
        original[0] = 99
        val returned = cache.get("example.com", DnsRecordType.A)!!
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), returned[0].addressBytes)
        returned[0].addressBytes[0] = 88
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), cache.get("example.com", DnsRecordType.A)!![0].addressBytes)
    }

    @Test
    fun defaultClockWorksWithThePlatformMonotonicClock() {
        val cache = DnsAnswerCache()
        val answer = DnsAnswer(DnsRecordType.A, byteArrayOf(8, 8, 8, 8), 30)
        cache.put("default-clock.example", DnsRecordType.A, listOf(answer))
        assertNotNull(cache.get("default-clock.example", DnsRecordType.A))
    }

    @Test
    fun expiresAtExactElapsedRealtimeDeadline() {
        var elapsedRealtime = 12_000L
        var wallClock = 900_000L
        val cache = DnsAnswerCache(maxTtlSeconds = 3) { elapsedRealtime }
        val answer = DnsAnswer(DnsRecordType.A, byteArrayOf(8, 8, 8, 8), 3)
        cache.put("monotonic.example", DnsRecordType.A, listOf(answer))
        wallClock -= 500_000L
        assertNotNull(cache.get("monotonic.example", DnsRecordType.A))
        elapsedRealtime += 2_999L
        wallClock += 2_000_000L
        assertNotNull(cache.get("monotonic.example", DnsRecordType.A))
        elapsedRealtime += 1L
        assertNull(cache.get("monotonic.example", DnsRecordType.A))
        assertEquals(0, cache.size())
    }

    @Test
    fun evictsLeastRecentlyUsedEntryWhenCapacityIsReached() {
        val cache = DnsAnswerCache(maxEntries = 2) { 0L }
        fun put(host: String, value: Byte) {
            cache.put(host, DnsRecordType.A, listOf(DnsAnswer(DnsRecordType.A, byteArrayOf(value, 0, 0, 1), 60)))
        }
        put("one.example", 1)
        put("two.example", 2)
        assertNotNull(cache.get("one.example", DnsRecordType.A)) // one becomes most recently used
        put("three.example", 3)
        assertNotNull(cache.get("one.example", DnsRecordType.A))
        assertNull(cache.get("two.example", DnsRecordType.A))
        assertNotNull(cache.get("three.example", DnsRecordType.A))
        assertEquals(2, cache.size())
    }

    @Test
    fun updatingExistingEntryDoesNotGrowCache() {
        val cache = DnsAnswerCache(maxEntries = 1) { 0L }
        val first = DnsAnswer(DnsRecordType.A, byteArrayOf(1, 1, 1, 1), 60)
        val second = DnsAnswer(DnsRecordType.A, byteArrayOf(2, 2, 2, 2), 60)
        cache.put("same.example", DnsRecordType.A, listOf(first))
        cache.put("same.example", DnsRecordType.A, listOf(second))
        assertEquals(1, cache.size())
        assertArrayEquals(byteArrayOf(2, 2, 2, 2), cache.get("same.example", DnsRecordType.A)!![0].addressBytes)
    }

    @Test
    fun removesOneTypeOrEveryTypeForHostname() {
        val cache = DnsAnswerCache { 0L }
        val a = DnsAnswer(DnsRecordType.A, byteArrayOf(1, 2, 3, 4), 60)
        val aaaa = DnsAnswer(DnsRecordType.AAAA, ByteArray(16).also { it[15] = 1 }, 60)
        cache.put("coherent.example", DnsRecordType.A, listOf(a))
        cache.put("coherent.example", DnsRecordType.AAAA, listOf(aaaa))
        cache.remove("coherent.example", DnsRecordType.A)
        assertNull(cache.get("coherent.example", DnsRecordType.A))
        assertNotNull(cache.get("coherent.example", DnsRecordType.AAAA))
        cache.removeHostname("coherent.example")
        assertNull(cache.get("coherent.example", DnsRecordType.AAAA))
    }

    @Test
    fun rejectsInvalidCapacityConfiguration() {
        try {
            DnsAnswerCache(maxEntries = 0) { 0L }
            throw AssertionError("Zero capacity must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }
}
