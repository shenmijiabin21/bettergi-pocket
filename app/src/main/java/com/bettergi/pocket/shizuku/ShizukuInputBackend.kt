package com.bettergi.pocket.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bettergi.pocket.genshin.GenshinPackages
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App 进程侧的 Shizuku 通道——项目唯一的触控注入通道。
 *
 * Shizuku 给的是「调用 Shizuku Binder 的权限」，不会把 App 进程变成 shell UID，
 * 所以注入必须在 Shizuku 拉起的 shell 进程里做：[ShizukuInputService]。
 * 这里只负责探测、授权、绑定、把 `IBinder` 包成 [IShizukuInput]，以及读前台应用。
 *
 * 通道不可用时 [isReady] 为 false：调用方应当停止动作，而不是降级到别的注入方式。
 */
object ShizukuInputBackend {

    enum class State {
        /** 没装 Shizuku，或 Shizuku 服务没在运行。 */
        NotRunning,

        /** Shizuku 在运行，但还没给本应用授权。 */
        NotGranted,

        /** 已授权，正在拉起 shell 进程。 */
        Connecting,

        /** shell 进程已连接，可以注入。 */
        Ready,

        /** 绑定失败（一般是 Shizuku 版本过旧或进程被杀）。 */
        Failed,
    }

    private const val TAG = "BetterGI.Shizuku"
    private const val REQUEST_CODE = 0x5A17
    private const val FOREGROUND_CACHE_MS = 1000L

    /** 绑定后迟迟连不上就判失败，让界面回到可重试状态，而不是永远停在「正在连接」。 */
    private const val BIND_TIMEOUT_MS = 5000L

    /** binder 存活与授权状态的缓存时长：界面刷新频繁，不该每次都跨进程。 */
    private const val FLAGS_TTL_MS = 500L

