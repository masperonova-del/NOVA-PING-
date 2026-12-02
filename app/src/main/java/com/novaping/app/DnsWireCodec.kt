package com.novaping.app

import java.net.IDN
import java.nio.charset.StandardCharsets

internal enum class DnsRecordType(val wireValue: Int) {
    A(1), AAAA(28)
}

internal sealed interface DnsWireResult {
    data class Positive(val answers: List<DnsAnswer>) : DnsWireResult
    data class NxDomain(val negativeTtlSeconds: Long?) : DnsWireResult
    data class NoData(val negativeTtlSeconds: Long?) : DnsWireResult
}

internal data class DnsAnswer(val type: DnsRecordType, val addressBytes: ByteArray, val ttlSeconds: Long) {
    init {
        require(addressBytes.size == if (type == DnsRecordType.A) 4 else 16)
        require(ttlSeconds >= 0)
    }
    override fun equals(other: Any?) = other is DnsAnswer && type == other.type &&
        addressBytes.contentEquals(other.addressBytes) && ttlSeconds == other.ttlSeconds
    override fun hashCode() = 31 * (31 * type.hashCode() + addressBytes.contentHashCode()) + ttlSeconds.hashCode()
}

/** Strict wire codec for single-question DNS A/AAAA queries and CNAME-backed address answers. */
internal object DnsWireCodec {
    private const val HEADER = 12
    private const val CLASS_IN = 1
    private const val TYPE_CNAME = 5
    private const val TYPE_SOA = 6
    private const val MAX_RECORDS = 512
    private const val MAX_CNAME_HOPS = 16

    fun encodeQuery(hostname: String, type: DnsRecordType, transactionId: Int): ByteArray {
        require(transactionId in 0..65535)
        val name = normalizeHostname(hostname)
        val question = ArrayList<Byte>()
        name.split('.').forEach { label ->
            val bytes = label.toByteArray(StandardCharsets.US_ASCII)
            require(bytes.size in 1..63)
            question.add(bytes.size.toByte())
            bytes.forEach(question::add)
        }
        question.add(0)
        question.add((type.wireValue ushr 8).toByte())
        question.add(type.wireValue.toByte())
        question.add(0)
        question.add(CLASS_IN.toByte())
        return ByteArray(HEADER + question.size).also {
            putU16(it, 0, transactionId)
            putU16(it, 2, 0x0100)
            putU16(it, 4, 1)
            question.toByteArray().copyInto(it, HEADER)
        }
    }

    /** True only for a matching DNS response header that explicitly requests TCP retry. */
    fun isTruncatedResponse(packet: ByteArray, expectedTransactionId: Int): Boolean {
        if (packet.size < HEADER || expectedTransactionId !in 0..65535) return false
        if (u16(packet, 0) != expectedTransactionId) return false
        val flags = u16(packet, 2)
        return (flags and 0x8000) != 0 &&
            (flags and 0x7800) == 0 &&
            (flags and 0x0200) != 0
    }

    /** Compatibility adapter: negative DNS answers remain empty lists for existing callers. */
    fun parseResponse(packet: ByteArray, expectedHostname: String, expectedType: DnsRecordType, expectedTransactionId: Int): List<DnsAnswer>? =
        when (val result = parseResponseResult(packet, expectedHostname, expectedType, expectedTransactionId)) {
            is DnsWireResult.Positive -> result.answers
            is DnsWireResult.NxDomain, is DnsWireResult.NoData -> emptyList()
            null -> null
        }

