# BetterGI Pocket

更好的原神（BetterGI）的 Android 口袋版。通过悬浮球在游戏上方提供屏幕识别、自动对话和地图追踪。

## 功能

- **悬浮球**：授权后以气泡形式显示在其他应用之上，可拖动、展开面板
- **屏幕共享**：捕获游戏画面，用于模板识别（Android 14+ 可选择单个应用）
- **自动对话**：识别剧情对话后自动点击选项；可选「快速点击跳过」以点击屏幕下方继续
- **地图追踪**：点击开始，在悬浮窗口中筛选、多选路线或整个目录，可执行对应路线的自动采集功能。**地图追踪期间请勿人工操作游戏**
- **启动原神**：打开已安装的客户端，可选在未检测到游戏时自动启动一次

触控注入只走 **Shizuku**（设备内 shell 权限）：事件从系统输入层注入，和真人手指同一条路径，不读也不改游戏数据。
不需要无障碍权限。实现与验证清单见 [Shizuku 输入通道](docs/Shizuku输入通道.md)。

地图追踪设置支持通过可搜索的下拉多选框配置行走位、生存位短／长战技及水、雷、风、火元素采集的候选角色；可调整优先级、清空和恢复默认，按已选顺序匹配当前队伍。队伍通过角色头像识别，要求单人四人队伍。设置说明、标定范围和验证记录见 [队伍识别与元素采集](docs/队伍识别与元素采集.md)。

支持国服官服、Bilibili 服、国际服、云原神及部分渠道服。

地图追踪当前标定来自 3040×1904 的安卓平板，地面采集已实测。其他分辨率、飞行和攀爬仍需验证；适配方法与已知限制见 [真机调试经验](docs/地图追踪-真机调试经验.md)。挖孔屏及游戏「UI 边界偏移」的适配机制和验证范围见 [多分辨率与 HUD 自动锚定](docs/多分辨率与HUD自动锚定.md)。

## 使用说明

### 两种 arm64 安装包

- **完整版（full）**：支持自动剧情和地图追踪，内置「地方特产」路线。
- **剧情版（story）**：支持自动剧情，以及屏幕共享、悬浮窗、启动游戏等配套功能；不含地图追踪。

