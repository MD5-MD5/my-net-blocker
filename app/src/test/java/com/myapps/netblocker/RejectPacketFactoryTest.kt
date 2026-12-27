package com.myapps.netblocker

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RejectPacketFactoryTest {

    @Test
    fun tcpSynGetsResetAck() {
        val syn = ipv4Tcp(flags = 0x02, seq = 1000, ack = 0)
        val reject = RejectPacketFactory.buildReject(syn, syn.size)!!

        assertEquals(0x45, reject[0].toInt() and 0xFF)
        assertEquals(40, u16(reject, 2))
        assertEquals(6, reject[9].toInt())
        assertArrayEquals(DST_IP, reject.copyOfRange(12, 16))
        assertArrayEquals(SRC_IP, reject.copyOfRange(16, 20))
        assertTrue(ipv4HeaderChecksumValid(reject))

        assertEquals(443, u16(reject, 20))
        assertEquals(12345, u16(reject, 22))
        assertEquals(0L, u32(reject, 24))
        assertEquals(1001L, u32(reject, 28))
        assertEquals(0x14, reject[33].toInt() and 0xFF)
        assertTrue(tcpV4ChecksumValid(reject))
    }

    @Test
    fun tcpAckSegmentGetsResetWithSeqFromAck() {
        val data = ipv4Tcp(flags = 0x10, seq = 1000, ack = 5000)
        val reject = RejectPacketFactory.buildReject(data, data.size)!!

        assertEquals(0x04, reject[33].toInt() and 0xFF)
        assertEquals(5000L, u32(reject, 24))
        assertEquals(0L, u32(reject, 28))
        assertTrue(tcpV4ChecksumValid(reject))
    }

    @Test
    fun tcpResetGetsNoReply() {
        val reset = ipv4Tcp(flags = 0x04, seq = 1000, ack = 0)
        assertNull(RejectPacketFactory.buildReject(reset, reset.size))
    }

    @Test
    fun udpGetsIcmpPortUnreachable() {
        val udp = ipv4Udp()
        val reject = RejectPacketFactory.buildReject(udp, udp.size)!!

        assertEquals(1, reject[9].toInt())
        assertEquals(56, u16(reject, 2))
        assertArrayEquals(DST_IP, reject.copyOfRange(12, 16))
        assertArrayEquals(SRC_IP, reject.copyOfRange(16, 20))
        assertTrue(ipv4HeaderChecksumValid(reject))

        assertEquals(3, reject[20].toInt())
        assertEquals(3, reject[21].toInt())
        assertTrue(checksumValid(reject.copyOfRange(20, reject.size)))
        // Quote = original IP header + first 8 bytes of transport header.
        assertArrayEquals(udp.copyOfRange(0, 28), reject.copyOfRange(28, 56))
    }

    @Test
    fun icmpEchoGetsNoReply() {
        val icmp = ipv4Icmp()
        assertNull(RejectPacketFactory.buildReject(icmp, icmp.size))
    }

    @Test
    fun nonFirstFragmentGetsNoReply() {
        val fragment = ipv4Udp()
        putU16(fragment, 6, 0x0001)
        assertNull(RejectPacketFactory.buildReject(fragment, fragment.size))
    }

    @Test
    fun ipv6TcpSynGetsResetAck() {
        val syn = ipv6Tcp(flags = 0x02, seq = 1000, ack = 0)
        val reject = RejectPacketFactory.buildReject(syn, syn.size)!!

        assertEquals(0x60, reject[0].toInt() and 0xF0)
        assertEquals(20, u16(reject, 4))
        assertEquals(6, reject[6].toInt())
        assertArrayEquals(DST_IP6, reject.copyOfRange(8, 24))
        assertArrayEquals(SRC_IP6, reject.copyOfRange(24, 40))

        assertEquals(443, u16(reject, 40))
        assertEquals(12345, u16(reject, 42))
        assertEquals(0L, u32(reject, 44))
        assertEquals(1001L, u32(reject, 48))
        assertEquals(0x14, reject[53].toInt() and 0xFF)
        assertTrue(tcpV6ChecksumValid(reject))
    }

    @Test
    fun ipv6UdpGetsIcmpv6PortUnreachable() {
        val udp = ipv6Udp()
        val reject = RejectPacketFactory.buildReject(udp, udp.size)!!

        assertEquals(58, reject[6].toInt())
        assertEquals(1, reject[40].toInt())
        assertEquals(4, reject[41].toInt())
        assertArrayEquals(DST_IP6, reject.copyOfRange(8, 24))
        assertArrayEquals(SRC_IP6, reject.copyOfRange(24, 40))
        assertTrue(icmpv6ChecksumValid(reject))
        assertArrayEquals(udp.copyOfRange(0, 48), reject.copyOfRange(48, 96))
    }

    @Test
    fun ipv6Icmpv6EchoGetsNoReply() {
        val icmp = ipv6Icmpv6()
        assertNull(RejectPacketFactory.buildReject(icmp, icmp.size))
    }

    @Test
    fun malformedInputGetsNoReply() {
        assertNull(RejectPacketFactory.buildReject(ByteArray(10), 10))
        assertNull(RejectPacketFactory.buildReject(ByteArray(40), 40))
        val bogusVersion = ByteArray(40)
        bogusVersion[0] = 0x70
        assertNull(RejectPacketFactory.buildReject(bogusVersion, 40))
    }

    private fun ipv4Tcp(flags: Int, seq: Long, ack: Long): ByteArray {
        val packet = ByteArray(40)
        packet[0] = 0x45
        putU16(packet, 2, 40)
        packet[8] = 64
        packet[9] = 6
        SRC_IP.copyInto(packet, 12)
        DST_IP.copyInto(packet, 16)
        putU16(packet, 20, 12345)
        putU16(packet, 22, 443)
        putU32(packet, 24, seq)
        putU32(packet, 28, ack)
        packet[32] = (5 shl 4).toByte()
        packet[33] = flags.toByte()
        return packet
    }

    private fun ipv4Udp(): ByteArray {
        val packet = ByteArray(32)
        packet[0] = 0x45
        putU16(packet, 2, 32)
        packet[8] = 64
        packet[9] = 17
        SRC_IP.copyInto(packet, 12)
        DST_IP.copyInto(packet, 16)
        putU16(packet, 20, 5353)
        putU16(packet, 22, 53)
        putU16(packet, 24, 12)
        return packet
    }

    private fun ipv4Icmp(): ByteArray {
        val packet = ByteArray(28)
        packet[0] = 0x45
        putU16(packet, 2, 28)
        packet[8] = 64
        packet[9] = 1
        SRC_IP.copyInto(packet, 12)
        DST_IP.copyInto(packet, 16)
        packet[20] = 8
        return packet
    }

    private fun ipv6Tcp(flags: Int, seq: Long, ack: Long): ByteArray {
        val packet = ByteArray(60)
        packet[0] = 0x60
        putU16(packet, 4, 20)
        packet[6] = 6
        packet[7] = 64
        SRC_IP6.copyInto(packet, 8)
        DST_IP6.copyInto(packet, 24)
        putU16(packet, 40, 12345)
        putU16(packet, 42, 443)
        putU32(packet, 44, seq)
        putU32(packet, 48, ack)
        packet[52] = (5 shl 4).toByte()
        packet[53] = flags.toByte()
        return packet
    }

    private fun ipv6Udp(): ByteArray {
        val packet = ByteArray(52)
        packet[0] = 0x60
        putU16(packet, 4, 12)
        packet[6] = 17
        packet[7] = 64
        SRC_IP6.copyInto(packet, 8)
        DST_IP6.copyInto(packet, 24)
        putU16(packet, 40, 5353)
        putU16(packet, 42, 53)
        putU16(packet, 44, 12)
        return packet
    }

    private fun ipv6Icmpv6(): ByteArray {
        val packet = ByteArray(48)
        packet[0] = 0x60
        putU16(packet, 4, 8)
        packet[6] = 58
        packet[7] = 64
        SRC_IP6.copyInto(packet, 8)
        DST_IP6.copyInto(packet, 24)
        packet[40] = 128.toByte()
        return packet
    }

    private fun ipv4HeaderChecksumValid(packet: ByteArray): Boolean =
        checksumValid(packet.copyOf(20))

    private fun tcpV4ChecksumValid(packet: ByteArray): Boolean {
        val pseudo = ByteArray(12)
        packet.copyInto(pseudo, 0, 12, 16)
        packet.copyInto(pseudo, 4, 16, 20)
        pseudo[9] = 6
        putU16(pseudo, 10, 20)
        return checksumValid(packet.copyOfRange(20, 40), pseudo)
    }

    private fun tcpV6ChecksumValid(packet: ByteArray): Boolean {
        val pseudo = ByteArray(40)
        packet.copyInto(pseudo, 0, 8, 24)
        packet.copyInto(pseudo, 16, 24, 40)
        putU32(pseudo, 32, 20)
        pseudo[39] = 6
        return checksumValid(packet.copyOfRange(40, 60), pseudo)
    }

    private fun icmpv6ChecksumValid(packet: ByteArray): Boolean {
        val icmp = packet.copyOfRange(40, packet.size)
        val pseudo = ByteArray(40)
        packet.copyInto(pseudo, 0, 8, 24)
        packet.copyInto(pseudo, 16, 24, 40)
        putU32(pseudo, 32, icmp.size.toLong())
        pseudo[39] = 58
        return checksumValid(icmp, pseudo)
    }

    /** True when the one's-complement sum over [pseudoHeader, bytes] folds to 0xFFFF. */
    private fun checksumValid(bytes: ByteArray, pseudoHeader: ByteArray? = null): Boolean {
        var sum = 0L
        fun add(part: ByteArray) {
            var i = 0
            while (i + 1 < part.size) {
                sum += u16(part, i).toLong()
                i += 2
            }
            if (part.size and 1 == 1) {
                sum += (part[part.size - 1].toInt() and 0xFF).toLong() shl 8
            }
        }
        if (pseudoHeader != null) add(pseudoHeader)
        add(bytes)
        while (sum ushr 16 != 0L) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum == 0xFFFFL
    }

    private fun u16(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)

    private fun u32(buffer: ByteArray, offset: Int): Long =
        (u16(buffer, offset).toLong() shl 16) or u16(buffer, offset + 2).toLong()

    private fun putU16(buffer: ByteArray, offset: Int, value: Int) {
        buffer[offset] = (value ushr 8 and 0xFF).toByte()
        buffer[offset + 1] = (value and 0xFF).toByte()
    }

    private fun putU32(buffer: ByteArray, offset: Int, value: Long) {
        putU16(buffer, offset, (value ushr 16 and 0xFFFF).toInt())
        putU16(buffer, offset + 2, (value and 0xFFFF).toInt())
    }

    companion object {
        private fun bytes(vararg values: Int): ByteArray =
            ByteArray(values.size) { values[it].toByte() }

        val SRC_IP = bytes(192, 168, 1, 5)
        val DST_IP = bytes(93, 184, 216, 34)
        val SRC_IP6 = bytes(0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
        val DST_IP6 = bytes(0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2)
    }
}