    /** Keeps valid negative DNS answers distinct from malformed or failed responses. */
    fun parseResponseResult(packet: ByteArray, expectedHostname: String, expectedType: DnsRecordType, expectedTransactionId: Int): DnsWireResult? {
        if (packet.size < HEADER || expectedTransactionId !in 0..65535 || u16(packet, 0) != expectedTransactionId) return null
        val flags = u16(packet, 2)
        val responseCode = flags and 0x000f
        // NXDOMAIN (3) is a valid negative answer, not an upstream transport failure.
        // Other non-zero response codes remain failures so the resolver can try another upstream.
        if ((flags and 0x8000) == 0 || (flags and 0x7800) != 0 ||
            (flags and 0x0200) != 0 || responseCode !in setOf(0, 3)) return null
        val qd = u16(packet, 4)
        val an = u16(packet, 6)
        val ns = u16(packet, 8)
        val ar = u16(packet, 10)
        if (qd != 1 || an > MAX_RECORDS || ns > MAX_RECORDS || ar > MAX_RECORDS) return null

        val expected = runCatching { normalizeHostname(expectedHostname) }.getOrNull() ?: return null
        val question = decodeName(packet, HEADER) ?: return null
        var offset = question.nextOffset
        if (question.name != expected || offset + 4 > packet.size ||
            u16(packet, offset) != expectedType.wireValue || u16(packet, offset + 2) != CLASS_IN) return null
        offset += 4

        val addressRecords = ArrayList<Pair<String, DnsAnswer>>()
        val cnameTargets = HashMap<String, Pair<String, Long>>()
        repeat(an) {
            val owner = decodeName(packet, offset) ?: return null
            offset = owner.nextOffset
            if (offset + 10 > packet.size) return null
            val type = u16(packet, offset)
            val klass = u16(packet, offset + 2)
            val ttl = u32(packet, offset + 4)
            val length = u16(packet, offset + 8)
            offset += 10
            if (offset + length > packet.size) return null
            val rdataStart = offset
            val rdataEnd = offset + length

            if (klass == CLASS_IN && type == TYPE_CNAME) {
                val decodedTarget = decodeName(packet, rdataStart) ?: return null
                if (decodedTarget.nextOffset != rdataEnd) return null
                val target = runCatching { normalizeHostname(decodedTarget.name) }.getOrNull() ?: return null
                val previous = cnameTargets[owner.name]
                if (previous != null && previous.first != target) return null
                cnameTargets[owner.name] = target to minOf(previous?.second ?: ttl, ttl)
            } else if (klass == CLASS_IN && type == expectedType.wireValue) {
                val required = if (expectedType == DnsRecordType.A) 4 else 16
                if (length != required) return null
                addressRecords.add(owner.name to DnsAnswer(
                    expectedType,
                    packet.copyOfRange(rdataStart, rdataEnd),
                    ttl
                ))
            }
            offset = rdataEnd
        }
        var negativeTtlSeconds: Long? = null
        repeat(ns) {
            val owner = decodeName(packet, offset) ?: return null
            offset = owner.nextOffset
            if (offset + 10 > packet.size) return null
            val type = u16(packet, offset)
            val klass = u16(packet, offset + 2)
            val ttl = u32(packet, offset + 4)
            val length = u16(packet, offset + 8)
            offset += 10
            val rdataStart = offset
            val rdataEnd = offset + length
            if (rdataEnd > packet.size) return null
            if (klass == CLASS_IN && type == TYPE_SOA) {
                val mname = decodeName(packet, rdataStart) ?: return null
                if (mname.nextOffset > rdataEnd) return null
                val rname = decodeName(packet, mname.nextOffset) ?: return null
                if (rname.nextOffset + 20 != rdataEnd) return null
                val minimum = u32(packet, rname.nextOffset + 16)
                // RFC 2308: negative TTL is min(SOA RR TTL, SOA.MINIMUM).
                // Accept only an SOA whose owner is the queried name or its parent zone.
                if (isDnsAncestorOrSelf(owner.name, expected)) {
                    val candidate = minOf(ttl, minimum)
                    negativeTtlSeconds = minOf(negativeTtlSeconds ?: candidate, candidate)
                }
            }
            offset = rdataEnd
        }
        repeat(ar) {
            val owner = decodeName(packet, offset) ?: return null
            offset = owner.nextOffset
            if (offset + 10 > packet.size) return null
            val length = u16(packet, offset + 8)
            offset += 10
            if (offset + length > packet.size) return null
            offset += length
        }
        if (offset != packet.size) return null

        // Follow only the alias chain rooted at the original question. Cycles and
        // excessive indirection are rejected rather than returning a partial answer.
        var current = expected
        var chainTtl = Long.MAX_VALUE
        val visited = HashSet<String>()
        var hops = 0
        while (true) {
            val cname = cnameTargets[current] ?: break
            if (!visited.add(current) || hops++ >= MAX_CNAME_HOPS) return null
            if (addressRecords.any { it.first == current }) return null
            chainTtl = minOf(chainTtl, cname.second)
            current = cname.first
        }
        if (!visited.add(current)) return null
        val answers = addressRecords.asSequence()
            .filter { it.first == current }
            .map { (_, answer) ->
                if (chainTtl == Long.MAX_VALUE) answer
                else answer.copy(ttlSeconds = minOf(answer.ttlSeconds, chainTtl))
            }
            .toList()
        return when {
            responseCode == 3 -> DnsWireResult.NxDomain(if (cnameTargets.isEmpty()) negativeTtlSeconds else null)
            answers.isEmpty() -> DnsWireResult.NoData(if (cnameTargets.isEmpty()) negativeTtlSeconds else null)
            else -> DnsWireResult.Positive(answers)
        }
    }

