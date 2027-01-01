# 第三方来源与许可证说明

本文件是仓库级别的第三方来源/许可证摘要，便于维护和发布前审计；它不是法律意见。仓库不包含《Slay the Spire 2》商业游戏本体、用户 payload、完整 Godot/Mono runtime 或签名密钥。

## 项目 LICENSE 建议

建议本仓库**原创代码**采用 **MIT License**（已在 [`LICENSE`](LICENSE) 中添加）。理由：

- 直接参考的 `StS2-Launcher_Mod_Manager` 使用 MIT；Godot Android template 也是 MIT。
- 当前 Gradle/.NET 依赖大多为 MIT、Apache-2.0、BSD 系列等宽松许可证，MIT 与其兼容性较好。
- MIT 不会把本仓库没有权利再授权的内容一并改许可证；第三方源码、模板、二进制 runtime、FMOD、Steam/NexusMods 服务 API、用户游戏文件等仍遵循各自许可证/服务条款。

注意：`SlayTheAmethystModded` 仓库截至本次整理未暴露标准 SPDX 顶层 `LICENSE`，但带有 `NOTICE` / `THIRD_PARTY_LICENSES.md`。`WorkshopAndroidDownloader` 仓库截至本次整理也未检测到标准顶层 `LICENSE`。本仓库中从这些项目改编/参考的 Steam 协议、SteamPipe 与 Workshop 下载实现应继续保留出处说明；公开分发前建议向上游确认可再分发许可或保留单独授权记录。

## 直接引用资源 / 参考代码实现的仓库

