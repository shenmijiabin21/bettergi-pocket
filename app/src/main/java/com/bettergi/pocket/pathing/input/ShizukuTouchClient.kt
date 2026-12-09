package com.bettergi.pocket.pathing.input

import android.util.Log
import com.bettergi.pocket.BuildConfig
import com.bettergi.pocket.shizuku.IShizukuInput
import com.bettergi.pocket.shizuku.ShizukuInputBackend
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 用 Shizuku 拉起的 shell 进程直接注入 [android.view.MotionEvent]。这是项目唯一的触控注入通道。
 *
 * - 每个触点有独立 pointerId，没有无障碍 `dispatchGesture` 的 `continueStroke` 续接约束和指针编号预算；
 * - 派发新动作不会取消正在进行的旧手势，摇杆按住 + 视角拖动 + 点按可以真正同时存在；
 * - 抬手同步等待完成，`releaseAll` 不需要处理「无法确认释放」。
 *
 * 坐标都是原生屏幕像素，执行层（`GameInput` / `PathExecutor`）不需要关心注入通道。
 * 服务未连接时所有方法返回 false，路线会因此停在「触点释放未确认」而不是乱点。
 */
class ShizukuTouchClient(
    private val remote: () -> IShizukuInput? = { ShizukuInputBackend.serviceOrNull() },
) : TouchClient {

    private val sequence = AtomicInteger(0)

    /** 视角触点当前的位置，用来决定 dragStep 是否需要补中间点。 */
    private var lastDrag: Pair<Int, Int>? = null

    override fun padHold(x: Int, y: Int): Boolean = down(PAD, x, y)

    override fun padRelease(): Boolean = up(PAD)

    override fun buttonDown(id: String, x: Int, y: Int): Boolean = down("$BUTTON_PREFIX$id", x, y)

    override fun buttonUp(id: String): Boolean = up("$BUTTON_PREFIX$id")

    override fun tap(x: Int, y: Int, durationMs: Long): Boolean {
        if (x < 0 || y < 0) return false
        val name = nextName("tap")
        if (!down(name, x, y)) {
            discard(name)
            return false
        }
        if (!sleep(durationMs.coerceAtLeast(1L))) {
            up(name)
            return false
        }
        return up(name)
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return false
        val name = nextName("swipe")
        if (!down(name, x1, y1)) {
            discard(name)
            return false
        }
        val steps = stepsFor(durationMs)
        for (step in 1..steps) {
            val ratio = step.toDouble() / steps
            val x = (x1 + (x2 - x1) * ratio).roundToInt()
            val y = (y1 + (y2 - y1) * ratio).roundToInt()
            if (!move(name, x, y)) {
                up(name)
                return false
            }
            if (!sleep(stepDelay(durationMs, steps))) {
                up(name)
                return false
            }
        }
        return up(name)
    }

    override fun pinch(
        centerX: Int,
        centerY: Int,
        startSpan: Int,
        endSpan: Int,
        durationMs: Long,
    ): Boolean {
        if (startSpan <= 0 || endSpan <= 0 || centerY < 0) return false
        val from = startSpan / 2.0
        val to = endSpan / 2.0
        val left = nextName("pinchL")
        val right = nextName("pinchR")
        if (!down(left, (centerX - from).roundToInt(), centerY)) {
            discard(left)
            return false
        }
        if (!down(right, (centerX + from).roundToInt(), centerY)) {
            up(left)
            return false
        }
        val steps = stepsFor(durationMs)
        for (step in 1..steps) {
            val ratio = step.toDouble() / steps
            val half = from + (to - from) * ratio
            val okLeft = move(left, (centerX - half).roundToInt(), centerY)
            val okRight = move(right, (centerX + half).roundToInt(), centerY)
            if (!okLeft || !okRight) {
                up(left)
                up(right)
                return false
            }
            if (!sleep(stepDelay(durationMs, steps))) {
                up(left)
                up(right)
                return false
            }
        }
        val okLeft = up(left)
        val okRight = up(right)
        return okLeft && okRight
    }

    override fun dragBegin(x: Int, y: Int): Boolean = down(DRAG, x, y)

    /**
     * 视角微调。位移很小时只发一个 MOVE，避免把路线线程拖慢；
     * 位移较大时补几段中间点，防止游戏忽略一次跨越大像素的单个 MOVE。
     */
    override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean {
        if (remote() == null) return false
        val current = lastDrag ?: return false
        if (x < 0 || y < 0) return false
        val distance = max(abs(x - current.first), abs(y - current.second))
        if (distance <= LARGE_STEP_PX) {
            if (!move(DRAG, x, y)) return false
            lastDrag = x to y
            return true
        }
        val steps = (distance / LARGE_STEP_PX).coerceIn(2, MAX_STEP_SPLIT)
        for (step in 1..steps) {
            val ratio = step.toDouble() / steps
            val nextX = (current.first + (x - current.first) * ratio).roundToInt()
            val nextY = (current.second + (y - current.second) * ratio).roundToInt()
            if (!move(DRAG, nextX, nextY)) return false
            if (step < steps && !sleep(STEP_GAP_MS)) return false
        }
        lastDrag = x to y
        if (BuildConfig.DEBUG) {
            Log.v(TAG, "dragStep 拆成 $steps 段，位移 $distance 像素")
        }
        return true
    }

    override fun dragEnd(): Boolean {
        lastDrag = null
        return up(DRAG)
    }

    override fun releaseAll(): Boolean {
        lastDrag = null
        val service = remote() ?: return false
        val ok = call(service) { it.releaseAll() }
        if (!ok) ShizukuInputBackend.resetRemoteState()
        return ok
    }

    /** shell 端注入是同步的，抬手返回即完成，不需要额外等待。 */
    override fun releaseAllAndWait(timeoutMs: Long): Boolean = releaseAll()

    private fun down(name: String, x: Int, y: Int): Boolean {
        if (x < 0 || y < 0) return false
        val service = remote() ?: return false
        val ok = call(service) { it.down(name, x, y) }
        if (name == DRAG) lastDrag = x to y
        return ok
    }

    private fun move(name: String, x: Int, y: Int): Boolean {
        val service = remote() ?: return false
        return call(service) { it.move(name, x, y) }
    }

    private fun up(name: String): Boolean {
        val service = remote() ?: return false
        if (call(service) { it.up(name) }) return true
        // 抬手失败必须再试一次；仍然失败说明这个触点在 shell 端已经不可信。
        Log.w(TAG, "抬手失败，重试 name=$name")
        if (call(service) { it.up(name) }) return true
        // 只丢弃这一个触点：整条流硬复位会把仍在按住的摇杆一起清掉，App 侧却以为还按着。
        call(service) { it.forget(name); true }
        if (name == DRAG) lastDrag = null
        return false
    }

    /**
     * 按下注入失败时，shell 端可能已经把触点记进了状态机（`PointerStream` 是先改状态再注入）。
     * 不显式丢弃的话，下一次手势会退化成「第二根手指」的 POINTER_DOWN，整条流再也收不到
     * ACTION_UP，通道就此永久失效。丢弃后编号也会归还给 0..31 的空闲池。
     */
    private fun discard(name: String) {
        val service = remote() ?: return
        call(service) { it.forget(name); true }
    }

    private fun call(service: IShizukuInput, block: (IShizukuInput) -> Boolean): Boolean {
        return try {
            block(service)
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku 输入调用失败", t)
            false
        }
    }

    /** 瞬时手势的名字必须唯一，避免和仍在按住的具名触点撞名。 */
    private fun nextName(prefix: String): String = "$prefix#${sequence.incrementAndGet()}"

    /** 中断由停止路线触发，交回运行时处理；返回 false 表示动作被打断。 */
    private fun sleep(ms: Long): Boolean {
        if (ms <= 0L) return true
        return try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun stepsFor(durationMs: Long): Int =
        (durationMs.coerceAtLeast(1L) / STEP_MS).toInt().coerceIn(MIN_STEPS, MAX_STEPS)

    private fun stepDelay(durationMs: Long, steps: Int): Long =
        (durationMs.coerceAtLeast(1L) / steps).coerceAtLeast(1L)

    private companion object {
        const val TAG = "BetterGI.Shizuku"
        const val PAD = "pad"
        const val DRAG = "drag"
        const val BUTTON_PREFIX = "btn:"
        const val STEP_MS = 16L
        const val MIN_STEPS = 2
        const val MAX_STEPS = 20
        const val LARGE_STEP_PX = 48
        const val MAX_STEP_SPLIT = 5
        const val STEP_GAP_MS = 8L
    }
}
