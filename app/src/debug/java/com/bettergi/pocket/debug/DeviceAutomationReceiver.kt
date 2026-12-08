package com.bettergi.pocket.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.bettergi.pocket.pathing.input.ShizukuTouchClient
import com.bettergi.pocket.service.TriggerForegroundService
import com.bettergi.pocket.shizuku.ShizukuInputBackend
import java.util.concurrent.atomic.AtomicBoolean

/** ADB 测试复用正式的 Shizuku 通道，不依赖 shell input，也不加入 Release 包。 */
class DeviceAutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ShizukuInputBackend.attach(context)
        val connected = awaitChannel(context)
        when (intent.action) {
            ACTION_STATUS -> {
                setResult(
                    if (connected) 0 else 1,
                    "connected=$connected;state=${ShizukuInputBackend.state};" +
                        "genshinForeground=${ShizukuInputBackend.isGenshinInForeground()}",
                    null,
                )
                return
            }
            ACTION_START_READOUT, ACTION_STOP_PATHING, ACTION_CAPTURE, ACTION_START_ROUTE, ACTION_HUD -> {
                val action = when (intent.action) {
                    ACTION_START_READOUT -> TriggerForegroundService.ACTION_DEBUG_READOUT
                    ACTION_HUD -> TriggerForegroundService.ACTION_DEBUG_HUD
                    ACTION_CAPTURE -> TriggerForegroundService.ACTION_DEBUG_CAPTURE
                    ACTION_START_ROUTE -> TriggerForegroundService.ACTION_DEBUG_ROUTE
                    else -> TriggerForegroundService.ACTION_DEBUG_PATHING_STOP
                }
                val service = Intent(context, TriggerForegroundService::class.java).setAction(action)
                intent.getStringExtra("path")?.let { service.putExtra(TriggerForegroundService.EXTRA_ROUTE_PATH, it) }
                if (intent.action == ACTION_START_ROUTE) {
                    service.putExtra(TriggerForegroundService.EXTRA_DEBUG_RECOVERY, intent.getBooleanExtra("force_recovery", false))
                }
                val accepted = try {
                    context.startService(service)
                    true
                } catch (e: Exception) {
                    setResult(1, "startService failed: ${e.javaClass.simpleName}: ${e.message}", null)
                    false
                }
                if (accepted) {
                    setResult(0, "accepted=$action;connected=$connected", null)
                }
                return
            }
        }
        if (intent.action != ACTION_TAP) {
            if (intent.action == ACTION_STOP_APP) {
                // 等价于点悬浮窗的关闭按钮：走服务自己的 ACTION_STOP。
                context.startService(
                    Intent(context, TriggerForegroundService::class.java)
                        .setAction(TriggerForegroundService.ACTION_STOP),
                )
                setResult(0, "stop requested", null)
                return
            }
            setResult(1, "unsupported action", null)
            return
        }
        val x = intent.getIntExtra("x", -1)
        val y = intent.getIntExtra("y", -1)
        val duration = intent.getIntExtra("duration", 50)
        val metrics = context.resources.displayMetrics
        if (x !in 0 until metrics.widthPixels || y !in 0 until metrics.heightPixels || duration !in 1..2000) {
            setResult(1, "invalid coordinates or duration", null)
            return
        }
        val injected = AtomicBoolean(false)
        if (connected) {
            // 广播在主线程，注入要按住 duration 再抬手，放到线程里执行。
            val thread = Thread({ injected.set(ShizukuTouchClient().tap(x, y, duration.toLong())) }, "DebugTap")
            thread.start()
            thread.join(TAP_TIMEOUT_MS)
        }
        // injected 仅代表提交成功；需用操作前后截图确认目标界面变化。
        setResult(if (injected.get()) 0 else 1, "gestureAccepted=${injected.get()};x=$x;y=$y", null)
    }

    /** 绑定是异步的，调试入口等它连上，最多两秒。 */
    private fun awaitChannel(context: Context): Boolean {
        ShizukuInputBackend.bind(context)
        val deadline = SystemClock.uptimeMillis() + BIND_TIMEOUT_MS
        while (!ShizukuInputBackend.isReady() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50L)
        }
        return ShizukuInputBackend.isReady()
    }

    companion object {
        private const val ACTION_HUD = "com.bettergi.pocket.debug.HUD"
        private const val ACTION_STATUS = "com.bettergi.pocket.debug.STATUS"
        private const val ACTION_TAP = "com.bettergi.pocket.debug.TAP"
        private const val ACTION_STOP_APP = "com.bettergi.pocket.debug.STOP_APP"
        private const val ACTION_START_READOUT = "com.bettergi.pocket.debug.PATHING_READOUT"
        private const val ACTION_STOP_PATHING = "com.bettergi.pocket.debug.PATHING_STOP"
        private const val ACTION_CAPTURE = "com.bettergi.pocket.debug.CAPTURE"
        private const val ACTION_START_ROUTE = "com.bettergi.pocket.debug.PATHING_ROUTE"
        private const val BIND_TIMEOUT_MS = 2000L
        private const val TAP_TIMEOUT_MS = 3000L
    }
}
