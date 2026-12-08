package com.bettergi.pocket.input

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bettergi.pocket.BuildConfig
import com.bettergi.pocket.overlay.OverlayWindowController
import com.bettergi.pocket.pathing.input.ShizukuTouchClient
import com.bettergi.pocket.shizuku.ShizukuInputBackend
import java.util.concurrent.Executors

/**
 * 实时任务（自动对话、自动拾取）的点击入口，注入走 Shizuku 的 shell 进程。
 *
 * 注入本身是阻塞的（要按住 durationMs 再抬手），所以放到单线程执行器里，不占用主线程；
 * 悬浮窗的触摸穿透仍然只能在主线程改。
 * 通道未连接时直接丢弃点击并记日志，避免任务以为点过了。
 *
 * 为了不在游戏里补点，排队做了三道闸：
 * - 队列里已有同坐标点击时直接丢弃（再排一个只会滞后执行）；
 * - 排队数超过 [MAX_PENDING] 时丢弃新点击；
 * - 执行时发现入队已超过 [STALE_MS] 就放弃注入，只恢复悬浮窗穿透。
 */
class ShizukuAutomationController(
    private val overlayController: OverlayWindowController,
) : AutomationController {

    private class Pending(val action: ClickAction, val enqueuedAtMs: Long)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val restorePassthrough = Runnable { overlayController.restoreClickPassthrough() }
    private val touch = ShizukuTouchClient()
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ShizukuClick").apply { isDaemon = true }
    }
    private val lock = Any()
    private var queued = 0
    private var lastX = Int.MIN_VALUE
    private var lastY = Int.MIN_VALUE

    override fun execute(action: AutomationAction) {
        val click = action as? ClickAction ?: return
        if (!ShizukuInputBackend.isReady()) {
            Log.w(TAG, "Shizuku 未连接，丢弃点击 ${click.x},${click.y}")
            return
        }
        val pending = Pending(click, SystemClock.uptimeMillis())
        synchronized(lock) {
            if (queued > 0 && click.x == lastX && click.y == lastY) {
                if (BuildConfig.DEBUG) Log.d(TAG, "队列中已有同坐标点击，丢弃 ${click.x},${click.y}")
                return
            }
            if (queued >= MAX_PENDING) {
                if (BuildConfig.DEBUG) Log.d(TAG, "点击队列已满，丢弃 ${click.x},${click.y}")
                return
            }
            queued += 1
            lastX = click.x
            lastY = click.y
        }
        mainHandler.post { dispatch(pending) }
    }

    private fun dispatch(pending: Pending) {
        val action = pending.action
        val armed = overlayController.prepareClickPassthrough(action.x, action.y)
        worker.execute {
            val ok = try {
                val waited = SystemClock.uptimeMillis() - pending.enqueuedAtMs
                if (waited > STALE_MS) {
                    Log.w(TAG, "点击排队 ${waited}ms 已过期，放弃注入 ${action.x},${action.y}")
                    false
                } else {
                    touch.tap(action.x, action.y, action.durationMs)
                }
            } finally {
                synchronized(lock) { queued -= 1 }
            }
            if (!ok) Log.w(TAG, "Shizuku 点击未执行 ${action.x},${action.y}")
            mainHandler.post {
                if (!armed) return@post
                mainHandler.removeCallbacks(restorePassthrough)
                if (ok) {
                    mainHandler.postDelayed(restorePassthrough, RESTORE_TOUCH_DELAY_MS)
                } else {
                    overlayController.restoreClickPassthrough()
                }
            }
        }
    }

    fun shutdown() {
        worker.shutdownNow()
    }

    private companion object {
        const val TAG = "BetterGI.Input"
        const val RESTORE_TOUCH_DELAY_MS = 40L

        /** 队列上限：实时任务最多排两个点击，再多只会越点越晚。 */
        const val MAX_PENDING = 2

        /** 入队超过这个时间就放弃注入，避免剧情结束后补点进游戏。 */
        const val STALE_MS = 300L
    }
}
