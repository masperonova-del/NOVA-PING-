package com.novaping.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class DnsWireCodecTest {
    private data class Record(val owner: String, val type: Int, val data: ByteArray, val ttl: Int = 120, val klass: Int = 1)

    private fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        name.split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun record(record: Record): ByteArray {
        val owner = when (record.owner) {
            "example.com" -> byteArrayOf(0xc0.toByte(), 0x0c)
            // Points forward to this RR's TYPE field (offset 31 in the fixed A query).
            "forward-pointer" -> byteArrayOf(0xc0.toByte(), 0x1f)
            else -> encodeName(record.owner)
        }
        val out = ByteArrayOutputStream()
        out.write(owner)
        out.write(record.type ushr 8)
        out.write(record.type)
        out.write(record.klass ushr 8)
        out.write(record.klass)
        out.write(record.ttl ushr 24)
        out.write(record.ttl ushr 16)
        out.write(record.ttl ushr 8)
        out.write(record.ttl)
        out.write(record.data.size ushr 8)
        out.write(record.data.size)
        out.write(record.data)
        return out.toByteArray()
    }

    private fun response(
        records: List<Record>,
        type: DnsRecordType = DnsRecordType.A,
        authority: List<Record> = emptyList(),
        responseCode: Int = 0
    ): ByteArray {
        val query = DnsWireCodec.encodeQuery("example.com", type, 0x4a21)
        val answers = records.flatMap { record(it).asIterable() }.toByteArray()
        val authorities = authority.flatMap { record(it).asIterable() }.toByteArray()
        val result = query.copyOf(query.size + answers.size + authorities.size)
        result[2] = 0x81.toByte()
        result[3] = (0x80 or responseCode).toByte()
        result[6] = 0
        result[7] = records.size.toByte()
        result[8] = 0
        result[9] = authority.size.toByte()
        result[10] = 0
        result[11] = 0
        answers.copyInto(result, query.size)
        authorities.copyInto(result, query.size + answers.size)
        return result
    }

    private fun soaData(minimum: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(encodeName("ns.example.com"))
        out.write(encodeName("hostmaster.example.com"))
        listOf(1L, 2L, 3L, 4L, minimum).forEach { value ->
            out.write((value ushr 24).toInt())
            out.write((value ushr 16).toInt())
            out.write((value ushr 8).toInt())
            out.write(value.toInt())
        }
        return out.toByteArray()
    }

    private fun response(type: DnsRecordType, data: ByteArray, ttl: Int = 120): ByteArray =
        response(listOf(Record("example.com", type.wireValue, data, ttl)), type)

    @Test
    fun encodesAAndAaaaQuestionsWithExpectedId() {
        val a = DnsWireCodec.encodeQuery("Example.COM.", DnsRecordType.A, 0x1234)
        val aaaa = DnsWireCodec.encodeQuery("example.com", DnsRecordType.AAAA, 0x5678)
        assertEquals(0x12, a[0].toInt() and 0xff)
        assertEquals(0x34, a[1].toInt() and 0xff)
        assertEquals(1, a[a.size - 3].toInt() and 0xff)
        assertEquals(28, aaaa[aaaa.size - 3].toInt() and 0xff)
        assertEquals("example.com", DnsWireCodec.normalizeHostname("Example.COM."))
    }

    @Test
    fun parsesValidatedIpv4AnswerAndTtl() {
        val packet = response(DnsRecordType.A, byteArrayOf(1, 1, 1, 1), 300)
        val parsed = DnsWireCodec.parseResponse(packet, "example.com", DnsRecordType.A, 0x4a21)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.size)
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), parsed[0].addressBytes)
        assertEquals(300L, parsed[0].ttlSeconds)
    }

    @Test
    fun parsesValidatedIpv6Answer() {
        val address = ByteArray(16).also { it[15] = 1 }
        val parsed = DnsWireCodec.parseResponse(
            response(DnsRecordType.AAAA, address),
            "example.com",
            DnsRecordType.AAAA,
            0x4a21
        )
        assertNotNull(parsed)
        assertArrayEquals(address, parsed!![0].addressBytes)
    }

    @Test
    fun followsSingleCnameAndUsesLowestTtl() {
        val parsed = DnsWireCodec.parseResponse(
            response(listOf(
                Record("example.com", 5, encodeName("edge.example.net"), 90),
                Record("edge.example.net", 1, byteArrayOf(9, 9, 9, 9), 300)
            )),
            "example.com", DnsRecordType.A, 0x4a21
        )
        assertNotNull(parsed)
        assertEquals(1, parsed!!.size)
        assertArrayEquals(byteArrayOf(9, 9, 9, 9), parsed[0].addressBytes)
        assertEquals(90L, parsed[0].ttlSeconds)
    }

    @Test
    fun followsMultiHopCnameChainAndUsesMinimumChainTtl() {
        val parsed = DnsWireCodec.parseResponse(
            response(listOf(
                Record("example.com", 5, encodeName("alias.example.net"), 80),
                Record("alias.example.net", 5, encodeName("edge.example.org"), 40),
                Record("edge.example.org", 1, byteArrayOf(1, 2, 3, 4), 300)
            )),
            "example.com", DnsRecordType.A, 0x4a21
        )
        assertNotNull(parsed)
        assertEquals(40L, parsed!![0].ttlSeconds)
    }

    @Test
    fun rejectsCnameCycles() {
        val parsed = DnsWireCodec.parseResponse(
            response(listOf(
                Record("example.com", 5, encodeName("alias.example.net")),
                Record("alias.example.net", 5, encodeName("example.com"))
            )),
            "example.com", DnsRecordType.A, 0x4a21
        )
        assertNull(parsed)
    }

    @Test
    fun rejectsConflictingCnameTargets() {
        val parsed = DnsWireCodec.parseResponse(
            response(listOf(
                Record("example.com", 5, encodeName("one.example.net")),
                Record("example.com", 5, encodeName("two.example.net"))
            )),
            "example.com", DnsRecordType.A, 0x4a21
        )
        assertNull(parsed)
    }

    @Test
    fun rejectsMalformedCnameTarget() {
        val parsed = DnsWireCodec.parseResponse(
            response(listOf(Record("example.com", 5, byteArrayOf(0xc0.toByte(), 0x7f)))),
            "example.com", DnsRecordType.A, 0x4a21
        )
        assertNull(parsed)
    }

    @Test
    fun rejectsCnameAndAddressAtSameOwner() {
        val parsed = DnsWireCodec.parseResponse(
            response(listOf(
                Record("example.com", 5, encodeName("edge.example.net")),
                Record("example.com", 1, byteArrayOf(8, 8, 8, 8))
            )),
            "example.com", DnsRecordType.A, 0x4a21
        )
        assertNull(parsed)
    }

    @Test
    fun acceptsNxDomainAsAValidNegativeResponse() {
        val packet = DnsWireCodec.encodeQuery("example.com", DnsRecordType.A, 0x4a21).copyOf().apply {
            this[2] = 0x81.toByte()
            this[3] = 0x83.toByte() // NXDOMAIN
        }
        val parsed = DnsWireCodec.parseResponse(packet, "example.com", DnsRecordType.A, 0x4a21)
        assertNotNull(parsed)
        assertEquals(0, parsed!!.size)
    }

    @Test
    fun distinguishesNxDomainFromNoData() {
        val nxDomainPacket = DnsWireCodec.encodeQuery("example.com", DnsRecordType.A, 0x4a21).copyOf().apply {
            this[2] = 0x81.toByte()
            this[3] = 0x83.toByte()
        }
        assertEquals(
            DnsWireResult.NxDomain(null),
            DnsWireCodec.parseResponseResult(nxDomainPacket, "example.com", DnsRecordType.A, 0x4a21)
        )

        val noDataPacket = DnsWireCodec.encodeQuery("example.com", DnsRecordType.AAAA, 0x4a21).copyOf().apply {
            this[2] = 0x81.toByte()
            this[3] = 0x80.toByte()
        }
        assertEquals(
            DnsWireResult.NoData(null),
            DnsWireCodec.parseResponseResult(noDataPacket, "example.com", DnsRecordType.AAAA, 0x4a21)
        )
    }

    @Test
    fun extractsRfc2308NegativeTtlAsMinimumOfSoaTtlAndMinimum() {
        val packet = response(
            records = emptyList(),
            authority = listOf(Record("example.com", 6, soaData(45), ttl = 120)),
            responseCode = 3
        )
        assertEquals(
            DnsWireResult.NxDomain(45),
            DnsWireCodec.parseResponseResult(packet, "example.com", DnsRecordType.A, 0x4a21)
        )
    }

    @Test
    fun doesNotUseSoaOutsideQueriedNameSuffixOrMalformedSoa() {
        val outsideZone = response(
            records = emptyList(),
            authority = listOf(Record("notexample.com", 6, soaData(45), ttl = 120)),
            responseCode = 3
        )
        assertEquals(
            DnsWireResult.NxDomain(null),
            DnsWireCodec.parseResponseResult(outsideZone, "example.com", DnsRecordType.A, 0x4a21)
        )
        val malformed = response(
            records = emptyList(),
            authority = listOf(Record("example.com", 6, byteArrayOf(1, 2, 3), ttl = 120)),
            responseCode = 3
        )
        assertNull(DnsWireCodec.parseResponseResult(malformed, "example.com", DnsRecordType.A, 0x4a21))
    }

    @Test
    fun returnsTypedPositiveAnswerWithoutChangingLegacyAdapter() {
        val packet = response(DnsRecordType.A, byteArrayOf(8, 8, 8, 8))
        val parsed = DnsWireCodec.parseResponseResult(packet, "example.com", DnsRecordType.A, 0x4a21)
        assertEquals(
            DnsWireResult.Positive(listOf(DnsAnswer(DnsRecordType.A, byteArrayOf(8, 8, 8, 8), 120))),
            parsed
        )
        assertEquals(1, DnsWireCodec.parseResponse(packet, "example.com", DnsRecordType.A, 0x4a21)?.size)
    }

    @Test
    fun rejectsServFailSoResolverCanTryAnotherUpstream() {
        val packet = DnsWireCodec.encodeQuery("example.com", DnsRecordType.A, 0x4a21).copyOf().apply {
            this[2] = 0x81.toByte()
            this[3] = 0x82.toByte() // SERVFAIL
        }
        assertNull(DnsWireCodec.parseResponse(packet, "example.com", DnsRecordType.A, 0x4a21))
    }

    @Test
    fun rejectsForwardDnsCompressionPointer() {
        val packet = response(listOf(
            Record("forward-pointer", DnsRecordType.A.wireValue, byteArrayOf(8, 8, 8, 8))
        ))
        assertNull(DnsWireCodec.parseResponse(packet, "example.com", DnsRecordType.A, 0x4a21))
    }

    @Test
    fun rejectsWrongTransactionIdAndTruncatedAnswer() {
        val packet = response(DnsRecordType.A, byteArrayOf(8, 8, 8, 8))
        assertNull(DnsWireCodec.parseResponse(packet, "example.com", DnsRecordType.A, 0x4a22))
        assertNull(DnsWireCodec.parseResponse(packet.copyOf(packet.size - 1), "example.com", DnsRecordType.A, 0x4a21))
    }

    @Test
    fun rejectsQuestionMismatchAndInvalidHostname() {
        val packet = response(DnsRecordType.A, byteArrayOf(8, 8, 4, 4))
        assertNull(DnsWireCodec.parseResponse(packet, "other.example", DnsRecordType.A, 0x4a21))
        try {
            DnsWireCodec.encodeQuery("bad name.example", DnsRecordType.A, 1)
            throw AssertionError("Invalid hostname must be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }
}
