package com.bettergi.pocket.input

import android.os.Handler
import android.os.Looper
import android.util.Log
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
 */
class ShizukuAutomationController(
    private val overlayController: OverlayWindowController,
) : AutomationController {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val restorePassthrough = Runnable { overlayController.restoreClickPassthrough() }
    private val touch = ShizukuTouchClient()
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ShizukuClick").apply { isDaemon = true }
    }

    override fun execute(action: AutomationAction) {
        when (action) {
            is ClickAction -> executeClick(action)
        }
    }

    private fun executeClick(action: ClickAction) {
        if (!ShizukuInputBackend.isReady()) {
            Log.w(TAG, "Shizuku 未连接，丢弃点击 ${action.x},${action.y}")
            return
        }
        mainHandler.post {
            val armed = overlayController.prepareClickPassthrough(action.x, action.y)
            worker.execute {
                val ok = touch.tap(action.x, action.y, action.durationMs)
                if (!ok) Log.w(TAG, "Shizuku 点击失败 ${action.x},${action.y}")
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
    }

    fun shutdown() {
        worker.shutdownNow()
    }

    private companion object {
        const val TAG = "BetterGI.Input"
        const val RESTORE_TOUCH_DELAY_MS = 40L
    }
}
