package com.novaping.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IcmpEchoPacketCodecTest {
    private val nonce = ByteArray(16) { (it + 1).toByte() }

    private fun reply(type: Int = 0, code: Int = 0, identifier: Int = 0x1234,
        sequence: Int = 7, payload: ByteArray = nonce): ByteArray =
        ByteArray(8 + payload.size).apply {
            this[0] = type.toByte()
            this[1] = code.toByte()
            this[4] = (identifier ushr 8).toByte()
            this[5] = identifier.toByte()
            this[6] = (sequence ushr 8).toByte()
            this[7] = sequence.toByte()
            payload.copyInto(this, 8)
        }

    @Test fun buildsEchoRequestWithExpectedHeaderAndNonce() {
        val packet = IcmpEchoPacketCodec.createEchoRequest(7, nonce)
        assertTrue(packet.size == 24)
        assertTrue((packet[0].toInt() and 0xFF) == 8)
        assertTrue((packet[1].toInt() and 0xFF) == 0)
        assertTrue((packet[7].toInt() and 0xFF) == 7)
        assertTrue(packet.copyOfRange(8, 24).contentEquals(nonce))
    }

    @Test fun acceptsOnlyMatchingEchoReply() {
        assertTrue(IcmpEchoPacketCodec.isMatchingEchoReply(reply(), 24, 7, 0x1234, nonce))
    }

    @Test fun rejectsWrongTypeCodeIdentifierSequenceNonceAndLength() {
        assertFalse(IcmpEchoPacketCodec.isMatchingEchoReply(reply(type = 8), 24, 7, 0x1234, nonce))
        assertFalse(IcmpEchoPacketCodec.isMatchingEchoReply(reply(code = 1), 24, 7, 0x1234, nonce))
        assertFalse(IcmpEchoPacketCodec.isMatchingEchoReply(reply(identifier = 2), 24, 7, 0x1234, nonce))
        assertFalse(IcmpEchoPacketCodec.isMatchingEchoReply(reply(sequence = 8), 24, 7, 0x1234, nonce))
        assertFalse(IcmpEchoPacketCodec.isMatchingEchoReply(reply(payload = ByteArray(16)), 24, 7, 0x1234, nonce))
        assertFalse(IcmpEchoPacketCodec.isMatchingEchoReply(reply(), 12, 7, 0x1234, nonce))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsZeroSequence() { IcmpEchoPacketCodec.createEchoRequest(0, nonce) }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsShortNonce() { IcmpEchoPacketCodec.createEchoRequest(1, ByteArray(8)) }
}
