package com.watchclash.app

import android.content.Context

/**
 * 失效节点临时黑名单。
 *
 * 测速超时（含 503/504）的节点记录于此，连接前生成配置时从 url-test/fallback
 * 自动选择组中剔除，避免自动选中失效的中转/IEPL 节点导致反复超时。
 *
 * 设计要点：
 * - 按配置隔离，互不影响；
 * - 24 小时 TTL 自动过期，防止节点恢复后被永久误杀；
 * - 测速成功的节点立即移出黑名单；
 * - 只影响自动选择组，select 组保留全部节点，用户仍可手动尝试任意节点。
 */
object NodeBlacklist {

    private const val PREFS = "watchclash_node_blacklist"
    private const val TTL_MS = 24L * 60 * 60 * 1000

    private fun suffix(profile: String?): String =
        if (profile.isNullOrEmpty()) "" else "_${profile.hashCode().toUInt().toString(36)}"

    /** 标记节点测速失败（记录时间戳，刷新 TTL）。 */
    fun markFailed(context: Context, profile: String?, node: String) {
        val s = suffix(profile)
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = (p.getStringSet("nodes$s", emptySet()) ?: emptySet()).toMutableSet()
        set.add(node)
        p.edit().putStringSet("nodes$s", set)
            .putLong("time$s", System.currentTimeMillis()).apply()
    }

    /** 标记节点测速成功：立即移出黑名单（节点已恢复）。 */
    fun markSuccess(context: Context, profile: String?, node: String) {
        val s = suffix(profile)
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = (p.getStringSet("nodes$s", emptySet()) ?: emptySet()).toMutableSet()
        if (set.remove(node)) p.edit().putStringSet("nodes$s", set).apply()
    }

    /** 读取当前有效黑名单；超过 TTL 自动清空，避免永久误杀。 */
    fun current(context: Context, profile: String?): Set<String> {
        val s = suffix(profile)
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val t = p.getLong("time$s", 0L)
        if (t <= 0L || System.currentTimeMillis() - t > TTL_MS) {
            p.edit().remove("nodes$s").remove("time$s").apply()
            return emptySet()
        }
        return p.getStringSet("nodes$s", emptySet()) ?: emptySet()
    }

    /** 清空指定配置的黑名单。 */
    fun clear(context: Context, profile: String?) {
        val s = suffix(profile)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("nodes$s").remove("time$s").apply()
    }
}
