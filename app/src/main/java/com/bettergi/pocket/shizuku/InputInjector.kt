package com.bettergi.pocket.shizuku

import android.app.Instrumentation
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent

/**
 * 真正把 [MotionEvent] 送进 `InputDispatcher` 的后端。
 *
 * shell 进程（UID 2000）自带 `INJECT_EVENTS`，几条路都不需要 root，按可用性依次尝试：
 * 1. 反射 `android.hardware.input.InputManager.injectInputEvent`，可指定 ASYNC/WAIT_FOR_FINISH，最快；
 * 2. 反射 `ServiceManager.getService("input")` + `IInputManager.Stub.asInterface`；
 * 3. `UiAutomation.injectInputEvent`（类与方法都是隐藏 API，全部走反射）；
 * 4. `Instrumentation.sendPointerSync`，需要 WindowManager，裸 shell 进程里通常不可用。
 *
 * 用户服务进程继承应用的 targetSdk，隐藏 API 限制是生效的（`adb shell input` 能用是因为它跑在
 * shell 命令进程里），所以先尝试解除限制再挑后端。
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

        /** `UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` */
        private const val UI_AUTOMATION_FLAG_DONT_SUPPRESS = 1

        fun resolve(): InputInjector {
            exemptHiddenApi()
            logEnvironment()
            reflectionInputManager()?.let { return it }
            binderInputManager()?.let { return it }
            uiAutomation()?.let { return it }
            instrumentation()?.let { return it }
            Log.e(TAG, "没有可用的注入后端")
            return InputInjector({ _, _ -> false }, 0, "unavailable")
        }

        /**
         * `dalvik.system.VMRuntime.setHiddenApiExemptions` 是灰名单成员，可以直接反射调用；
         * 传 `"L"` 表示豁免全部隐藏 API。
         */
        private fun exemptHiddenApi(): Boolean = try {
            val vmRuntime = Class.forName("dalvik.system.VMRuntime")
            val runtime = vmRuntime.getDeclaredMethod("getRuntime").invoke(null)
            val set = vmRuntime.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
            set.invoke(runtime, arrayOf("L"))
            Log.i(TAG, "已解除隐藏 API 限制")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "解除隐藏 API 限制失败：${t.javaClass.simpleName}: ${t.message}")
            false
        }

        private fun logEnvironment() {
            listOf(
                "android.hardware.input.InputManager",
                "android.hardware.input.IInputManager\$Stub",
                "android.os.ServiceManager",
                "android.app.UiAutomation",
            ).forEach { name ->
                val info = try {
                    val type = Class.forName(name)
                    val picked = type.declaredMethods.map { it.name }.distinct().sorted().filter {
                        it.contains("getInstance") || it.contains("injectInputEvent") ||
                            it.contains("getService") || it == "connect"
                    }
                    "存在，候选方法=$picked"
                } catch (t: Throwable) {
                    "不可用：${t.javaClass.simpleName}"
                }
                Log.i(TAG, "$name -> $info")
            }
        }

        private fun reflectionInputManager(): InputInjector? = try {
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
            Log.w(TAG, "路径 1 反射 InputManager 不可用：${t.javaClass.simpleName}: ${t.message}")
            null
        }

        private fun binderInputManager(): InputInjector? = try {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val binder = serviceManager.getDeclaredMethod("getService", String::class.java)
                .invoke(null, "input") as android.os.IBinder
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val remote = stub.getDeclaredMethod("asInterface", android.os.IBinder::class.java)
                .invoke(null, binder)
            val method = remote.javaClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
            )
            InputInjector(
                injectEvent = { event, mode -> method.invoke(remote, event, mode) as? Boolean ?: false },
                deviceId = touchDeviceId(),
                label = "IInputManager.injectInputEvent",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "路径 2 IInputManager Binder 不可用：${t.javaClass.simpleName}: ${t.message}")
            null
        }

        /**
         * `UiAutomation` 的类、构造和 `connect()` 都不在公开 SDK 里，全部走反射。
         * `sync=true` 对应 WAIT_FOR_FINISH。
         */
        private fun uiAutomation(): InputInjector? = try {
            val type = Class.forName("android.app.UiAutomation")
            val automation = type.getDeclaredConstructor(Int::class.javaPrimitiveType)
                .newInstance(UI_AUTOMATION_FLAG_DONT_SUPPRESS)
            type.getDeclaredMethod("connect").invoke(automation)
            val method = type.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Boolean::class.javaPrimitiveType,
            )
            InputInjector(
                injectEvent = { event, mode ->
                    method.invoke(automation, event, mode == MODE_WAIT_FOR_FINISH) as? Boolean ?: false
                },
                deviceId = touchDeviceId(),
                label = "UiAutomation.injectInputEvent",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "路径 3 UiAutomation 不可用：${t.javaClass.simpleName}: ${t.message}")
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
            Log.w(TAG, "路径 4 Instrumentation 不可用：${t.javaClass.simpleName}: ${t.message}")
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
