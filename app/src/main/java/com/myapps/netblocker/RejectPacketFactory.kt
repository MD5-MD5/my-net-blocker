package com.myapps.netblocker

/**
 * Builds rejection packets for traffic read from the VPN tunnel so blocked apps
 * fail fast instead of retrying until timeout. TCP gets a RST, everything else
 * gets an ICMP/ICMPv6 destination-unreachable. Silent drops keep apps retrying
 * and the radio awake, which is what drains the battery.
 *
 * Pure JVM code (no Android dependencies) so it can be unit tested.
 */
object RejectPacketFactory {
    private const val IPPROTO_ICMP = 1
    private const val IPPROTO_TCP = 6
    private const val IPPROTO_ICMPV6 = 58

    private const val FLAG_FIN = 0x01
    private const val FLAG_SYN = 0x02
    private const val FLAG_RST = 0x04
    private const val FLAG_ACK = 0x10

    private const val ICMP_DEST_UNREACH = 3
    private const val ICMP_PORT_UNREACH = 3
    private const val ICMPV6_DEST_UNREACH = 1
    private const val ICMPV6_PORT_UNREACH = 4

    /**
     * Returns the packet to inject back into the tunnel, or null when the
     * packet should just be dropped (fragments, ICMP errors, malformed input).
     */
    fun buildReject(packet: ByteArray, length: Int): ByteArray? {
        if (length < 20 || length > packet.size) return null
        return when (packet[0].toInt() ushr 4 and 0x0F) {
            4 -> buildIPv4Reject(packet, length)
            6 -> buildIPv6Reject(packet, length)
            else -> null
        }
    }

    private fun buildIPv4Reject(packet: ByteArray, length: Int): ByteArray? {
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl) return null
        val totalLength = u16(packet, 2).coerceIn(ihl, length)
        val protocol = packet[9].toInt() and 0xFF
        val fragment = u16(packet, 6)
        val fragmentOffset = fragment and 0x1FFF
        val src = packet.copyOfRange(12, 16)
        val dst = packet.copyOfRange(16, 20)

        // Never answer ICMP error messages, that only creates response loops.
        if (protocol == IPPROTO_ICMP) return null

