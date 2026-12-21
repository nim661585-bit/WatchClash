package com.watchclash.app

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TCP 连接中继：将客户端 TUN 内的 TCP 连接通过 SOCKS5 CONNECT 转发给 mihomo 混合端口。
 *
 * v1.13.0 重写要点（此前版本的关键缺陷）：
 * 1. 必须按 MSS 分段。之前把 socket 读到的一块（最大 64KB）整体塞进一个 TCP 包，
 *    远超 TUN 的 MTU(1400)，大响应（网页/图片/视频）会被内核丢弃 → 页面卡死/协议错误。
 * 2. 序号与窗口状态必须在同一把锁下更新。之前"发数据"和"回 ACK"两个线程
 *    并发修改 ourSeq/ourAck，会写乱序号，客户端判定连接异常直接断开。
 * 3. 必须尊重对端通告窗口，窗口为 0 时暂停发送。
 * 4. 客户端上行数据交给独立线程写 socket，避免 socket 阻塞卡住整个 TUN 读循环。
 */
class TcpRelay(
    private val vpn: ClashVpnService,
    private val clientIp: ByteArray,
    private val clientPort: Int,
    private val dstIp: ByteArray,
    private val dstPort: Int,
    clientInitialSeq: Int,
    clientMss: Int = 0,
) {
    private val socket = Socket()
    private var output: OutputStream? = null
    private val closed = AtomicBoolean(false)

    @Volatile
    var lastActive: Long = System.currentTimeMillis()
        private set

    fun isClosed(): Boolean = closed.get()

    /** 保护 sndNxt / sndUna / rcvNxt / clientWnd 及向 TUN 写包的有序性。 */
    private val lock = Object()

    private var sndNxt = 0            // 下一个要发出的序号
    private var sndUna = 0            // 最老的未确认序号
    private var rcvNxt = 0            // 期望从客户端收到的下一个序号
    private var clientWnd = 65535     // 对端通告窗口
    private var finSent = false

    /** MTU 1400 下：IPv6(40)+TCP(20)+1200=1260，留足余量。 */
    private val mss = 1200

    /** 实际分段上限：尊重客户端 SYN 中通告的 MSS，但不超过自身 MTU 限制。 */
    private val segMss: Int = if (clientMss in 200..mss) clientMss else mss

    /** 客户端 → socket 的写队列（有界，防止内存膨胀），避免在锁内做阻塞写。 */
    private val writeQueue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(512)

    companion object {
        private val EMPTY_SENTINEL = ByteArray(0)
    }

    init {
        rcvNxt = clientInitialSeq + 1
        sndNxt = Random().nextInt() and 0x7FFFFFFF
    }

    fun run() {
        try {
            // 必须先 protect 再 connect，否则本地回环连接也可能被 VPN 路由截获
            vpn.protectSocket(socket)
            socket.connect(InetSocketAddress("127.0.0.1", MihomoCore.MIXED_PORT), 8000)
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val out = socket.getOutputStream()
            output = out
            if (!socks5Connect(input, out, dstIp, dstPort)) {
                sendRst()
                return
            }
            Thread({ socketWriteLoop() }, "tcp-tx").start()

            // SYN-ACK：宣告 MSS，建立发送基准
            synchronized(lock) {
                writeTcp(IpPacket.TCP_SYN or IpPacket.TCP_ACK, null, mssOpt = mss)
                sndNxt += 1
                sndUna = sndNxt
            }

            // socket -> 客户端：按 MSS 分段发送
            val buf = ByteArray(32768)
            while (!closed.get()) {
                val n = input.read(buf)
                if (n < 0) {
                    sendFin()
                    break
                }
                if (n > 0) sendData(buf, n)
            }
        } catch (_: Exception) {
            if (!closed.get()) sendRst()
        } finally {
            close()
        }
    }

    /** 主线程回调：收到客户端的 TCP 分段。 */
    fun onClientSegment(tcp: IpPacket.TcpHeader, payload: ByteArray) {
        if (closed.get()) return
        lastActive = System.currentTimeMillis()
        try {
            if ((tcp.flags and IpPacket.TCP_RST) != 0) {
                close()
                return
            }
            val ackPacket: ByteArray? = synchronized(lock) {
                clientWnd = tcp.window

                if ((tcp.flags and IpPacket.TCP_ACK) != 0) {
                    val delta = tcp.ack - sndUna
                    val inFlight = sndNxt - sndUna
                    if (delta in 0..inFlight) sndUna = tcp.ack
                }

                if ((tcp.flags and IpPacket.TCP_FIN) != 0) {
                    if (payload.isNotEmpty() && tcp.seq == rcvNxt) {
                        if (writeQueue.offer(payload.copyOf())) rcvNxt += payload.size
                    }
                    rcvNxt += 1
                    // 客户端半关闭：队列尾放哨兵，写线程写完剩余数据后 shutdownOutput
                    writeQueue.offer(EMPTY_SENTINEL)
                    lock.notifyAll()
                    return@synchronized buildTcp(IpPacket.TCP_ACK, null)
                }

                if (payload.isNotEmpty() && tcp.seq == rcvNxt) {
                    // 队列满时不推进 rcvNxt，让客户端重传（相当于零窗口）
                    if (writeQueue.offer(payload.copyOf())) rcvNxt += payload.size
                }
                lock.notifyAll()
                buildTcp(IpPacket.TCP_ACK, null)
            }
            // 锁外写 TUN，避免拥塞时拖住其他连接
            if (ackPacket != null) vpn.writeTun(ackPacket)
        } catch (_: Exception) {
            close()
        }
    }

    private fun sendData(src: ByteArray, len: Int) {
        var off = 0
        var stall = 0
        while (off < len && !closed.get()) {
            val packet = nextSegment(src, off, len)
            if (packet == null) {
                if (closed.get()) return
                // 长时间无窗口（对端卡住）则断开，避免线程永久阻塞
                if (++stall > 150) { // 约 30s
                    // 主动 RST，让客户端立刻失败重连，而不是无限等待（表现为「网页一直转圈」）
                    sendRst()
                    close()
                    return
                }
                continue
            }
            stall = 0
            off += packet.second
            // 锁外写 TUN，避免阻塞 TUN 读线程造成死锁
            vpn.writeTun(packet.first)
        }
    }

    /** 取下一段待发数据，返回（报文, 长度）；暂无窗口时返回 null。 */
    private fun nextSegment(src: ByteArray, off: Int, len: Int): Pair<ByteArray, Int>? {
        synchronized(lock) {
            if (closed.get()) return null
            var waited = 0
            while (clientWnd <= 0 && waited < 15000) {
                try {
                    lock.wait(200)
                } catch (_: InterruptedException) {
                    return null
                }
                waited += 200
            }
            if (closed.get()) return null

            val space = clientWnd - (sndNxt - sndUna)
            if (space <= 0) {
                try {
                    lock.wait(200)
                } catch (_: InterruptedException) {
                    return null
                }
                return null
            }
            val chunk = minOf(minOf(segMss, len - off), space)
            val piece = src.copyOfRange(off, off + chunk)
            val p = buildTcp(IpPacket.TCP_ACK, piece)
            sndNxt += chunk
            return Pair(p, chunk)
        }
    }

    private fun sendFin() {
        val packet = synchronized(lock) {
            if (finSent || closed.get()) return
            var waited = 0
            while (sndNxt != sndUna && waited < 5000 && !closed.get()) {
                try {
                    lock.wait(100)
                } catch (_: InterruptedException) {
                    break
                }
                waited += 100
            }
            if (closed.get()) return
            val p = buildTcp(IpPacket.TCP_FIN or IpPacket.TCP_ACK, null)
            sndNxt += 1
            finSent = true
            p
        }
        vpn.writeTun(packet)
    }

    /** 构造报文（不写 TUN）。调用方需保证序号在锁内取用。 */
    private fun buildTcp(flags: Int, payload: ByteArray?, mssOpt: Int = 0): ByteArray =
        IpPacket.buildTcpPacket(
            dstIp, clientIp, dstPort, clientPort,
            sndNxt, rcvNxt, flags, 0xFFFF, payload, mssOpt
        )

    /** 必须持有 lock 调用。 */
    private fun writeTcp(flags: Int, payload: ByteArray?, mssOpt: Int = 0) {
        vpn.writeTun(buildTcp(flags, payload, mssOpt))
    }

    private fun sendRst() {
        try {
            synchronized(lock) {
                val packet = IpPacket.buildTcpPacket(
                    dstIp, clientIp, dstPort, clientPort,
                    sndNxt, rcvNxt, IpPacket.TCP_RST or IpPacket.TCP_ACK, 0, ByteArray(0)
                )
                vpn.writeTun(packet)
            }
        } catch (_: Exception) {
        }
    }

    private fun socketWriteLoop() {
        val out = output ?: return
        while (!closed.get()) {
            val data = try {
                writeQueue.take()
            } catch (_: InterruptedException) {
                return
            }
            if (data === EMPTY_SENTINEL) {
                // 客户端 FIN：数据已全部写出，半关闭 socket 输出
                try {
                    out.flush()
                    socket.shutdownOutput()
                } catch (_: Exception) {
                    close()
                }
                continue
            }
            try {
                out.write(data)
                out.flush()
            } catch (_: Exception) {
                close()
                return
            }
        }
    }

    private fun socks5Connect(input: InputStream, output: OutputStream, dstIp: ByteArray, dstPort: Int): Boolean {
        output.write(byteArrayOf(5, 1, 0))
        output.flush()
        val resp = ByteArray(2)
        readFully(input, resp)
        if (resp[0].toInt() != 5 || resp[1].toInt() != 0) return false

        val baos = ByteArrayOutputStream()
        baos.write(5)
        baos.write(1)
        baos.write(0)
        // 目标是 fake-ip 时还原成域名，让 mihomo 按域名分流并远端解析
        val domain = FakeDns.resolve(dstIp)
        if (domain != null) {
            val domainBytes = domain.toByteArray(Charsets.UTF_8)
            baos.write(3) // ATYP = 域名
            baos.write(domainBytes.size)
            baos.write(domainBytes)
        } else {
            baos.write(if (dstIp.size == 4) 1 else 4)
            baos.write(dstIp)
        }
        baos.write((dstPort shr 8) and 0xFF)
        baos.write(dstPort and 0xFF)
        output.write(baos.toByteArray())
        output.flush()

        val h = ByteArray(4)
        readFully(input, h)
        if (h[0].toInt() != 5 || h[1].toInt() != 0) return false
        skipAddress(input, h[3].toInt())
        return true
    }

    private fun skipAddress(input: InputStream, atyp: Int) {
        val addrLen = when (atyp) {
            1 -> 4
            4 -> 16
            3 -> {
                val lb = ByteArray(1)
                readFully(input, lb)
                lb[0].toInt() and 0xFF
            }
            else -> return
        }
        val skip = ByteArray(addrLen + 2)
        readFully(input, skip)
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            try { socket.close() } catch (_: Exception) {}
            synchronized(lock) { lock.notifyAll() }
        }
    }
}
