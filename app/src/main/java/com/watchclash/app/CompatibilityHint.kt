package com.watchclash.app

import android.content.Context
import android.os.Build
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 设备兼容性提示。
 *
 * 纯血鸿蒙（HarmonyOS NEXT / 5+）已彻底移除 AOSP，根本无法安装 APK——
 * 也就是说这段安卓代码在纯血鸿蒙上没有运行机会。这里的作用有两点：
 *  1. 首页常驻「设备兼容说明」入口，用户在任何设备上都能主动查看支持范围；
 *  2. 若检测到疑似鸿蒙 NEXT 的运行环境（例如第三方转译容器），给出一次提示。
 *
 * 检测仅做「宽松推断」，任何异常都当作普通安卓处理，绝不影响主流程。
 */
object CompatibilityHint {

    /** 是否疑似纯血鸿蒙 / 非标准安卓环境。仅用于提示，不影响功能。 */
    fun looksLikePureHarmony(context: Context): Boolean {
        return try {
            val tags = listOf(
                sysProp("hw_sc.build.platform.version"),
                sysProp("ro.build.version.emui"),
                sysProp("persist.sys.ohos.version"),
                sysProp("ohos.build.version"),
            )
            // 厂商为华为/荣耀，且存在鸿蒙特征属性但未发现明确 AOSP 版本 → 宽松判定
            val vendorHuawei = listOf(Build.MANUFACTURER, Build.BRAND)
                .any { it.contains("huawei", true) || it.contains("honor", true) }
            val harmonyTag = tags.any { it.contains("NEXT", true) || it.contains("5.") || it.contains("6.") }
            vendorHuawei && harmonyTag
        } catch (_: Exception) {
            false
        }
    }

    private fun sysProp(key: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", key))
        val line = BufferedReader(InputStreamReader(p.inputStream)).use { it.readLine() }
        line ?: ""
    } catch (_: Exception) {
        ""
    }
}
