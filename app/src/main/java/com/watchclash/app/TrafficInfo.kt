package com.watchclash.app

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 订阅流量信息：从订阅响应头 `subscription-userinfo` 解析套餐用量，
 * 持久化后在首页显示「剩余流量 / 到期时间」。
 *
 * 标准响应头形如：
 *   subscription-userinfo: upload=123456; download=654321; total=1073741824; expire=1750000000
 * 其中 upload/download/total 单位为字节，expire 为 Unix 秒时间戳。
 */
object TrafficInfo {

    data class SubTraffic(
        val upload: Long,
        val download: Long,
        val total: Long,
        val expire: Long,
    ) {
        /** 已用流量（上行 + 下行），用饱和加法防止极端异常值 Long 溢出成负数。 */
        val used: Long get() {
            val u = if (upload > 0) upload else 0
            val d = if (download > 0) download else 0
            return if (Long.MAX_VALUE - u < d) Long.MAX_VALUE else u + d
        }

        /** 剩余流量（总量 - 已用，不为负）。 */
        val remaining: Long get() = if (total > used) total - used else 0
    }

    private const val PREFS = "watchclash_traffic"

    /** 解析 subscription-userinfo 响应头；缺失或无法解析时返回 null。 */
    fun parseSubscription(header: String?): SubTraffic? {
        if (header.isNullOrBlank()) return null
        var upload = -1L
        var download = -1L
        var total = -1L
        var expire = -1L
        for (part in header.split(Regex("[;,]"))) {
            val kv = part.split("=", limit = 2)
            if (kv.size != 2) continue
            val key = kv[0].trim().lowercase(Locale.US)
            val value = kv[1].trim().trim('"', '\'')
            val num = value.toLongOrNull() ?: continue
            when (key) {
                "upload" -> upload = num
                "download" -> download = num
                "total" -> total = num
                "expire" -> expire = num
            }
        }
        // 四个字段都没有有效值时视为未提供
        if (total <= 0 && upload < 0 && download < 0 && expire <= 0) return null
        return SubTraffic(upload, download, total, expire)
    }

    /** key 后缀：按配置名隔离；空 profile 表示全局（兼容旧数据）。 */
    private fun suffix(profile: String?): String =
        if (profile.isNullOrEmpty()) "" else "_${profile.hashCode().toUInt().toString(36)}"

    fun save(context: Context, t: SubTraffic, profile: String? = null) {
        val s = suffix(profile)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("upload$s", t.upload)
            .putLong("download$s", t.download)
            .putLong("total$s", t.total)
            .putLong("expire$s", t.expire)
            .apply()
    }

    fun load(context: Context, profile: String? = null): SubTraffic? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val s = suffix(profile)
        val upload = p.getLong("upload$s", -1)
        val download = p.getLong("download$s", -1)
        val total = p.getLong("total$s", -1)
        val expire = p.getLong("expire$s", -1)
        if (total <= 0 && upload < 0 && download < 0 && expire <= 0) return null
        return SubTraffic(upload, download, total, expire)
    }

    /** 清除指定配置的流量；profile 为空时清全局。 */
    fun clear(context: Context, profile: String? = null) {
        val s = suffix(profile)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("upload$s").remove("download$s")
            .remove("total$s").remove("expire$s")
            .apply()
    }

    /** 生成首页显示的紧凑文本。 */
    fun describe(t: SubTraffic?): String {
        if (t == null) return "剩余流量: 订阅未提供"
        val parts = mutableListOf<String>()
        if (t.total > 0) {
            parts.add("剩余 ${formatBytes(t.remaining)} / ${formatBytes(t.total)}")
            parts.add("已用 ${formatBytes(t.used)}")
        } else if (t.used > 0) {
            parts.add("已用 ${formatBytes(t.used)}")
        } else {
            parts.add("订阅未提供流量额度")
        }
        if (t.expire > 0) parts.add("到期 ${formatExpire(t.expire)}")
        return "流量 " + parts.joinToString(" · ")
    }

    /** 字节数人性化格式化。 */
    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "-"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        if (gb < 1024) return String.format(Locale.US, "%.2f GB", gb)
        val tb = gb / 1024.0
        return String.format(Locale.US, "%.2f TB", tb)
    }

    /** Unix 秒时间戳格式化为日期。 */
    fun formatExpire(expire: Long): String {
        if (expire <= 0) return "未知"
        return try {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            // expire 单位秒；用 Math.multiplyExact 检测溢出，异常值回退「未知」
            sdf.format(Date(Math.multiplyExact(expire, 1000L)))
        } catch (_: Exception) {
            "未知"
        }
    }
}
