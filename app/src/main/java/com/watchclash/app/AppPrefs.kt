package com.watchclash.app

import android.content.Context
import android.content.SharedPreferences

object AppPrefs {
    private const val NAME = "watchclash_prefs"
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    }

    var currentProfile: String
        get() = prefs.getString("current_profile", "") ?: ""
        set(value) = prefs.edit().putString("current_profile", value).apply()

    var mode: String
        get() = prefs.getString("mode", "rule") ?: "rule"
        set(value) = prefs.edit().putString("mode", value).apply()

    /** 当前（最近一次）订阅 URL，兼容旧逻辑。 */
    var subscriptionUrl: String
        get() = prefs.getString("subscription_url", "") ?: ""
        set(value) = prefs.edit().putString("subscription_url", value).apply()

    /** 订阅 URL 按配置文件名关联，切换配置后仍知道各自的来源链接（用于流量自动刷新）。 */
    fun subscriptionUrlFor(profileName: String): String =
        prefs.getString("sub_url_$profileName", "") ?: ""

    fun setSubscriptionUrlFor(profileName: String, url: String) {
        prefs.edit().putString("sub_url_$profileName", url).apply()
    }

    var disclaimerAccepted: Boolean
        get() = prefs.getBoolean("disclaimer_accepted", false)
        set(value) = prefs.edit().putBoolean("disclaimer_accepted", value).apply()

    /** 界面布局：auto / phone / round / square */
    var layoutMode: String
        get() = prefs.getString("layout_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("layout_mode", value).apply()
}
