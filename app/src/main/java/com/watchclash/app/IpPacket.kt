package com.watchclash.app

/**
 * IP/TCP/UDP 数据包解析与构造工具。
 * 支持 IPv4 与 IPv6（无扩展头或常见扩展头）。
 */
object IpPacket {
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    const val TCP_FIN = 0x01
    const val TCP_SYN = 0x02
    const val TCP_RST = 0x04
    const val TCP_PSH = 0x08
    const val TCP_ACK = 0x10

    data class IpHeader(
        val version: Int,
        val protocol: Int,
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val ttl: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    data class TcpHeader(
        val srcPort: Int,
        val dstPort: Int,
        val seq: Int,
        val ack: Int,
        val flags: Int,
        val headerLen: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
        val window: Int,
        val mss: Int,
    )

    data class UdpHeader(
        val srcPort: Int,
        val dstPort: Int,
        val length: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    fun parseIp(packet: ByteArray, length: Int): IpHeader? {
        if (length < 20) return null
        val version = (packet[0].toInt() shr 4) and 0xF
        return when (version) {
            4 -> parseIpv4(packet, length)
            6 -> parseIpv6(packet, length)
            else -> null
        }
    }

    private fun parseIpv4(packet: ByteArray, length: Int): IpHeader? {
        if (length < 20) return null
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl) return null
        val totalLen = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
        val frag = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
        // 丢弃分片（非首片没有传输层端口，无法中继）
        if ((frag and 0x3FFF) != 0) return null
        val protocol = packet[9].toInt() and 0xFF
        val ttl = packet[8].toInt() and 0xFF
        val src = packet.copyOfRange(12, 16)
        val dst = packet.copyOfRange(16, 20)
        val payloadOffset = ihl
        val payloadLength = totalLen - ihl
        if (payloadLength < 0) return null
        // 以实际读取长度为上限：totalLen 字段异常（损坏/伪造）时若直接采用，
        // 后续 copyOfRange 会越界抛异常，进而拖垮整条 TUN 读循环导致 VPN 意外停止。
        val actualPayload = minOf(payloadLength, length - ihl)
        return IpHeader(4, protocol, src, dst, ttl, payloadOffset, actualPayload)
    }

    private fun parseIpv6(packet: ByteArray, length: Int): IpHeader? {
        if (length < 40) return null
        val payloadLen = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        var nextHeader = packet[6].toInt() and 0xFF
        val ttl = packet[7].toInt() and 0xFF
        val src = packet.copyOfRange(8, 24)
        val dst = packet.copyOfRange(24, 40)
        var offset = 40
        var guard = 0
        while (guard++ < 8) {
            when (nextHeader) {
                PROTO_TCP, PROTO_UDP -> {
                    val payloadLength = payloadLen - (offset - 40)
                    if (payloadLength < 0) return null
                    // 同样以实际读取长度为上限，防止长度字段异常导致越界
                    val actualPayload = minOf(payloadLength, length - offset)
                    return IpHeader(6, nextHeader, src, dst, ttl, offset, actualPayload)
                }
                44 -> { // Fragment
                    if (offset + 8 > length) return null
                    val fragOff = ((packet[offset + 2].toInt() and 0xFF) shl 8) or (packet[offset + 3].toInt() and 0xFF)
                    if ((fragOff and 0xFFF8) != 0) return null
                    nextHeader = packet[offset].toInt() and 0xFF
                    offset += 8
                }
                0, 43, 60 -> { // Hop-by-Hop / Routing / Destination
                    if (offset + 2 > length) return null
                    val hdrLen = ((packet[offset + 1].toInt() and 0xFF) + 1) * 8
                    nextHeader = packet[offset].toInt() and 0xFF
                    offset += hdrLen
                }
                51 -> { // AH
                    if (offset + 2 > length) return null
                    val hdrLen = ((packet[offset + 1].toInt() and 0xFF) + 2) * 4
                    nextHeader = packet[offset].toInt() and 0xFF
                    offset += hdrLen
                }
                else -> return null
            }
        }
        return null
    }

    fun parseTcp(packet: ByteArray, hdr: IpHeader): TcpHeader? {
        val off = hdr.payloadOffset
        if (hdr.payloadLength < 20) return null
        val srcPort = ((packet[off].toInt() and 0xFF) shl 8) or (packet[off + 1].toInt() and 0xFF)
        val dstPort = ((packet[off + 2].toInt() and 0xFF) shl 8) or (packet[off + 3].toInt() and 0xFF)
        val seq = readInt(packet, off + 4)
        val ack = readInt(packet, off + 8)
        val dataOffset = ((packet[off + 12].toInt() shr 4) and 0xF) * 4
        val flags = packet[off + 13].toInt() and 0xFF
        val window = ((packet[off + 14].toInt() and 0xFF) shl 8) or (packet[off + 15].toInt() and 0xFF)
        if (dataOffset < 20) return null
        val payloadLength = hdr.payloadLength - dataOffset
        if (payloadLength < 0) return null
        var mss = 0
        if (dataOffset > 20) {
            var opt = off + 20
            val optEnd = off + dataOffset
            while (opt < optEnd) {
                val kind = packet[opt].toInt() and 0xFF
                if (kind == 0) break
                if (kind == 1) { opt++; continue }
                if (opt + 1 >= optEnd) break
                val optLen = packet[opt + 1].toInt() and 0xFF
                if (optLen < 2) break
                if (kind == 2 && optLen == 4 && opt + 3 < optEnd) {
                    mss = ((packet[opt + 2].toInt() and 0xFF) shl 8) or (packet[opt + 3].toInt() and 0xFF)
                }
                opt += optLen
            }
        }
        return TcpHeader(
            srcPort, dstPort, seq, ack, flags, dataOffset,
            off + dataOffset, payloadLength, window, mss,
        )
    }

    fun parseUdp(packet: ByteArray, hdr: IpHeader): UdpHeader? {
        val off = hdr.payloadOffset
        if (hdr.payloadLength < 8) return null
        val srcPort = ((packet[off].toInt() and 0xFF) shl 8) or (packet[off + 1].toInt() and 0xFF)
        val dstPort = ((packet[off + 2].toInt() and 0xFF) shl 8) or (packet[off + 3].toInt() and 0xFF)
        val udpLen = ((packet[off + 4].toInt() and 0xFF) shl 8) or (packet[off + 5].toInt() and 0xFF)
        val declared = udpLen - 8
        if (declared < 0) return null
        // 关键：用 IP 层实际 payload 长度兜底。UDP 头里的长度字段可能异常/被伪造，
        // 若直接采用 declared，后续 handleUdp 的 copyOfRange 会越界抛异常，
        // 进而拖垮整条 TUN 读循环导致 VPN 意外停止。
        val payloadLength = minOf(declared, hdr.payloadLength - 8)
        return UdpHeader(srcPort, dstPort, udpLen, off + 8, payloadLength)
    }

    private fun readInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    // ---------------- 构造 ----------------

    // 多个 TcpRelay/UdpRelay 线程会并发构造报文，IP identification 计数器必须原子递增，
    // 否则存在数据竞争（重复/回退的 ID）。
    private val identCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private fun nextIdent(): Int = identCounter.incrementAndGet() and 0xFFFF

    /** 构造 TCP 报文（含 IP 头），mss > 0 时附加 MSS 选项（用于 SYN-ACK）。 */
    fun buildTcpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seq: Int,
        ack: Int,
        flags: Int,
        window: Int,
        payload: ByteArray?,
        mss: Int = 0,
    ): ByteArray {
        val optLen = if (mss > 0) 4 else 0
        val headerLen = 20 + optLen
        val tcp = ByteArray(headerLen + (payload?.size ?: 0))
        tcp[0] = ((srcPort shr 8) and 0xFF).toByte()
        tcp[1] = (srcPort and 0xFF).toByte()
        tcp[2] = ((dstPort shr 8) and 0xFF).toByte()
        tcp[3] = (dstPort and 0xFF).toByte()
        writeInt(tcp, 4, seq)
        writeInt(tcp, 8, ack)
        tcp[12] = ((headerLen / 4) shl 4).toByte()
        tcp[13] = flags.toByte()
        tcp[14] = ((window shr 8) and 0xFF).toByte()
        tcp[15] = (window and 0xFF).toByte()
        if (mss > 0) {
            tcp[20] = 2 // kind = MSS
            tcp[21] = 4 // length
            tcp[22] = ((mss shr 8) and 0xFF).toByte()
            tcp[23] = (mss and 0xFF).toByte()
        }
        payload?.let { System.arraycopy(it, 0, tcp, headerLen, it.size) }
        val sum = transportChecksum(srcIp, dstIp, PROTO_TCP, tcp)
        tcp[16] = ((sum shr 8) and 0xFF).toByte()
        tcp[17] = (sum and 0xFF).toByte()
        return wrapIp(srcIp, dstIp, PROTO_TCP, tcp)
    }

