package com.watchclash.app

import android.content.Context
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 节点选择：解析订阅配置中的 select 代理组，并通过 mihomo API 切换节点。
 */
object NodeSelector {

    data class SelectorGroup(val name: String, val nodes: List<String>)

    private fun apiBase() = "http://127.0.0.1:${MihomoCore.API_PORT}"

    /**
     * 读取指定配置中的 select 类型代理组（用于节点选择）。
     * @param profile 指定要读取的配置文件；传 null 时回退到「当前配置」。
     * 明确传入配置可避免「后台线程里二次读取 current」在切换配置瞬间产生竞态，
     * 导致节点列表读到切换前的旧配置。
     */
    fun readGroups(context: Context, profile: File? = null): List<SelectorGroup> {
        return try {
            val target = profile ?: ProfileManager.current(context) ?: return emptyList()
            VpnStatus.log("读取节点列表: 配置=${target.name}")
            @Suppress("UNCHECKED_CAST")
            val map = Yaml().load<Any?>(target.readText()) as? Map<String, Any?> ?: return emptyList()
            val groups = map["proxy-groups"] as? List<*> ?: return emptyList()
            val result = mutableListOf<SelectorGroup>()
            for (g in groups) {
                val gm = g as? Map<*, *> ?: continue
                if (!gm["type"].toString().equals("select", true)) continue
                val name = gm["name"]?.toString() ?: continue
                // 订阅常把「剩余流量：XX GB」「套餐到期：XX」这类信息伪装成节点塞进 proxies，
                // 它们不是真实代理，测速只会得到 504/503 并让用户误以为节点全挂。读取时剔除。
                val nodes = (gm["proxies"] as? List<*>)?.mapNotNull { it?.toString() }
                    ?.filterNot { looksLikePlaceholder(it) } ?: continue
                if (nodes.isNotEmpty()) result.add(SelectorGroup(name, nodes))
            }
            result
        } catch (e: Exception) {
            VpnStatus.log("读取节点列表失败: ${e.message}")
            emptyList()
        }
    }

    /**
     * 判断是否为订阅塞进 proxies 的「信息展示项」而非真实节点。
     * 用「含中文冒号或单位 + 流量/套餐/到期」的组合特征，尽量保守以免误伤真实节点名。
     */
    private fun looksLikePlaceholder(name: String): Boolean {
        if (name.length > 40) return true
        val keywords = listOf("剩余流量", "已用流量", "总流量", "套餐", "到期", "过期", "剩余天数", "重置时间", "有效期")
        if (keywords.any { name.contains(it) }) return true
        // 「剩余流量：94.04 GB」这类：含中文冒号且带流量单位
        if (name.contains("：") && Regex("GB|MB|TB|天|小时", RegexOption.IGNORE_CASE).containsMatchIn(name)) return true
        return false
    }

