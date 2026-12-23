package com.watchclash.app

import android.app.Application

class WatchClashApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppPrefs.init(this)
        CrashHandler.install(this)
        // 重试上次未发送成功的错误报告（崩溃时可能断网，启动后补发）
        ErrorReporter.flushPending(this)
    }
}
