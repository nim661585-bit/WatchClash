package com.watchclash.app

import android.content.Context
import android.net.Uri
import org.yaml.snakeyaml.Yaml

/**
 * 配置导出：把当前配置还原成通用 Clash YAML。
 * 导入时为手表环境注入了 mixed-port / external-controller / dns / sniffer / 自建 GLOBAL 等
 * 运行时字段，这些对其他客户端无意义甚至有害；导出时剥掉，只保留通用内容：
 * proxies / proxy-groups / proxy-providers / rule-providers / rules。
 */
object ConfigExporter {

    private val KEEP = setOf(
        "proxies", "proxy-groups", "proxy-providers", "rule-providers", "rules"
    )

    /** 返回通用格式的 YAML 文本。 */
    fun toGenericYaml(raw: String): String {
        return try {
            @Suppress("UNCHECKED_CAST")
            val map = Yaml().load<Any?>(raw) as? MutableMap<String, Any?> ?: return raw
            val out = linkedMapOf<String, Any?>()

            // 按通用顺序输出
            KEEP.forEach { k ->
                if (map.containsKey(k)) out[k] = map[k]
            }
            // 清理代理组里的 mihomo 专有/本 App 注入字段
            cleanGroups(out["proxy-groups"])

            val header = buildString {
                append("# WatchClash 导出的通用 Clash 配置\n")
                append("# 可导入 Clash Verge / Clash.Meta / Stash / OpenClash 等客户端\n")
            }
            header + "\n" + Yaml().dump(out)
        } catch (_: Exception) {
            // 解析失败时做文本级剥离，尽量给出可用结果
            stripByText(raw)
        }
    }

    /** 移除本 App 注入的 url-test「自动测速」组与 GLOBAL 的 default-selected 字段。 */
    @Suppress("UNCHECKED_CAST")
    private fun cleanGroups(groups: Any?) {
        val list = groups as? MutableList<Any?> ?: return
        val iterator = list.iterator()
        while (iterator.hasNext()) {
            val g = iterator.next() as? MutableMap<String, Any?> ?: continue
            val name = g["name"]?.toString() ?: ""
            val type = g["type"]?.toString() ?: ""
            // App 自建的自动测速组：其他客户端无此组也能正常工作，移除保持干净
            if (name == "自动测速" && type.equals("url-test", true)) {
                iterator.remove()
                continue
            }
            g.remove("default-selected")
        }
        // 引用了「自动测速」的 GLOBAL，把默认项指向该组第一个真实节点/组
        list.forEach { item ->
            val g = item as? MutableMap<String, Any?> ?: return@forEach
            if (g["name"]?.toString().equals("GLOBAL", true)) {
                val proxies = g["proxies"] as? MutableList<Any?> ?: return@forEach
                val cleaned = proxies.filter { it?.toString() != "自动测速" }
                g["proxies"] = cleaned
                g.remove("default-selected")
            }
        }
    }

    /** 文本级兜底：按行删除本 App 注入的顶级配置段。 */
    private fun stripByText(raw: String): String {
        val dropTop = setOf(
            "port", "socks-port", "redir-port", "mixed-port", "allow-lan",
            "external-controller", "external-ui", "secret", "mode", "log-level",
            "dns", "sniffer", "tun", "profile"
        )
        val lines = raw.lines().toMutableList()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val key = line.substringBefore(':').trim()
            if (!line.startsWith(" ") && !line.startsWith("\t") && key in dropTop) {
                lines.removeAt(i)
                // 删除该段下所有缩进行
                while (i < lines.size && (lines[i].startsWith(" ") || lines[i].startsWith("\t") || lines[i].isBlank())) {
                    lines.removeAt(i)
                }
            } else {
                i++
            }
        }
        return "# WatchClash 导出的通用 Clash 配置\n\n" + lines.joinToString("\n").trim()
    }

    data class Prepared(val fileName: String, val content: String)

    /** 准备导出的通用配置（供用户自选保存位置）。无配置返回 null。 */
    fun prepare(context: Context): Prepared? {
        val profile = ProfileManager.current(context) ?: return null
        val generic = toGenericYaml(profile.readText(Charsets.UTF_8))
        return Prepared("watchclash_config_${profile.nameWithoutExtension}.yaml", generic)
    }

    /** 把内容写入用户通过系统文件选择器选定的 Uri。返回是否成功。 */
    fun writeToUri(context: Context, uri: Uri, content: String): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
            } ?: return false
            true
        } catch (e: Exception) {
            VpnStatus.log("导出配置写入失败: ${e.message}")
            false
        }
    }

    /**
     * 注：旧的 exportAndShare() 已移除。
     * 它把文件写到 getExternalFilesDir()/exports 再用 FileProvider 分享，
     * 在部分机型（老鸿蒙 / 魔改安卓）上 FileProvider 配置的 root 与该路径不匹配，
     * getUriForFile() 抛 "Failed to find configured root"，导致点击导出即崩溃。
     * 现在配置导出统一走系统文件选择器（SAF, ACTION_CREATE_DOCUMENT）让用户自选位置，
     * 彻底绕开 FileProvider 路径兼容问题。
     */
}
