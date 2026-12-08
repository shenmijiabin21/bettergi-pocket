package com.bettergi.pocket.trigger

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.bettergi.pocket.capture.ScreenCaptureController
import com.bettergi.pocket.input.ActionEmitter
import com.bettergi.pocket.input.AutomationAction
import com.bettergi.pocket.input.AutomationController
import com.bettergi.pocket.pathing.TaskGate
import com.bettergi.pocket.recognition.CaptureContent
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.settings.TriggerSettingsRepository

class TriggerEngine(
    private val settingsRepository: TriggerSettingsRepository,
    private val captureController: ScreenCaptureController,
    private val features: List<TriggerFeature>,
    private val actionController: AutomationController,
) {
    private val thread = HandlerThread("TriggerEngine").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        running = true
        handler.post(tickRunnable)
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
    }

    fun release() {
        stop()
        thread.quitSafely()
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return

            // 地图追踪独占取帧。不取图、不丢帧，等它结束后再继续实时任务。
            if (TaskGate.exclusiveRunning) {
                handler.postDelayed(this, WAIT_CAPTURE_MS)
                return
            }

            val settings = settingsRepository.get()
            if (!settings.screenShareEnabled) {
                stop()
                return
            }

            if (!captureController.isRunning()) {
                handler.postDelayed(this, WAIT_CAPTURE_MS)
                return
            }

            val enabled = features.filter { it.isEnabled(settings) }
            val needFrame = enabled.any { it.needsFrame(settings) }

            if (enabled.isEmpty()) {
                captureController.discardLatestImages()
                handler.postDelayed(this, TICK_INTERVAL_MS)
                return
            }

            try {
                val emitter = BufferedActionEmitter()
                if (needFrame) {
                    val captured = captureController.acquireLatestBgr()
                    if (captured != null) {
                        CaptureContent.fromBgr(captured.bgr, captured.width, captured.height).use { content ->
                            val tick = FeatureTick(captured.width, captured.height, content)
                            enabled.forEach { it.onTick(tick, settings, emitter) }
                        }
                    } else {
                        val size = captureController.capturedSize()
                        if (size != null) {
                            val tick = FeatureTick(size.first, size.second, content = null)
                            enabled.filterNot { it.needsFrame(settings) }
                                .forEach { it.onTick(tick, settings, emitter) }
                        }
                    }
                } else {
                    captureController.discardLatestImages()
                    val size = captureController.capturedSize()
                    if (size != null) {
                        val tick = FeatureTick(size.first, size.second, content = null)
                        enabled.forEach { it.onTick(tick, settings, emitter) }
                    }
                }
                emitter.flushTo(actionController)
            } catch (e: Exception) {
                Log.e(TAG, "recognize frame failed", e)
            }

            handler.postDelayed(this, tickInterval(settings, enabled))
        }
    }

    /**
     * 节拍按实际需要取：每拍都要取帧 + 整帧缩放，10Hz 在只开自动对话时是浪费。
     * 快跳开启时注入本身有 220ms 冷却，150ms 一拍足够；不需要取帧的任务可以更慢。
     */
    private fun tickInterval(settings: TriggerSettings, enabled: List<TriggerFeature>): Long = when {
        enabled.none { it.needsFrame(settings) } -> IDLE_TICK_MS
        settings.quickSkipDialogueEnabled -> QUICK_SKIP_TICK_MS
        else -> DIALOGUE_TICK_MS
    }

    private class BufferedActionEmitter : ActionEmitter {
        private val pending = ArrayList<AutomationAction>(4)

        override fun emit(action: AutomationAction) {
            pending.add(action)
        }

        fun flushTo(controller: AutomationController) {
            pending.forEach { controller.execute(it) }
            pending.clear()
        }
    }

    private companion object {
        const val TAG = "BetterGI.Engine"
        const val TICK_INTERVAL_MS = 100L
        const val WAIT_CAPTURE_MS = 300L

        /** 没有任何任务需要取帧时的空转节拍。 */
        const val IDLE_TICK_MS = 250L

        /** 只开自动对话且开了快跳：注入有 220ms 冷却，150ms 一拍足够。 */
        const val QUICK_SKIP_TICK_MS = 150L

        /** 只开自动对话、没开快跳：只需要识别选项，200ms 一拍足够。 */
        const val DIALOGUE_TICK_MS = 200L
    }
}
