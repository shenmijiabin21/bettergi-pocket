package com.bettergi.pocket.shizuku

import android.app.Instrumentation
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent

/**
 * 真正把 [MotionEvent] 送进 `InputDispatcher` 的后端。
 *
 * shell 进程（UID 2000）自带 `INJECT_EVENTS`，两条路都不需要 root：
 * 1. 反射 `android.hardware.input.InputManager.injectInputEvent`，可指定 ASYNC/WAIT_FOR_FINISH，最快；
 * 2. 公开 API `Instrumentation.sendPointerSync`，隐藏 API 被拦时的兜底（固定 WAIT_FOR_FINISH）。
 *
 * 注入的事件从 InputDispatcher 进入，和真实触摸走同一条路：这是**模拟操作**，不读也不改游戏数据。
 */
internal class InputInjector private constructor(
    private val injectEvent: (MotionEvent, Int) -> Boolean,
    val deviceId: Int,
    private val label: String,
) {

    fun inject(event: MotionEvent, mode: Int): Boolean {
        return try {
            injectEvent.invoke(event, mode)
        } catch (t: Throwable) {
            Log.w(TAG, "注入失败 backend=$label", t)
            false
        }
    }

    fun describe(): String = "$label deviceId=$deviceId"

    companion object {
        private const val TAG = "BetterGI.Shizuku"

        /** `InputManager.INJECT_INPUT_EVENT_MODE_ASYNC` */
        const val MODE_ASYNC = 0

        /** `InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH` */
        const val MODE_WAIT_FOR_FINISH = 2

        fun resolve(): InputInjector {
            reflection()?.let { return it }
            instrumentation()?.let { return it }
            Log.e(TAG, "没有可用的注入后端")
            return InputInjector({ _, _ -> false }, 0, "unavailable")
        }

        private fun reflection(): InputInjector? = try {
            val type = Class.forName("android.hardware.input.InputManager")
            val instance = type.getDeclaredMethod("getInstance").invoke(null)
            val method = type.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
            )
            InputInjector(
                injectEvent = { event, mode -> method.invoke(instance, event, mode) as? Boolean ?: false },
                deviceId = touchDeviceId(),
                label = "InputManager.injectInputEvent",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "反射 InputManager 不可用，改用 Instrumentation", t)
            null
        }

        private fun instrumentation(): InputInjector? = try {
            val instrumentation = Instrumentation()
            InputInjector(
                injectEvent = { event, _ ->
                    instrumentation.sendPointerSync(event)
                    true
                },
                deviceId = touchDeviceId(),
                label = "Instrumentation.sendPointerSync",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Instrumentation 注入不可用", t)
            null
        }

        /** 优先用真实触摸屏的 deviceId；用虚拟 deviceId 可能被系统丢弃。 */
        private fun touchDeviceId(): Int {
            val ids = InputDevice.getDeviceIds()
            val touch = ids.firstOrNull { id ->
                val sources = InputDevice.getDevice(id)?.sources ?: 0
                (sources and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN
            }
            return touch ?: ids.firstOrNull() ?: 0
        }
    }
}
