package com.watchclash.app

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * fake-ip DNS 劫持：拦截手表系统的 DNS 查询，返回 198.18.x.x 假 IP，
 * 并维护「域名 ↔ 假 IP」映射。转发给 mihomo 时把假 IP 还原成域名，
 * 让 mihomo 能按域名规则分流，并通过远端 DNS 拿到未被污染的干净结果。
 */
object FakeDns {

    data class DnsQuery(val id: Int, val domain: String, val qtype: Int, val questionEnd: Int)

    private val domainToIp = ConcurrentHashMap<String, String>()
    private val ipToDomain = ConcurrentHashMap<String, String>()
    private val counter = AtomicInteger(0)

    /** 为域名分配（或复用）一个 fake-ip，返回 "198.18.x.y"。 */
    fun allocate(domain: String): String {
        domainToIp[domain]?.let { return it }
        synchronized(this) {
            domainToIp[domain]?.let { return it }
            var n = counter.incrementAndGet() and 0xFFFF
            if (n == 0) n = counter.incrementAndGet() and 0xFFFF // 跳过 198.18.0.0
            val ip = "198.18.${(n shr 8) and 0xFF}.${n and 0xFF}"
            domainToIp[domain] = ip
            ipToDomain[ip] = domain
            return ip
        }
    }

    /** 目标 IP 若是 fake-ip，返回对应域名；否则返回 null。 */
    fun resolve(ip: ByteArray): String? {
        if (ip.size != 4) return null
        val a = ip[0].toInt() and 0xFF
        val b = ip[1].toInt() and 0xFF
        if (a != 198 || b != 18) return null
        val s = "$a.$b.${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"
        return ipToDomain[s]
    }

    /** 返回域名对应的 fake-ip 字节形式（4 字节），用于回包时还原源地址。 */
    fun ipBytesFor(domain: String): ByteArray {
        val s = allocate(domain)
        val parts = s.split('.')
        return byteArrayOf(
            (parts[0].toInt() and 0xFF).toByte(),
            (parts[1].toInt() and 0xFF).toByte(),
            (parts[2].toInt() and 0xFF).toByte(),
            (parts[3].toInt() and 0xFF).toByte(),
        )
    }

    fun clear() {
        domainToIp.clear()
        ipToDomain.clear()
        counter.set(0)
    }

    /** 解析 DNS 查询报文（仅标准单问题、无压缩指针的常见情况）。 */
    fun parseQuery(payload: ByteArray): DnsQuery? {
        if (payload.size < 17) return null // 12 头 + 至少 1 字节域名 + 1 结束 + 4 qtype/qclass
        val id = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        // QR 位为 1 表示是响应，不是查询
        if ((payload[2].toInt() and 0x80) != 0) return null
        val qdcount = ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
        if (qdcount != 1) return null
        val labels = mutableListOf<String>()
        var off = 12
        while (off < payload.size) {
            val len = payload[off].toInt() and 0xFF
            if (len == 0) {
                off++
                break
            }
            if ((len and 0xC0) == 0xC0) return null // 不支持压缩指针的 question
            off++
            if (off + len > payload.size) return null
            labels.add(String(payload, off, len, Charsets.UTF_8))
            off += len
        }
        if (labels.isEmpty()) return null
        if (off + 4 > payload.size) return null
        val qtype = ((payload[off].toInt() and 0xFF) shl 8) or (payload[off + 1].toInt() and 0xFF)
        val domain = labels.joinToString(".").lowercase()
        return DnsQuery(id, domain, qtype, off + 4)
    }

    /** 构造 A 记录响应（返回 fake-ip）。 */
    fun buildAResponse(query: ByteArray, questionEnd: Int, fakeIp: String): ByteArray {
        val ipBytes = fakeIp.split('.').map { it.toInt() and 0xFF }
        val resp = ByteArray(questionEnd + 16)
        System.arraycopy(query, 0, resp, 0, questionEnd)
        resp[2] = 0x81.toByte() // QR=1, RD=1
        resp[3] = 0x80.toByte() // RA=1, RCODE=0
        resp[4] = 0
        resp[5] = 1 // QDCOUNT = 1
        resp[6] = 0
        resp[7] = 1 // ANCOUNT = 1
        resp[8] = 0
        resp[9] = 0 // NSCOUNT = 0
        resp[10] = 0
        resp[11] = 0 // ARCOUNT = 0
        val a = questionEnd
        resp[a] = 0xC0.toByte()
        resp[a + 1] = 0x0C.toByte() // 压缩指针 -> question 域名
        resp[a + 2] = 0
        resp[a + 3] = 1 // TYPE = A
        resp[a + 4] = 0
        resp[a + 5] = 1 // CLASS = IN
        resp[a + 6] = 0
        resp[a + 7] = 0
        resp[a + 8] = 0
        resp[a + 9] = 60 // TTL = 60s
        resp[a + 10] = 0
        resp[a + 11] = 4 // RDLENGTH = 4
        resp[a + 12] = ipBytes[0].toByte()
        resp[a + 13] = ipBytes[1].toByte()
        resp[a + 14] = ipBytes[2].toByte()
        resp[a + 15] = ipBytes[3].toByte()
        return resp
    }

    /** 构造空响应（用于 AAAA 等不劫持的类型，让客户端回退）。 */
    fun buildEmptyResponse(query: ByteArray, questionEnd: Int): ByteArray {
        val resp = ByteArray(questionEnd)
        System.arraycopy(query, 0, resp, 0, questionEnd)
        resp[2] = 0x81.toByte()
        resp[3] = 0x80.toByte()
        resp[4] = 0
        resp[5] = 1 // QDCOUNT = 1
        resp[6] = 0
        resp[7] = 0 // ANCOUNT = 0
        resp[8] = 0
        resp[9] = 0
        resp[10] = 0
        resp[11] = 0
        return resp
    }
}
