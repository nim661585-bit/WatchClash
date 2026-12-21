package com.watchclash.app

import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * mihomo（Clash.Meta）内核进程管理。
 *
 * 内核以 native 库形式（libmihomo.so）打包进 jniLibs，安装时由系统提取到
 * 可执行的 nativeLibraryDir；运行时直接 exec 该文件。
 * （不能解压到 filesDir 执行：应用数据目录挂载为 noexec。）
 */
object MihomoCore {
    const val MIXED_PORT = 7890
    const val API_PORT = 9090
    private const val LIB_NAME = "libmihomo.so"

    private var process: Process? = null
    private val running = AtomicBoolean(false)
    /**
     * 内核代次令牌：每次 start/stop 递增。日志读取线程捕获启动时的代次，
     * 只在自己仍是当前代次时才在 EOF 处重置 running，避免「快速断开重连」时
     * 旧内核的日志线程读到 EOF，把刚启动的新内核 running 误置为 false
     * （会连带导致 waitReady/isRunning 误判、连接流程失败）。
     */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    fun isRunning(): Boolean = running.get()

    /** 内核可执行文件路径（位于可执行的 nativeLibraryDir）。 */
    fun binaryPath(context: Context): String {
        val dir = context.applicationInfo.nativeLibraryDir
        val lib = File(dir, LIB_NAME)
        if (!lib.exists()) {
            throw IOException("内核文件不存在: ${lib.absolutePath}")
        }
        // 安装时通常已具备执行权限；此处兜底尝试一次
        if (!lib.canExecute()) {
            try {
                lib.setExecutable(true, false)
            } catch (_: Exception) {
            }
        }
        return lib.absolutePath
    }

    @Synchronized
    fun start(context: Context, configPath: String): Result<Unit> {
        stop()
        val myGen = generation.incrementAndGet()
        return try {
            val abis = try {
                Build.SUPPORTED_ABIS
            } catch (e: Exception) {
                arrayOf(Build.CPU_ABI)
            }
            VpnStatus.log("设备 ABI: ${abis.joinToString(", ")}")
            val bin = binaryPath(context)
            val workDir = File(context.filesDir, "core")
            if (!workDir.exists()) workDir.mkdirs()
            // 预置 GeoIP/GeoSite 数据，避免内核联网下载导致卡在初始化
            ensureGeodata(context, workDir)
            val pb = ProcessBuilder(bin, "-f", configPath, "-d", workDir.absolutePath)
            pb.redirectErrorStream(true)
            val p = pb.start()
            process = p
            running.set(true)
            Thread({
                try {
                    p.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { VpnStatus.log(it) }
                    }
                } catch (_: Exception) {
                } finally {
                    // 日志流读完 = 该内核进程已退出。仅当代次仍属于本次时才重置运行标志：
                    // 快速断开/重连时旧内核日志线程会在新内核启动后才读到 EOF，
                    // 若无条件 set(false)，会把新内核状态误改，导致 waitReady/isRunning 误判。
                    if (myGen == generation.get()) {
                        running.set(false)
                        VpnStatus.log("mihomo 内核进程已退出")
                    }
                }
            }, "mihomo-log").start()
            Result.success(Unit)
        } catch (e: Exception) {
            running.set(false)
            process = null
            VpnStatus.log("内核启动失败: ${e.message}")
            Result.failure(e)
        }
    }

    /**
     * 把打包进 assets 的 geodata（GeoIP MMDB / GeoSite）复制到内核工作目录。
     * 内核启动时会加载这些文件；缺失时它会尝试联网下载，在无法联网的手表上会一直卡住。
     */
    private fun ensureGeodata(context: Context, workDir: File) {
        val files = listOf("geoip.metadb", "geosite.dat", "geoip.dat")
        for (name in files) {
            val target = File(workDir, name)
            if (target.exists() && target.length() > 0) continue
            try {
                context.assets.open("geodata/$name").use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                VpnStatus.log("已预置 geodata: $name (${target.length()} 字节)")
            } catch (e: Exception) {
                VpnStatus.log("预置 geodata 失败: $name (${e.message})")
            }
        }
    }

    @Synchronized
    fun stop() {
        // 递增代次，使正在运行的旧日志线程在 EOF 处不再重置状态（新 start 会用自己的代次）。
        generation.incrementAndGet()
        running.set(false)
        process?.destroy()
        try {
            process?.waitFor()
        } catch (_: InterruptedException) {
        }
        process = null
    }

    /**
     * 等待内核指定端口就绪（供「未连接时测速」等场景复用）。
     * 内核进程退出或超时返回 false。
     */
    fun waitReady(port: Int, timeoutMs: Int): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!running.get()) return false
            try {
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress("127.0.0.1", port), 500)
                }
                return true
            } catch (_: Exception) {
                try { Thread.sleep(200) } catch (_: InterruptedException) { return false }
            }
        }
        return false
    }
}
