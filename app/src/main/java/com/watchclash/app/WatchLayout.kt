package com.watchclash.app

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * 界面布局适配（用户可自己选择，不依赖自动检测）。
 *
 * - 手机布局：常规 16dp 边距，宽屏铺满。
 * - 方屏手表：紧凑边距，控件更高更容易点。
 * - 圆屏手表：按圆形屏幕的最大内接矩形铺开内容，**不留大片空白**；
 *   同时给 ScrollView 设置圆形背景，圆角外不出现突兀的方形白底。
 */
object WatchLayout {

    enum class Mode(val pref: String, val label: String) {
        AUTO("auto", "自动识别"),
        PHONE("phone", "手机布局"),
        ROUND("round", "圆屏手表"),
        SQUARE("square", "方屏手表");

        companion object {
            fun from(pref: String?): Mode = values().firstOrNull { it.pref == pref } ?: AUTO
        }
    }

    /** 当前实际生效的模式（AUTO 时按系统圆形屏标志推断）。 */
    fun resolve(activity: Activity): Mode {
        val saved = Mode.from(AppPrefs.layoutMode)
        if (saved != Mode.AUTO) return saved
        val round = try {
            activity.resources.configuration.screenLayout and
                Configuration.SCREENLAYOUT_ROUND_MASK == Configuration.SCREENLAYOUT_ROUND_YES
        } catch (_: Exception) {
            false
        }
        return if (round) Mode.ROUND else Mode.SQUARE
    }

    /** 用 IdentityHashMap 记录按钮原始高度（不能用 setTag(int,...)：key 必须是应用资源 ID）。 */
    private val originalHeights = java.util.IdentityHashMap<android.widget.Button, Int>()

    fun apply(activity: Activity) {
        try {
            applyInternal(activity)
        } catch (e: Exception) {
            // 布局适配属于锦上添花，任何异常都不能让 App 闪退
            android.util.Log.e("WatchLayout", "布局适配失败，已忽略: ${e.message}")
        }
    }

    private fun applyInternal(activity: Activity) {
        val mode = resolve(activity)
        val root = activity.findViewById<LinearLayout>(R.id.root_content) ?: return
        val scroll = root.parent as? ScrollView
        val dm = activity.resources.displayMetrics
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        fun dp(v: Float): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, dm
        ).toInt()

        when (mode) {
            Mode.PHONE -> {
                scroll?.setBackgroundColor(Color.parseColor("#F5F6F8"))
                root.setPadding(dp(16f), dp(16f), dp(16f), dp(16f))
                scaleTouchTargets(root, 1.0f)
            }
            Mode.SQUARE -> {
                scroll?.setBackgroundColor(Color.parseColor("#F5F6F8"))
                root.setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
                scaleTouchTargets(root, 1.05f)
            }
            Mode.ROUND -> {
                // 圆形屏幕：内容铺到内接矩形（边长 ≈ 短边 × 0.707），
                // 左右边距 ≈ 短边 14%，上下 8%，把可视面积用满，不留大片空白。
                val hPad = (shortSide * 0.14f).toInt().coerceAtLeast(dp(10f))
                val vPad = (shortSide * 0.08f).toInt().coerceAtLeast(dp(8f))
                root.setPadding(hPad, vPad, hPad, vPad)
                // 圆形底：四角透明，避免方形白底露在圆角外
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#F5F6F8"))
                }
                scroll?.background = bg
                scaleTouchTargets(root, 1.05f)
            }
            Mode.AUTO -> Unit
        }
    }

    /** 手表上适当加大按钮点击区域；记录原始高度，避免反复切换布局时叠加放大。 */
    private fun scaleTouchTargets(root: ViewGroup, factor: Float) {
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child !is android.widget.Button) continue
            val lp = child.layoutParams ?: continue
            if (lp.height <= 0) continue
            val original = originalHeights[child] ?: lp.height.also { originalHeights[child] = it }
            lp.height = (original * factor).toInt()
            child.layoutParams = lp
        }
    }
}
