package com.bettergi.pocket.pathing.executor

import com.bettergi.pocket.capture.CapturedBgrFrame
import com.bettergi.pocket.pathing.PathingTestData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PathingRuntimeTest {
    @Test
    fun `next frame skips anything that is not newer`() {
        val first = frame(1)
        val same = frame(1)
        val second = frame(2)
        val source = object : PathingFrameSource {
            private val queued = ArrayDeque(listOf(first, same, second))
            override fun isCapturing() = true
            override fun acquireNewer(afterSequence: Long, timeoutMs: Long): CapturedBgrFrame? {
                val next = queued.removeFirstOrNull() ?: return null
                return if (next.sequence > afterSequence) next else {
                    next.bgr.release()
                    null
                }
            }
        }
        val runtime = PathingRuntime(source, sleep = {}, nanoTime = { 0L })
        val got = runtime.nextFrame(0)
        assertEquals(1L, got!!.sequence)
        got.bgr.release()
        assertNull(runtime.nextFrame(0))
        val later = runtime.nextFrame(0)
        assertEquals(2L, later!!.sequence)
        later.bgr.release()
    }

    @Test
    fun `delay waits the requested time and cancel aborts it`() {
        var now = 0L
        val slept = ArrayList<Long>()
        val runtime = PathingRuntime(
            frames = idleFrames(),
            sleep = { ms ->
                slept += ms
                now += ms * 1_000_000L
            },
            nanoTime = { now },
        )
        runtime.delay(120)
        assertEquals(120L, slept.sum())

        runtime.cancel()
        assertThrows(CancellationException::class.java) {
            runtime.delay(50)
        }
    }

    @Test
    fun `暂停时 delay 挂起，恢复后继续`() {
        val runtime = PathingRuntime(idleFrames())
        runtime.pause()
        val finished = CountDownLatch(1)
        Thread({ runtime.delay(10); finished.countDown() }, "pause-delay").start()

        assertFalse("暂停期间不应返回", finished.await(300, TimeUnit.MILLISECONDS))
        runtime.resume()
        assertTrue("恢复后应继续执行", finished.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `暂停时只释放一次触点`() {
        val releases = AtomicInteger(0)
        val runtime = PathingRuntime(idleFrames(), onPause = { releases.incrementAndGet() })
        runtime.pause()
        val finished = CountDownLatch(1)
        Thread({ runtime.delay(10); finished.countDown() }, "pause-release").start()
        Thread.sleep(200)

        assertEquals(1, releases.get())
        runtime.resume()
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals("恢复后不应重复释放", 1, releases.get())
    }

    @Test
    fun `暂停期间停止仍然生效`() {
        val runtime = PathingRuntime(idleFrames())
        runtime.pause()
        val error = AtomicReference<Throwable?>(null)
        val thread = Thread({ error.set(runCatching { runtime.delay(10) }.exceptionOrNull()) }, "pause-stop")
        thread.start()
        Thread.sleep(150)

        runtime.cancel()
        thread.join(2000)
        assertTrue("停止必须打断暂停", error.get() is CancellationException)
    }

    @Test
    fun `暂停期间不判定外部停止条件`() {
        val checks = AtomicInteger(0)
        val runtime = PathingRuntime(
            frames = idleFrames(),
            stopCheck = {
                checks.incrementAndGet()
                "外部停止"
            },
        )
        runtime.pause()
        val thread = Thread({ runCatching { runtime.delay(10) } }, "pause-stopcheck")
        thread.start()
        Thread.sleep(200)
        assertEquals("暂停期间不应触发外部停止", 0, checks.get())

        runtime.resume()
        thread.join(2000)
        assertTrue("恢复后应重新判定", checks.get() > 0)
    }

    @Test
    fun `重复暂停不重复计数`() {
        val runtime = PathingRuntime(idleFrames())
        assertEquals(0, runtime.pauseEpoch)
        runtime.pause()
        assertEquals(1, runtime.pauseEpoch)
        runtime.pause()
        assertEquals(1, runtime.pauseEpoch)
        runtime.resume()
        runtime.pause()
        assertEquals(2, runtime.pauseEpoch)
    }

    /**
     * 暂停发生在 delay 等待**中途**时，暂停流逝的时间不能算进等待时间。
     * 旧实现用绝对截止时间，暂停 60 秒后 delay(1000) 实际只等 50ms 就返回，
     * 长按战技、CD 等待、传送后的稳定等待都会因此提前结束。
     */
    @Test
    fun `暂停期间流逝的时间不计入 delay`() {
        var now = 0L
        var pausedOnce = false
        val slept = ArrayList<Long>()
        var rt: PathingRuntime? = null
        val runtime = PathingRuntime(
            frames = idleFrames(),
            sleep = { ms ->
                slept += ms
                now += ms * 1_000_000L
                val current = rt!!
                if (!pausedOnce) {
                    pausedOnce = true
                    current.pause()
                    now += 60_000L * 1_000_000L // 暂停 60 秒
                } else if (current.paused) {
                    current.resume()
                }
            },
            nanoTime = { now },
        )
        rt = runtime

        runtime.delay(1000)

        assertTrue("暂停时长不应计入 delay，实际只等了 ${slept.sum()}ms", slept.sum() >= 950L)
    }

    @Test
    fun `有效时间在暂停期间不前进`() {
        var now = 0L
        val runtime = PathingRuntime(idleFrames(), sleep = {}, nanoTime = { now })

        val before = runtime.effectiveNowMs()
        now += 10_000L * 1_000_000L
        assertEquals(before + 10_000L, runtime.effectiveNowMs())

        runtime.pause()
        now += 60_000L * 1_000_000L
        assertEquals("暂停期间有效时间不应前进", before + 10_000L, runtime.effectiveNowMs())

        runtime.resume()
        now += 5_000L * 1_000_000L
        assertEquals(before + 15_000L, runtime.effectiveNowMs())
    }

    @Test
    fun `未暂停时 resume 不累计暂停时长`() {
        var now = 0L
        val runtime = PathingRuntime(idleFrames(), sleep = {}, nanoTime = { now })

        val before = runtime.effectiveNowMs()
        runtime.resume()
        now += 1_000L * 1_000_000L

        assertEquals(before + 1_000L, runtime.effectiveNowMs())
    }

    /**
     * 暂停期间不判 `stopCheck`（切到别的应用不该被终止），但通道级条件必须照判：
     * 否则暂停时屏幕共享或 Shizuku 被关掉，路线线程会一直挂着，实时任务被 TaskGate 永久饿死。
     */
    @Test
    fun `暂停期间通道级条件仍然判定`() {
        val checks = AtomicInteger(0)
        val runtime = PathingRuntime(
            frames = idleFrames(),
            pauseStopCheck = {
                checks.incrementAndGet()
                "屏幕共享已停止"
            },
        )
        runtime.pause()
        val error = AtomicReference<Throwable?>(null)
        val thread = Thread({ error.set(runCatching { runtime.delay(10) }.exceptionOrNull()) }, "pause-channel")
        thread.start()
        thread.join(2000)

        assertTrue("暂停期间通道级条件应触发停止", error.get() is CancellationException)
        assertTrue("应至少判定一次", checks.get() > 0)
        assertEquals("屏幕共享已停止", runtime.stopReason)
        assertTrue(runtime.cancelled)
    }

    private fun idleFrames() = object : PathingFrameSource {
        override fun isCapturing() = false
        override fun acquireNewer(afterSequence: Long, timeoutMs: Long) = null
    }

    private fun frame(sequence: Long): CapturedBgrFrame {
        return CapturedBgrFrame(1, 1, Mat(1, 1, CvType.CV_8UC3), sequence)
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            PathingTestData.ensureOpenCv()
        }
    }
}