| 名称 | URL | 本仓库用途 | 上游许可/注意事项 |
| --- | --- | --- | --- |
| SlayTheAmethystModded | <https://github.com/ModinMobileSTS/SlayTheAmethystModded> | Steam 登录、SteamPipe 下载、Steam Cloud 相关实现与设计参考；`android/steam-protocol/`、`android/steam-content/` 的协议/下载代码从该项目思路与源码改编。默认关闭的鼠标悬浮按钮参考其圆形、拖动、闲置淡出及左右键指示设计；本仓库三态输入逻辑和 Canvas 图标独立实现，未复制该按钮源码或图标资源。 | 顶层许可未检测到标准 SPDX；上游包含 `NOTICE` 与第三方许可证摘要。保留署名，发布前确认改编源码授权。 |
| WorkshopAndroidDownloader | <https://github.com/Apricityx/WorkshopAndroidDownloader> | Android Steam Workshop 浏览、下载、UGC manifest/chunk 下载与已下载条目更新记录流程参考；本仓库新增的 Workshop 页面、`SteamPublishedFileClient` 与 `android/steam-content/.../workshop/` 相关实现参考/裁剪自该项目。 | 顶层许可未检测到标准 SPDX。保留署名，发布前确认改编源码授权。 |
| Android Open Source Project | [Android tombstone.proto](https://android.googlesource.com/platform/system/core/+/refs/heads/main/debuggerd/proto/tombstone.proto) | 对照公开协议字段读取 Android 12+ 原生崩溃栈，不打包系统源码或生成类。 | [AOSP 许可说明](https://source.android.com/docs/setup/about/licenses)。 |
| SteamTracking/Protobufs | [Steam PublishedFile 消息](https://github.com/SteamTracking/Protobufs/blob/master/steam/steammessages_publishedfile.steamclient.proto)、[Authentication 消息](https://github.com/SteamTracking/Protobufs/blob/master/steam/steammessages_auth.steamclient.proto) | 工坊依赖、GetDetails 和扫码登录协议字段参考。 | [The Unlicense](https://github.com/SteamTracking/Protobufs/blob/master/LICENSE)。 |
| SteamKit / steam-session | [SteamKit](https://github.com/SteamRE/SteamKit/tree/master/SteamKit2/SteamKit2/Steam/Authentication)、[steam-session](https://github.com/DoctorMcKay/node-steam-session) | 核对扫码会话轮换、挑战地址和账号标识语义，不引入其运行时或代码。 | [SteamKit 许可](https://github.com/SteamRE/SteamKit/blob/master/LICENSE) / [steam-session 许可](https://github.com/DoctorMcKay/node-steam-session/blob/master/LICENSE)。 |
| 尖塔补给站 / Spire Supply Station（apricityx） | <https://workshop.apricityx.top> | 默认关闭的第三方匿名 Workshop 下载源；原生 HTTP 客户端参考公开下载协议获取 descriptor / CDN token，再复用已有下载器。不打包站点页面、油猴脚本或浏览器扩展。 | API 可公开访问不等于授予站点代码再分发许可或第三方接入授权。正式发布前应与维护者确认调用许可及频率限制；遵守站点用户协议、Steam 条款和 MOD 作者许可，保留署名，不绕过限流或内容下架。 |
| StS2-Launcher_Mod_Manager | <https://github.com/iunius612/StS2-Launcher_Mod_Manager> | Android launcher/runtime、Godot/Mono publish 目录、兼容补丁加载顺序与构建脚本的参考来源；`.env` 可指向本地准备的 runtime/template 产物。 | MIT License。运行时二进制产物不提交到本仓库，随本地配置同步/构建。 |
| sts2-android-compat | <https://github.com/ModinMobileSTS/sts2-android-compat> | `port-mod/` submodule：Android 兼容补丁源码，按游戏版本分支构建 `STS2Mobile.dll` 与 `port_compat.pck`。 | 独立仓库；以其自身许可证/提交历史为准。 |
| godot-debug-menu | <https://github.com/godot-extended-libraries/godot-debug-menu> | `port-mod/overlay/addons/debug_menu/` 打包该 Godot 4.x debug menu add-on，作为设置页可选的游戏内性能 overlay，显示 FPS、帧时间、CPU/GPU frame graph 和硬件/渲染器信息。 | MIT License；保留上游 `LICENSE.md`。 |

原版 Steam 联机：Android ARM64 客户端引导、全局/游戏管道和接口布局参考 [steamclient-android](https://github.com/mvscottdev/steamclient-android)（[MIT](https://github.com/mvscottdev/steamclient-android/blob/main/LICENSE)，通知随 APK 置于 `assets/steamclient-android-LICENSE.txt`）。组件归档格式参考 [GameNative](https://github.com/utkarshdalal/GameNative)，接口核对参考 [Steamworks SDK 接口声明](https://github.com/Facepunch/Facepunch.Steamworks/tree/605054339ad88fd09eeb7e0a82ca0eb78737b334/Generator/steam_sdk) 和 [Valve GameNetworkingSockets](https://github.com/ValveSoftware/GameNetworkingSockets)。未引入其 SDK 头文件、桌面客户端、旧式 P2P 实现或游戏资源。Android Steam 客户端五个库不随 APK 分发，用户可确认从第三方 `downloads.gamenative.app` 下载或从本机导入。它们及游戏所带 Steamworks.NET 不适用本项目 MIT 授权；须遵守 Valve、游戏及相关组件的许可和服务条款。下载地址或哈希不构成再分发授权。

## 直接资源、模板与本地同步产物

| 组件 | 本仓库位置/用途 | 许可证/注意事项 |
| --- | --- | --- |
| Godot Engine Android template | `android/` Gradle template 结构、`GodotApp.java` 等；构建时同步 Godot Android AAR / GodotSharp / Mono publish runtime 到 gitignored 路径。 | MIT。保留 Godot 文件头；完整 runtime 不入库。 |
| 桌面渲染回归 | `tools/android/native/test-*.cpp` 用 [libpng](https://www.libpng.org/pub/png/libpng.html)、[libwebp](https://developers.google.com/speed/webp) 读取本地参考样本，使用 [OpenSSL 3 libcrypto](https://openssl-library.org/) 核对贴图内容。 | libpng License、BSD-3-Clause（另见 WebP 的 PATENTS）、Apache-2.0。仅测试机系统库，不引入 APK 依赖，不提交参考贴图。 |
| 桌面静态文字回归 | `tools/android/native/test-richtext-idle.cpp` 使用 [Cairo](https://www.cairographics.org/) 对照重绘和复用时的像素。 | LGPL-2.1-only 或 MPL-1.1，使用测试机系统库，不随 APK 分发。 |
| PowerVR 变换反馈程序缓存 | `tools/android/native/powervr-cache.patch` 回移 [Godot #111329](https://github.com/godotengine/godot/pull/111329)。 | MIT，Godot 授权随自编 APK 分发。 |
| 性能分支可选原生构建 | `tools/android/native/` 维护对 [Godot 4.5.1](https://github.com/godotengine/godot/tree/4.5.1-stable) 和 [.NET 9.0.7 Mono](https://github.com/dotnet/runtime/tree/v9.0.7) 的补丁，含 HP van Braam 的 [Godot 并发释放修复](https://github.com/godotengine/godot/commit/6409ce6bb646e2c73362771b5e5e172de42a5a59)，链接 [Godot Swappy](https://github.com/godotengine/godot-swappy/releases/tag/from-source-2025-01-31)。 | Godot / Mono：MIT，Swappy：Apache-2.0。自编 APK 的 `assets/native-licenses/` 带对应源码树的授权、第三方声明；不提交完整源码树或库。原有 BCL、模板及插件的许可仍独立适用。 |
| 资源与音频文件读取 | `pck-open.patch` 参考 [Godot #113150](https://github.com/godotengine/godot/pull/113150) 的 PCK 打开失败处理；`fmod-io.patch` 和 `fmod-io.h` 改编自上列 Godot 配套的 [fmod-gdextension 文件回调](https://github.com/utopia-rise/fmod-gdextension/tree/fda1f89a08c0048ed313b333f90b7a7258ce2e61/src/callback)，含[失败打开与空关闭保护](https://github.com/utopia-rise/fmod-gdextension/commit/a3ca50585d8ce44752adb4f05ef9b53de9ed3fde)。 | Godot 与 fmod-gdextension 代码按各自 MIT 授权；FMOD Core/Studio 库许可不变。 |
| Vulkan 描述符池与绘制保护 | `tools/android/native/vulkan-descriptors.patch` 改编自 Godot 4.5 分支的 [空集合保护](https://github.com/godotengine/godot/commit/33d385b0bfbc95526a47d13d6576b0a41ab7d98d)、[池分配恢复](https://github.com/godotengine/godot/commit/f767a389610771d9168db7b42241675f74ce8faf) 与 [不可变采样器计数](https://github.com/godotengine/godot/commit/6c2d9c871139df1d437925df9e720b2e4ab47a37)。失败池隔离与线性池重置保护改编自 yang（[@bigxinyuan222，PR #188](https://github.com/ModinMobileSTS/Sts2MobileLauncher/pull/188/commits/217c0b9d9c9aff29a175c2d98645ebb9a1568607)）。 | MIT，Godot 授权随自编 APK 分发。 |
| Godot.NET.Sdk 4.5.1（仅原生回归） | `port-mod/tests/FramePreparation.Tests` 验证真实 ResourceLoader/节点生命周期；`port-mod/tests/BaseLibExtendedSave.Tests` 验证真实 BaseLib 扩展存档跨进程写入/读回；`port-mod/tests/SpineWarmup.Tests` 验证独立 Spine 预览的真实渲染与生命周期；均配合官方桌面 .NET 引擎，不改变发布 APK 的依赖。 | MIT；<https://github.com/godotengine/godot>。测试引擎下载与生成产物仅保留在 ignored 路径，不提交。 |
| Spine Runtimes / spine-godot 4.2 | `dual` 的实验渲染扩展基于 [spine-godot 与 spine-cpp](https://github.com/EsotericSoftware/spine-runtimes/tree/0cc0803ea7003a51a1939b87262c8bedb4986494) 和 [godot-cpp 4.5](https://github.com/godotengine/godot-cpp/tree/e83fd0904c13356ed1d4c3d09f8bb9132bdc6b77)（MIT）构建；`tools/android/native/spine-skinning.patch`、`spine-pose.patch`、`spine-empty.patch`、`spine-retain.patch`、`spine-balance.patch`、`spine-cpu.patch` 和 `spine-wrapper-lifetime.patch` 改编了其网格提交、蒙皮选择、骨骼与插槽更新及动画绑定生命周期，`port-mod/tests/SpineWarmup.Tests` 使用自建网格与纹理。只提交补丁，不收录上游源码树、游戏素材或库。 | [Spine Runtimes License Agreement](https://esotericsoftware.com/spine-runtimes-license)（2025-04-05，Copyright © 2013–2025 Esoteric Software LLC）不是 MIT。评估以外的集成/分发须符合 Spine Editor License §2，或按 Runtime License 的另一条款由每名产品用户持有 Editor license。双运行时 APK 附带 `assets/native-licenses/Spine-Runtimes.txt` 和 `godot-cpp.txt`；该声明不替代授权。其他模板自带的 Spine 仍需按实际来源审计。 |
| Material Symbols Rounded | `android/res/font/material_symbols_rounded.ttf` 作为离线生成输入；`tools/android/generate-material-symbol-vectors.py` 从字体导出 `android/res/drawable/ic_ms_*.xml` 官方轮廓 vector，Java 侧 `MaterialSymbols` 运行时加载这些 vector 统一启动器 MD3 图标。 | Google Fonts / Material Symbols，Apache-2.0；生成的 vector 资源仍按该来源审计。 |
| FMOD Android engine + Godot plugin | 来自 [Utopia-rise/fmod-gdextension 6.1.0-4.5.0](https://github.com/utopia-rise/fmod-gdextension/releases/tag/6.1.0-4.5.0) 的 `addons.zip`。构建时同步 FMOD 2.03.06 core/Studio、Godot 原生桥和插件 AAR 到 Git 忽略的 `android/libs/`，并校验原生三件套的 SHA-256；见 [FMOD Android 构建输入](doc/build/building-and-packaging.md#44-fmod-android-构建输入)。 | FMOD 自身许可及 Godot 插件上游许可分别适用；本仓库不提交 AAR/原生库，正式分发前仍须确认再分发授权。 |
| 可选 [16 KiB FMOD 桥](doc/build/building-and-packaging.md#fmod-16k) | [fmod-gdextension](https://github.com/utopia-rise/fmod-gdextension/tree/fda1f89a08c0048ed313b333f90b7a7258ce2e61) 与 [godot-cpp](https://github.com/godotengine/godot-cpp/tree/e83fd0904c13356ed1d4c3d09f8bb9132bdc6b77)，编译时仅从 [FMOD 官方集成仓库](https://github.com/fmod/fmod-for-unreal/tree/716995c9b06c664871de311141af8658661ee9b8/FMODStudio/Source/FMODStudio/Public/FMOD) 取 2.03.06 公共头文件，不链接 Unreal。`tools/android/native/fmod-audible.patch` 改编该 Godot 扩展的音乐总线、性能采集和文件回调，保留 Core/Studio 运行库。 | 三个仓库的 MIT 声明随 APK 分发；头文件保留 Firelight Technologies 版权，FMOD 商业运行库许可独立适用。 |
| .NET / Godot Mono runtime 与 crypto native jar | 通过 `.env` / `tools/android/sync-runtime-from-references.sh` 同步到 `android/assets/dotnet_bcl/` 等 gitignored 路径。 | .NET / Godot / 上游组件各自许可证；发布包前审计实际打入 APK 的文件。 |
| 独立 Android x86_64 导入版 | [CoreCLR android-x64 11.0.1](https://www.nuget.org/packages/Microsoft.NETCore.App.Runtime.android-x64/11.0.1)、[Mono android-x64 9.0.7](https://www.nuget.org/packages/Microsoft.NETCore.App.Runtime.Mono.android-x64/9.0.7) 和 [MonoMod x86_64 原生辅助代码](https://github.com/MonoMod/MonoMod/tree/e7306f4986c01e86241603cd0ecd592c57cca6d1/src/MonoMod.Core/Platforms/Architectures/x86_64)，沿用双运行时声明；[FMOD Engine Android SDK](https://www.fmod.com/download) 2.03.06 的 Core/Studio 库由构建者独立提供。 | .NET、MonoMod 为 MIT 及各自第三方声明；FMOD 受其自身许可约束，Spine 仍需上列许可。NASM 仅为宿主构建工具。 |
| CoreCLR 与双运行时 | [Microsoft.NETCore.App.Runtime.android-arm64 11.0.1](https://www.nuget.org/packages/Microsoft.NETCore.App.Runtime.android-arm64/11.0.1)、[MonoMod.Core 1.4.0-prerelease.4 / Utils 25.1.0-prerelease.4](https://github.com/MonoMod/MonoMod/tree/e7306f4986c01e86241603cd0ecd592c57cca6d1)，含适配 Bionic 的 Core 和 NDK 编译的 ARM64 异常桥与缓存辅助代码。`DotnetProxyTrustManager.java` 改编自 dotnet/runtime [9.0.7](https://github.com/dotnet/runtime/tree/v9.0.7/src/native/libs/System.Security.Cryptography.Native.Android) 和 [11.0.1](https://github.com/dotnet/runtime/tree/v11.0.1/src/native/libs/System.Security.Cryptography.Native.Android) 的同名 JNI 桥。 | MIT，运行时与 MonoMod 授权和运行时第三方声明随包放入 `assets/native-licenses/`。缓存刷新源自 LLVM compiler-rt（[Apache-2.0 WITH LLVM-exception](https://github.com/llvm/llvm-project/blob/4f28393db7302dc6c5952fd154fc9e7037330f7c/compiler-rt/LICENSE.TXT)）。所有运行库和下载缓存留在本地。 |
| Android compatibility pack zips | 构建时生成到 `android/assets/compat_packs/*.zip`，APK 打包阶段作为 assets 安装源。 | 生成产物不再由 git 跟踪；从 `port-mod` 分支源码重新构建。 |

实验性 `MONO_MEMORY_STATS_FIX=1` 使用 `tools/android/patch-mono-memory-stats.py` 对现有 Ekyso 定制 ARM64 `libmonosgen-2.0.so` 的总量查询做单指令修改，不提交或另行下载该二进制。实现依据 [.NET 9.0.7 Mono 内存查询源码](https://github.com/dotnet/runtime/blob/v9.0.7/src/mono/mono/utils/memfuncs.c)（MIT）及当前库的只读指令分析；定制库来源为 [Ekyso/StS2-Launcher](https://github.com/Ekyso/StS2-Launcher)。未获得匹配定制库的完整源码/构建配置，不能宣称为源码可复现构建；发布前仍需审计实际二进制及其上游 notices。前后 SHA、实验范围及恢复方式见 [构建说明](doc/build/building-and-packaging.md#41-实验性-mono-内存总量修复默认关闭)。本地一次性指令验证使用 Unicorn 2.1.4（<https://github.com/unicorn-engine/unicorn>，GPL-2.0），仅在 ignored 验证环境使用，不随 APK 或仓库分发；正式修复脚本与安全回归只依赖 Python 标准库。

默认启用的 `tools/android/patch-monomod-corlib.py` 依据 [Ekyso/Harmony 的 MonoMod `Extensions.SetMonoCorlibInternal`](https://github.com/Ekyso/Harmony/blob/main/LocalMonoMod/src/MonoMod.Utils/Extensions.cs)（MIT）及当前已核对的托管 IL / 原生访问检查入口，只移除 staged `MonoMod.Utils.dll` 中旧 Mono 布局的原生写入，保留程序集解析缓存。不提交第三方 DLL，不重建或修改 native Mono，也不新增 APK 依赖；脚本只依赖 Python 标准库，托管回归复用本机现有 Harmony/MonoMod/Cecil。发布前仍须保留这些既有组件的 notices 并审计实际输出，不能将此修复宣称为上游完整源码重建。输入/输出 SHA、配套原生库限制及测试边界见 [构建说明](doc/build/building-and-packaging.md#42-monomod-原生布局安全修复默认启用)。

## 主要 Gradle / JVM 依赖

| 依赖 | 用途 | 上游许可证 |
| --- | --- | --- |
| AndroidX Fragment / RecyclerView / DocumentFile / Core SplashScreen / Security Crypto | Android UI、文件访问、加密 SharedPreferences。 | Apache-2.0 |
| Material Components for Android | Material 3 UI 组件。 | Apache-2.0 |
| [ZXing Core](https://github.com/zxing/zxing/tree/zxing-3.5.3/core) (`com.google.zxing:core:3.5.3`) | 本机编码 Steam 登录二维码，不调用外部制码服务。 | [Apache-2.0](https://github.com/zxing/zxing/blob/zxing-3.5.3/LICENSE)。 |
| [Sora Editor](https://github.com/Rosemoe/sora-editor/tree/0.23.7) (`io.github.rosemoe:editor:0.23.7`) | 仅引入未修改的 Android 编辑器核心，提供行号、文本编辑、缩放、撤销重做、查找替换与增量高亮接口。 | © Rosemoe，LGPL-2.1-or-later。APK 内“文件详情 → Sora Editor”提供[许可全文与源代码入口](android/res/raw/sora_license.txt)。[对应版本源代码](https://repo.maven.apache.org/maven2/io/github/rosemoe/editor/0.23.7/editor-0.23.7-sources.jar)；分发时保留许可、提供对应库源码和用修改版库重新链接应用所需的材料，不限制为调试库修改所作的逆向工程。 |
| [Markwon](https://github.com/noties/Markwon) 4.6.2（core、ext-tables） / [commonmark-java](https://github.com/commonmark/commonmark-java) 0.13.0 | 日志助手的原生 Markdown 文本与表格渲染。 | [Apache-2.0](https://github.com/noties/Markwon/blob/v4.6.2/LICENSE) / [BSD-2-Clause](https://github.com/commonmark/commonmark-java/blob/commonmark-parent-0.13.0/LICENSE.txt) |
| CustomActivityOnCrash (`cat.ereza:customactivityoncrash`) | 崩溃页入口。 | Apache-2.0 |
| OkHttp / Okio / MockWebServer | Steam CM WebSocket、HTTP/CDN 请求、NexusMods 请求，以及不打入 APK 的 Steam CDN 重定向回归测试。 | Apache-2.0 |
| Protocol Buffers / protobuf Gradle plugin | Steam protobuf 消息编解码与生成。 | BSD-3-Clause |
| Kotlin stdlib / coroutines / serialization | Steam 协议与下载子模块。 | Apache-2.0 |
| Kotlin Test / JUnit 4 | Steam 子模块与 `android/test` 的 JVM 回归；不打入发布 APK。 | Apache-2.0 / Eclipse Public License 1.0 |
| Robolectric (`org.robolectric:robolectric:4.15.1`) | 启动器云同步决策、本地快照和 MOD 导入文件安全回归；仅测试使用，不打入 APK。 | MIT；<https://github.com/robolectric/robolectric> |
| Android desugar_jdk_libs | 为 Android 7.x 等旧系统补齐 `java.time` 等 Java 8+ library API；随 APK 构建。 | GPL-2.0 with Classpath Exception |
| JavaSteam (`in.dragonbra:javasteam`) | Steam 账号、CM、RemoteStorage 等协议支持。 | MIT |
| Bouncy Castle (`bcprov-jdk18on`) | JavaSteam 加密及启动器官方兼容包 Ed25519 验签。 | Bouncy Castle License / MIT-style |
| SLF4J NOP | 日志 facade no-op backend。 | MIT |
| XZ for Java | Steam VZip/LZMA chunk 解压。 | Public Domain / 0BSD-style upstream notice |
| zstd Android Prefab (`com.fpliu.ndk.pkg.prefab.android.21:zstd`) | Steam VZstd depot chunk JNI 静态链接 1.5.2。 | [BSD-3-Clause](https://github.com/facebook/zstd/blob/v1.5.2/LICENSE)；APK 附 `assets/native-licenses/zstd.txt`。 |
| MTDataFilesProvider (`com.github.L-JINBIN:MTDataFilesProvider`) | debug/dev/release 文件访问 provider 依赖。 | 上游未检测到标准 license；发布前应单独确认。 |
| libarchive-android `1.1.6` / libarchive | `ArchiveExtractor` 的非 ZIP 本体/MOD 归档读取。 | Android wrapper 以 Apache-2.0 发布；AAR 内置 libarchive 及其压缩组件，分别受 libarchive BSD-2-Clause/组件自带许可与 notices 约束（含 zlib、bzip2、XZ/liblzma、LZ4、zstd、Mbed TLS）；发布前审计实际 AAR 的完整 notices。 |
| Zip4j (`net.lingala.zip4j:zip4j:2.12.0`) | 本地 ZIP 导入、加密检测和 ZipCrypto/AES 解密。 | Apache-2.0；<https://github.com/srikanth-lingala/zip4j> |

## 兼容包构建工具依赖

- [Python `cryptography`](https://github.com/pyca/cryptography)：本机发布脚本签名及 APK 内置官方 Release 的 Ed25519 验签，不打入 APK；[上游提供 Apache-2.0 或 BSD-3-Clause 双许可](https://github.com/pyca/cryptography/blob/main/LICENSE)。

## 可选参考 MOD / 排查仓库

这些仓库仅用于 MOD 兼容性排查或文档参考，不应把其源码/构建产物提交到本仓库：

| 名称 | URL | 用途 | 许可证/注意事项 |
| --- | --- | --- | --- |
| STS2-RitsuLib | <https://github.com/BAKAOLC/STS2-RitsuLib> | 常见前置 MOD 兼容性排查。 | MIT |
| BaseLib-StS2 | <https://github.com/Alchyr/BaseLib-StS2> | 常见前置 MOD 兼容性排查；`port-mod/tests/BaseLibExtendedSave.Tests` 动态加载用户本机提供的 DLL，验证卡牌修改数据的真实 JSON 持久化，不复制其源码或分发其二进制。 | MIT；不新增 APK 内置 BaseLib 依赖。 |
| sts2-quickRestart | <https://github.com/freude916/sts2-quickRestart> | 快速重开 UI/流程兼容性参考。 | 未检测到标准 license；仅作本地参考。 |

## 发布前合规检查

1. 确认 APK 不包含用户游戏 zip、解包后的商业 payload、original/reference DLL、keystore 或账号/token。
2. 验证 `android/assets/compat_packs/*.zip`；发行 APK 应原样内置验签通过的官方 full family，不重打已发布 ZIP。不要把 ZIP 产物加入 git。
3. 对实际打入 APK 的 Godot/.NET/FMOD/native runtime 与 Gradle 依赖导出完整 license/notice 清单。
4. 对 `SlayTheAmethystModded`、`WorkshopAndroidDownloader` 改编代码和无标准 license 的依赖保留授权依据或替换为自研/明确许可实现。
5. README、`doc/` 与本文件需同步记录新增第三方来源。
