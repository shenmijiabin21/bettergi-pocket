# Shizuku 输入通道（唯一注入通道）

## 一、这是什么

项目的触控注入**只走 Shizuku**：设备内 shell 权限（UID 2000）下直接注入 `MotionEvent`。
无障碍服务（`AccessibilityService` + `dispatchGesture`）已整体移除，不再需要无障碍权限。

- 仍然是**模拟操作**：事件从 `InputDispatcher` 进入，和真人手指走同一条路，不读也不改游戏数据。
- 相比原来的无障碍方案：没有 `continueStroke` 续接约束、没有指针编号预算、
  派发新动作不会取消旧手势、抬手可以同步确认完成。
- 代价：必须安装 Shizuku 并激活（无线调试或 root），每次开机要重新激活；未连接时自动点击与地图追踪不可用。

## 二、架构

```
App 进程 (com.bettergi.pocket)                Shizuku 拉起的 shell 进程 (UID 2000)
┌────────────────────────────────┐           ┌──────────────────────────────────┐
│ PathExecutor / GameInput       │           │ ShizukuInputService              │
│   ↓ TouchClient                │           │  (IShizukuInput.Stub)            │
│ PassthroughTouchClient         │           │   PointerStream（触点状态机）     │
│   ↓                            │           │   InputInjector                  │
│ ShizukuTouchClient ────────────┼──Binder──▶│     InputManager.injectInputEvent│
│                                │           │     或 Instrumentation           │
│ TriggerEngine                  │           │        .sendPointerSync          │
│   ↓ AutomationController       │           │                                  │
│ ShizukuAutomationController ───┼──Binder──▶│ 同上                              │
│                                │           │   foregroundPackage()            │
│ ShizukuInputBackend            │◀──────────┤     UsageStats / dumpsys         │
│   状态、授权、前台判定          │           │                                  │
└────────────────────────────────┘           └──────────────────────────────────┘
```

关键点：Shizuku 只给「调用 Shizuku Binder 的权限」，**不会**把 App 进程变成 shell UID，
而 `injectInputEvent` 需要 `INJECT_EVENTS`。所以注入必须放在 Shizuku 拉起的 shell 进程里。
前台应用判定也放在 shell 进程（shell 自带 `PACKAGE_USAGE_STATS`），应用侧不再申请任何额外权限。

## 三、代码落点

| 文件 | 作用 |
|---|---|
| `aidl/com/bettergi/pocket/shizuku/IShizukuInput.aidl` | 跨进程接口：按下 / 移动 / 抬起 / 全部抬起 / 硬复位 / 前台包名 |
| `shizuku/PointerStream.kt` | 纯逻辑触点状态机：每次注入携带全部触点、顺序稳定、动作下标正确（有单测） |
| `shizuku/InputInjector.kt` | 注入后端：反射 `InputManager.injectInputEvent`，被拦时退到 `Instrumentation.sendPointerSync` |
| `shizuku/ShizukuInputService.kt` | shell 端服务：构造 `MotionEvent` 注入；触点状态只有这一份；读前台应用 |
| `shizuku/ShizukuInputBackend.kt` | App 端：探测 / 授权 / 绑定 / 状态回调 / 前台判定（1 秒缓存） |
| `pathing/input/ShizukuTouchClient.kt` | `TouchClient` 实现，执行层（`GameInput`/`PathExecutor`）零改动 |
| `pathing/input/PassthroughTouchClient.kt` | 注入前让开挡住落点的悬浮窗（注入按坐标派发，会被可触摸悬浮窗吃掉） |
| `input/ShizukuAutomationController.kt` | 实时任务点击（自动对话 / 自动拾取） |

已删除：`InputAccessibilityService`、`GestureComposer`、`AccessibilityBridgeProvider`、
`AccessibilityTouchClient`、`AccessibilityAutomationController`、`AccessibilityServiceHealth`、
`res/xml/accessibility_service_config.xml`，以及 Manifest 里的无障碍 Service / Provider。

## 四、注入细节（必须实机确认）