    /** 构造 UDP 报文（含 IP 头）。 */
    fun buildUdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
    ): ByteArray {
        val udp = ByteArray(8 + payload.size)
        udp[0] = ((srcPort shr 8) and 0xFF).toByte()
        udp[1] = (srcPort and 0xFF).toByte()
        udp[2] = ((dstPort shr 8) and 0xFF).toByte()
        udp[3] = (dstPort and 0xFF).toByte()
        val udpLen = 8 + payload.size
        udp[4] = ((udpLen shr 8) and 0xFF).toByte()
        udp[5] = (udpLen and 0xFF).toByte()
        System.arraycopy(payload, 0, udp, 8, payload.size)
        val sum = transportChecksum(srcIp, dstIp, PROTO_UDP, udp)
        udp[6] = ((sum shr 8) and 0xFF).toByte()
        udp[7] = (sum and 0xFF).toByte()
        return wrapIp(srcIp, dstIp, PROTO_UDP, udp)
    }

    private fun wrapIp(srcIp: ByteArray, dstIp: ByteArray, protocol: Int, payload: ByteArray): ByteArray {
        val isV4 = srcIp.size == 4
        val ipLen = if (isV4) 20 else 40
        val packet = ByteArray(ipLen + payload.size)
        if (isV4) {
            packet[0] = 0x45.toByte()
            val total = packet.size
            packet[2] = ((total shr 8) and 0xFF).toByte()
            packet[3] = (total and 0xFF).toByte()
            val ident = nextIdent()
            packet[4] = ((ident shr 8) and 0xFF).toByte()
            packet[5] = (ident and 0xFF).toByte()
            packet[6] = 0x40.toByte() // DF
            packet[7] = 0
            packet[8] = 64 // TTL
            packet[9] = protocol.toByte()
            System.arraycopy(srcIp, 0, packet, 12, 4)
            System.arraycopy(dstIp, 0, packet, 16, 4)
            val sum = ipv4Checksum(packet, 20)
            packet[10] = ((sum shr 8) and 0xFF).toByte()
            packet[11] = (sum and 0xFF).toByte()
        } else {
            packet[0] = 0x60.toByte()
            packet[4] = ((payload.size shr 8) and 0xFF).toByte()
            packet[5] = (payload.size and 0xFF).toByte()
            packet[6] = protocol.toByte()
            packet[7] = 64 // Hop Limit
            System.arraycopy(srcIp, 0, packet, 8, 16)
            System.arraycopy(dstIp, 0, packet, 24, 16)
        }
        System.arraycopy(payload, 0, packet, ipLen, payload.size)
        return packet
    }

    private fun writeInt(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v shr 24) and 0xFF).toByte()
        b[off + 1] = ((v shr 16) and 0xFF).toByte()
        b[off + 2] = ((v shr 8) and 0xFF).toByte()
        b[off + 3] = (v and 0xFF).toByte()
    }

    private fun ipv4Checksum(b: ByteArray, len: Int): Int {
        var sum = 0L
        var i = 0
        while (i < len - 1) {
            sum += ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < len) sum += (b[i].toInt() and 0xFF) shl 8
        while ((sum shr 16) > 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum.toInt() and 0xFFFF).inv() and 0xFFFF
    }

    private fun transportChecksum(srcIp: ByteArray, dstIp: ByteArray, protocol: Int, seg: ByteArray): Int {
        var sum = 0L
        if (srcIp.size == 4) {
            sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
            sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
            sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
            sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
            sum += protocol
            sum += seg.size
        } else {
            var i = 0
            while (i < 16) {
                sum += ((srcIp[i].toInt() and 0xFF) shl 8) or (srcIp[i + 1].toInt() and 0xFF)
                i += 2
            }
            i = 0
            while (i < 16) {
                sum += ((dstIp[i].toInt() and 0xFF) shl 8) or (dstIp[i + 1].toInt() and 0xFF)
                i += 2
            }
            sum += (seg.size shr 16) and 0xFFFF
            sum += seg.size and 0xFFFF
            sum += protocol
        }
        var i = 0
        while (i < seg.size - 1) {
            sum += ((seg[i].toInt() and 0xFF) shl 8) or (seg[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < seg.size) sum += (seg[i].toInt() and 0xFF) shl 8
        while ((sum shr 16) > 0) sum = (sum and 0xFFFF) + (sum shr 16)
        var checksum = (sum.toInt() and 0xFFFF).inv() and 0xFFFF
        if (protocol == PROTO_UDP && checksum == 0) checksum = 0xFFFF
        return checksum
    }
}

fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
