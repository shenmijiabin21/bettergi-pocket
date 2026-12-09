package com.bettergi.pocket.shizuku

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent

/**
 * 运行在 Shizuku 拉起的 shell 进程（UID 2000）里，拥有 `INJECT_EVENTS`。
 *
 * 必须 public 且保留无参构造：Shizuku 用 APK 的 dex 直接加载这个类。
 * 服务端（`rikka.shizuku.server.UserService.create`）先找 `Context` 构造，找不到再退回无参构造，
 * 所以两个都提供；Shizuku v13.6.0 走的正是 `Context` 那条。
 * 不要在这里用应用自己的单例，进程里拿不到。
 *
 * 触点状态只在这里维护一份（[PointerStream]），App 端只发「按下/移动/抬起」这类高层指令，
 * 因此多触点的一致性由同一处保证，不受 App 端多线程影响。
 */
class ShizukuInputService() : IShizukuInput.Stub() {

    private var appContext: Context? = null

    constructor(context: Context) : this() {
        // 服务端用 createPackageContextAsUser 建出来的 Context，applicationContext 可能为空，兜底保留自身。
        appContext = context.applicationContext ?: context
    }

    private val stream = PointerStream()
    private val injector = InputInjector.resolve()
    private var downTime = 0L

    /** 最近一次调用方（App 进程）的 PID，看门狗用它判断客户端是否还活着。 */
    @Volatile
    private var clientPid: Int = 0

    /** 客户端包名，用来防止 PID 被别的进程复用后误判。 */
    private val clientPackage: String? = appContext?.packageName ?: selfPackageName()

    /** 连续判死次数：单次判死可能是 /proc 读不到造成的误判，连续两次才真的回收。 */
    private var deadStrikes = 0