| 项 | 取值 | 原因 |
|---|---|---|
| `deviceId` | 第一个 `SOURCE_TOUCHSCREEN` 设备 | 虚拟 deviceId 可能被系统丢弃 |
| `source` | `SOURCE_TOUCHSCREEN` | 否则游戏可能当成鼠标事件 |
| `flags` | `0` | 不带 `FLAG_IS_ACCESSIBILITY_EVENT` |
| `downTime` | 整条流共用 DOWN 时刻，UP 后清零 | 系统按 downTime 归组 |
| 指针顺序 | 每次注入都发全部触点，顺序固定 | 否则 `InputDispatcher` 判定指针不一致并丢弃 |
| 指针编号 | **只用 0..31**，取当前空闲的最小编号，抬起或丢弃后立即归还 | `InputDispatcher` 用 `BitSet32` 记录触点编号；**真机实测编号 0..31 全部成功，编号 32 起 `injectInputEvent` 同步返回 false** |
| 抬手模式 | 只有整条流最后一个触点用 `WAIT_FOR_FINISH`，中间抬单指用 `ASYNC` | 保证返回时触点已离开，又不拖慢摇杆和视角 |
| 大位移 `dragStep` | 拆成 2~5 段 MOVE，段间 8 ms | 一次跨越几十像素的单个 MOVE 可能被游戏忽略 |
| 重复抬起未知触点 | 返回 `true` | 避免把无害的重复释放当成注入失败而硬复位 |
| 抬手失败 | 重试一次，仍失败只 `forget` 该触点 | 整条流硬复位会连带清掉仍在按住的摇杆 |
| 用户服务进程 | `daemon(false)` + 解绑 `remove=true` | 应用被杀时不残留 shell 进程 |

## 五、稳定性加固（防误点、防卡死）

| 问题 | 处理 |
|---|---|
| 快跳每拍都点，注入又是阻塞的，点击会排队，剧情结束后补点进游戏 | `AutoSkipFeature` 快跳加 220 ms 冷却；`ShizukuAutomationController` 丢弃队列中同坐标点击、队列上限 2、入队超过 300 ms 直接放弃注入 |
| 绑定后 shell 进程没起来，既不回调成功也不回调断开，界面永远停在「正在连接」 | 绑定后挂 5 秒看门狗，超时复位为「连接失败」并允许重试 |
| 先开应用后启 Shizuku 不会自动连 | 注册 `addBinderReceivedListenerSticky`，binder 到达且已授权时自动绑定 |
| 应用被杀后 shell 进程残留 | `daemon(false)`，解绑时 `remove=true` |
| 抬手失败把整条流清空，App 侧却以为摇杆还按着 | shell 端新增 `forget(id)` 只丢单个触点；App 侧同步清掉视角触点记录 |
| 指针编号自增越界，自动对话约 7 秒后注入全部被拒 | `PointerStream` 改为 0..31 空闲最小编号复用，抬起/丢弃立即归还（快跳 220ms 冷却 → 32 次约 7 秒必踩） |
| 一次注入失败后 shell 端残留触点，后续手势退化成「第二根手指」，通道永久失效 | `ShizukuTouchClient` 按下失败立即 `forget`；`ShizukuAutomationController` 失败后 `releaseAll()` + `resetRemoteState()` 自愈 |
| 两个点击的穿透收尾互相 `removeCallbacks` 抵消，`passthroughDepth` 降不回 0，悬浮窗永久透明且不可触摸 | 不再取消别人的恢复：每次成功准备配一次延迟恢复，`restoreClickPassthrough` 本身幂等 |
| shell 进程被回收后无人重绑，自动点击与地图追踪永久停用 | `onServiceDisconnected` 后带退避自动重绑（1.5s 起、间隔 6s、最多 5 次），用户主动解绑后不再重绑 |
| 看门狗把「读不到 cmdline」当成客户端已死，5 秒自杀 | 空 cmdline 视为存活；连续 2 次判死（10 秒）才回收 shell 进程 |

## 五点五、指针编号上限（2026-12-09 真机实测）

设备 24129PN74C（Android 17 / SDK 37，MIUI），Shizuku 13.6.0.r1086，注入后端 `IInputManager.injectInputEvent deviceId=8`。

用 Debug 广播入口 `com.bettergi.pocket.debug.TAP` 连发 40 次注入（落点 600,1500，duration 60）：

