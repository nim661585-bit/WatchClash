package com.watchclash.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 内置 APK 下载器：替代浏览器直链。
 * - 流式下载到应用私有目录，实时回调进度
 * - 支持取消
 * - 下载完成后用 FileProvider 调起系统安装器
 * - 支持把安装包另存到公共「下载」目录
 */
object ApkDownloader {

    data class Result(val file: File?, val error: String?)
    interface Callback {
        fun onProgress(percent: Int, downloaded: Long, total: Long)
        fun onDone(result: Result)
    }

    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
    }

    /** 后台下载；回调切到主线程由调用方处理。 */
    fun download(context: Context, url: String, fileName: String, cb: Callback) {
        cancelled.set(false)
        Thread({
            var conn: HttpURLConnection? = null
            try {
                val target = File(context.filesDir, "downloads")
                if (!target.exists()) target.mkdirs()
                val safe = fileName.replace(Regex("[^A-Za-z0-9._\\-]"), "_")
                val out = File(target, safe)

                conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 20000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "WatchClash-Updater")
                val code = conn.responseCode
                if (code !in 200..299) {
                    cb.onDone(Result(null, "HTTP $code"))
                    return@Thread
                }

                val total = conn.contentLength.toLong().coerceAtLeast(0)
                val input = conn.inputStream
                FileOutputStream(out).use { fos ->
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var lastPct = -1
                    while (true) {
                        if (cancelled.get()) {
                            fos.close()
                            out.delete()
                            cb.onDone(Result(null, "cancelled"))
                            return@Thread
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        downloaded += n
                        val pct = if (total > 0) (downloaded * 100 / total).toInt() else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            cb.onProgress(pct, downloaded, total)
                        }
                    }
                }
                input.close()
                if (out.length() < 1024 * 1024) {
                    out.delete()
                    cb.onDone(Result(null, "安装包不完整"))
                    return@Thread
                }
                cb.onDone(Result(out, null))
            } catch (e: Exception) {
                cb.onDone(Result(null, e.message ?: "下载失败"))
            } finally {
                conn?.disconnect()
            }
        }, "apk-download").start()
    }

    /** 调起系统安装器。兼容国产 ROM：安装前检查「未知来源」权限并引导授权。 */
    fun install(context: Context, file: File) {
        // Android 8+（API26）安装未知来源应用需用户授权；国产 ROM 管控更严，
        // 未授权时直接 start 会被静默拦截（表现为「点安装无反应」）。先引导授权。
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                if (!context.packageManager.canRequestPackageInstalls()) {
                    val settingsIntent = Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(settingsIntent)
                        android.widget.Toast.makeText(
                            context, "请先允许「安装未知应用」权限，再点立即安装",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } catch (_: Exception) {
                        // 部分 ROM 无此设置页，仍尝试直接安装
                        startInstallActivity(context, file)
                    }
                    return
                }
            } catch (_: Exception) {
            }
        }
        startInstallActivity(context, file)
    }

    private fun startInstallActivity(context: Context, file: File) {
        try {
            val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            // 某些手表系统无安装界面，退回用浏览器打开
            try {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                context.startActivity(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            } catch (_: Exception) {
            }
        }
    }

    /** 另存到公共 Download 目录（Android 10+ 用 MediaStore，无需存储权限）。 */
    fun saveToDownloads(context: Context, file: File, displayName: String): Boolean {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: return false
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: return false
                values.clear()
                values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
                if (!dir.exists()) dir.mkdirs()
                val dest = File(dir, displayName)
                file.inputStream().use { it.copyTo(FileOutputStream(dest)) }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /** 把已下载的安装包写入用户通过系统文件选择器选定的 Uri。 */
    fun saveToUri(context: Context, file: File, uri: Uri): Boolean {
        return try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out, 64 * 1024) }
            } ?: return false
            true
        } catch (_: Exception) {
            false
        }
    }
}
