package com.watchclash.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class ClashVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.watchclash.app.action.CONNECT"
        const val ACTION_DISCONNECT = "com.watchclash.app.action.DISCONNECT"
        private const val CHANNEL_ID = "vpn_status"
        private const val NOTIFICATION_ID = 1
        private const val TUN_ADDR = "10.0.0.2"
        private const val TUN_ADDR_V6 = "fd00:51c1:5c1a:53::2"
        private const val MTU = 1400
    }

    private var tun: ParcelFileDescriptor? = null
    private var tunOutput: FileOutputStream? = null
    private val running = AtomicBoolean(false)
    private val tunWriteLock = Any()
    /** TUN 写队列：单线程顺序写，避免多线程阻塞写导致整条隧道卡死。 */
    private val tunWriteQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(4096)
    private val tcpConnections = ConcurrentHashMap<String, TcpRelay>()
    private val udpConnections = ConcurrentHashMap<String, UdpRelay>()
    /** 防止并发启动：隧道建立耗时，running 要到建立完成后才置 true，期间需单独加锁。 */
    private val starting = AtomicBoolean(false)
    /**
     * 启动代次令牌：每次启动/停止都递增。异步启动线程在关键点比对令牌，
     * 若已被新的一次停止/启动取代则立即放弃，避免「切换配置/快速断开重连」时
     * 旧线程把状态回写成 CONNECTED 或重复建立 TUN 导致出错。
     */
    private val startGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    /** 保护 tun/running/tunOutput 的建立与关闭关键区，避免「建立到一半被断开」产生幽灵连接。 */
    private val connLock = Any()

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            stopVpn()
            stopForegroundCompatRemove()
            // 不在这里 stopSelf：切换配置时会在 setState(IDLE) 的监听回调里立刻重连，
            // 若此刻 stopSelf，其 onDestroy 会在新连接启动之后才执行，把刚建立的新连接打断（闪退根因）。
            // 断开后服务保持存活（无前台通知、开销极小），下次连接直接复用，或由系统按需回收。
            return START_NOT_STICKY
        }
        startForegroundCompat()
        startVpn()
        return START_STICKY
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    /**
     * 停止前台服务的兼容实现。
     * stopForeground(int) 重载自 API 24 才有；API 21~23 上调用会因找不到方法而崩溃。
     * 旧版本用 stopForeground(boolean)，传 true 表示同时移除通知，行为等价。
     */
    private fun stopForegroundCompatRemove() {
        try {
            // stopForeground(true) 自 API 5 起一直可用（传 true = 同时移除通知），
            // 在 API 24+ 上虽被 stopForeground(int) 取代，但仍兼容。
            // 统一走此方法，避免旧实现里 API24+ 分支误调用自身导致的无限递归崩溃。
            @Suppress("DEPRECATION")
            stopForeground(true)
        } catch (_: Exception) {
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // 部分魔改 ROM 对 specialUse 类型支持有差异；降级为不带类型的启动
            VpnStatus.log("前台服务启动兼容处理: ${e.message}")
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) {
            }
        }
    }

    private fun startVpn() {
        if (running.get()) return
        if (!starting.compareAndSet(false, true)) return

        // 捕获本次启动代次；任何一次 stopVpn 都会递增它，使本线程后续步骤自动放弃
        val gen = startGeneration.incrementAndGet()
        fun valid(): Boolean = gen == startGeneration.get()

        val profile = ProfileManager.current(this)
        if (profile == null) {
            VpnStatus.setState(VpnStatus.State.ERROR)
            VpnStatus.log("未找到订阅配置，请先导入")
            starting.set(false)
            stopSelf()
            return
        }

        VpnStatus.setState(VpnStatus.State.CONNECTING)
        VpnStatus.log("启动 mihomo 内核…")

        // 内核启动 + 隧道建立耗时，放到后台线程，避免阻塞主线程
        Thread({
            try {
            // 1. 连接前归一化配置（补 GLOBAL 组、端口、DNS 等）
            val configFile = ConfigImporter.prepareForCore(this, profile)
            if (!valid()) {
                VpnStatus.log("启动流程已被新操作取代，放弃（阶段: 内核启动前）")
                return@Thread
            }
            val result = MihomoCore.start(this, configFile.absolutePath)
            if (!valid()) {
                VpnStatus.log("启动流程已被新操作取代，放弃（阶段: 内核启动后）")
                // 仅当处于 IDLE（纯断开/切换，无新连接接管）时清理可能残留的内核；
                // 若是新连接在进行(CONNECTING)，内核由新线程管理，不能误杀。
                if (VpnStatus.state == VpnStatus.State.IDLE) MihomoCore.stop()
                return@Thread
            }
            if (result.isFailure) {
                VpnStatus.log("内核启动失败（详见上方错误信息）")
                VpnStatus.setState(VpnStatus.State.ERROR)
                stopVpn()
                stopSelf()
                return@Thread
            }
            // 2. 等待内核端口就绪
            if (!waitForPort(MihomoCore.MIXED_PORT, 20000, gen = { valid() })) {
                if (!valid()) return@Thread
                VpnStatus.log("内核未能在限定时间内就绪")
                VpnStatus.setState(VpnStatus.State.ERROR)
                stopVpn()
                stopSelf()
                return@Thread
            }
            if (!valid()) {
                VpnStatus.log("启动流程已被新操作取代，放弃（阶段: 内核就绪后）")
                return@Thread
            }
            VpnStatus.log("内核已就绪，建立 VPN 隧道…")

            // 3. 建立 TUN。IPv4 是必需项；IPv6 在部分旧系统/魔改 ROM 上不被支持，
            //    单独容错——失败只降级为纯 IPv4，绝不阻断整条隧道。
            var established: ParcelFileDescriptor? = null
            try {
                val builder = Builder()
                    .setSession("WatchClash")
                    .setMtu(MTU)
                    .addAddress(TUN_ADDR, 32)
                    .addRoute("0.0.0.0", 0)
                    .addDnsServer("223.5.5.5")
                    .setBlocking(true)
                try {
                    builder.addDisallowedApplication(packageName)
                } catch (e: Exception) {
                    VpnStatus.log("排除自身应用失败（忽略）: ${e.message}")
                }
                // IPv6 单独尝试，失败不影响 IPv4 隧道
                try {
                    builder.addAddress(TUN_ADDR_V6, 128)
                    builder.addRoute("::", 0)
                } catch (e: Exception) {
                    VpnStatus.log("IPv6 不受系统支持，已降级为纯 IPv4: ${e.message}")
                }
                // 国外 ROM/无国内 DNS 环境：8.8.8.8 作为补充，失败则忽略
                try {
                    builder.addDnsServer("8.8.8.8")
                } catch (_: Exception) {
                }
                established = builder.establish()
            } catch (e: Exception) {
                VpnStatus.log("VPN 隧道建立失败: ${e.message}")
                VpnStatus.setState(VpnStatus.State.ERROR)
                stopVpn()
                stopSelf()
                return@Thread
            }
            // 隧道已建立，但期间可能被 stopVpn/新配置取代：丢弃这条隧道，不回写状态
            if (!valid()) {
                try { established?.close() } catch (_: Exception) {}
                VpnStatus.log("启动流程已被新操作取代，已丢弃多余隧道")
                return@Thread
            }
            if (established == null) {
                VpnStatus.log("VPN 隧道建立失败：系统未返回 FD")
                VpnStatus.setState(VpnStatus.State.ERROR)
                stopVpn()
                stopSelf()
                return@Thread
            }

            // 关键区：tun/running/tunOutput 的赋值与 stopVpn 的关闭互斥，
            // 防止「隧道刚建立、尚未置 running」的窗口内被断开而产生幽灵连接。
            synchronized(connLock) {
                if (!valid()) {
                    try { established?.close() } catch (_: Exception) {}
                    VpnStatus.log("启动流程已被新操作取代，已丢弃多余隧道")
                    return@Thread
                }
                tun = established
                running.set(true)
                // 先准备好 TUN 写流，再启动读写线程，避免写线程启动时 tunOutput 还未就绪
                tunOutput = FileOutputStream(established.fileDescriptor)
            }
            VpnStatus.setState(VpnStatus.State.CONNECTED)
            VpnStatus.log("VPN 已连接（mihomo 内核 + 本地中继）")
            // 应用用户上次选择的代理模式（全局/规则/直连）
            val modeApplied = ModeManager.applySaved()
            VpnStatus.log("代理模式: ${ModeManager.load()}${if (modeApplied.isSuccess) "" else "（应用失败）"}")
            Thread({ tunWriteLoop() }, "tun-writer").start()
            Thread({ readTunLoop(gen) }, "tun-reader").start()
            Thread({ cleanupLoop() }, "relay-cleaner").start()
            } finally {
                // 仅当代次仍属于本次时才释放锁，避免旧线程误释放新启动的锁
                if (gen == startGeneration.get()) starting.set(false)
            }
        }, "vpn-start").start()
    }

    private fun readTunLoop(gen: Int) {
        val fd = tun ?: return
        val input = FileInputStream(fd.fileDescriptor)
        val buffer = ByteArray(65535)
        while (running.get() && gen == startGeneration.get()) {
            val len = try {
                input.read(buffer)
            } catch (_: Exception) {
                break
            }
            if (len <= 0) break
            handlePacket(buffer, len)
        }
        // 只有代次仍属于本次（没有新连接接管）时才清理并停止服务；
        // 否则是切换配置/快速重连导致隧道被关闭，交给新的连接流程管理，
        // 避免迟到的 stopVpn/stopSelf 误伤刚建立的新连接（快速重连被秒断的根因）。
        if (gen == startGeneration.get()) {
            stopVpn()
            stopSelf()
        }
    }

    /** 单线程写 TUN：所有回包排队顺序写出，任何线程都不会被写阻塞。 */
    private fun tunWriteLoop() {
        while (running.get()) {
            val packet = try {
                tunWriteQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            val ok = synchronized(tunWriteLock) {
                try {
                    tunOutput?.write(packet)
                    tunOutput?.flush()
                    true
                } catch (_: Exception) {
                    false
                }
            }
            if (!ok) break
        }
    }

    private fun handlePacket(packet: ByteArray, len: Int) {
        val ip = IpPacket.parseIp(packet, len) ?: return
        when (ip.protocol) {
            IpPacket.PROTO_TCP -> {
                val tcp = IpPacket.parseTcp(packet, ip) ?: return
                handleTcp(ip, tcp, packet)
            }
            IpPacket.PROTO_UDP -> {
                val udp = IpPacket.parseUdp(packet, ip) ?: return
                handleUdp(ip, udp, packet)
            }
        }
    }

    private fun handleTcp(ip: IpPacket.IpHeader, tcp: IpPacket.TcpHeader, packet: ByteArray) {
        val key = "${ip.srcIp.toHexString()}:${tcp.srcPort}:${ip.dstIp.toHexString()}:${tcp.dstPort}"
        val isSyn = (tcp.flags and IpPacket.TCP_SYN) != 0 && (tcp.flags and IpPacket.TCP_ACK) == 0
        if (isSyn) {
            // SYN 重传时不要重复建连（否则会覆盖旧中继、泄漏 socket）
            val existing = tcpConnections[key]
            if (existing != null && !existing.isClosed()) return
            val relay = TcpRelay(
                this, ip.srcIp, tcp.srcPort, ip.dstIp, tcp.dstPort, tcp.seq,
                clientMss = tcp.mss,
            )
            tcpConnections[key] = relay
            Thread({ relay.run() }, "tcp-$key").start()
            return
        }
        val relay = tcpConnections[key] ?: return
        val payload = if (tcp.payloadLength > 0) {
            packet.copyOfRange(tcp.payloadOffset, tcp.payloadOffset + tcp.payloadLength)
        } else {
            ByteArray(0)
        }
        relay.onClientSegment(tcp, payload)
        // 仅 RST 立即移除；FIN 后客户端仍会回 ACK，交给清理线程处理，
        // 否则剩余下行数据得不到确认会导致连接挂死。
        if ((tcp.flags and IpPacket.TCP_RST) != 0) {
            tcpConnections.remove(key)
        }
    }

    private fun handleUdp(ip: IpPacket.IpHeader, udp: IpPacket.UdpHeader, packet: ByteArray) {
        val key = "${ip.srcIp.toHexString()}:${udp.srcPort}"
        var relay = udpConnections[key]
        if (relay == null) {
            relay = UdpRelay(this, ip.srcIp, udp.srcPort)
            udpConnections[key] = relay
            Thread({ relay.run() }, "udp-$key").start()
        }
        val payload = packet.copyOfRange(udp.payloadOffset, udp.payloadOffset + udp.payloadLength)
        relay.onClientPacket(ip.dstIp, udp.dstPort, payload)
    }

    fun writeTun(packet: ByteArray) {
        // 入队即返回；短暂等待仍满则丢弃（TCP 会重传，UDP 可容忍）
        try {
            if (!tunWriteQueue.offer(packet, 50, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                VpnStatus.log("TUN 写队列拥塞，丢弃一个回包")
            }
        } catch (_: InterruptedException) {
        }
    }

    fun protectSocket(socket: Socket) {
        protect(socket)
    }

    fun protectSocket(socket: java.net.DatagramSocket) {
        protect(socket)
    }

    private fun waitForPort(port: Int, timeoutMs: Int, gen: () -> Boolean = { true }): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!gen()) return false
            if (!MihomoCore.isRunning()) return false
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 500)
                }
                return true
            } catch (_: Exception) {
                try { Thread.sleep(200) } catch (_: InterruptedException) { return false }
            }
        }
        return false
    }

    private fun cleanupLoop() {
        while (running.get()) {
            try { Thread.sleep(15_000) } catch (_: InterruptedException) { return }
            val now = System.currentTimeMillis()
            // 不用 removeIf（Java 8 默认方法在 API < 24 会 NoSuchMethodError），
            // 手动迭代删除，兼容旧系统。
            val udpIt = udpConnections.entries.iterator()
            while (udpIt.hasNext()) {
                if (now - udpIt.next().value.lastActive > 60_000) udpIt.remove()
            }
            // 清理已关闭或长时间无活动的 TCP 中继（防止 socket/fd 泄漏耗尽）
            val tcpIt = tcpConnections.entries.iterator()
            while (tcpIt.hasNext()) {
                val e = tcpIt.next()
                if (e.value.isClosed() || now - e.value.lastActive > 300_000) tcpIt.remove()
            }
        }
    }

    private fun stopVpn() {
        // 与 startVpn 的隧道建立关键区互斥：先把 running 置 false 并递增代次，
        // 让任何尚在进行的启动线程在下一道 valid() 检查处立即放弃，杜绝幽灵连接。
        val wasRunning: Boolean
        synchronized(connLock) {
            wasRunning = running.getAndSet(false)
            // 无论是否在运行，都递增代次令牌，使旧启动线程自行放弃。
            startGeneration.incrementAndGet()
        }
        if (!wasRunning) {
            // 未在运行态：可能正处于「连接中」(starting=true, running=false) 或启动失败路径。
            // 关键：必须释放 starting 锁并把状态归位到 IDLE，否则：
            //  1) 后台 startVpn 线程建立好隧道后会把状态改回 CONNECTED（幽灵连接）；
            //  2) 界面一直卡在「连接中」，点连接按钮被判为「断开」而无法重新启动。
            starting.set(false)
            MihomoCore.stop()
            stopForegroundCompatRemove()
            // 仅在确实处于连接中时才归位；若已经在 ERROR/IDLE，不覆盖错误信息
            if (VpnStatus.state == VpnStatus.State.CONNECTING) {
                VpnStatus.setState(VpnStatus.State.IDLE)
                VpnStatus.log("已取消连接中的启动流程")
            }
            return
        }
        VpnStatus.setState(VpnStatus.State.STOPPING)
        tcpConnections.values.forEach { it.close() }
        udpConnections.values.forEach { it.close() }
        tcpConnections.clear()
        udpConnections.clear()
        synchronized(connLock) {
            try { tun?.close() } catch (_: Exception) {}
            tun = null
            tunOutput = null
        }
        MihomoCore.stop()
        stopForegroundCompatRemove()
        FakeDns.clear()
        VpnStatus.setState(VpnStatus.State.IDLE)
        VpnStatus.log("VPN 已断开")
    }

    private fun createChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        // FLAG_IMMUTABLE 自 API23 起存在；API21/22 用 FLAG_UPDATE_CURRENT，避免旧系统异常
        val piFlag = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            piFlag
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(getString(R.string.vpn_notification_title))
            .setContentText(getString(R.string.vpn_notification_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()
    }
}
