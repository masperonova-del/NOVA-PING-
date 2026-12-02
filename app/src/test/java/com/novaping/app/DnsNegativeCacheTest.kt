package com.novaping.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class DnsNegativeCacheTest {
    @Test
    fun nxDomainAppliesAcrossRecordTypesUntilTtlExpires() {
        var now = 1_000L
        val cache = DnsNegativeCache { now }
        cache.putNxDomain("missing.example", 10)
        assertNotNull(cache.get("missing.example", DnsRecordType.A))
        assertNotNull(cache.get("missing.example", DnsRecordType.AAAA))
        now += 10_000
        assertNull(cache.get("missing.example", DnsRecordType.A))
    }

    @Test
    fun noDataIsScopedToTheRequestedRecordType() {
        val cache = DnsNegativeCache { 5_000L }
        cache.putNoData("v4-only.example", DnsRecordType.AAAA, 30)
        assertNotNull(cache.get("v4-only.example", DnsRecordType.AAAA))
        assertNull(cache.get("v4-only.example", DnsRecordType.A))
    }

    @Test
    fun doesNotCacheMissingSoaOrZeroTtl() {
        val cache = DnsNegativeCache { 0L }
        cache.putNxDomain("no-soa.example", null)
        cache.putNoData("zero-ttl.example", DnsRecordType.A, 0)
        assertEquals(0, cache.size())
    }

    @Test
    fun nxDomainReplacesAllOlderNegativeEntriesForTheName() {
        val cache = DnsNegativeCache { 0L }
        cache.putNoData("same.example", DnsRecordType.AAAA, 30)
        cache.putNxDomain("same.example", 30)
        assertNotNull(cache.get("same.example", DnsRecordType.A))
        assertNotNull(cache.get("same.example", DnsRecordType.AAAA))
        assertEquals(1, cache.size())
    }

    @Test
    fun positiveAnswerInvalidationRemovesNxDomainAndSameTypeNoDataOnly() {
        val cache = DnsNegativeCache { 0L }
        cache.putNoData("mixed.example", DnsRecordType.AAAA, 30)
        cache.putNxDomain("other.example", 30)
        cache.putNoData("mixed.example", DnsRecordType.A, 30)
        cache.invalidateForPositive("mixed.example", DnsRecordType.A)
        assertNull(cache.get("mixed.example", DnsRecordType.A))
        assertNotNull(cache.get("mixed.example", DnsRecordType.AAAA))
        cache.invalidateForPositive("other.example", DnsRecordType.A)
        assertNull(cache.get("other.example", DnsRecordType.AAAA))
    }

    @Test
    fun capsTtlAndEnforcesLruCapacity() {
        var now = 0L
        val cache = DnsNegativeCache(maxTtlSeconds = 2, maxEntries = 2) { now }
        cache.putNxDomain("one.example", 100)
        cache.putNoData("two.example", DnsRecordType.A, 100)
        assertNotNull(cache.get("one.example", DnsRecordType.A))
        cache.putNxDomain("three.example", 100)
        assertNotNull(cache.get("one.example", DnsRecordType.A))
        assertNull(cache.get("two.example", DnsRecordType.A))
        now = 2_000L
        assertNull(cache.get("three.example", DnsRecordType.A))
    }
}
