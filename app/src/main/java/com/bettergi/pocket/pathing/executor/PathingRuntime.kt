package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import java.util.concurrent.CancellationException
import kotlin.math.min

/**
 * 地图追踪工作线程上的取帧、等待、暂停和取消。
 * BGI 的 async/await 按顺序执行；这里在一条线程上阻塞，`delay` 在停止时抛 [CancellationException]，对应 BGI 的 `ct`。
 *
 * @param stopCheck 每 [STOP_CHECK_INTERVAL_MS] 检查一次外部停止条件（原神离开前台、Shizuku 断开等），
 *   返回非空原因时停止，原因记在 [stopReason]；暂停期间不检查，恢复后再判定
 * @param onPause 暂停被路线线程观察到时调用一次，用来释放全部触点
 */
class PathingRuntime(
    private val frames: PathingFrameSource,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val nanoTime: () -> Long = { System.nanoTime() },
    private val stopCheck: (() -> String?)? = null,
    private val onPause: () -> Unit = {},
) {
    @Volatile
    var cancelled: Boolean = false
        private set

    @Volatile
    var stopReason: String? = null
        private set

    @Volatile
    var paused: Boolean = false
        private set

    /** 每暂停一次加一。执行器用它发现「触点已被外部释放，按住状态需要重建」。 */
    @Volatile
    var pauseEpoch: Int = 0
        private set

    private var lastSequence = 0L
    private var stopCheckedAtNs = 0L
    private var stopCheckedOnce = false
    private var pauseReleased = false

    fun cancel() {
        cancelled = true
    }

    /** 只置标志；真正的触点释放由路线线程在下一个门点完成，避免在界面线程上做注入。 */
    fun pause() {
        if (paused) return
        paused = true
        pauseEpoch += 1
    }

    fun resume() {
        paused = false
    }

    fun isCapturing(): Boolean = frames.isCapturing()

    /**
     * 等到 [ms] 结束。停止或线程中断时抛 [CancellationException]；暂停期间挂起，恢复后继续计时。
     */
    fun delay(ms: Long) {
        awaitResume()
        checkCancelled()
        if (ms <= 0L) return
        val end = nanoTime() + ms * 1_000_000L
        while (nanoTime() < end) {
            awaitResume()
            checkCancelled()
            val leftMs = (end - nanoTime()) / 1_000_000L
            if (leftMs <= 0L) break
            try {
                sleep(min(leftMs, SLEEP_SLICE_MS))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException()
            }
        }
        checkCancelled()
    }

    /**
     * 取一张比上次更新的画面。超时返回 null，本帧按识别失败处理。
     * 返回的 Mat 由调用方释放。
     */
    fun nextFrame(timeoutMs: Long): CapturedBgrFrame? {
        awaitResume()
        checkCancelled()
        val frame = frames.acquireNewer(lastSequence, timeoutMs)
        if (cancelled || Thread.currentThread().isInterrupted) {
            frame?.bgr?.release()
            throw CancellationException(stopReason)
        }
        if (frame != null) {
            lastSequence = frame.sequence
        }
        return frame
    }

    /**
     * 暂停门：路线线程在这里挂起，直到恢复。
     * 第一次进入时释放全部触点，避免暂停期间摇杆一直被按住；
     * 暂停期间停止仍然立即生效，外部停止条件（切后台、Shizuku 断开）留到恢复后再判定。
     */
    private fun awaitResume() {
        while (paused) {
            if (!pauseReleased) {
                pauseReleased = true
                onPause()
            }
            if (cancelled || Thread.currentThread().isInterrupted) {
                throw CancellationException(stopReason)
            }
            try {
                sleep(PAUSE_SLICE_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException()
            }
        }
        pauseReleased = false
    }

    private fun checkCancelled() {
        val check = stopCheck
        if (!cancelled && !paused && check != null) {
            val now = nanoTime()
            if (!stopCheckedOnce || now - stopCheckedAtNs >= STOP_CHECK_INTERVAL_MS * 1_000_000L) {
                stopCheckedOnce = true
                stopCheckedAtNs = now
                check()?.let {
                    stopReason = it
                    cancelled = true
                }
            }
        }
        if (cancelled || Thread.currentThread().isInterrupted) {
            throw CancellationException(stopReason)
        }
    }

    private companion object {
        const val SLEEP_SLICE_MS = 50L
        const val PAUSE_SLICE_MS = 50L
        const val STOP_CHECK_INTERVAL_MS = 500L
    }
}
