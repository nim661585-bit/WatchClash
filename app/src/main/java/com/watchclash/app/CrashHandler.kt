package com.watchclash.app

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 全局崩溃捕获：把未捕获异常的堆栈写入持久文件，供下次导出日志时带上。
 * 手表上闪退后进程即被杀，普通日志缓存在内存里会丢失，故必须落盘。
 */
object CrashHandler {

    private const val FILE_NAME = "crash.log"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val text = buildString {
                    append("===== 崩溃 ").append(System.currentTimeMillis()).append(" =====\n")
                    append("线程: ").append(thread.name).append("\n")
                    append(sw.toString()).append("\n")
                }
                File(app.filesDir, FILE_NAME).appendText(text, Charsets.UTF_8)
            } catch (_: Throwable) {
            }
            // 自动上报崩溃（设备型号/IP/日志），内部同步尝试 + 落盘待下次重试
            try {
                ErrorReporter.onCrash(app, thread, throwable)
            } catch (_: Throwable) {
            }
            // 让系统默认处理仍可弹出「应用已停止」并记录 logcat
            previous?.uncaughtException(thread, throwable)
        }
    }

    /**
     * 返回已记录的崩溃堆栈（若有）。
     * 只保留最近 3 天的记录：崩溃落盘后不会自动清除，旧记录会被反复附到每次导出的日志里，
     * 让已修复的历史崩溃（如旧的 FileProvider 导出崩溃）一直出现在新版本日志中误导排查。
     */
    fun read(context: Context): String {
        return try {
            val f = File(context.applicationContext.filesDir, FILE_NAME)
            if (!f.exists()) return ""
            val raw = f.readText(Charsets.UTF_8)
            val cutoff = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
            // split("===== 崩溃 ") 后每个块开头只剩时间戳数字（如 "1796950217764 =====\n..."），
            // 若还去找 "===== 崩溃 (\d+) =====" 前缀将永远匹配不到，过期崩溃就永远删不掉。
            val stamp = Regex("^(\\d+)")
            val out = StringBuilder()
            raw.split("===== 崩溃 ").forEach { block ->
                if (block.isBlank()) return@forEach
                val ts = stamp.find(block)?.groupValues?.get(1)?.toLongOrNull()
                // 解析不出时间的旧块保守保留；明确过期（>3天）的丢弃
                if (ts != null && ts < cutoff) return@forEach
                out.append("===== 崩溃 ").append(block)
            }
            out.toString()
        } catch (_: Exception) {
            ""
        }
    }

    fun clear(context: Context) {
        try {
            File(context.applicationContext.filesDir, FILE_NAME).delete()
        } catch (_: Exception) {
        }
    }
}