| 次数 | 指针编号 | 结果 |
|---|---|---|
| 1–32 | 0–31 | `gestureAccepted=true`，MIUI 正常派发 |
| 33 | **32** | `注入失败 PointerFrame(DOWN, index=0, ids=32, ...)` |
| 34–40 | 32（残留） | `注入失败 PointerFrame(MOVE, index=0, ids=32, ...)` |

杀掉 shell 进程让编号归零后重跑，结果完全一致：**成功次数恒为 32，边界与进程年龄无关**。

日志证据：`artifacts/device/live-095713.log`。

第二条现象同时暴露了状态机泄漏：`PointerStream` 是「先改状态再注入」，DOWN 注入失败后触点仍留在
`fingers` 里，App 端 `tap()` 又直接返回不补 `up`，于是后续每次 `down` 都命中同名触点退化成 `MOVE`，
整条流再也收不到 `ACTION_UP`，`downTime` 永不归零 —— 通道就此永久失效，且原代码没有任何自愈路径。

## 六、性能与延迟

| 问题 | 处理 |
|---|---|
| shell 端前台判定每次扫 6 小时事件、兜底还要 fork `dumpsys` | `ForegroundReader` 结果缓存 400ms，回溯窗口降到 15 分钟，`dumpsys` 结果缓存 1s；`MOVE_TO_FOREGROUND` 按 API 29 分支换成 `ACTIVITY_RESUMED` |
| `state` 在界面线程做同步 binder 调用（pingBinder + checkSelfPermission） | 改为缓存标志（500ms TTL），并由 binder received/dead 与授权结果事件即时刷新 |
| 每拍都取帧 + 整帧缩放，固定 10Hz | `TriggerEngine` 节拍自适应：无需取帧 250ms、开快跳 150ms、只开自动对话 200ms |
| 每次手势都跳主线程做悬浮窗穿透 | `OverlayWindowController.hasTouchableWindows()`，没有可触摸悬浮窗时直接注入，不再往返主线程 |

> 仍然存在、但改动面较大的两项：识别按 ROI 局部缩放（现在是整帧 resize 到 1920 宽）、
> 以及把路线线程的注入调用从「每步一次 binder」合并成批量指令。

## 七、代码清理

- 删除自动拾取死代码：`AutoPickFeature`（`AVAILABLE=false`，点击屏幕底边正中、800ms 间隔都是已知不可用的旧值）及其测试、
  `TriggerSettings.autoPickEnabled`、设置键、悬浮窗那一行和 XML。自动拾取要恢复的话需要另做：标定 `pickup` 点 + 识别物品交互条 + 200ms 间隔。
- 删除无人调用的 API：`PathingController.isPaused()`、`NoOpAutomationController`。
- 日志降噪：`dragStep` 拆分、对话选项点击、点击去重/队列满都改成只在 `BuildConfig.DEBUG` 下输出；
  「Shizuku 未连接」「点击未执行」「注入失败」等异常路径仍然保留。
- `ShizukuInputBackend` 的状态监听统一在主线程回调（含注册时的首次回调），监听者不需要自己切线程。

## 八、用户侧步骤

1. 安装 Shizuku，用无线调试（Android 11+）或 root 激活。
2. 打开助手 → 悬浮球面板 → **Shizuku 输入** 行，点右侧「授权」完成授权。
3. 状态显示「已连接 · …」即可使用；显示「未安装或未启动」时自动点击与地图追踪不可用。

## 九、已知代价

- 需要额外安装 Shizuku，每次开机要重新激活。
- `ShizukuInputService` 必须 public + 无参构造（同时提供 `Context` 构造），AIDL Stub 要在同一个 APK 的 dex 里（已加 keep 规则）。
- 反射 `InputManager` 属于隐藏 API；若被拦会自动退到 `Instrumentation`（同步注入，单次更慢）。
- 通道不可用时功能直接停用（不点、不跑路线），这是刻意的：宁可不点，也不要乱点。

## 九、注入后端与 Android 版本

`InputInjector` 按可用性依次尝试，实测结果写在每条后面：

| 顺序 | 后端 | 说明 |
|---|---|---|
| 1 | 反射 `InputManager.getInstance().injectInputEvent` | Android 17 上 **`getInstance()` 已被移除**，直接 `NoSuchMethodException` |
| 2 | `ServiceManager.getService("input")` + `IInputManager.Stub.asInterface` | **Android 17 实测可用**，当前生效的后端 |
| 3 | `UiAutomation.injectInputEvent` | 类、构造和 `connect()` 都不在公开 SDK，全部走反射 |
| 4 | `Instrumentation.sendPointerSync` | 依赖 `WindowManagerGlobal`，裸 shell 进程里会 NPE |

