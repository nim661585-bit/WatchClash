package com.watchclash.app

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * 错误自动上报（全自动，用户零配置）：
 * 把崩溃/异常信息、设备型号、公网 IP、运行日志 POST 到内置中转服务，
 * 由服务端用其持有的邮箱授权码统一发信到开发者邮箱。
 * 授权码只在服务端，不进 APK，任何用户反编译都拿不到，也无需用户配置。
 *
 * 可靠性策略：
 * 1. 崩溃时进程即将结束，异步线程来不及发，故【同步】尝试一次（短超时）。
 * 2. 无论成功与否，先把报告落盘为待发文件；下次 App 启动时重试，确保断网时也不丢。
 * 3. 发送成功才删除待发文件。
 */
object ErrorReporter {

    // 统一中转服务：与下载站同一域名，App 只管把报告 POST 过去，发信凭据留在服务端。
    // 这样每个用户装上即自动上报、零配置，且 APK 里没有任何邮箱授权码可泄露。
    private const val RELAY_URL = "https://aeeee7c87813854d1.app.workbuddy.host/report"
    private const val PENDING_FILE = "pending_report.txt"
    private const val CONNECT_TIMEOUT = 8000
    private const val READ_TIMEOUT = 12000

    /** 崩溃回调里调用：同步尝试上报 + 落盘待发。 */
    fun onCrash(context: Context, thread: Thread, throwable: Throwable) {
        val app = context.applicationContext
        // 崩溃线程里不联网查 IP（服务端 /report 会记录真实来源 IP），并缩短超时，
        // 避免系统「应用已停止」弹窗被拖慢几十秒。
        val body = buildBody(app, thread.name, throwable, fetchIp = false)
        persist(app, body)
        sendBlocking(body, connectTimeout = 3000, readTimeout = 5000) // 同步，进程马上结束，异步来不及
    }

    /** App 启动时调用：把上次未发成功的报告重试发出。 */
    fun flushPending(context: Context) {
        val app = context.applicationContext
        val f = File(app.filesDir, PENDING_FILE)
        if (!f.exists()) return
        val body = try {
            f.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return
        }
        Thread({
            if (sendBlocking(body)) {
                try { f.delete() } catch (_: Exception) {}
            }
        }, "report-flush").start()
    }

    /** 手动上报当前崩溃堆栈（供「上报错误」按钮使用），异步执行。 */
    fun reportManually(context: Context) {
        val app = context.applicationContext
        val crash = CrashHandler.read(app)
        val body = buildBody(
            app,
            "manual",
            RuntimeException("用户手动触发上报\n\n最近崩溃记录:\n$crash"),
        )
        Thread({
            val ok = sendBlocking(body)
            VpnStatus.log(if (ok) "错误报告已发送" else "错误报告发送失败，已保存待下次重试")
            if (!ok) persist(app, body)
        }, "report-manual").start()
    }

    private fun buildBody(context: Context, threadName: String, throwable: Throwable, fetchIp: Boolean = true): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val appVer = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        } catch (_: Exception) {
            "unknown"
        }
        // 公网 IP：走独立请求，失败不影响主体上报。
        // 崩溃路径传 fetchIp=false，由服务端 /report 记录真实来源 IP，避免阻塞崩溃线程。
        val ip = if (fetchIp) fetchPublicIp() else "（由服务端记录）"
        val model = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT})"
        val logTail = try { VpnStatus.logsText().takeLast(3000) } catch (_: Exception) { "" }

        return buildString {
            append("时间: ").append(java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()
            ).format(java.util.Date())).append("\n")
            append("App版本: ").append(appVer).append("\n")
            append("设备型号: ").append(model).append("\n")
            append("Android版本: ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("公网IP: ").append(ip).append("\n")
            append("线程: ").append(threadName).append("\n\n")
            append("===== 错误堆栈 =====\n").append(sw.toString()).append("\n")
            if (logTail.isNotBlank()) {
                append("\n===== 运行日志(末尾) =====\n").append(logTail).append("\n")
            }
        }
    }

    /**
     * 获取公网出口 IP；国内外服务回退，兼容国内网络（部分国外服务在国内不可达）。
     * 顺序：国内可达的 myip.ipip.net 优先，再两个国外服务。全部失败返回 unknown，绝不阻塞上报。
     */
    private fun fetchPublicIp(): String {
        for (url in listOf(
            "https://myip.ipip.net",     // 国内可达，返回「当前 IP：x.x.x.x  来自于：…」
            "https://ipinfo.io/ip",      // 国外
            "https://icanhazip.com",     // 国外
        )) {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                conn.requestMethod = "GET"
                val text = conn.inputStream.bufferedReader().use { it.readText() }.trim()
                // 从任意文本中提取第一个 IPv4，兼容纯 IP 与「当前 IP：x.x.x.x」两种格式
                val ip = Regex("(\\d{1,3}\\.){3}\\d{1,3}").find(text)?.value
                if (!ip.isNullOrBlank()) return ip
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return "unknown"
    }

    /**
     * 同步发送：把报告 POST 到内置中转服务，由服务端统一发邮件。
     * 全自动，无需用户配置；失败返回 false 走落盘重试。
     */
    private fun sendBlocking(body: String, connectTimeout: Int = CONNECT_TIMEOUT, readTimeout: Int = READ_TIMEOUT): Boolean {
        var conn: HttpURLConnection? = null
        try {
            // JSON 里只放主题和正文；设备型号、公网 IP 已在 buildBody 里写入正文。
            val json = buildString {
                append("{\"subject\":").append(jsonStr("WatchClash 错误上报"))
                append(",\"body\":").append(jsonStr(body)).append("}")
            }
            conn = URL(RELAY_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            try { conn.inputStream?.bufferedReader()?.use { it.read() } } catch (_: Exception) {}
            return code in 200..299
        } catch (_: Exception) {
            return false
        } finally {
            conn?.disconnect()
        }
    }

    /** 测试中转通道是否可用（供「上报设置」弹窗的测试按钮调用）。 */
    fun testSmtp(onResult: (Boolean) -> Unit) {
        val body = buildString {
            append("这是一封 WatchClash 错误上报通道的测试邮件。\n\n")
            append("收到即表示自动上报已正常工作，后续崩溃/异常会自动发到此邮箱。\n\n")
            append("设备型号: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
            append(" (").append(Build.PRODUCT).append(")\n")
            append("Android版本: ").append(Build.VERSION.RELEASE)
            append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("公网IP: ").append(fetchPublicIp()).append("\n")
            append("时间: ").append(java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()
            ).format(java.util.Date())).append("\n")
        }
        Thread({ onResult(sendBlocking(body)) }, "report-test").start()
    }

    /** 极简 JSON 字符串转义，避免正文里的引号/换行破坏报文。 */
    private fun jsonStr(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.append("\"").toString()
    }

    private fun persist(context: Context, body: String) {
        try {
            File(context.filesDir, PENDING_FILE).writeText(body, Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }
}