    /** 查询某代理组当前选中的节点（内核运行时）。 */
    fun current(group: String): String? {
        return try {
            val conn = URL("${apiBase()}/proxies/${encPath(group)}").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            val code = conn.responseCode
            if (code !in 200..299) return null
            val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
            conn.disconnect()
            val map = Yaml().load<Any?>(body) as? Map<*, *>
            map?.get("now")?.toString()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 读取内核当前实际加载的代理/代理组名称集合。
     *
     * 订阅常把「剩余流量：XX GB」「套餐到期：长期有效」这类占位文本，以及
     * 嵌套组名塞进 select 组的 proxies 列表。它们并非真实代理，内核 API 里
     * 查不到，直接测速会得到 404 Resource not found。用本方法做白名单过滤，
     * 只测内核真实存在的代理，从源头消除无效请求与 404 日志。
     *
     * 读取失败/内核未就绪时返回空集合，调用方应据此跳过过滤而非误判全部不可用。
     */
    fun availableProxies(): Set<String> {
        return try {
            val conn = URL("${apiBase()}/proxies").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 5000
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return emptySet()
            }
            val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
            conn.disconnect()
            val root = Yaml().load<Any?>(body) as? Map<*, *> ?: return emptySet()
            val proxies = root["proxies"] as? Map<*, *> ?: return emptySet()
            proxies.keys.mapNotNull { it?.toString() }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    /**
     * 等待内核代理列表真正加载完成后再返回白名单。
     *
     * mihomo 的 API 端口早于 proxy-providers 节点注册就绪：端口刚监听时
     * /proxies 往往还是空的或只有内置组，此时读取会把真实节点误判为
     * 「内核中无此代理」。轮询到连续两次读到相同且非空的集合再返回。
     * 超时则返回最后一次读到的集合（可能不全，但聊胜于无）。
     */
    fun waitAvailableProxies(maxWaitMs: Int = 5000): Set<String> {
        var last: Set<String> = emptySet()
        var stable = 0
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val cur = availableProxies()
            if (cur.isNotEmpty() && cur == last) {
                stable++
                if (stable >= 2) return cur
            } else {
                stable = 0
            }
            last = cur
            try { Thread.sleep(250) } catch (_: InterruptedException) { break }
        }
        return last
    }

    /** 切换某代理组到指定节点。 */
    fun select(group: String, node: String): Result<Unit> {
        return try {
            val conn = URL("${apiBase()}/proxies/${encPath(group)}").openConnection() as HttpURLConnection
            conn.requestMethod = "PUT"
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write("""{"name":"${jsonEscape(node)}"}""".toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) Result.success(Unit)
            else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 主动测试单个节点的延迟（毫秒），超时/失败返回 null。
     * 探测地址国内外双回退：Cloudflare 全球可达，gstatic 兜底。
     * 只要任一地址通就返回，成功节点无额外开销；只有都不通才判失败。
     */
    fun delay(node: String, timeoutMs: Int = 8000): Int? {
        // 国内国外都可达优先；gstatic 在国内直连受干扰，仅作兜底
        val targets = listOf(
            "http://cp.cloudflare.com/generate_204",
            "http://www.gstatic.com/generate_204",
        )
        for (target in targets) {
            val r = delayOnce(node, target, timeoutMs)
            if (r.value != null) return r.value
            // 404 Resource not found = 该名字在内核里不是真实代理，换探测 URL 也一样，
            // 立即停止，避免每个失效项白白请求两次、刷两行 404 日志。
            if (r.missingProxy) return null
        }
        return null
    }

    private data class DelayResult(val value: Int?, val missingProxy: Boolean = false)

    private fun delayOnce(node: String, target: String, timeoutMs: Int): DelayResult {
        return try {
            // expected=204：generate_204 真实返回 204，显式声明避免某些版本按 200 判定失败。
            val url = "${apiBase()}/proxies/${encPath(node)}/delay" +
                    "?timeout=$timeoutMs&url=${encQuery(target)}&expected=204"
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            // mihomo 内部按 timeoutMs 探测，API 层需多留 2 秒读余量，避免边界处
            // 内部还没返回、外层先 SocketTimeout 而误判成「超时」。
            conn.readTimeout = timeoutMs + 2000
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = try {
                    conn.errorStream?.readBytes()?.toString(Charsets.UTF_8)?.take(160)
                } catch (_: Exception) { null }
                conn.disconnect()
                // 代理名不存在属于确定性错误，静默跳过，不记日志（白名单已先行过滤，理论上很少到这里）
                if (code == 404 && err?.contains("Resource not found", true) == true) {
                    return DelayResult(null, missingProxy = true)
                }
                // 503（dial 目标失败）/504（探测超时）是节点本身的正常测速结果，界面会显示「超时」，
                // 不再逐条记日志——103 个节点 × 2 地址会刷出 200+ 行，把真正的故障信息淹没。
                if (code == 503 || code == 504) return DelayResult(null)
                VpnStatus.log("测速失败[$node]($target): HTTP $code ${err ?: ""}")
                return DelayResult(null)
            }
            val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
            conn.disconnect()
            val map = Yaml().load<Any?>(body) as? Map<*, *>
            val d = (map?.get("delay") as? Number)?.toInt()
            if (d == null) VpnStatus.log("测速失败[$node]($target): 无 delay 字段 body=$body")
            DelayResult(d)
        } catch (e: Exception) {
            // 内核被连接/断开流程抢占退出时，对 9090 的请求会抛 ConnectException。
            // 这是并发时序、非节点问题，且会一次刷出成百上千行，这里静默处理。
            if (e !is java.net.ConnectException) {
                VpnStatus.log("测速失败[$node]($target): ${e.javaClass.simpleName} ${e.message ?: ""}")
            }
            DelayResult(null)
        }
    }

    /** query 参数编码：空格用 + 是合法的。 */
    private fun encQuery(s: String): String = URLEncoder.encode(s, "UTF-8")

    /**
     * URL 路径段编码：必须把空格编码成 %20，不能用 URLEncoder 默认的 +。
     * 路径解码不会把 + 还原成空格，节点名含空格时会 404 → 被误报为「超时」。
     */
    private fun encPath(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun jsonEscape(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
}
