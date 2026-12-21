package com.watchclash.app

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UDP 中继：每个客户端 UDP 流建立一个 DatagramSocket，
 * 通过标准 SOCKS5 UDP（独立 UDP socket）与 mihomo 混合端口通信。
 *
 * mihomo 的 mixed-port 同时监听 TCP（HTTP+SOCKS5）与 UDP（SOCKS5 UDP），
 * UDP 数据报格式：RSV(2) FRAG(1) ATYP(1) DST.ADDR DST.PORT DATA。
 * 注意：mihomo 不支持在 TCP 连接上承载 UDP 数据报（UDP over TCP），
 * 必须使用独立的 UDP socket 收发。
 */
class UdpRelay(
    private val vpn: ClashVpnService,
    private val clientIp: ByteArray,
    private val clientPort: Int,
) {
    @Volatile
    var lastActive: Long = System.currentTimeMillis()

    @Volatile
    private var socket: DatagramSocket? = null
    private val closed = AtomicBoolean(false)
    private val queue = LinkedBlockingQueue<Triple<ByteArray, Int, ByteArray>>() // dstIp, dstPort, payload

    fun run() {
        try {
            val s = DatagramSocket()
            vpn.protectSocket(s)
            socket = s
            Thread({ writeLoop() }, "udp-write").start()
            val buf = ByteArray(65535)
            while (!closed.get()) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    s.receive(pkt)
                } catch (_: Exception) {
                    break
                }
                if (pkt.length > 0) handleProxyPacket(pkt.data, pkt.length)
            }
        } finally {
            close()
        }
    }

    private fun writeLoop() {
        val s = socket ?: return
        val server: InetAddress
        try {
            server = InetAddress.getByName("127.0.0.1")
        } catch (_: Exception) {
            return
        }
        while (!closed.get()) {
            val item = try {
                queue.poll(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            val (dstIp, dstPort, payload) = item
            try {
                val data = buildUdpData(dstIp, dstPort, payload)
                s.send(DatagramPacket(data, data.size, server, MihomoCore.MIXED_PORT))
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun buildUdpData(dstIp: ByteArray, dstPort: Int, payload: ByteArray): ByteArray {
        val domain = FakeDns.resolve(dstIp)
        val out: ByteArrayOutputStream
        if (domain != null) {
            val domainBytes = domain.toByteArray(Charsets.UTF_8)
            out = ByteArrayOutputStream(4 + 1 + domainBytes.size + 2 + payload.size)
            out.write(0) // RSV
            out.write(0) // RSV
            out.write(0) // FRAG = 0
            out.write(3) // ATYP：域名
            out.write(domainBytes.size)
            out.write(domainBytes)
        } else {
            out = ByteArrayOutputStream(4 + dstIp.size + 2 + payload.size)
            out.write(0) // RSV
            out.write(0) // RSV
            out.write(0) // FRAG = 0
            out.write(if (dstIp.size == 4) 1 else 4) // ATYP：IPv4=1，IPv6=4
            out.write(dstIp)
        }
        out.write((dstPort shr 8) and 0xFF)
        out.write(dstPort and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    fun onClientPacket(dstIp: ByteArray, dstPort: Int, payload: ByteArray) {
        lastActive = System.currentTimeMillis()
        // DNS 查询（UDP 53）劫持：返回 fake-ip，避免域名被污染
        if (dstPort == 53) {
            handleDnsQuery(dstIp, payload)
            return
        }
        queue.offer(Triple(dstIp, dstPort, payload))
    }

    /** 拦截 DNS 查询，返回 fake-ip（A）或空响应（AAAA 等）。 */
    private fun handleDnsQuery(dnsServerIp: ByteArray, payload: ByteArray) {
        try {
            val query = FakeDns.parseQuery(payload) ?: return
            val resp = if (query.qtype == 1) {
                val fakeIp = FakeDns.allocate(query.domain)
                FakeDns.buildAResponse(payload, query.questionEnd, fakeIp)
            } else {
                FakeDns.buildEmptyResponse(payload, query.questionEnd)
            }
            // 扮演 DNS 服务器回包：src = 原 DNS 服务器:53 -> 客户端
            val packet = IpPacket.buildUdpPacket(dnsServerIp, clientIp, 53, clientPort, resp)
            vpn.writeTun(packet)
        } catch (_: Exception) {
        }
    }

    private fun handleProxyPacket(data: ByteArray, len: Int) {
        // 响应格式：RSV(2) FRAG(1) ATYP(1) SRC.ADDR SRC.PORT PAYLOAD
        var off = 3
        if (off + 1 > len) return
        val atyp = data[off].toInt() and 0xFF
        off += 1
        val srcIp: ByteArray
        when (atyp) {
            1 -> {
                if (off + 4 > len) return
                srcIp = data.copyOfRange(off, off + 4)
                off += 4
            }
            4 -> {
                if (off + 16 > len) return
                srcIp = data.copyOfRange(off, off + 16)
                off += 16
            }
            3 -> {
                if (off + 1 > len) return
                val l = data[off].toInt() and 0xFF
                off += 1
                if (off + l > len) return
                // mihomo 用域名回包时，客户端只认它当初发往的 fake-ip，
                // 必须把域名换回同一个 fake-ip，否则回包会被系统丢弃（DNS 超时）。
                val domain = String(data, off, l, Charsets.UTF_8)
                srcIp = FakeDns.ipBytesFor(domain)
                off += l
            }
            else -> return
        }
        if (off + 2 > len) return
        if (srcIp.size != 4 && srcIp.size != 16) return
        val srcPort = ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
        off += 2
        val payload = data.copyOfRange(off, len)
        val packet = IpPacket.buildUdpPacket(srcIp, clientIp, srcPort, clientPort, payload)
        vpn.writeTun(packet)
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            try { socket?.close() } catch (_: Exception) {}
        }
    }
}