        if (protocol == IPPROTO_TCP && fragmentOffset == 0 && totalLength >= ihl + 20) {
            return buildTcpResetV4(packet, ihl, totalLength, src, dst)
        }
        if (fragmentOffset != 0) return null
        return buildIcmpUnreachableV4(packet, ihl, totalLength, src, dst)
    }

    private fun buildIPv6Reject(packet: ByteArray, length: Int): ByteArray? {
        if (length < 40) return null
        val payloadLength = u16(packet, 4)
        val totalLength = (40 + payloadLength).coerceAtMost(length)
        if (totalLength < 40) return null
        val nextHeader = packet[6].toInt() and 0xFF
        val src = packet.copyOfRange(8, 24)
        val dst = packet.copyOfRange(24, 40)

        // Never answer ICMPv6 messages, and cannot parse through fragment headers.
        if (nextHeader == IPPROTO_ICMPV6 || nextHeader == 44) return null

        if (nextHeader == IPPROTO_TCP && totalLength >= 40 + 20) {
            return buildTcpResetV6(packet, totalLength, src, dst)
        }
        return buildIcmpUnreachableV6(packet, totalLength, src, dst)
    }

    private fun buildTcpResetV4(
        packet: ByteArray,
        ihl: Int,
        totalLength: Int,
        src: ByteArray,
        dst: ByteArray
    ): ByteArray? {
        val segment = buildTcpReset(packet, ihl, totalLength) ?: return null

        val pseudoHeader = ByteArray(12)
        src.copyInto(pseudoHeader, 0)
        dst.copyInto(pseudoHeader, 4)
        pseudoHeader[8] = 0
        pseudoHeader[9] = IPPROTO_TCP.toByte()
        putU16(pseudoHeader, 10, segment.size)

        putU16(segment, 16, internetChecksum(listOf(pseudoHeader, segment)))

        val ip = ByteArray(20 + segment.size)
        ip[0] = 0x45
        putU16(ip, 2, ip.size)
        ip[8] = 64
        ip[9] = IPPROTO_TCP.toByte()
        dst.copyInto(ip, 12)
        src.copyInto(ip, 16)
        putU16(ip, 10, internetChecksum(listOf(ip.copyOf(20))))
        segment.copyInto(ip, 20)
        return ip
    }

    private fun buildTcpResetV6(
        packet: ByteArray,
        totalLength: Int,
        src: ByteArray,
        dst: ByteArray
    ): ByteArray? {
        val segment = buildTcpReset(packet, 40, totalLength) ?: return null

        val pseudoHeader = ByteArray(40)
        src.copyInto(pseudoHeader, 0)
        dst.copyInto(pseudoHeader, 16)
        putU32(pseudoHeader, 32, segment.size.toLong())
        pseudoHeader[39] = IPPROTO_TCP.toByte()

        putU16(segment, 16, internetChecksum(listOf(pseudoHeader, segment)))

        val ip = ByteArray(40 + segment.size)
        ip[0] = 0x60
        putU16(ip, 4, segment.size)
        ip[6] = IPPROTO_TCP.toByte()
        ip[7] = 64
        dst.copyInto(ip, 8)
        src.copyInto(ip, 24)
        segment.copyInto(ip, 40)
        return ip
    }

    /** RFC 793 reset generation: seq/ack derived from the offending segment. */
    private fun buildTcpReset(
        packet: ByteArray,
        transportOffset: Int,
        totalLength: Int
    ): ByteArray? {
        val srcPort = u16(packet, transportOffset)
        val dstPort = u16(packet, transportOffset + 2)
        val seq = u32(packet, transportOffset + 4)
        val ack = u32(packet, transportOffset + 8)
        val dataOffset = (packet[transportOffset + 12].toInt() ushr 4 and 0x0F) * 4
        if (dataOffset < 20 || totalLength < transportOffset + dataOffset) return null
        val flags = packet[transportOffset + 13].toInt() and 0xFF
        // Never answer a RST with another RST.
        if (flags and FLAG_RST != 0) return null

        val rstSeq: Long
        val rstAck: Long
        val rstFlags: Int
        if (flags and FLAG_ACK != 0) {
            rstSeq = ack
            rstAck = 0
            rstFlags = FLAG_RST
        } else {
            var segmentLen = totalLength - transportOffset - dataOffset
            if (flags and FLAG_SYN != 0) segmentLen++
            if (flags and FLAG_FIN != 0) segmentLen++
            rstSeq = 0
            rstAck = seq + segmentLen
            rstFlags = FLAG_RST or FLAG_ACK
        }

        val segment = ByteArray(20)
        putU16(segment, 0, dstPort)
        putU16(segment, 2, srcPort)
        putU32(segment, 4, rstSeq)
        putU32(segment, 8, rstAck)
        segment[12] = (5 shl 4).toByte()
        segment[13] = rstFlags.toByte()
        return segment
    }

    private fun buildIcmpUnreachableV4(
        packet: ByteArray,
        ihl: Int,
        totalLength: Int,
        src: ByteArray,
        dst: ByteArray
    ): ByteArray {
        val quotedLength = minOf(ihl + 8, totalLength)
        val icmp = ByteArray(8 + quotedLength)
        icmp[0] = ICMP_DEST_UNREACH.toByte()
        icmp[1] = ICMP_PORT_UNREACH.toByte()
        packet.copyInto(icmp, 8, 0, quotedLength)
        putU16(icmp, 2, internetChecksum(listOf(icmp)))

        val ip = ByteArray(20 + icmp.size)
        ip[0] = 0x45
        putU16(ip, 2, ip.size)
        ip[8] = 64
        ip[9] = IPPROTO_ICMP.toByte()
        dst.copyInto(ip, 12)
        src.copyInto(ip, 16)
        putU16(ip, 10, internetChecksum(listOf(ip.copyOf(20))))
        icmp.copyInto(ip, 20)
        return ip
    }

    private fun buildIcmpUnreachableV6(
        packet: ByteArray,
        totalLength: Int,
        src: ByteArray,
        dst: ByteArray
    ): ByteArray {
        val quotedLength = minOf(40 + 8, totalLength)
        val icmp = ByteArray(8 + quotedLength)
        icmp[0] = ICMPV6_DEST_UNREACH.toByte()
        icmp[1] = ICMPV6_PORT_UNREACH.toByte()
        packet.copyInto(icmp, 8, 0, quotedLength)

        val pseudoHeader = ByteArray(40)
        src.copyInto(pseudoHeader, 0)
        dst.copyInto(pseudoHeader, 16)
        putU32(pseudoHeader, 32, icmp.size.toLong())
        pseudoHeader[39] = IPPROTO_ICMPV6.toByte()
        putU16(icmp, 2, internetChecksum(listOf(pseudoHeader, icmp)))

        val ip = ByteArray(40 + icmp.size)
        ip[0] = 0x60
        putU16(ip, 4, icmp.size)
        ip[6] = IPPROTO_ICMPV6.toByte()
        ip[7] = 64
        dst.copyInto(ip, 8)
        src.copyInto(ip, 24)
        icmp.copyInto(ip, 40)
        return ip
    }

    private fun internetChecksum(parts: List<ByteArray>): Int {
        var sum = 0L
        for (part in parts) {
            var i = 0
            while (i + 1 < part.size) {
                sum += u16(part, i)
                i += 2
            }
            if (part.size and 1 == 1) {
                sum += (part[part.size - 1].toInt() and 0xFF) shl 8
            }
        }
        while (sum ushr 16 != 0L) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return ((sum xor 0xFFFF) and 0xFFFF).toInt()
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
}