从 [Releases](https://github.com/babalae/bettergi-pocket/releases) 下载所需版本的 APK：

| 安装包 | 功能 |
| --- | --- |
| `bettergi-pocket-arm64-story.apk` | 自动剧情 |
| `bettergi-pocket-arm64-full.apk` | 自动剧情 + 地图追踪 |

### 首次使用

1. 安装并打开应用，按提示开启**悬浮窗**权限
2. 安装 [Shizuku](https://shizuku.rikka.app/)，用**无线调试**（Android 11+）或 root 激活
3. 打开本应用的悬浮球面板，找到 **Shizuku 输入** 一行，点右侧「授权」，在 Shizuku 弹窗里允许
4. 状态变成「已连接」后，点开悬浮球，打开**共享屏幕**，在系统弹窗中选择原神画面
5. 按需打开**自动对话**等开关
6. 使用地图追踪时，点击**开始**打开路线与设置悬浮窗口。点目录名称进入，勾选目录会选中全部子目录的路线，也可多选单个文件；选好后点击**执行**，运行期间点击**停止**结束队列。筛选框使用系统输入法，可直接输入中文目录或路线名，也支持拼音、首字母和编号（拼音需要 Android 10+）；设置页可调整小道具间隔、显示坐标。先确认游戏 UI 与当前标定匹配，且路线上的物品尚未采集

地图追踪设置页可切换默认地图匹配方式（模板匹配 / SIFT，初始为模板匹配）。路线未填写匹配方式或值为空时跟随设置，路线指定的方式优先；路线列表会显示实际算法和来源，坐标显示也使用该默认设置。

自动使用小道具支持独立启用开关，使用间隔可通过系统数字键盘输入秒数（如 `0.5`），最多 3 位小数。输入后自动保存，关闭开关会保留间隔。

## 构建与打包

```powershell
# 剧情版：不需要任何地图资源，约 44 MB
./gradlew.bat :app:assembleDebug -PincludePathing=false

# 完整版：必须先同步地图与路线资源（不进 git），约 255 MB
./tools/prepare-ci-pathing-assets.ps1 -RouteDir <bettergi-scripts-list 仓库>\repo\pathing
./gradlew.bat :app:assembleDebug
```

### 环境

- **JDK 17+**（AGP 9 / Gradle 9 的最低要求；系统只有 Java 8 时会直接失败）
- **Android SDK**：`platforms;android-36.1`、`build-tools;36.x`；完整版还要 `ndk;28.2.13676358` 与 `cmake;3.22.1`（版本以 `app/build.gradle.kts` 为准）
- 没有 `local.properties` 时用环境变量 `ANDROID_HOME` 指定 SDK

### 完整版必须先同步资源

`app/src/main/assets/pathing/` 下的地图底图、传送点 `tp.json` 和特产路线**都不进 git**（约 198 MiB，被 `.gitignore` 排除），仓库里只有 `layout.json`。不同步直接打包，APK 能装能编译，但地图追踪会拒绝启动。

两种同步方式：

| 方式 | 命令 | 前提 |
|---|---|---|
| CI 方式（推荐） | `tools/prepare-ci-pathing-assets.ps1 -RouteDir <路径>` | 能访问 NuGet 与 GitHub，不需要本地 BetterGI |
| 本地方式 | `tools/sync-pathing-assets.ps1` | 需要本地 BetterGI 编译输出目录，路径见脚本默认值 |

`RouteDir` 指向 [bettergi-scripts-list 的 release 分支](https://github.com/babalae/bettergi-scripts-list/tree/release/repo/pathing) 克隆后的 `repo/pathing`。脚本会校验 NuGet 包的 SHA-256，并只同步「地方特产」分类。

### 容易踩的坑

- **PowerShell 5.1**：脚本是带 BOM 的 UTF-8。仓库里的 `tools/*.ps1` 已统一加 BOM，**自己新增脚本时也要加**，否则 5.1 会按 ANSI 解析中文注释并报语法错；有 PowerShell 7（`pwsh`）就直接用 7。
- **`prepare-ci-pathing-assets.ps1` 依赖压缩程序集**：5.1 下需要 `Add-Type -AssemblyName System.IO.Compression.FileSystem`（脚本已内置）。
- **Gradle wrapper 的 `networkTimeout=10000`**（`gradle/wrapper/gradle-wrapper.properties`）只有 10 秒，慢网下载发行版会超时。卡在这里时改用本地 Gradle 发行版，或临时调大该值。
- **`assembleRelease` 产物未签名**：`app-release-unsigned.apk` 不能直接安装。本地自用请用 `assembleDebug`（调试证书签名，可直接 `adb install -r`）；正式签名流程见 [构建与发布](docs/构建与发布.md)。
- **两个变体共用输出路径**：`assembleDebug` 与 `assembleRelease` 的产物都在 `app/build/outputs/apk/{debug,release}/`，连续打两个变体时先复制走前一个。
- **同步过资源的工作区不要再整目录重置**：会连同 198 MiB 资源一起删掉，需要重新同步。

## 详细说明

以下截图介绍自动剧情连点，支持大部分分辨率下的原神、云原神。地图追踪的验证范围见上文。

注意：无法小窗使用。

![image\.png](docs/images/image.png)

1. 安装完成后，点击图标后打开，会出现一个悬浮气泡（注意在安装期间请给与悬浮气泡权限）。

2. 启动原神

3. 点击共享屏幕，选择共享整个屏幕（选择共享原神应用也可以）

![image\.png](docs/images/image%205.png)

4. 然后开启自动对话功能

![image\.png](docs/images/image%201.png)

## 常见问题

### 面板里显示「未安装或未启动 Shizuku」

Shizuku 没装，或者服务没在运行。无线调试激活每次开机都要重新做一遍：
开发者选项 → 无线调试 → 使用配对码配对设备，然后在 Shizuku 里输入配对码，再用 `adb` 启动服务。
root 设备可以让 Shizuku 开机自启。

### 显示「未授权」

点这一行右侧的「授权」，在 Shizuku 的弹窗里选择允许。授权一次后只要 Shizuku 服务还在跑就一直有效。

### 清理后台后点击失效

Shizuku 进程被系统杀掉后注入通道会断开。重新激活 Shizuku，再点这一行右侧的「刷新」。

### 通道没连上时会乱点吗

不会。通道不可用时自动点击直接丢弃，地图追踪拒绝启动——宁可不点，也不会乱点。

开发者文档：[构建与发布](docs/构建与发布.md)。
