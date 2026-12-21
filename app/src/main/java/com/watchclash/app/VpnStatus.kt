package com.watchclash.app

import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList

object VpnStatus {
    enum class State { IDLE, CONNECTING, CONNECTED, STOPPING, ERROR }

    @Volatile
    var state: State = State.IDLE
        private set

    private const val MAX_LOG_LINES = 1000
    private val logBuffer = ArrayDeque<String>()
    private val bufferLock = Any()

    private val stateListeners = CopyOnWriteArrayList<(State) -> Unit>()

    fun addStateListener(listener: (State) -> Unit) = stateListeners.add(listener)
    fun removeStateListener(listener: (State) -> Unit) = stateListeners.remove(listener)

    fun setState(newState: State) {
        if (state != newState) {
            state = newState
            stateListeners.forEach { it(newState) }
        }
    }

    /**
     * 记录日志：追加到全局缓冲，供「导出日志」使用。
     * 服务在后台产生日志时也能收集，不依赖 Activity 是否在前台。
     */
    fun log(message: String) {
        synchronized(bufferLock) {
            logBuffer.addLast(message)
            while (logBuffer.size > MAX_LOG_LINES) logBuffer.removeFirst()
        }
    }

    /** 返回当前日志快照文本。 */
    fun logsText(): String = synchronized(bufferLock) { logBuffer.joinToString("\n") }

    /** 清空日志缓冲。 */
    fun clearLogs() = synchronized(bufferLock) { logBuffer.clear() }
}
