package com.bettergi.pocket.pathing.input

import android.os.Handler
import android.os.Looper
import com.bettergi.pocket.overlay.OverlayWindowController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 地图追踪的触控先让开挡住落点的悬浮窗，再把笔画交给 Shizuku 注入。
 * 注入事件按坐标派发，落在可触摸的悬浮窗上会被它吃掉，所以穿透仍然必需。
 * 悬浮窗标志只能在主线程改，所以从路线线程进来时会切过去等它改完再派发。
 */
class PassthroughTouchClient(
    private val overlay: OverlayWindowController,
    private val delegate: TouchClient = ShizukuTouchClient(),
) : TouchClient {
    private val main = Handler(Looper.getMainLooper())
    private var holdArmed = false
    private var dragArmed = false
    private var lastDragX = 0
    private var lastDragY = 0
    private val armedButtons = HashSet<String>()

    override fun padHold(x: Int, y: Int): Boolean {
        if (!overlay.hasTouchableWindows()) return delegate.padHold(x, y)
        return onMain {
            val armed = overlay.prepareAreaPassthrough(x, y, x, y)
            val ok = delegate.padHold(x, y)
            if (armed) {
                if (ok) holdArmed = true else overlay.restoreClickPassthrough()
            }
            ok
        }
    }

    override fun padRelease(): Boolean {
        if (!overlay.hasTouchableWindows()) {
            clearArmedAsync()
            return delegate.padRelease()
        }
        return onMain {
            val ok = delegate.padRelease()
            if (holdArmed) {
                holdArmed = false
                overlay.restoreClickPassthrough()
            }
            ok
        }
    }

    override fun buttonDown(id: String, x: Int, y: Int): Boolean {
        if (!overlay.hasTouchableWindows()) return delegate.buttonDown(id, x, y)
        return onMain {
            val armed = overlay.prepareAreaPassthrough(x, y, x, y)
            val ok = delegate.buttonDown(id, x, y)
            if (armed) {
                if (ok) armedButtons += id else overlay.restoreClickPassthrough()
            }
            ok
        }
    }

    override fun buttonUp(id: String): Boolean {
        if (!overlay.hasTouchableWindows()) {
            clearArmedAsync()
            return delegate.buttonUp(id)
        }
        return onMain {
            val ok = delegate.buttonUp(id)
            if (armedButtons.remove(id)) overlay.restoreClickPassthrough()
            ok
        }
    }

    override fun tap(x: Int, y: Int, durationMs: Long): Boolean {
        if (!overlay.hasTouchableWindows()) return delegate.tap(x, y, durationMs)
        var armed = false
        if (!onMain { armed = overlay.prepareAreaPassthrough(x, y, x, y); true }) return false
        // WindowManager 的输入窗口更新异步生效；路线线程等待两帧，避免 DOWN 仍落到旧悬浮窗。
        if (armed && Looper.myLooper() != main.looper) {
            val ready = CountDownLatch(1)
            main.postDelayed({ ready.countDown() }, 64L)
            val updated = try { ready.await(SYNC_TIMEOUT_MS,TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
            if (!updated) {
                main.post { overlay.restoreClickPassthrough() }
                return false
            }
        }
        // 注入在调用线程执行：Shizuku 通道要按住 durationMs 再抬手，放到主线程会卡住界面。
        val ok = delegate.tap(x, y, durationMs)
        if (armed) scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        return ok
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        if (!overlay.hasTouchableWindows()) return delegate.swipe(x1, y1, x2, y2, durationMs)
        var armed = false
        if (!onMain { armed = overlay.prepareAreaPassthrough(x1, y1, x2, y2); true }) return false
        val ok = delegate.swipe(x1, y1, x2, y2, durationMs)
        if (armed) scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        return ok
    }

    override fun dragBegin(x: Int, y: Int): Boolean {
        lastDragX = x
        lastDragY = y
        if (!overlay.hasTouchableWindows()) return delegate.dragBegin(x, y)
        return onMain {
            val armed = overlay.prepareAreaPassthrough(x, y, x, y)
            val ok = delegate.dragBegin(x, y)
            if (armed) {
                if (ok) dragArmed = true else overlay.restoreClickPassthrough()
            }
            ok
        }
    }

    override fun pinch(centerX: Int, centerY: Int, startSpan: Int, endSpan: Int, durationMs: Long): Boolean {
        if (!overlay.hasTouchableWindows()) {
            return delegate.pinch(centerX, centerY, startSpan, endSpan, durationMs)
        }
        val radius = (maxOf(startSpan, endSpan) + 1) / 2
        var armed = false
        if (!onMain {
                armed = overlay.prepareAreaPassthrough(centerX - radius, centerY, centerX + radius, centerY)
                true
            }
        ) return false
        val ok = delegate.pinch(centerX, centerY, startSpan, endSpan, durationMs)
        if (armed) scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        return ok
    }

    override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean {
        val fromX = lastDragX
        val fromY = lastDragY
        lastDragX = x
        lastDragY = y
        if (!overlay.hasTouchableWindows()) return delegate.dragStep(x, y, durationMs)
        return onMain {
            if (!dragArmed && overlay.prepareAreaPassthrough(fromX, fromY, x, y)) {
                dragArmed = true
            }
            val ok = delegate.dragStep(x, y, durationMs)
            if (!ok && dragArmed) {
                dragArmed = false
                overlay.restoreClickPassthrough()
            }
            ok
        }
    }

    override fun dragEnd(): Boolean {
        if (!overlay.hasTouchableWindows()) {
            clearArmedAsync()
            return delegate.dragEnd()
        }
        return onMain {
            val ok = delegate.dragEnd()
            if (dragArmed) {
                dragArmed = false
                scheduleRestore(RESTORE_DELAY_MS)
            }
            ok
        }
    }

    override fun releaseAll(): Boolean {
        if (!overlay.hasTouchableWindows()) {
            clearArmedAsync()
            return delegate.releaseAll()
        }
        return onMain {
            val ok = delegate.releaseAll()
            restoreHolds()
            ok
        }
    }

    override fun releaseAllAndWait(timeoutMs: Long): Boolean {
        if (!overlay.hasTouchableWindows()) {
            clearArmedAsync()
            return delegate.releaseAllAndWait(timeoutMs)
        }
        // 在主线程上不能等路线线程的抬手确认，但释放本身是同步完成的，必须如实返回结果：
        // 报 false 会让 GameInput 抛 TouchReleaseException，把一次正常释放当成故障。
        if (Looper.myLooper() == main.looper) return releaseAll()
        var interrupted = Thread.interrupted()
        try {
            // 不占住应用主线程；实际抬手完成后再恢复悬浮窗的触摸拦截。
            val ok = delegate.releaseAllAndWait(timeoutMs)
            interrupted = Thread.interrupted() || interrupted
            return onMain { restoreHolds(); true } && ok
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun restoreHolds() {
        var armed = armedButtons.size
        armedButtons.clear()
        if (holdArmed) {
            holdArmed = false
            armed++
        }
        if (dragArmed) {
            dragArmed = false
            armed++
        }
        repeat(armed) { overlay.restoreClickPassthrough() }
    }

    /**
     * 没有可触摸悬浮窗时的清理：穿透深度必须归零，否则窗口隐藏前留下的深度会让它恢复后仍然不可触摸。
     * 恢复只能在主线程做，所以 post 回去。
     */
    private fun clearArmedAsync() {
        var armed = armedButtons.size
        armedButtons.clear()
        if (holdArmed) {
            holdArmed = false
            armed++
        }
        if (dragArmed) {
            dragArmed = false
            armed++
        }
        if (armed > 0) {
            main.post { repeat(armed) { overlay.restoreClickPassthrough() } }
        }
    }

    /** 恢复穿透只能在主线程执行，所以这里统一 post，调用线程不限。 */
    private fun scheduleRestore(delayMs: Long) {
        if (delayMs <= 0L) {
            main.post { overlay.restoreClickPassthrough() }
        } else {
            main.postDelayed({ overlay.restoreClickPassthrough() }, delayMs)
        }
    }

    private fun onMain(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == main.looper) return block()
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val posted = main.post {
            try {
                result.set(block())
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        val completed = try {
            latch.await(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            // 停止会中断路线线程，主线程仍会执行已提交的释放；把取消交回 runtime 处理。
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) return false
        return result.get()
    }

    private companion object {
        const val RESTORE_DELAY_MS = 40L
        const val SYNC_TIMEOUT_MS = 3000L
    }
}