    private val watchdog = Thread({
        while (true) {
            try {
                Thread.sleep(WATCHDOG_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val pid = clientPid
            if (pid <= 0) continue
            if (isProcessAlive(pid)) {
                deadStrikes = 0
                continue
            }
            deadStrikes += 1
            if (deadStrikes < WATCHDOG_STRIKES) {
                Log.w(TAG, "客户端进程 $pid 第 $deadStrikes 次判死，先不回收")
                continue
            }
            Log.i(TAG, "客户端进程 $pid 连续 $deadStrikes 次不存在，抬起全部触点后退出 shell 进程")
            runCatching { releaseAll() }
            android.os.Process.killProcess(android.os.Process.myPid())
            return@Thread
        }
    }, "ShizukuWatchdog").apply {
        isDaemon = true
        start()
    }

    override fun touchDeviceId(): Int {
        rememberCaller()
        return injector.deviceId
    }

    override fun describe(): String {
        rememberCaller()
        return injector.describe()
    }

    override fun foregroundPackage(): String {
        rememberCaller()
        return ForegroundReader.read(appContext)
    }

    @Synchronized
    override fun down(id: String, x: Int, y: Int): Boolean {
        rememberCaller()
        return send(stream.down(id, x, y))
    }

    @Synchronized
    override fun move(id: String, x: Int, y: Int): Boolean {
        rememberCaller()
        return send(stream.move(id, x, y))
    }

    @Synchronized
    override fun up(id: String): Boolean {
        rememberCaller()
        // 触点已经不在状态里：视为「早已抬起」，返回成功。
        // 否则 App 端会把一次无害的重复释放当成注入失败，进而硬复位打断正在按住的摇杆。
        val frame = stream.up(id) ?: return true
        return send(frame)
    }

    @Synchronized
    override fun releaseAll(): Boolean {
        rememberCaller()
        var ok = true
        stream.releaseAll().forEach { ok = send(it) && ok }
        downTime = 0L
        return ok
    }

    @Synchronized
    override fun reset() {
        stream.clear()
        downTime = 0L
    }

    @Synchronized
    override fun forget(id: String) {
        stream.forget(id)
        if (stream.isEmpty) downTime = 0L
    }

    /**
     * Shizuku 销毁用户服务时只发一条 `USER_SERVICE_TRANSACTION_destroy` 事务，
     * 不会包装我们的 Binder（见 `rikka.shizuku.server.UserService.create`）。
     * 不处理它的话，解绑或客户端退出后 shell 进程会一直残留。
     */
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == USER_SERVICE_TRANSACTION_DESTROY) {
            Log.i(TAG, "收到 Shizuku 销毁指令，先抬起全部触点再退出 shell 进程")
            runCatching { releaseAll() }
            android.os.Process.killProcess(android.os.Process.myPid())
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun send(frame: PointerFrame?): Boolean {
        val target = frame ?: return false
        val now = SystemClock.uptimeMillis()
        if (target.startsStream || downTime == 0L) downTime = now

        val properties = Array(target.pointerCount) { index ->
            MotionEvent.PointerProperties().apply {
                id = target.pointerIds[index]
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(target.pointerCount) { index ->
            MotionEvent.PointerCoords().apply {
                x = target.xs[index]
                y = target.ys[index]
                pressure = 1f
                size = 1f
            }
        }

        val event = MotionEvent.obtain(
            downTime,
            now,
            encodeAction(target),
            target.pointerCount,
            properties,
            coords,
            0, // metaState
            0, // buttonState
            1f, // xPrecision
            1f, // yPrecision
            injector.deviceId,
            0, // edgeFlags
            InputDevice.SOURCE_TOUCHSCREEN,
            0, // flags：不带 FLAG_IS_ACCESSIBILITY_EVENT
        )

        // 只有整条流最后一个触点抬起才同步等待：保证返回时触点确实已经离开，
        // 避免残留触点挡住后续 DOWN/MOVE。中间抬起单指用 ASYNC，不拖慢摇杆和视角。
        val mode = if (target.endsStream) {
            InputInjector.MODE_WAIT_FOR_FINISH
        } else {
            InputInjector.MODE_ASYNC
        }
        val ok = injector.inject(event, mode)
        event.recycle()
        if (target.endsStream) downTime = 0L
        if (!ok) Log.w(TAG, "注入失败 $target")
        return ok
    }

    private fun encodeAction(frame: PointerFrame): Int = when (frame.kind) {
        PointerEventKind.DOWN -> MotionEvent.ACTION_DOWN
        PointerEventKind.UP -> MotionEvent.ACTION_UP
        PointerEventKind.MOVE -> MotionEvent.ACTION_MOVE
        PointerEventKind.POINTER_DOWN ->
            MotionEvent.ACTION_POINTER_DOWN or (frame.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        PointerEventKind.POINTER_UP ->
            MotionEvent.ACTION_POINTER_UP or (frame.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    }

    private companion object {
        const val TAG = "BetterGI.Shizuku"

        /** `rikka.shizuku.ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy` */
        const val USER_SERVICE_TRANSACTION_DESTROY = 16777115

        /** 客户端存活检查周期：应用被系统杀掉后，shell 进程最多再活这么久。 */
        const val WATCHDOG_INTERVAL_MS = 5000L

        /** 连续判死多少次才真的回收 shell 进程。 */
        const val WATCHDOG_STRIKES = 2
    }

    private fun rememberCaller() {
        val pid = Binder.getCallingPid()
        if (pid > 0) clientPid = pid
    }

    /** 没有 Context 时从自身进程名反推包名（`包名:后缀`）。 */
    private fun selfPackageName(): String? = try {
        java.io.File("/proc/self/cmdline").readBytes()
            .takeWhile { it != 0.toByte() }
            .toByteArray()
            .toString(Charsets.UTF_8)
            .substringBefore(':')
            .takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
        null
    }

    private fun isProcessAlive(pid: Int): Boolean {
        if (!java.io.File("/proc/$pid").exists()) return false
        val expected = clientPackage ?: return true
        return try {
            val cmdline = java.io.File("/proc/$pid/cmdline").readBytes()
                .takeWhile { it != 0.toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
            // 读不到 cmdline（权限/SELinux 拦成空内容）时保守认为还活着：
            // 误杀会直接掐断正在运行的注入通道，而误留只是多留一个 shell 进程。
            if (cmdline.isBlank()) return true
            cmdline == expected || cmdline.startsWith("$expected:")
        } catch (_: Throwable) {
            // 读不到 cmdline 时保守认为还活着，避免误杀正在运行的客户端。
            true
        }
    }
}

/**
 * 前台应用判定。shell UID 自带 `PACKAGE_USAGE_STATS`，所以不需要在应用里再申请任何权限；
 * 拿不到 Context 或使用记录时退到 `dumpsys activity activities`。
 *
 * 结果在 shell 端缓存：路线运行时每 500ms 判一次停止条件，不能每次都扫事件或 fork 进程。
 */
private object ForegroundReader {

    /** 只需要最近一次前台切换，回溯窗口不用大。 */
    private const val LOOKBACK_MS = 15 * 60 * 1000L
    private const val CACHE_MS = 400L
    private const val DUMPSYS_CACHE_MS = 1000L

    @Volatile
    private var cached: String = ""

    @Volatile
    private var cachedAtMs = 0L

    @Volatile
    private var dumpsysCached: String? = null

    @Volatile
    private var dumpsysAtMs = 0L

    fun read(context: Context?): String {
        val now = SystemClock.uptimeMillis()
        if (now - cachedAtMs < CACHE_MS) return cached
        val value = fromUsageStats(context) ?: fromDumpsys(now) ?: ""
        cached = value
        cachedAtMs = now
        return value
    }

    private fun fromUsageStats(context: Context?): String? {
        val ctx = context ?: return null
        val manager = ctx.getSystemService(UsageStatsManager::class.java) ?: return null
        val end = System.currentTimeMillis()
        val events = manager.queryEvents(end - LOOKBACK_MS, end) ?: return null
        // MOVE_TO_FOREGROUND 在 API 29 起改名成 ACTIVITY_RESUMED（值相同），按版本选常量避免 deprecated 警告。
        val resumedType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            @Suppress("DEPRECATION")
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }
        val event = UsageEvents.Event()
        var last: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType != resumedType) continue
            val pkg = event.packageName ?: continue
            if (pkg == ctx.packageName || pkg in TRANSIENT_PACKAGES) continue
            last = pkg
        }
        return last
    }

    private fun fromDumpsys(now: Long): String? {
        dumpsysCached?.let { if (now - dumpsysAtMs < DUMPSYS_CACHE_MS) return it }
        val pkg = try {
            val process = Runtime.getRuntime().exec(arrayOf("dumpsys", "activity", "activities"))
            val text = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            val line = text.lineSequence()
                .firstOrNull { it.contains("mResumedActivity") || it.contains("topResumedActivity") }
            val component = line?.substringAfter(" u0 ", "")?.trim()?.substringBefore(' ')
            component?.substringBefore('/')?.takeIf { it.contains('.') }
        } catch (t: Throwable) {
            Log.w("BetterGI.Shizuku", "dumpsys 读取前台应用失败", t)
            null
        }
        dumpsysCached = pkg
        dumpsysAtMs = now
        return pkg
    }

    private val TRANSIENT_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
    )
}
