package com.novaping.app

/** Codec for IPv4 ICMP Echo packets carried by Linux ping datagram sockets. */
internal object IcmpEchoPacketCodec {
    private const val HEADER_SIZE = 8

    fun createEchoRequest(sequence: Int, nonce: ByteArray): ByteArray {
        require(sequence in 1..0xFFFF)
        require(nonce.size >= 16)
        return ByteArray(HEADER_SIZE + nonce.size).apply {
            this[0] = 8 // ICMP_ECHO
            this[1] = 0
            // The kernel assigns the socket identifier and recomputes checksum.
            this[4] = 0
            this[5] = 0
            this[6] = (sequence ushr 8).toByte()
            this[7] = sequence.toByte()
            nonce.copyInto(this, HEADER_SIZE)
        }
    }

    fun isMatchingEchoReply(
        packet: ByteArray,
        length: Int,
        expectedSequence: Int,
        expectedIdentifier: Int,
        expectedNonce: ByteArray
    ): Boolean {
        if (length < HEADER_SIZE + 16 || length > packet.size) return false
        if ((packet[0].toInt() and 0xFF) != 0) return false // ICMP_ECHOREPLY
        if ((packet[1].toInt() and 0xFF) != 0) return false
        if (readU16(packet, 4) != expectedIdentifier) return false
        if (readU16(packet, 6) != expectedSequence) return false
        if (length != HEADER_SIZE + expectedNonce.size) return false
        for (index in expectedNonce.indices) {
            if (packet[HEADER_SIZE + index] != expectedNonce[index]) return false
        }
        return true
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
}
