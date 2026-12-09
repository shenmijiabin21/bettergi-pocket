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
 *
 * 注入失败必须自愈：shell 端的触点状态机是「先改状态再注入」，一次失败就会留下永不抬起的
 * 残留触点，之后每次点击都退化成「第二根手指」，通道永久失效。因此失败后统一抬起并清空
 * shell 端状态，让下一次点击重新开一条干净的流。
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
        // 没有可触摸的悬浮窗时不用改窗口标志，直接进注入线程：省掉一次主线程往返，
        // 也避免主线程被日志/UI 刷新占住时把点击拖过 STALE_MS。
        if (overlayController.hasTouchableWindows()) {
            mainHandler.post { dispatch(pending) }
        } else {
            inject(pending, armed = false)
        }
    }

    private fun dispatch(pending: Pending) {
        val action = pending.action
        val armed = try {
            overlayController.prepareClickPassthrough(action.x, action.y)
        } catch (t: Throwable) {
            Log.w(TAG, "悬浮窗穿透准备失败 ${action.x},${action.y}", t)
            false
        }
        inject(pending, armed)
    }

    private fun inject(pending: Pending, armed: Boolean) {
        try {
            worker.execute { runInjection(pending, armed) }
        } catch (t: Throwable) {
            synchronized(lock) { queued -= 1 }
            if (armed) mainHandler.post { overlayController.restoreClickPassthrough() }
            Log.w(TAG, "点击任务提交失败 ${pending.action.x},${pending.action.y}", t)
        }
    }

    private fun runInjection(pending: Pending, armed: Boolean) {
        val action = pending.action
        val ok = try {
            val waited = SystemClock.uptimeMillis() - pending.enqueuedAtMs
            if (waited > STALE_MS) {
                Log.w(TAG, "点击排队 ${waited}ms 已过期，放弃注入 ${action.x},${action.y}")
                false
            } else {
                touch.tap(action.x, action.y, action.durationMs)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku 点击异常 ${action.x},${action.y}", t)
            false
        } finally {
            synchronized(lock) { queued -= 1 }
        }

        if (!ok) {
            Log.w(TAG, "Shizuku 点击未执行 ${action.x},${action.y}，复位 shell 端触点状态")
            // 一次失败就可能把 shell 端的触点状态机弄脏：残留触点会让后续注入全部退化成
            // 「第二根手指」，整条流再也收不到 ACTION_UP，通道就此永久失效。
            // 这里统一抬起并清空，保证下一次点击能重新开一条干净的流。
            runCatching { touch.releaseAll() }
            ShizukuInputBackend.resetRemoteState()
        }

        if (!armed) return
        // 每次成功准备的穿透都必须配一次恢复。不能用 removeCallbacks 取消别人的恢复：
        // 两个点击的收尾会互相抵消，passthroughDepth 永远降不回 0，悬浮窗就永久不可触摸且透明。
        // restoreClickPassthrough 自身幂等（深度为 0 时直接返回），多排几个是安全的。
        mainHandler.postDelayed(restorePassthrough, RESTORE_TOUCH_DELAY_MS)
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
