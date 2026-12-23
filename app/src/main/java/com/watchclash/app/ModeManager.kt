package com.watchclash.app

import org.yaml.snakeyaml.Yaml
import java.net.HttpURLConnection
import java.net.URL

/**
 * 代理模式管理：全局 / 规则 / 直连。
 *
 * 通过 mihomo 内置 API（PATCH /configs）实时切换 mode；
 * 模式会持久化，连接后自动应用上次选择。
 */
object ModeManager {

    const val GLOBAL = "global"
    const val RULE = "rule"
    const val DIRECT = "direct"

    private fun apiBase() = "http://127.0.0.1:${MihomoCore.API_PORT}"

    /** 切换代理模式（内核运行时）。 */
    fun setMode(mode: String): Result<Unit> {
        return try {
            val conn = URL("${apiBase()}/configs").openConnection() as HttpURLConnection
            conn.requestMethod = "PATCH"
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write("""{"mode":"$mode"}""".toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) Result.success(Unit)
            else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 查询当前模式（内核运行时）。 */
    fun current(): String? {
        return try {
            val conn = URL("${apiBase()}/configs").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            val code = conn.responseCode
            if (code !in 200..299) return null
            val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
            conn.disconnect()
            val map = Yaml().load<Any?>(body) as? Map<*, *>
            map?.get("mode")?.toString()
        } catch (e: Exception) {
            null
        }
    }

    fun save(mode: String) {
        AppPrefs.mode = mode
    }

    fun load(): String = AppPrefs.mode

    /** 把已保存的模式应用到内核（连接成功后调用）。 */
    fun applySaved(): Result<Unit> {
        val m = load()
        return if (m.isNotEmpty()) setMode(m) else Result.success(Unit)
    }
}