用户服务进程继承应用的 targetSdk，**隐藏 API 限制是生效的**（`adb shell input` 能用是因为它跑在 shell 命令进程里），
所以 `resolve()` 第一步会调用 `dalvik.system.VMRuntime.setHiddenApiExemptions(["L"])` 解除限制，再挑后端。
当前实际生效的后端会写进连接日志，例如 `Shizuku 输入服务已连接：IInputManager.injectInputEvent deviceId=8`。

## 十、与 Shizuku 版本的兼容性（已核对 v13.6.0）

- **依赖不用升级**：`dev.rikka.shizuku:api|provider|shared|aidl` 在 Maven Central 的最新版本仍是 **13.1.5**（共 12 个版本）。
  `v13.6.0` 是 **Shizuku 应用**的版本，API 协议版本是 `ShizukuApiConstants.SERVER_VERSION = 13`、`SERVER_PATCH_VERSION = 6`。
- **握手**：客户端 13.1.5 走 `attachApplicationV13`，会带 `ATTACH_APPLICATION_API_VERSION`；
  v13.6.0 服务端只把 `apiVersion == -1`（12.2.0 及更早）的客户端当成 pre-13 降级处理，本项目不受影响。
- **绑定参数**：服务端 `UserServiceManager.addUserService` 读取 `USER_SERVICE_ARG_COMPONENT / TAG / DAEMON / VERSION_CODE / PROCESS_NAME / DEBUGGABLE / NO_CREATE / USE_32_BIT`，
  与 13.1.5 `Shizuku.UserServiceArgs` 提供的字段一一对应；本项目只设置 component、tag、daemon。
- **解绑**：`unbindUserService(args, conn, remove=true)` 在客户端直接走 `removeUserService(null, bundle(remove=true))`，
  服务端读 `USER_SERVICE_ARG_REMOVE`（13.1.4 之前的客户端不带该键，服务端默认按 true 处理），行为一致。
- **`processNameSuffix` 必须设置**：13.1.5 客户端的 `UserServiceArgs.forAdd` 会 `requireNonNull`，缺了会在 `bindUserService` 里直接抛
  `NullPointerException: process name suffix must not be null`，表现为「连接失败」。服务端用它拼进程名 `包名:后缀`。
- **服务类加载**：v13.6.0 的 `rikka.shizuku.server.UserService.create` 先 `getConstructor(Context.class)`，失败再退回无参构造；
  `ShizukuInputService` 两个构造都提供，且是 public、继承 `IBinder`，两条路径都能起来。
  `Context` 来自 `createPackageContextAsUser(pkg, CONTEXT_INCLUDE_CODE | CONTEXT_IGNORE_SECURITY)`，
  `applicationContext` 可能为空，所以代码里做了兜底，读不到就退到 `dumpsys`。
- **APK 更新**：v13.6.0 新增 `ApkChangedObservers`，应用升级后服务端会主动移除旧的用户服务记录，不会残留旧 dex 的进程。
- API 方法签名在 master 上与 13.1.5 完全一致：`pingBinder` / `isPreV11` / `checkSelfPermission` / `requestPermission(int)` /
  `addRequestPermissionResultListener` / `addBinderDeadListener` / `bindUserService` / `unbindUserService`。

## 十一、验证清单

- [ ] 单点：注入 DOWN → 若干 MOVE → UP，开发者选项「显示点按操作反馈」能看到落点。
- [ ] 多点：摇杆按住 + 视角拖动 + 点按同时存在 2 秒，三个触点都在。
- [ ] 双指缩放：大地图 pinch 正常，结束后无残留触点。
- [ ] 释放：路线结束 / 停止后 `releaseAllAndWait` 返回 true。
- [ ] 前台判定：切到别的应用再切回原神，地图追踪能正确停止 / 恢复。
- [ ] 断连：杀掉 Shizuku 后点击与路线立即停止并给出提示，不产生乱点。
- [ ] 稳定性：同一条特产路线连跑 10 次，比较完成率与残留触点。
