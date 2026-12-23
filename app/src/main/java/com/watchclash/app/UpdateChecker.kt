package com.watchclash.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用更新检测：从官网（平时上传下载页的站点）读取 version.json，
 * 与本机版本比较，有新版则提示前往下载。
 */
object UpdateChecker {

    /** 官网首页（也是下载页）。 */
    const val HOME_URL = "https://aeeee7c87813854d1.app.workbuddy.host/index.html?sharecode=SLH2TS5GWT"
    /** 版本信息文件，随下载页一起上传。 */
    const val VERSION_URL = "https://aeeee7c87813854d1.app.workbuddy.host/version.json?sharecode=SLH2TS5GWT"
    /** GitHub 仓库（源码与 Releases 安装包）。 */
    const val GITHUB_URL = "https://github.com/nim661585-bit/WatchClash"

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val downloadUrl: String,
        val notes: String,
        val lanzouUrl: String = "",
        val lanzouPwd: String = "",
    )

    /** 异步检测；回调在主线程。 */
    fun check(context: Context, callback: (Result<UpdateInfo?>) -> Unit) {
        Thread({
            val result = try {
                val conn = URL(VERSION_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "GET"
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    throw java.io.IOException("HTTP $code")
                }
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val json = JSONObject(text)
                val info = UpdateInfo(
                    versionCode = json.optInt("versionCode", -1),
                    versionName = json.optString("versionName", ""),
                    downloadUrl = json.optString("downloadUrl", HOME_URL),
                    notes = json.optString("notes", ""),
                    lanzouUrl = json.optString("lanzouUrl", ""),
                    lanzouPwd = json.optString("lanzouPwd", "").ifBlank { pwdFromUrl(json.optString("lanzouUrl", "")) },
                )
                val currentCode = try {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionCode
                } catch (_: Exception) {
                    -1
                }
                if (info.versionCode > currentCode) Result.success(info) else Result.success(null)
            } catch (e: Exception) {
                Result.failure(e)
            }
            Handler(Looper.getMainLooper()).post { callback(result) }
        }, "update-check").start()
    }

    /** 用浏览器打开官网/下载页。 */
    fun openHome(context: Context) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(HOME_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    /** 用浏览器打开 GitHub 仓库；失败返回 false 以便界面提示地址。 */
    fun openGithub(context: Context): Boolean {
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 用浏览器打开新版本 APK 直链。 */
    fun openDownload(context: Context, info: UpdateInfo) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            openHome(context)
        }
    }

    /** 用浏览器打开任意链接；失败返回 false 以便界面提示地址。 */
    fun openUrl(context: Context, url: String): Boolean {
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 蓝奏云分享 ID 绑定 iyiy7.com 主域；部分网络对该域名解析异常，可换二级前缀绕过。 */
    private val LANZOU_ALT_PREFIXES = arrayOf("wwbka", "pan", "www", "wwx", "wwsa", "lanzou")

    /** 生成备用域名链接（仅替换二级前缀，保留路径与提取码）。 */
    fun lanzouAltUrl(url: String, index: Int): String {
        val i = ((index % LANZOU_ALT_PREFIXES.size) + LANZOU_ALT_PREFIXES.size) % LANZOU_ALT_PREFIXES.size
        return try {
            val u = Uri.parse(url)
            val host = u.host ?: return url
            val dot = host.indexOf('.')
            if (dot <= 0) return url
            val rebuilt = Uri.Builder()
                .scheme(u.scheme ?: "http")
                .authority(LANZOU_ALT_PREFIXES[i] + host.substring(dot))
                .path(u.path)
                .query(u.query)
                .fragment(u.fragment)
                .build()
            rebuilt.toString()
        } catch (_: Exception) {
            url
        }
    }

    /** 从带 ?pwd=xxxx 的链接中解析提取码。 */
    fun pwdFromUrl(url: String): String {
        return try {
            Uri.parse(url).getQueryParameter("pwd")?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    /** 异步读取 version.json 中的蓝奏云文件夹链接与提取码（每次发布会自动更新），回调在主线程。 */
    fun fetchLanzouInfo(callback: (String?, String) -> Unit) {
        Thread({
            var url: String? = null
            var pwd = ""
            try {
                val conn = URL(VERSION_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "GET"
                if (conn.responseCode != HttpURLConnection.HTTP_OK) throw java.io.IOException("HTTP ${conn.responseCode}")
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val json = JSONObject(text)
                val u = json.optString("lanzouUrl", "").trim()
                if (u.isNotEmpty()) {
                    url = u
                    pwd = json.optString("lanzouPwd", "").trim().ifEmpty { pwdFromUrl(u) }
                }
            } catch (_: Exception) {
            }
            val finalUrl = url
            val finalPwd = pwd
            Handler(Looper.getMainLooper()).post { callback(finalUrl, finalPwd) }
        }, "fetch-lanzou").start()
    }
}