    /** 断开后多久开始自动重绑，以及每次重绑之间的间隔。 */
    private const val REBIND_DELAY_MS = 1500L
    private const val REBIND_INTERVAL_MS = 6000L
    private const val MAX_REBIND_ATTEMPTS = 5

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<(State) -> Unit>()
    private val refreshing = AtomicBoolean(false)
    private val refreshExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ShizukuForeground").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val bindWatchdog = Runnable {
        synchronized(lock) {
            if (service == null && binding) {
                Log.w(TAG, "绑定超时，Shizuku 输入服务没有连上")
                binding = false
                failed = true
                boundArgs = null
                notifyState()
            }
        }
    }

    /** shell 进程被回收（系统回收、看门狗误判）后自动重绑：没有它，自动点击会在一次回收后永久失效。 */
    private var rebindAttempts = 0

    /** 用户明确解绑（退出助手）后不再自动重绑。 */
    @Volatile
    private var userUnbound = false

    private val rebindRunnable: Runnable = Runnable {
        val ctx = appContext ?: return@Runnable
        if (service != null || userUnbound) return@Runnable
        if (!binderAlive() || !hasPermission()) {
            // Shizuku 本身没起来：交给 binder received 事件，不在这里空转。
            rebindAttempts = 0
            return@Runnable
        }
        if (rebindAttempts >= MAX_REBIND_ATTEMPTS) {
            Log.w(TAG, "自动重绑已失败 $rebindAttempts 次，停止重试，等待用户手动授权")
            return@Runnable
        }
        rebindAttempts += 1
        Log.i(TAG, "第 $rebindAttempts 次自动重绑 Shizuku 输入服务")
        bind(ctx)
        mainHandler.postDelayed(rebindRunnable, REBIND_INTERVAL_MS)
    }

    private fun scheduleRebind() {
        if (userUnbound) return
        mainHandler.removeCallbacks(rebindRunnable)
        mainHandler.postDelayed(rebindRunnable, REBIND_DELAY_MS)
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var service: IShizukuInput? = null

    @Volatile
    private var binding = false

    @Volatile
    private var failed = false

    @Volatile
    private var cachedDescription: String? = null

    @Volatile
    private var attached = false

    @Volatile
    private var foregroundCache: String? = null

    @Volatile
    private var foregroundCacheAt = 0L

    /** 绑定时用的参数，解绑时必须原样传回。 */
    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null

    @Volatile
    private var bindStartedAtMs = 0L

    @Volatile
    private var binderAliveCached = false

    @Volatile
    private var permissionGrantedCached = false

    @Volatile
    private var flagsAtMs = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val remote = binder?.let(IShizukuInput.Stub::asInterface)
            if (remote == null) {
                Log.w(TAG, "输入服务返回空 Binder")
                failed = true
                binding = false
                mainHandler.removeCallbacks(bindWatchdog)
                notifyState()
                return
            }
            service = remote
            failed = false
            binding = false
            rebindAttempts = 0
            userUnbound = false
            mainHandler.removeCallbacks(bindWatchdog)
            mainHandler.removeCallbacks(rebindRunnable)
            cachedDescription = runCatching { remote.describe() }.getOrNull()
            Log.i(TAG, "Shizuku 输入服务已连接：$cachedDescription")
            notifyState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Shizuku 输入服务已断开")
            service = null
            cachedDescription = null
            binding = false
            mainHandler.removeCallbacks(bindWatchdog)
            resetForegroundCache()
            notifyState()
            // shell 进程被回收后必须自己接回去，否则自动点击与地图追踪就此永久停用。
            scheduleRebind()
        }
    }

    /** Shizuku 启动（或重启）后自动重连：已授权就直接绑定，不用等用户手点。 */
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshFlags()
        failed = false
        notifyState()
        val ctx = appContext
        if (ctx != null && permissionGrantedCached) bind(ctx)
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        permissionGrantedCached = grantResult == PackageManager.PERMISSION_GRANTED
        flagsAtMs = SystemClock.elapsedRealtime()
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            appContext?.let(::bind)
        } else {
            Log.w(TAG, "用户拒绝了 Shizuku 授权")
        }
        notifyState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku Binder 已死亡")
        service = null
        cachedDescription = null
        binding = false
        binderAliveCached = false
        permissionGrantedCached = false
        flagsAtMs = SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(bindWatchdog)
        resetForegroundCache()
        notifyState()
    }

    /** 进程启动时调用一次：注册监听并缓存 Context。重复调用只生效一次。 */
    fun attach(context: Context) {
        appContext = context.applicationContext
        if (attached) return
        attached = true
        refreshFlags()
        runCatching {
            Shizuku.addRequestPermissionResultListener(permissionListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        }.onFailure { Log.w(TAG, "注册 Shizuku 监听失败", it) }
    }

    /** Shizuku Binder 是否存活（装了并且服务在跑）。读缓存，避免在界面线程上做同步 binder 调用。 */
    fun binderAlive(): Boolean {
        refreshFlagsIfStale()
        return binderAliveCached
    }

    fun hasPermission(): Boolean {
        refreshFlagsIfStale()
        return permissionGrantedCached
    }

    private fun refreshFlagsIfStale() {
        if (SystemClock.elapsedRealtime() - flagsAtMs < FLAGS_TTL_MS) return
        refreshFlags()
    }

    private fun refreshFlags() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = alive && runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        binderAliveCached = alive
        permissionGrantedCached = granted
        flagsAtMs = SystemClock.elapsedRealtime()
    }

    /** 注入通道是否立即可用。它是唯一通道，不可用时调用方必须停止动作。 */
    fun isReady(): Boolean = service != null

    fun serviceOrNull(): IShizukuInput? = service

    /** 注入后端说明，连接前为 null。 */
    fun describe(): String? = cachedDescription

    /**
     * 前台应用包名；通道未连接或读不到时为 null。结果缓存 1 秒，避免每拍都跨进程。
     * 主线程上不阻塞：改为后台刷新并返回上一次的结果。
     */
    fun foregroundPackage(): String? {
        val remote = service ?: return null
        if (SystemClock.elapsedRealtime() - foregroundCacheAt < FOREGROUND_CACHE_MS) return foregroundCache
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (refreshing.compareAndSet(false, true)) {
                refreshExecutor.execute {
                    try {
                        queryForeground(remote)
                    } finally {
                        refreshing.set(false)
                    }
                }
            }
            return foregroundCache
        }
        return queryForeground(remote)
    }

    /** `true`/`false` 表示原神是否在前台；通道未连接或读不到前台应用时为 `null`。 */
    fun isGenshinInForeground(): Boolean? {
        if (service == null) return null
        val pkg = foregroundPackage() ?: return null
        return GenshinPackages.isGenshinPackage(pkg)
    }

    private fun queryForeground(remote: IShizukuInput): String? {
        val pkg = runCatching { remote.foregroundPackage() }.getOrNull()?.takeIf { it.isNotBlank() }
        foregroundCache = pkg
        foregroundCacheAt = SystemClock.elapsedRealtime()
        return pkg
    }

    val state: State
        get() = when {
            service != null -> State.Ready
            !binderAlive() -> State.NotRunning
            !hasPermission() -> State.NotGranted
            binding -> State.Connecting
            failed -> State.Failed
            else -> State.NotGranted
        }

    /** 注册状态监听。回调统一在主线程执行（包括注册时的首次回调），监听者不用再自己 post。 */
    fun addListener(listener: (State) -> Unit) {
        listeners += listener
        val current = state
        mainHandler.post { runCatching { listener(current) } }
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners -= listener
    }

    /** 拉起 Shizuku 的授权弹窗；已授权时直接绑定。 */
    fun requestPermission() {
        if (!binderAlive()) {
            Log.w(TAG, "Shizuku 未运行，无法请求授权")
            notifyState()
            return
        }
        if (hasPermission()) {
            appContext?.let(::bind)
            return
        }
        runCatching { Shizuku.requestPermission(REQUEST_CODE) }
            .onFailure { Log.w(TAG, "请求 Shizuku 授权失败", it) }
    }

    /** 绑定 shell 进程里的输入服务。已连接时直接返回 true。 */
    fun bind(context: Context): Boolean {
        val ctx = context.applicationContext.also { appContext = it }
        if (service != null) return true
        if (!hasPermission()) {
            notifyState()
            return false
        }
        userUnbound = false
        synchronized(lock) {
            if (service != null) return true
            // 上一次绑定没连上（进程被回收、Shizuku 重启）时允许重新绑定，否则会永远停在「正在连接」。
            val elapsed = SystemClock.elapsedRealtime() - bindStartedAtMs
            if (binding && elapsed < BIND_TIMEOUT_MS) return true
            binding = true
            failed = false
            bindStartedAtMs = SystemClock.elapsedRealtime()
        }
        notifyState()
        // daemon(true)：重新绑定时复用已有 shell 进程，不再每次新起一个（旧的会变孤儿）。
        // 退出仍靠 unbind(remove=true) 触发 Shizuku 的销毁事务，shell 端会抬起触点后自行退出。
        val args = Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, ShizukuInputService::class.java.name),
        )
            .daemon(true)
            .tag("bettergi-input")
            // Shizuku 13.1.5 的 UserServiceArgs.forAdd 要求后缀非空，缺了会在 bindUserService 里直接抛 NPE。
            // 服务端用它拼进程名：`包名:后缀`。
            .processNameSuffix("shizuku_input")
        boundArgs = args
        // bindUserService 返回 void：只有抛异常才算绑定失败，是否连上由 ServiceConnection 回调给出。
        val accepted = runCatching { Shizuku.bindUserService(args, connection) }
            .onFailure { Log.w(TAG, "绑定 Shizuku 输入服务失败", it) }
            .isSuccess
        if (!accepted) {
            binding = false
            failed = true
            boundArgs = null
            notifyState()
            return false
        }
        mainHandler.removeCallbacks(bindWatchdog)
        mainHandler.postDelayed(bindWatchdog, BIND_TIMEOUT_MS)
        return true
    }

    fun unbind() {
        mainHandler.removeCallbacks(bindWatchdog)
        mainHandler.removeCallbacks(rebindRunnable)
        userUnbound = true
        val args = boundArgs
        if (args != null) {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
                .onFailure { Log.w(TAG, "解绑 Shizuku 输入服务失败", it) }
        }
        boundArgs = null
        service = null
        cachedDescription = null
        binding = false
        resetForegroundCache()
        notifyState()
    }

    /** 注入失败后调用：让 shell 端丢弃触点状态，避免残留触点挡住后续按下。 */
    fun resetRemoteState() {
        runCatching { service?.reset() }
    }

    private fun notifyState() {
        val current = state
        // 状态变化可能来自 binder 回调线程，统一 post 到主线程，监听者不需要自己切线程。
        mainHandler.post {
            listeners.forEach { listener ->
                runCatching { listener(current) }
            }
        }
    }

    private fun resetForegroundCache() {
        foregroundCache = null
        foregroundCacheAt = 0L
    }
}
