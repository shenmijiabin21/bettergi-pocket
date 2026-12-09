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
 * @param pauseStopCheck 暂停期间**仍然**要判定的停止条件，只放通道级的原因（屏幕共享停止、Shizuku 断开）。
 *   这类原因和「用户切到别的应用」无关；不判的话暂停时通道被关掉，路线线程会一直挂着，
 *   实时任务也被 `TaskGate` 永久饿死，界面还没有任何提示
 */
class PathingRuntime(
    private val frames: PathingFrameSource,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val nanoTime: () -> Long = { System.nanoTime() },
    private val stopCheck: (() -> String?)? = null,
    private val onPause: () -> Unit = {},
    private val pauseStopCheck: (() -> String?)? = null,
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

    private val pauseLock = Any()

    /** 本次暂停开始的时刻；未暂停时为 0。 */
    private var pauseStartedNs = 0L

    /** 累计已暂停的时长（纳秒）。等待、超时、CD 都要把它排除，否则暂停会让它们提前到期。 */
    private var pausedAccumNs = 0L

    fun cancel() {
        cancelled = true
    }

    /** 只置标志；真正的触点释放由路线线程在下一个门点完成，避免在界面线程上做注入。 */
    fun pause() {
        synchronized(pauseLock) {
            if (paused) return
            paused = true
            pauseStartedNs = nanoTime()
            pauseEpoch += 1
        }
    }

    fun resume() {
        synchronized(pauseLock) {
            if (!paused) return
            paused = false
            pausedAccumNs += nanoTime() - pauseStartedNs
            pauseStartedNs = 0L
        }
    }

    /**
     * 排除暂停区间的单调时间（纳秒）。暂停期间它不前进，
     * 所以 [delay] 的剩余等待、路径点超时、技能 CD 都不会被暂停时长吃掉。
     */
    private fun effectiveNanoTime(): Long = synchronized(pauseLock) {
        val ongoing = if (paused) nanoTime() - pauseStartedNs else 0L
        nanoTime() - pausedAccumNs - ongoing
    }

    /**
     * 排除暂停区间的毫秒时间。执行器的路径点超时、卡死回退时限、拾取/小道具间隔，
     * 以及队伍的技能 CD、切人冷却都应基于它，否则暂停多久就会被判多久。
     */
    fun effectiveNowMs(): Long = effectiveNanoTime() / 1_000_000L

    fun isCapturing(): Boolean = frames.isCapturing()

    /**
     * 等到 [ms] 结束。停止或线程中断时抛 [CancellationException]；暂停期间挂起，恢复后继续计时。
     * 计时用排除暂停区间的有效时间：暂停多久，剩余等待就还剩多久。
     */
    fun delay(ms: Long) {
        awaitResume()
        checkCancelled()
        if (ms <= 0L) return
        val end = effectiveNanoTime() + ms * 1_000_000L
        while (effectiveNanoTime() < end) {
            awaitResume()
            checkCancelled()
            val leftMs = (end - effectiveNanoTime()) / 1_000_000L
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
            pauseStopCheck?.let { check ->
                check()?.let {
                    stopReason = it
                    cancelled = true
                    throw CancellationException(it)
                }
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
