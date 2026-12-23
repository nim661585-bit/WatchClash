package com.watchclash.app

import android.content.Context
import android.util.Base64
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object ConfigImporter {

    data class ImportResult(val file: File, val proxyCount: Int, val traffic: TrafficInfo.SubTraffic? = null)

    /**
     * 从订阅 URL 下载并导入配置。
     * @param fixedName 指定时强制用该文件名保存（用于「更新节点」覆写原配置，避免累积多份）；
     *                  为空时按内容猜测名称（首次导入）。
     */
    fun importUrl(context: Context, url: String, fixedName: String? = null): ImportResult {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20000
        conn.readTimeout = 40000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "clash-meta/1.0 watchclash")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw Exception("HTTP $code")
            val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
            val content = normalize(body)
            val name = fixedName?.takeIf { it.isNotBlank() } ?: guessName(url, content)
            // 解析订阅套餐流量信息（subscription-userinfo），有则持久化、无则清空旧值
            val header = readSubscriptionInfo(conn)
            val traffic = TrafficInfo.parseSubscription(header)
            val result = importContent(context, name, content)
            // URL 与配置名绑定，供切换配置/自动刷新时按各自来源拉流量
            if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
                AppPrefs.subscriptionUrl = url
                AppPrefs.setSubscriptionUrlFor(result.file.name, url)
            }
            if (traffic != null) TrafficInfo.save(context, traffic, result.file.name)
            else TrafficInfo.clear(context, result.file.name)
            if (traffic != null) {
                VpnStatus.log("订阅流量: 已用 ${TrafficInfo.formatBytes(traffic.used)} / 总 ${TrafficInfo.formatBytes(traffic.total)}，到期 ${TrafficInfo.formatExpire(traffic.expire)}")
            }
            return result.copy(traffic = traffic)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 仅探测订阅流量余量，不下载/解析配置体。
     * 用 HEAD 请求（多数订阅服务支持），失败则回退 GET 但只读响应头后立即断开，
     * 尽量省流量——手表场景下这点很重要。
     */
    fun fetchTraffic(url: String): TrafficInfo.SubTraffic? {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        fun probe(method: String): TrafficInfo.SubTraffic? {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 12000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "clash-meta/1.0 watchclash")
                conn.requestMethod = method
                val code = conn.responseCode
                if (code !in 200..299) return null
                return TrafficInfo.parseSubscription(readSubscriptionInfo(conn))
            } catch (_: Exception) {
                return null
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        // HEAD 不支持/无流量头时回退 GET（GET 也不读 body，只读头）
        return probe("HEAD") ?: probe("GET")
    }

    /**
     * 忽略大小写查找 subscription-userinfo 响应头。
     * 优先用 HttpURLConnection 按名称取值（内部已忽略大小写、实现最可靠）；
     * 兜底再遍历——注意索引 0 是状态行、getHeaderFieldKey(0) 返回 null，
     * 必须从索引 1 开始，否则会一无所获（这是之前流量始终读不到的根因）。
     */
    private fun readSubscriptionInfo(conn: HttpURLConnection): String? {
        val direct = conn.getHeaderField("subscription-userinfo")
        if (!direct.isNullOrBlank()) return direct
        var i = 1
        while (true) {
            val key = conn.getHeaderFieldKey(i) ?: break
            if (key.equals("subscription-userinfo", true)) return conn.getHeaderField(i)
            i++
        }
        return null
    }

    /** 导入已有内容（文件 / 扫码 URL 下载后的结果）。 */
    fun importContent(context: Context, name: String, raw: String): ImportResult {
        val content = normalize(raw)
        val finalYaml = injectRuntimeSettings(content)
        val f = ProfileManager.save(context, name, finalYaml)
        ProfileManager.setCurrent(f.name)
        val count = countProxies(finalYaml)
        VpnStatus.log("导入配置: ${f.name}（节点数: $count）")
        return ImportResult(f, count)
    }

    /** 解码 base64 包裹的订阅；已是 YAML 则原样返回。 */
    fun normalize(raw: String): String {
        var s = raw.trim().removePrefix("\uFEFF")
        if (s.isEmpty()) throw Exception("内容为空")
        if (looksLikeYaml(s)) return s
        if (looksLikeNodeList(s)) return convertNodeList(s)
        // 尝试 base64 解码
        try {
            val cleaned = s.replace(Regex("\\s"), "")
            val decoded = String(Base64.decode(cleaned, Base64.DEFAULT), Charsets.UTF_8).trim()
            if (looksLikeYaml(decoded)) return decoded
            if (looksLikeNodeList(decoded)) return convertNodeList(decoded)
            // 某些订阅是 URL-safe base64
            val decoded2 = String(Base64.decode(cleaned, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8).trim()
            if (looksLikeYaml(decoded2)) return decoded2
            if (looksLikeNodeList(decoded2)) return convertNodeList(decoded2)
        } catch (_: Exception) {
        }
        return s
    }

    private fun looksLikeYaml(s: String): Boolean {
        return s.contains("proxies:") || s.contains("proxy-groups:") ||
            s.contains("proxy-providers:") || s.contains("mixed-port") ||
            s.contains("mode:") && (s.contains("port:") || s.contains("rules:"))
    }

    private fun looksLikeNodeList(s: String): Boolean {
        val lower = s.trim().lowercase()
        return lower.contains("ss://") || lower.contains("vmess://") ||
            lower.contains("vless://") || lower.contains("trojan://") ||
            lower.contains("hysteria2://") || lower.contains("hy2://") ||
            lower.contains("tuic://")
    }

    /** 确保内核所需的运行参数：混合端口、关闭 tun、关闭外网访问等。 */
    fun injectRuntimeSettings(content: String): String {
        return try {
            @Suppress("UNCHECKED_CAST")
            val map = Yaml().load<Any?>(content) as? MutableMap<String, Any?> ?: return textInject(content)
            map["mixed-port"] = MihomoCore.MIXED_PORT
            map["allow-lan"] = false
            map.remove("tun")
            map.remove("port")
            map.remove("socks-port")
            map.remove("redir-port")
            map["external-controller"] = "127.0.0.1:${MihomoCore.API_PORT}"
            map.remove("secret")
            map.remove("external-ui")
            if (!map.containsKey("mode")) map["mode"] = "rule"
            if (!map.containsKey("log-level")) map["log-level"] = "info"
        // 强制注入防污染 DNS：外层已用 fake-ip 还原域名，这里用「国内直连 + 国外走代理」保证干净解析
        // ipv6=false：AAAA 污染严重（日志里大量 2001::1 / 2001:4860:: 超时），关闭内核 IPv6 解析
        val dnsMap = linkedMapOf<String, Any?>(
            "enable" to true,
            "ipv6" to false,
            // default-nameserver 必须是纯 IP：用于解析 DoH 服务器域名本身（先有鸡再有蛋）
            "default-nameserver" to listOf("223.5.5.5", "119.29.29.29")
        )
        // 关键：节点自己的落地域名（如机场动态域名 xx.tube-cat.com）也走 UDP 53 会被污染，
        // 解析到错误 IP → dial 超时（日志里 context deadline exceeded）。用 proxy-server-nameserver
        // 让 mihomo 专门用 DoH 解析节点域名，规避污染——这正是同内核 Clash Meta 默认更稳的原因。
        // 双 DoH 互备（腾讯 + 阿里，国内可达且抗污染）。不放 UDP 兜底：混用会取到被污染的 UDP 结果，
        // 两个大厂 DoH 同时不可达的概率极低；default-nameserver 已保证 DoH 域名本身能被解析。
        dnsMap["proxy-server-nameserver"] = listOf(
            "https://doh.pub/dns-query",
            "https://dns.alidns.com/dns-query"
        )
        dnsMap["nameserver"] = listOf("223.5.5.5", "119.29.29.29")
        dnsMap["fallback"] = listOf("8.8.8.8", "1.1.1.1")
        dnsMap["fallback-filter"] = mapOf(
            "geoip" to true,
            "geoip-code" to "CN",
            "ipcidr" to listOf("240.0.0.0/4")
        )
        map["dns"] = dnsMap
        // 关键：开启域名嗅探。浏览器若用 DoH/自身 DNS 绕过系统解析（FakeDns 拦不到），
        // 会拿污染 IP（如 199.16.158.12）直连，TLS 握手收到非 TLS 数据 →
        // 浏览器报「使用了不受支持的协议 / ERR_SSL_PROTOCOL_ERROR」。
        // Sniffer 从 TLS ClientHello 的 SNI 读出真实域名并覆盖目标，重新按域名规则走代理 + 干净解析。
        map["sniffer"] = mapOf(
            "enable" to true,
            "force-dns-mapping" to true,
            "parse-pure-ip" to true,
            "override-destination" to true,
            "sniff" to mapOf(
                "TLS" to mapOf("ports" to listOf(443, 8443)),
                "HTTP" to mapOf("ports" to listOf(80, "8080-8880")),
                "QUIC" to mapOf("ports" to listOf(443, 8443))
            )
        )
        normalizeProxyGroups(map)
        Yaml().dump(map)
    } catch (e: Exception) {
        textInject(content)
    }
}

    /**
     * 归一化代理组，确保「全局」模式可用。
     *
     * mihomo 的 global 模式会把所有流量交给名字叫 GLOBAL 的 select 组。
     * 但很多订阅自带的 GLOBAL 组为空或没有正确引用节点，导致全局模式下
     * 实际走 DIRECT（日志里表现为 dial tcp <目标IP> 直连超时，手表提示网络未连接）。
     *
     * 这里做两件事：
     * 1. 由应用自建一个可靠的空组兜底的 GLOBAL，并把 GLOBAL 放到第一位；
     * 2. 新建一个应用可控的 url-test 组，让 GLOBAL 默认自动选择最快可用节点。
     * 订阅原有的组与规则保持不变，规则模式不受影响。
     */
    private fun normalizeProxyGroups(map: MutableMap<String, Any?>) {
        try {
            val providers = ((map["proxy-providers"] as? Map<*, *>)?.keys ?: emptyList<Any?>())
                .mapNotNull { it?.toString() }
            val inlineProxies = (map["proxies"] as? List<*> ?: emptyList<Any?>())
                .mapNotNull { p -> (p as? Map<*, *>)?.get("name")?.toString() }
            val groups = (map["proxy-groups"] as? List<*> ?: emptyList<Any?>())
                .mapNotNull { it as? Map<*, *> }
                .toMutableList()
            val groupNames = groups.mapNotNull { it["name"]?.toString() }

            val hasMembers = providers.isNotEmpty() || inlineProxies.isNotEmpty()

            // 应用自建自动测速组（固定名称，保证重复归一化幂等）
            val autoName = "自动测速"
            val autoExists = groupNames.contains(autoName)

            // 组装 GLOBAL：默认走自动测速，其次 DIRECT、订阅其它组、内联节点
            val globalMembers = linkedSetOf<String>()
            if (hasMembers) globalMembers.add(autoName)
            globalMembers.add("DIRECT")
            groupNames.filter { !it.equals("GLOBAL", true) && it != autoName }.forEach { globalMembers.add(it) }
            inlineProxies.forEach { globalMembers.add(it) }

            val global = linkedMapOf<String, Any?>(
                "name" to "GLOBAL",
                "type" to "select",
                "proxies" to globalMembers.toList()
            )
            if (providers.isNotEmpty()) global["use"] = providers
            if (hasMembers) global["default-selected"] = autoName

            // 保留除旧 GLOBAL 与旧 auto 之外的组，保持订阅原有组与规则不变
            val rest = groups.filter {
                val n = it["name"].toString()
                !n.equals("GLOBAL", true) && n != autoName
            }
            val rebuilt = mutableListOf<Map<*, *>>()
            rebuilt.add(global)
            if (hasMembers) {
                if (autoExists) {
                    rebuilt.add(groups.first { it["name"].toString() == autoName })
                } else {
                    val auto = linkedMapOf<String, Any?>(
                        "name" to autoName,
                        "type" to "url-test",
                        "url" to "http://cp.cloudflare.com/generate_204",
                        "interval" to 300
                    )
                    if (providers.isNotEmpty()) auto["use"] = providers
                    if (inlineProxies.isNotEmpty()) auto["proxies"] = inlineProxies
                    rebuilt.add(auto)
                }
            }
            rebuilt.addAll(rest)
            map["proxy-groups"] = rebuilt
        } catch (_: Exception) {
            // 归一化失败时保持订阅原样，避免破坏原本可用的配置
        }
    }

    /**
     * 连接前归一化配置并写入内核工作目录，返回最终配置文件。
     * 对已导入的旧配置也会在连接时补上 GLOBAL 组，保证全局模式可用。
     */
    fun prepareForCore(context: Context, profile: File): File {
        var normalized = injectRuntimeSettings(profile.readText())
        // 失效节点剔除：把测速超时的节点从自动选择组（url-test/fallback）里移除，
        // 避免 GLOBAL/自动选择反复选中失效的中转/IEPL 节点导致连接超时。
        // 黑名单带 24h TTL 可自动恢复，测速成功也会立即移除，不会永久误杀。
        val blacklist = NodeBlacklist.current(context, profile.nameWithoutExtension)
        if (blacklist.isNotEmpty()) {
            normalized = applyBlacklist(normalized, blacklist)
        }
        val dir = File(context.filesDir, "core")
        if (!dir.exists()) dir.mkdirs()
        val f = File(dir, "config.yaml")
        f.writeText(normalized)
        // 自检：确认嗅探与 DNS 配置确实写入了，便于从日志判断是否生效
        val hasSniffer = normalized.contains("sniffer:") && normalized.contains("parse-pure-ip")
        val hasDoh = normalized.contains("proxy-server-nameserver")
        VpnStatus.log("配置检查: 域名嗅探=${if (hasSniffer) "已启用" else "未启用"}，节点域名DoH=${if (hasDoh) "已启用" else "未启用"}")
        if (blacklist.isNotEmpty()) VpnStatus.log("配置检查: 已剔除 ${blacklist.size} 个失效节点（自动选择组）")
        return f
    }

    /**
     * 从 url-test / fallback 自动选择组中剔除失效节点。
     * 只处理内联 proxies 列表（该订阅为内联节点），不动 select 组——用户仍可手动尝试任意节点。
     * 空组保护：过滤后为空则保留原样，避免 mihomo 因空组报错。
     */
    private fun applyBlacklist(yaml: String, blacklist: Set<String>): String {
        return try {
            @Suppress("UNCHECKED_CAST")
            val map = Yaml().load<Any?>(yaml) as? MutableMap<String, Any?> ?: return yaml
            val groups = map["proxy-groups"] as? List<*> ?: return yaml
            var changed = false
            val rebuilt = groups.map { g ->
                val gm = g as? Map<*, *> ?: return@map g
                val type = gm["type"]?.toString()?.lowercase(java.util.Locale.US) ?: ""
                if (type != "url-test" && type != "fallback") return@map g
                val proxies = (gm["proxies"] as? List<*>)?.mapNotNull { it?.toString() } ?: return@map g
                val kept = proxies.filterNot { it in blacklist }
                // 空组保护：全部被剔除则保留原列表
                if (kept.isEmpty() || kept.size == proxies.size) return@map g
                changed = true
                val out = LinkedHashMap<Any?, Any?>(gm)
                out["proxies"] = kept
                out as Map<*, *>
            }
            if (!changed) return yaml
            map["proxy-groups"] = rebuilt
            Yaml().dump(map)
        } catch (_: Exception) {
            yaml
        }
    }

    private fun textInject(content: String): String {
        val lines = content.lines().toMutableList()
        if (lines.none { it.trim().startsWith("mixed-port") }) {
            lines.add(0, "mixed-port: ${MihomoCore.MIXED_PORT}")
            lines.add(1, "allow-lan: false")
        }
        return lines.joinToString("\n")
    }

    private fun countProxies(yaml: String): Int {
        return try {
            val map = Yaml().load<Any?>(yaml) as? Map<*, *> ?: return 0
            val proxies = map["proxies"] as? List<*> ?: return 0
            proxies.size
        } catch (e: Exception) {
            0
        }
    }

    private fun guessName(url: String, content: String): String {
        // 尝试从内容中提取名称
        val m = Regex("^(?:#|//)?\\s*(.+?)\\s*$").find(content.lineSequence().firstOrNull() ?: "")
        if (m != null && m.groupValues[1].isNotBlank() && !m.groupValues[1].startsWith("port") && !m.groupValues[1].startsWith("mixed")) {
            return m.groupValues[1].take(40)
        }
        val path = url.substringAfterLast('/', "")
        val name = path.substringBefore('?').substringBefore('#')
        return if (name.isNotBlank() && name != "sub" && name != "subscribe") name.take(40)
        else "订阅_${System.currentTimeMillis()}"
    }

    private data class NodeProxy(val name: String, val yaml: String)

    /** 将节点 URL 列表（ss:// vmess:// vless:// trojan:// …）转换为 Clash 配置。 */
    private fun convertNodeList(text: String): String {
        val proxies = StringBuilder()
        val names = mutableListOf<String>()
        var index = 0
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val node = convertNode(line, index)
            if (node != null) {
                proxies.append(node.yaml).append("\n")
                names.add(node.name)
                index++
            }
        }
        if (index == 0) throw Exception("无法解析节点列表")
        return buildString {
            append("mixed-port: ${MihomoCore.MIXED_PORT}\n")
            append("allow-lan: false\n")
            append("mode: rule\n")
            append("log-level: info\n")
            append("proxies:\n")
            append(proxies.toString().prependIndent("  "))
            append("proxy-groups:\n")
            append("  - name: PROXY\n")
            append("    type: select\n")
            append("    proxies:\n")
            append("      - DIRECT\n")
            names.forEach { append("      - ").append(it).append("\n") }
            append("rules:\n")
            append("  - MATCH,PROXY\n")
        }
    }

    private fun convertNode(line: String, index: Int): NodeProxy? {
        return try {
            when {
                line.startsWith("ss://", true) -> convertSs(line, index)
                line.startsWith("vmess://", true) -> convertVmess(line, index)
                line.startsWith("vless://", true) -> convertVless(line, index)
                line.startsWith("trojan://", true) -> convertTrojan(line, index)
                line.startsWith("hysteria2://", true) || line.startsWith("hy2://", true) -> convertHysteria2(line, index)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun convertSs(line: String, index: Int): NodeProxy? {
        val raw = line.substringAfter("://")
        val name = raw.substringAfter('#', "").let { if (it.isEmpty()) "节点$index" else java.net.URLDecoder.decode(it, "UTF-8") }
        val body = raw.substringBefore('#')
        val at = body.indexOf('@')
        val (method, password) = if (at >= 0) {
            val mp = String(Base64.decode(body.substringBefore('@'), Base64.DEFAULT), Charsets.UTF_8)
            val c = mp.indexOf(':')
            if (c < 0) return null
            mp.substring(0, c) to mp.substring(c + 1)
        } else {
            val mp = String(Base64.decode(body, Base64.DEFAULT), Charsets.UTF_8)
            val c = mp.indexOf(':')
            if (c < 0) return null
            mp.substring(0, c) to mp.substring(c + 1)
        }
        val hostPort = body.substringAfter('@').substringBefore('/')
        val host = hostPort.substringBeforeLast(':')
        val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
        return NodeProxy(name, buildString {
            append("- name: \"").append(name).append("\"\n")
            append("  type: ss\n")
            append("  server: ").append(host).append("\n")
            append("  port: ").append(port).append("\n")
            append("  cipher: ").append(method).append("\n")
            append("  password: \"").append(password).append("\"\n")
        })
    }

    private fun convertVmess(line: String, index: Int): NodeProxy? {
        val raw = line.substringAfter("://")
        val json = String(Base64.decode(raw.substringBefore('#'), Base64.DEFAULT), Charsets.UTF_8)
        val name = raw.substringAfter('#', "").let { if (it.isEmpty()) "节点$index" else java.net.URLDecoder.decode(it, "UTF-8") }
        val map = Yaml().load<Map<String, Any?>>(json) ?: return null
        val nameInJson = map["ps"]?.toString() ?: name
        return NodeProxy(nameInJson, buildString {
            append("- name: \"").append(nameInJson).append("\"\n")
            append("  type: vmess\n")
            append("  server: ").append(map["add"]).append("\n")
            append("  port: ").append(map["port"] ?: 443).append("\n")
            append("  uuid: ").append(map["id"]).append("\n")
            append("  alterId: ").append(map["aid"] ?: 0).append("\n")
            append("  cipher: ").append(map["scy"] ?: "auto").append("\n")
            append("  udp: true\n")
        })
    }

    private fun convertVless(line: String, index: Int): NodeProxy? {
        val raw = line.substringAfter("://")
        val name = raw.substringAfter('#', "").let { if (it.isEmpty()) "节点$index" else java.net.URLDecoder.decode(it, "UTF-8") }
        val body = raw.substringBefore('#')
        val at = body.indexOf('@')
        if (at < 0) return null
        val uuid = body.substring(0, at)
        val hostPort = body.substring(at + 1).substringBefore('?')
        val host = hostPort.substringBeforeLast(':')
        val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
        return NodeProxy(name, buildString {
            append("- name: \"").append(name).append("\"\n")
            append("  type: vless\n")
            append("  server: ").append(host).append("\n")
            append("  port: ").append(port).append("\n")
            append("  uuid: ").append(uuid).append("\n")
            append("  udp: true\n")
        })
    }

    private fun convertTrojan(line: String, index: Int): NodeProxy? {
        val raw = line.substringAfter("://")
        val name = raw.substringAfter('#', "").let { if (it.isEmpty()) "节点$index" else java.net.URLDecoder.decode(it, "UTF-8") }
        val body = raw.substringBefore('#')
        val at = body.indexOf('@')
        if (at < 0) return null
        val password = body.substring(0, at)
        val hostPort = body.substring(at + 1).substringBefore('?')
        val host = hostPort.substringBeforeLast(':')
        val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
        return NodeProxy(name, buildString {
            append("- name: \"").append(name).append("\"\n")
            append("  type: trojan\n")
            append("  server: ").append(host).append("\n")
            append("  port: ").append(port).append("\n")
            append("  password: \"").append(password).append("\"\n")
            append("  udp: true\n")
        })
    }

    private fun convertHysteria2(line: String, index: Int): NodeProxy? {
        val raw = line.substringAfter("://")
        val name = raw.substringAfter('#', "").let { if (it.isEmpty()) "节点$index" else java.net.URLDecoder.decode(it, "UTF-8") }
        val body = raw.substringBefore('#')
        val at = body.indexOf('@')
        if (at < 0) return null
        val password = body.substring(0, at)
        val hostPort = body.substring(at + 1).substringBefore('?')
        val host = hostPort.substringBeforeLast(':')
        val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
        return NodeProxy(name, buildString {
            append("- name: \"").append(name).append("\"\n")
            append("  type: hysteria2\n")
            append("  server: ").append(host).append("\n")
            append("  port: ").append(port).append("\n")
            append("  password: \"").append(password).append("\"\n")
        })
    }
}
