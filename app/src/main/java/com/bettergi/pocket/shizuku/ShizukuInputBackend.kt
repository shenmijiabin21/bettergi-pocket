package com.bettergi.pocket.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.ServiceConnection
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

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<(State) -> Unit>()
    private val refreshing = AtomicBoolean(false)
    private val refreshExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ShizukuForeground").apply { isDaemon = true }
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

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val remote = binder?.let(IShizukuInput.Stub::asInterface)
            if (remote == null) {
                Log.w(TAG, "输入服务返回空 Binder")
                failed = true
                binding = false
                notifyState()
                return
            }
            service = remote
            failed = false
            binding = false
            cachedDescription = runCatching { remote.describe() }.getOrNull()
            Log.i(TAG, "Shizuku 输入服务已连接：$cachedDescription")
            notifyState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Shizuku 输入服务已断开")
            service = null
            cachedDescription = null
            binding = false
            resetForegroundCache()
            notifyState()
        }
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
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
        resetForegroundCache()
        notifyState()
    }

    /** 进程启动时调用一次：注册监听并缓存 Context。重复调用只生效一次。 */
    fun attach(context: Context) {
        appContext = context.applicationContext
        if (attached) return
        attached = true
        runCatching {
            Shizuku.addRequestPermissionResultListener(permissionListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        }.onFailure { Log.w(TAG, "注册 Shizuku 监听失败", it) }
    }

    /** Shizuku Binder 是否存活（装了并且服务在跑）。 */
    fun binderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean = runCatching {
        binderAlive() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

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

    fun addListener(listener: (State) -> Unit) {
        listeners += listener
        listener(state)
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
        synchronized(lock) {
            if (binding) return true
            if (service != null) return true
            binding = true
        }
        notifyState()
        val args = Shizuku.UserServiceArgs(
            ComponentName(ctx.packageName, ShizukuInputService::class.java.name),
        ).daemon(true).tag("bettergi-input")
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
        }
        return accepted
    }

    fun unbind() {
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
        listeners.forEach { listener ->
            runCatching { listener(current) }
        }
    }

    private fun resetForegroundCache() {
        foregroundCache = null
        foregroundCacheAt = 0L
    }
}
