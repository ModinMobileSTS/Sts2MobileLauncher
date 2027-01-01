<p align="center">
  <img src="doc/images/icon.png" width="128" alt="App Icon">
</p>

<h1 align="center">Slay the Spire 2 Android 启动器</h1>

<p align="center">
  基于 Godot/Mono 运行时的非官方开源《杀戮尖塔2》移动端兼容层与启动器环境。
</p>

<p align="center">
  <a href="https://github.com/ModinMobileSTS/Sts2MobileLauncher/blob/main/LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License">
  </a>
  <img src="https://img.shields.io/badge/Platform-Android_7.0+-brightgreen.svg" alt="Platform">
  <img src="https://img.shields.io/badge/Godot-4.5_Mono-478CBF.svg" alt="Godot">
</p>

**性能优化与诊断**：支持高刷的设备新建配置默认上限 **120 FPS**（60 Hz 设备默认 60 FPS），「设置 → 系统 → 使用底层优化」默认开启（含 4 个细项）。主菜单和可选路线的地图静置 5 秒后可降至 24 FPS，输入时恢复原上限，不覆盖旧配置。「设置 → 系统」提供默认关闭的独立开关「降低战斗渲染分辨率」及「战斗渲染分辨率比例」（自动分辨率下仅横屏战斗生效，特效、动画速度、竖屏和战斗外分辨率不变）。支持的内核可以换出简中字体的冷数据，不降低文字质量。跨设备排查时，可在「设置 → 系统」开启默认关闭的「性能记录」，复现后关闭并点「查看性能记录」。点选 JSONL 记录即可用内置性能分析器查看帧耗时峰值、慢帧与设备数据，文件菜单仍可导出或分享（[记录说明](doc/build/adb-automation-debugging.md#performance-recording)）。120 Hz 和帧率上限不是实测帧率保证。

在性能分析器的「设备」页可查看整机估算功耗和累计耗能，含屏幕、系统与其他应用。分析器会从记录中推断电流单位（µA 或 mA）和放电正负号，旧记录也可直接打开。读数缺失或不一致时会说明原因。请断开外部供电后录制，对比前先看有效时长与覆盖率。

「设置 → 画面 → 功耗优化」默认开启，升级保留已保存的开关状态。使用配套完整兼容包时，更改在下次启动游戏时生效。这个开关同时减少 CPU 重复计算，简化雾气、光效、粒子和部分屏幕特效；部分背景和原版、MOD 角色的细节可能变软。配套 OpenGL ES 引擎还会复用未变的绘制数据，减少普通卡牌与静态背景的重复合成，并把适合的 Spine 网格交给 GPU 蒙皮。无 MOD 时，连续绘制的普通图片即使倾斜或分成多个图块，也可按原顺序合并提交。动画节奏、帧率上限、刷新率和渲染分辨率不变，可独立选择战斗降分辨率。双运行时版使用修改过的 [Spine Runtime](THIRD_PARTY_LICENSES.md)，评估用途不代表取得分发授权。

配套完整兼容包还会为识别出的水面、火焰、攻击、形态和卡牌特效使用轻量着色器。波纹、冲击闪光和灾厄染色等细节可能与原版不同。主菜单背景清晰时不再绘制模糊层，受伤红边播放结束后停绘。无需同时开启「着色器兼容」。要对照原效果，请关闭「功耗优化」并重新启动游戏。

「功耗优化」也会降低瀑布、流沙、烟雾、战斗爆发、角色、事件和菜单中的粒子密度，部分火星改用较简单的漂移轨迹。卡牌拖尾仍按原时长淡出，金币、治疗量和需要等待完成信号的粒子保留原控制方式。

在支持的无 MOD 游戏中，「功耗优化」还会减少声音监听位置的重复更新及普通音效的参数查询。使用[新版播放桥](doc/build/building-and-packaging.md#fmod-16k)时，有声播放可跳过已确认无增益的均衡段，音频库数据直接写入解码输入缓冲。Android 9 及以上使用内置扬声器且系统媒体音量为零时，还可[减少无声混音](doc/runtime/compat-pack-loading-flow.md#android-音频路由与后台静音)。不改变采样率、缓冲区、声部上限或播放进度。

使用自编引擎的 Android 版会在 PowerVR 设备上自动跳过有问题的 OpenGL ES 粒子程序缓存，避免第二次启动或再次进入战斗时读取旧程序导致闪退。粒子效果保留，无需清数据或手动关缓存。

使用自编引擎的 Android 版除 [Godot 并发释放修复](https://github.com/godotengine/godot/pull/118678) 外，也处理了托管资源交接、[资源包无法打开](https://github.com/godotengine/godot/pull/113150)、恢复游戏窗口和启动时手柄重连的问题。[新版播放桥](doc/build/building-and-packaging.md#fmod-16k) 处理音频读取中断和[音频库缺失](https://github.com/utopia-rise/fmod-gdextension/commit/a3ca50585d8ce44752adb4f05ef9b53de9ed3fde)。这些修复需要更新 APK，单独更新兼容包不生效，无需调整音频设置。

配合新版兼容包，CoreCLR 和自编 Mono 的「战斗代码预热」都会优先准备首回合、当前牌组和新入手的牌，分别学习实战中漏掉的方法，供下次启动使用。启动及单人战斗黑屏可能略长，换取更少的首次出牌停顿；不模拟出牌。见[预热范围和等待上限](doc/runtime/compat-pack-loading-flow.md#performance-preloading)。

若系统资源不足，无法启动全部预热线程，游戏会改用一个线程或停止本次预热，未预热的代码仍会按需编译。这不能排除游戏期间因其他原因耗尽内存的可能。

「底层优化」也会利用奖励列表和转场提前准备卡面，单人卡组选牌按帧准备，保留原版确认、取消与重抽。仅在匹配的游戏版本和卡牌界面启用。

搭配本地兼容包和自编运行时，性能记录可区分托管分配、GC 暂停与延迟释放原生资源。扩大新生代也可能延长单次暂停，建议先做[同机 GC 对照](doc/build/adb-automation-debugging.md#gc-trials)。

[真机自动游玩](doc/build/adb-automation-debugging.md#autoplay)支持整局、首战、商店购买、卡牌奖励和删牌、休息点锻造及指定楼层。使用专用双隔离配置，运行 `python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID --scenario tools/debug/scenarios/card-screens.json` 即可记录两类选牌界面的开关和耗时，收尾保留测试 APK。

[双运行时版](doc/build/building-and-packaging.md#coreclr)默认使用 [CoreCLR 11.0.1](https://www.nuget.org/packages/Microsoft.NETCore.App.Runtime.android-arm64/11.0.1) 和 [MonoMod](https://github.com/MonoMod/MonoMod/tree/e7306f4986c01e86241603cd0ecd592c57cca6d1)。如遇旧版游戏或 MOD 不兼容，在「版本管理 → 启动配置 → 编辑」选择 **Mono 9**，下次启动游戏生效。无需重装、重复导入本体或搬迁存档。两套运行时共用 Godot 引擎，包含配套的 [.NET Android TLS 绑定](https://github.com/dotnet/runtime/tree/v11.0.1/src/native/libs/System.Security.Cryptography.Native.Android)。

## 应用截图


<p align="center">
  <img src="doc/images/screenshot_1.jpg" width="24%" alt="首页仪表盘">
  <img src="doc/images/screenshot_2.jpg" width="24%" alt="Steam 下载">
  <img src="doc/images/screenshot_3.jpg" width="24%" alt="MOD 管理">
  <img src="doc/images/screenshot_4.jpg" width="24%" alt="游戏内画面">
</p>

## 项目简介

本项目是一个实验性的、非官方的《杀戮尖塔2》Android 移植与启动器框架。它**不包含**任何游戏本体文件，而是提供了一个 Android 运行外壳，让玩家能在手机上导入并运行自己合法拥有的 PC 版游戏文件，同时支持 MOD 加载、Steam 创意工坊公开浏览/下载记录（未登录时可匿名浏览公开条目，并默认启用兼容访问路径以绕过部分网络下 Steam Community 直连超时）、本地存档快照、Steam Cloud/WebDAV 云存档同步，以及关于页的启动器更新检查。

启动器跟随 Android 系统语言。台湾、香港、澳门的繁中用户共用一套繁体中文界面，无需手动切换；这不会改变导入游戏的语言。

准备游戏文件时，**启动游戏**按钮会变成进度条。文件校验通过后，波纹从按钮中心展开，随后进入游戏启动画面。关闭系统动画时会直接进入启动画面。

[启动画面](doc/runtime/compat-pack-loading-flow.md#7-godot-启动与-runtime-入口)会显示当前阶段、本次使用的运行时和所选渲染器。计时从进入该画面开始，不是倒计时。

**Steam 创意工坊**：点击作者名查看其作品，按返回键会回到原先浏览、搜索或订阅列表的位置。5 分钟内再次进入相同的公开列表可复用首页，超过 5 分钟但未满一天时先显示有标记的旧列表并刷新。前置 MOD 会核对 Steam 依赖和当前目录内实际安装的文件，检查不完整时可重试。「创意工坊兼容访问」按当前网络的实际响应选择原站或兼容线路，不按系统语言判断。检查更新或下载时，若条目详情请求超时或收到错误页面，可自动换另一条线路重试；关闭兼容访问则只走原站。此设置不切换 MOD 下载源。UGC 分块默认在非计费网络用 6 路、计费网络用 2 路，手动设置优先。[工坊设置说明](doc/modding/mod-and-compat-notes.md)

**已安装的工坊 MOD**：更新时沿用原下载源和分支。需要换源时，在条目详情页或点「已下载」中的状态，选「选择下载源重新下载」，再选 Steam 或已开启的尖塔补给站，无需先卸载。「版本未知」表示暂时无法比较安装版本；「Steam 检查失败」只表示未能查到更新信息，不代表下载失败。

**应用核心架构分为三层：**
1. **Android 启动器外壳 (`android/`)：** 负责游戏数据的导入、Steam 账号登录与本体下载、Steam 创意工坊公开浏览/下载记录（含默认开启的兼容访问路径）、Steam 云存档同步、本地文件/MOD 管理，并在准备就绪后拉起 Godot 游戏进程。
2. **Android 兼容包 (`port-mod/` 子模块)：** 作为底层 Hook（基于 Harmony），在游戏启动的最早期加载，用于拦截并修复 PC 版在 Android 上的各种水土不服（如输入适配、路径重定向、PC 专有 Shader 替换、MOD 加载器桥接等）。
3. **游戏本体 (用户提供)：** 由用户通过导入 PC 版 `SlayTheSpire2.zip` 或在应用内登录 Steam 账号通过 SteamPipe 接口合法下载。

**Steam 本体下载中断后**，打开 **Steam 中心 → 游戏下载**，在原版本下点 **继续下载**。启动器会重新向 Steam 请求授权，校验本地文件，只补下载缺失或损坏的分块。想稍后再下，可点 **停止并保留进度**。

在 **设置 → 存档 → 存档对比与待处理同步** 中，分别点选 Steam Cloud 和 WebDAV，可只读对比三方各档位的当前对局、累计进度和已记录版本。两个服务失败后可分别重试；仅全自动模式下干净退出、尚未开始写入就断网且本地存档未变的上传，可在启动器联网后自动重试一次。Steam 私人存档只走其授权的文件服务器，不走工坊兼容访问线路。**存档时间线** 支持恢复前检查与对比、收藏手动快照和锁定重要快照，已保护的快照不计入滚动上限。

遇到冲突时，先对比手机和云端的进度与时间，点 **冲突详情** 查看文件和完整档位信息。选择保留哪一端后，还需要确认一次，操作会影响当前配置的所有可同步档位。Steam 报告重复上传时，启动器会核对云端副本；无法确认时保留待处理记录，不自动覆盖或重复上传。

已同步的对局在本机结束后，如果同档位的本地历史记录能确认对局结果，普通拉取 Steam Cloud 或 WebDAV 存档时会跳过云端未变的该局存档及其备份，不会删除云端副本。首次同步或云端内容变化时仍按原规则处理；发生冲突时明确选择保留云端，仍可恢复云端副本。

Steam Cloud 与 WebDAV 会分别同步普通存档（`profile1–3/saves`）和 MOD 存档（`modded/profile1–3/saves`），以及各自的 `profile.save` 档位选择文件，不自动合并。PC 即使只装纯 UI／快速重开 MOD，也可能使用 MOD 存档目录。手机不使用 MOD 时，先备份两套存档，再视情况显式使用 **附加设置 → MOD存档转移 → MOD存档 → 普通存档**；此操作会覆盖目标档位，不能转换含 MOD 专属内容的存档。详见[存档路径映射](doc/plan/steam/steam-login-download-cloud-plan.md#102-本地路径映射)。

闪退后请尽快重新打开启动器，**先别再进游戏**，点 **查看日志 → 一键打包最新**。Android 11 及以上会一并打包最近 24 小时内、上次启动游戏之后的最新异常退出报告（如有）。在“崩溃报告”中还可单独查看或分享最近 7 天内最多 5 份报告，包含系统退出原因、设备与启动配置、内存统计和可用的调用栈。Android 12 起可读取原生崩溃栈，系统可能已将其清理。关闭日志可停用收集。报告仅保存在本机，除非主动分享或使用日志助手。

在**查看日志 → 右上角日志助手**配置支持工具调用的 OpenAI 兼容服务，就可以直接问“上次启动游戏崩溃是什么原因？”。助手会从当前及历史日志中查找文件、搜索关键词、按行读取证据，不用选文件或等待日志停止写入。回复以 Markdown 流式显示，可随时停止、追问。问题和查到的片段会发送给所配置的服务；[使用说明](doc/architecture/project-structure.md#31-日志分析模块)。

在**设置 → 系统 → 存储空间管理 → 其他文件**中，`tmp` 是启动器、游戏运行时和模组共用的临时目录。完全退出后再打开启动器或直接启动游戏，会自动清理上次留下的 `MonoMod_DMD_<32 位十六进制数>.dll`。这些是临时补丁程序集，不是 JIT 缓存。本次运行新生成的文件和其他临时文件都会保留。

使用**内置局域网联机新建房间**时，房主可以在游戏内将人数上限设为 **2–7 人（含房主）**。原版大厅协议无法传输 8 人名单，超过 7 人的旧设置按 7 人生效，加入者不用改设置。每日挑战和关闭自定义上限后新建的房间仍限 4 人。此设置不控制 Steam 或外部大厅 MOD。

5–7 人仍属实验功能。full 兼容包会按实际数量动态创建宝箱遗物槽和休息点角色槽，并为第五位玩家提供安全默认焦点、分散宝箱奖励和剪刀石头布手势。这修复了五人宝箱在剪刀石头布后卡住的问题，但其他原版界面仍可能存在四人假设。
在 Android 上，full 兼容包会补回 PC 本体场景中缺失的联机表情按钮。进入多人大厅后（包括角色选择/准备界面和显示中的等待面板），游戏正式开始前也会保留该按钮；按住右下角悬浮按钮并拖动选择原版表情轮盘的一项，松手后通过本体已有的反应同步器发送。轮盘按 viewport 坐标精确居中到按钮，并在响应式 Canvas/UI 尺寸变化后为每个选项保持稳定的未选中基准；被指向的选项仍保留原版向外强调动画，但转完一圈不再让整组项目向右下漂移。松手发送前还会把 viewport 中心逆变换到反应容器的 control 坐标，再交给原版本地动画和网络归一化路径，缩放 Canvas 下也能在正确位置看到发出的表情。“附加设置 → 系统 → 显示联机表情按钮”可实时控制显示，默认开启。

游戏内快捷面板、鼠标左右键和键盘的悬浮按钮拖离原位后仍会完整显示。松手时快捷面板入口自动贴边，键鼠按钮记住放下的位置。

在**设置 → 操作 → 使用内置全键盘**中开启后，可以一指按住 Ctrl、Alt、Shift 或 Win，另一指点按目标键。单点修饰键只对下一键生效；长按到键帽变深色即可松手，连续使用。例如锁定 Alt 后依次点 `1` 到 `5`，就能向游戏或 MOD 发送 `Alt+1` 到 `Alt+5`。再点一次 Alt 解锁。切换键盘、收起面板或离开游戏也会解除锁定。

使用 full 兼容包时，主菜单的选项超出屏幕就能在按钮上单指上下滑动，轻点仍是选择。无需安装 MOD；如果 RitsuLib 等 MOD 已提供滚动菜单，则沿用它的布局和滚动效果。

使用新版完整兼容包时，默认自动模式下可按游戏原有的手柄键位出牌、选择卡牌奖励，无需再点屏幕确认。手指点牌仍按已保存的预览和二次确认设置操作。

启动器 `v0.1.16-fix` 配合完整兼容包 `v0.8.4`，修复部分手柄的 LT / RT（L2 / R2）松开后仍被当作按住的问题，也支持只上报按键的手柄。自动模式和外设操作模式都沿用游戏键位，默认松开 LT 查看抽牌堆，松开 RT 查看弃牌堆。

如果只想解决 RitsuLib 0.6.27 抽牌、出牌卡顿，`v0.1.16` 用户也可以在「版本 → 兼容包 → 在线更新」安装 [v0.8.3](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.3) 或更新版本，保持「设置 → 系统 → 使用底层优化」开启并重启游戏，无需降级 MOD。

游戏内一次 Android 返回手势或按键只会取消或暂停一次，连续两次返回仍分别生效。实体键盘 Esc 的按下、松开和自定义键位不变。

**设置 → 操作 → 外设操作（PC 模式）** 默认关闭。开启后，下次启动就使用原版键鼠和手柄交互，不需要先动鼠标，触屏也不会切回触控模式。暂停触摸预览、额外确认、移动端手牌和提示调整、悬浮表情按钮及菜单手指拖动。内置键盘、悬浮键鼠和键盘自动弹出也暂停，仍可手动打开系统键盘。关闭后重启即可恢复原有触控偏好与自动切换。游戏内效果需 v0.8.2 或更新的完整兼容包，旧版和离线包不支持。

兼容包还会用游戏自带本地化字体补齐 Godot 独立下拉弹窗（包括 `OptionButton` 的选项与分隔行）；部分三星 ROM 不会替这些弹窗可靠选择中文字体。此修复保留原字体与已有 fallback，也不额外打包游戏字体。

---

## 法律声明

- **非官方作品：** 本项目为玩家社区开源的技术研究工程，不隶属于 Mega Crit、Slay the Spire 2 或 Godot 引擎官方，也不能代表其任何立场。
- **不提供游戏资产：** 本仓库**绝对不包含**、也不分发任何受版权保护的商业游戏资源（包含但不限于音频、图像、PCK文件、DLL核心逻辑等）。
- **合法使用：** 请遵守相关软件许可、平台规则和当地法律。您必须**合法拥有**《Slay the Spire 2》的 PC 副本，才能使用此工具在您自己的设备上运行游戏。
- **禁止分发侵权 APK：** 请勿将打包了商业游戏资产的直装版 APK 用于公开发布或商业牟利。

---

## 鸣谢与参考项目

本项目的诞生离不开开源社区的探索，特别感谢以下项目的启发与代码参考：

- **[ZXing Core](https://github.com/zxing/zxing/tree/zxing-3.5.3/core)**
  用于在本机生成 Steam 登录二维码。认证流程参考 [SteamTracking](https://github.com/SteamTracking/Protobufs)、[SteamKit](https://github.com/SteamRE/SteamKit) 和 [steam-session](https://github.com/DoctorMcKay/node-steam-session)。
- **[StS2-Launcher_Mod_Manager](https://github.com/iunius612/StS2-Launcher_Mod_Manager)**
  提供了底层的 Godot/Mono 运行时剥离思路、Android 兼容补丁加载顺序以及部分构建脚本的设计参考。
- **[SlayTheAmethystModded](https://github.com/ModinMobileSTS/SlayTheAmethystModded)**
  STS1 的非官方移动端启动器。本作的 `steam-protocol` (Steam 协议)、`steam-content` (SteamPipe 游戏下载) 以及 Steam Cloud 云存档的逆向接入方案与源码主要移植/改编自该项目。
- **[WorkshopAndroidDownloader](https://github.com/Apricityx/WorkshopAndroidDownloader)**
  Android Steam 创意工坊下载器参考项目，用于本启动器的工坊浏览、下载和更新记录流程。
- **[SteamTracking/Protobufs](https://github.com/SteamTracking/Protobufs)**（The Unlicense）：核对 Steam 工坊条目依赖数量和子项 ID 的协议字段。
- **[STS2-RitsuLib](https://github.com/BAKAOLC/STS2-RitsuLib) / [BaseLib-StS2](https://github.com/Alchyr/BaseLib-StS2)**
  作为 Android 端 MOD 兼容性排查的重要测试基准参考库。
- **[Google Material Symbols](https://fonts.google.com/icons)**
  提供启动器 UI 使用的官方 Rounded 图标轮廓，并由 bundled 字体离线生成 Android vector drawable。
- **[Android desugar_jdk_libs](https://github.com/google/desugar_jdk_libs)**
  为 Android 7.x 设备提供包括 `java.time` 在内的 Java 8+ library API 兼容实现。

*(详细的第三方开源协议，包括不会打入 APK 的 Kotlin Test/JUnit、[Robolectric](https://github.com/robolectric/robolectric)（启动器数据安全回归）、[Cairo](https://www.cairographics.org/)（桌面文字像素对照）与 OkHttp MockWebServer 测试依赖，见 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md))*

---

## 核心安全说明

为了您的设备与账号安全，使用及编译本应用时请务必注意：

1. **ADB 与 Debuggable 风险：**
   当前默认的 release 构建选项中**保留了 `debuggable=true`**（为了便于发生崩溃时抓取日志排查）。这意味着任何连接到您的手机并获得 `ADB` 权限的电脑或恶意软件，都能提取此应用的数据（包含加密保存的 Steam 凭据）。**请绝对不要将手机的 ADB 调试权限授予不可信的电脑或第三方应用市场。**
2. **Steam 账号安全：**
   - 本应用**绝不会**将您的 Steam 账号密码上传至任何第三方服务器。密码和本次登录输入的 Steam Guard 动态码只在内存中使用，不写入磁盘、Android service Intent 或日志。
   - 首页「登录 Steam」提供**账号密码登录**（填账号名，不是昵称）和**扫码登录**（用另一台设备上的 Steam 手机令牌扫码）。请勿分享二维码，设备或地点不符时不要批准。收不到推送时，可改用 Steam 提供的其他验证方式，倒计时不会重置。
   - 待确认的登录请求（扫码时含当前二维码信息）仅在本机临时加密保存，默认 4 分钟有效。提交后若响应丢失，启动器不会自动重复提交密码或动态码。从下载页登录后，核对原选择再点「继续下载」。
   - 已保存账号不代表网络畅通。Steam 中心和创意工坊里的「验证令牌」都会联网检查，断网不会退出账号。反馈问题可使用「复制登录诊断」，不要发送账号、验证码或登录二维码截图。
   - `Refresh Token` 通过 Android 的 `EncryptedSharedPreferences` 加密保存在本地。
   - 手机 App 确认出现后会立即开始轮询。您可以正常切到 Steam App 批准后再返回，不需要把启动器挂小窗或分屏；认证前台服务会尽量保持事务并在 Steam CM 断线后恢复，取消或过期则清理待处理事务。
   - **强烈建议：** 只使用从可信源码自行编译或可信渠道获取的 APK 登录 Steam。
3. **恶意 MOD 风险：**
   《杀戮尖塔2》的 MOD 本质上是任意执行的 C# 代码。**恶意 MOD 可以绕过沙盒直接读取您手机上的本地文件（包括存有 Steam Token 的配置）**。在尝试安装来源不明的未知 MOD 之前，**请务必在设置中退出 Steam 登录**，以防账号被盗。

---

## 如何构建本项目 (APK打包)

> **提示:** 完整的环境配置与参数说明请查阅 [`doc/build/building-and-packaging.md`](doc/build/building-and-packaging.md)。

### 1. 环境准备
- **操作系统:** Linux / macOS / WSL (Windows)
- **工具链:** 
  - JDK 17+
  - Android SDK (API 35) & NDK
  - .NET SDK (用于编译 C# 兼容插件)
  - Python 3

### 2. 获取源码
因为包含了兼容包子模块，克隆时请带上 `--recursive` 参数：
```bash
git clone --recursive https://github.com/ModinMobileSTS/Sts2MobileLauncher.git
cd Sts2MobileLauncher
```

### 3. 配置本地环境
复制环境变量模板，并根据你的本机实际路径修改 `.env` 文件：
```bash
cp .env.example .env
cp local.properties.example local.properties
```
> **注意：** `.env` 文件中必须配置好 `JAVA_HOME`、`ANDROID_HOME`、`DOTNET_BIN`，以及用于编译兼容包的原版 PC DLL 引用路径 (`STS2_ORIGINAL_*_REFERENCE_DIR`)。

### 4. 同步运行时与依赖
准备好本地参考输入后，运行以下脚本，将运行时产物同步到 Git 忽略的目录：
```bash
tools/android/sync-runtime-from-references.sh
```
脚本锁定的 FMOD 2.03.06 Android 原生库及 `fmod-release.aar` 来自 Utopia-rise 的 [6.1.0-4.5.0 预编译插件包](https://github.com/utopia-rise/fmod-gdextension/releases/download/6.1.0-4.5.0/addons.zip)。debug/release 输入路径、SHA-256 和 APK 不能替代参考输入的原因见 [FMOD Android 构建输入](doc/build/building-and-packaging.md#44-fmod-android-构建输入)。

构建 **16 KiB** 版需[重编 ARM64 播放桥](doc/build/building-and-packaging.md#fmod-16k)，使用固定版 Godot 扩展、godot-cpp 与 [FMOD 官方 2.03.06 C/C++ 头文件](https://github.com/fmod/fmod-for-unreal/tree/716995c9b06c664871de311141af8658661ee9b8/FMODStudio/Source/FMODStudio/Public/FMOD)，保留两个原版 FMOD 引擎库。准备好后，未显式选择库目录的双运行时构建优先使用新版桥。原上游桥仍需 4 KiB 兼容模式。两种构建的 Workshop 均静态链接 zstd。

### 5. 编译兼容包 (Compat Packs)
将 full compatibility family 包和通用 offline bootstrap 一并构建并放入 Assets：
```bash
tools/android/stage-bundled-compat-artifacts.sh
```
启动器 `v0.1.16-fix` 默认验签并原样内置[官方兼容包 v0.8.4](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.4)（revision 804，支持 CoreCLR 和 Mono），另行构建最低优先级的通用离线兜底包。离线包的 wildcard 只代表允许尽力尝试，不是任意未来版本的兼容保证；probe v2 只接管已理解的运行时 API 形状，在真实 ModelDb 初始化成功后才标记通过，并避免已知失败的相同 pack/version/payload SHA 组合再次自动选中。可单独运行 `offline-bootstrap/tools/test-offline-contract.sh`，验证合成 API 变更和本机已配置的所有原版引用。

完整包保留全部 12 个兼容目标，包括正式版 **v0.111.1** 和 Steam `public-beta` **v0.115.0**（build `27301894`）。测试未发布的兼容层改动时才使用 `COMPAT_PACK_BUILD_MODE=matrix`，详见[构建与发布流程](doc/build/building-and-packaging.md#6-构建内置兼容包)。

当前启动配置没有可用兼容包时，点击启动不再只显示错误，而会打开推荐 Bottom Sheet：先推荐与当前本体匹配的内置或已安装 full target；只有没有 full target 命中时，才提供通用离线兜底。用户点“使用推荐并继续”后才会修改当前启动配置，也可以直接从面板进入兼容包管理。

只构建 full family 包可运行 `tools/android/stage-bundled-compat-packs.sh`。legacy 分版本分支包仍可用于诊断：
```bash
COMPAT_PACK_BUILD_MODE=legacy tools/android/stage-bundled-compat-packs.sh
```

### 6. 构建导入版 APK

普通构建、网盘内测和直装版仍仅限 **ARM64**。GitHub 正式发布时可额外提供[独立的实验性 x86_64 导入版](doc/build/building-and-packaging.md#x86-64)，不支持原版 Steam 联机，保留启动器 Steam 下载、云存档和 LAN。构建需要合法取得的 FMOD Engine Android 2.03.06 SDK 和配套的 [Android x64 运行库](THIRD_PARTY_LICENSES.md)。
执行构建脚本。这将会输出一个**不包含**游戏本体的 “导入版 APK”（推荐的合规分发方式）：
```bash
tools/package/build_importer_apk.sh
```
构建成功后，APK 将输出至 `dist/sts2-re-importer.apk`。

正常 APK 内置 Android 高刷新兼容路径：应用会声明游戏分类以便 OEM 游戏/GPU
调度识别 `GodotApp`，但只在游戏处于前台、获得焦点且渲染 `Surface`
有效时请求当前屏幕的最高兼容刷新率。请求按 Activity 生命周期合并，
游戏暂停或 `Surface` 销毁后会取消未完成工作；Android 12+ 对每个有效
Surface epoch 只发出一次 `Surface.setFrameRate(..., CHANGE_FRAME_RATE_ALWAYS)`，
若 Android 提供对应高刷 mode 则设置精确 `Window` display mode；若只提供
alternative refresh rate，则清空精确 mode ID 并只请求目标刷新率。随后做有界延迟验证；不使用
`SurfaceControl`。
可在“附加设置 → 系统”的预加载下方关闭高刷新请求；同一分区也提供
默认关闭的性能面板。使用更新后的完整兼容包时，完整面板会分别显示实际渲染目标
（`Render`，含战斗降分辨率）和窗口大小（`Window`），切换分辨率无需重启面板。

“附加设置 → 系统 → 预加载详细管理”新增默认关闭的实验性“原生渲染副本预热”，需使用更新后的完整兼容包。它从静态 VFX 场景和当前战斗提取纯原生绘制替身，原版源节点不进树、不执行 `_Ready()`，但离树实例化仍可能执行构造器。新路径只依赖预加载总开关；旧预热选项保留，可手动全部关闭以单独比较。它不预热音频或托管代码 JIT，不承诺覆盖全部 shader 或消除卡顿。详见[预热边界和诊断](doc/runtime/compat-pack-loading-flow.md)。

使用 Vulkan 时，新版自编引擎遇到描述符池碎片化（`-12`）或池容量不足会自动换池，不用手动切换渲染器。普通池成功释放描述符集合后才会重试，线性池则要等到整池重置成功（[感谢 @bigxinyuan222](https://github.com/ModinMobileSTS/Sts2MobileLauncher/pull/188)）。设备显存不足、设备丢失等错误不会重试。

全屏渲染分辨率会由 full compat 在游戏启动时应用，也可以在游戏内 Android
设置页即时切换。根 Window 始终保留 Godot `CanvasItems` 逻辑缩放，只改变
renderer 侧渲染目标，因此卡牌、控件、触控坐标和其他内容的相对布局保持不变。
实际目标会跟随当前 CanvasItems 画面比例，例如 `2400×1080` attachment 选择
`1280×720` 时实际使用 `1600×720`。该路径不改变 Android Surface 尺寸，也不
重新触发高刷请求；画面比例、UI 缩放、全局缩放和字体缩放继续各自独立生效。

“附加设置 → 画面 → 画面细项 → 旋转模式”新增可选的**竖屏（需配合竖屏 MOD）**。
默认仍为“跟随系统”的横屏模式，不会自动开启竖屏；请先自行安装并启用兼容的竖屏 UI
MOD，启动器不内置竖屏界面。配合更新后的 full compat，竖屏逻辑画布以 1080 为宽度，
高度跟随实际竖屏画面比例。原先的横屏比例和 UI 缩放选择保留，但竖屏期间不覆盖该画布；
游戏缩放与字体缩放仍独立生效。切回横屏后恢复保存的比例/UI 缩放，渲染分辨率仍是独立设置。


---

## 更多文档

如果您想参与开发、了解兼容包的运作原理或更深入的架构设计，请查阅 `doc/` 目录：

- [项目结构与版本模型](doc/architecture/project-structure.md)
- [构建与打包详细指南](doc/build/building-and-packaging.md)
- [运行时加载与兼容包生命周期](doc/runtime/compat-pack-loading-flow.md)
- [MOD 兼容补丁开发注意事项](doc/modding/mod-and-compat-notes.md)