    fun normalizeHostname(hostname: String): String {
        val input = hostname.trim().removeSuffix(".")
        require(input.isNotEmpty() && input.length <= 253)
        require(!input.contains('/') && !input.contains(':') && !input.contains('@'))
        val ascii = IDN.toASCII(input, IDN.USE_STD3_ASCII_RULES).lowercase()
        require(ascii.length <= 253 && ascii.split('.').all { it.isNotEmpty() && it.length <= 63 })
        require(ascii.split('.').none { it.startsWith('-') || it.endsWith('-') })
        return ascii
    }

    private fun isDnsAncestorOrSelf(zone: String, name: String): Boolean =
        name == zone || name.endsWith(".$zone")

    private data class DecodedName(val name: String, val nextOffset: Int)

    private fun decodeName(packet: ByteArray, start: Int): DecodedName? {
        if (start !in packet.indices) return null
        val labels = ArrayList<String>()
        val visited = HashSet<Int>()
        var cursor = start
        var next = -1
        var jumps = 0
        var wireLength = 1
        while (true) {
            if (cursor !in packet.indices) return null
            val length = u8(packet, cursor)
            if ((length and 0xc0) == 0xc0) {
                if (cursor + 1 >= packet.size || jumps++ >= 16) return null
                val pointer = ((length and 0x3f) shl 8) or u8(packet, cursor + 1)
                // RFC 1035 compression pointers reference a prior occurrence.
                // Reject forward/self references before following attacker-controlled offsets.
                if (pointer >= cursor || pointer !in packet.indices || !visited.add(pointer)) return null
                if (next == -1) next = cursor + 2
                cursor = pointer
                continue
            }
            if ((length and 0xc0) != 0 || length > 63) return null
            cursor++
            if (length == 0) {
                if (next == -1) next = cursor
                break
            }
            if (cursor + length > packet.size) return null
            wireLength += length + 1
            if (wireLength > 255) return null
            val bytes = packet.copyOfRange(cursor, cursor + length)
            if (bytes.any { (it.toInt() and 0xff) !in 0x21..0x7e }) return null
            labels.add(String(bytes, StandardCharsets.US_ASCII).lowercase())
            cursor += length
        }
        return DecodedName(labels.joinToString("."), next)
    }

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xff
    private fun u16(b: ByteArray, o: Int) = (u8(b, o) shl 8) or u8(b, o + 1)
    private fun u32(b: ByteArray, o: Int) = (u16(b, o).toLong() shl 16) or u16(b, o + 2).toLong()
    private fun putU16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 8).toByte()
        b[o + 1] = v.toByte()
    }
}
