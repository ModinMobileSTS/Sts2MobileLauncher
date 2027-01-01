# 构建环境、Runtime 二进制修补、产物红线与验证清单

本文件面向修改 Gradle/打包脚本、运行时二进制同步/修补、APK 签名、Git 忽略/产物生成或执行回归/ADB 验收的代理与维护者。完整配置说明见 [`doc/build/local-configuration.md`](../build/local-configuration.md)、[`doc/build/building-and-packaging.md`](../build/building-and-packaging.md) 与 [`doc/build/adb-automation-debugging.md`](../build/adb-automation-debugging.md)。

## 1. Android / Gradle 基线配置

来自 `android/config.gradle` 与 `android/gradle.properties`：

- AGP `8.6.1` / Gradle wrapper `8.13` / Kotlin `2.1.20` / Java `17`
- compileSdk & targetSdk `35` / minSdk `24` / buildTools `35.0.0` / NDK `28.1.13356709` / CMake `3.22.1`（`libworkshop_zstd.so`、`libsts2_steam.so`、`libsts2_frame_trace.so` JNI）
- DEX 打包：`useLegacyPackaging = true`（APK 内压缩）。release 开启 R8 与资源裁剪，`android/runtime.pro` 保留 Godot、FMOD、托管桥、TLS、归档和 JavaSteam 反射入口；改动需检查签名验证、运行时切换、Steam 登录/云、MOD 和 JNI 回调。
- Steam 子模块：`android/steam-protocol`、`android/steam-content`（JavaSteam `1.6.0`、OkHttp `5.3.2`、protobuf `4.31.1`、AndroidX Security Crypto、Android Prefab zstd、XZ）
- flavor `mono` / 默认 build type `release`（`assembleMonoRelease`）/ ABI `arm64-v8a`
- `applicationId`：`com.megacrit.sts2re` / `versionName`：`v0.1.16-fix` / `versionCode`：`119`
- **注意**：`release` build type 当前保留 `debuggable true`（便于 `run-as` 验证）；容器系统自带 Java 可能只是 JRE，务必走 `tools/android/gradle-with-s2-env.sh <task>`（或先 `source tools/android/env-from-s2.sh`）。实际打包推荐走 `tools/package/*.sh`，不要裸跑 Gradle。
- **外部参考仓库**：用 `tools/deps/prepare-external-projects.sh` 按 `tools/deps/external-github-projects.json` 准备可公开 clone 的仓库（`SlayTheAmethystModded`、`WorkshopAndroidDownloader`、`StS2-Launcher_Mod_Manager` 等），不下载商业/私有输入。

## 2. APK 签名方案与证书连续性

- release signing config 显式启用 **v1/v2/v3、关闭 v4**，只交付 APK，不生成或依赖 `.idsig`。签名参数由 `.env` 的 `RELEASE_KEYSTORE_*` 或 `local.properties` 的 `android.release_keystore_*` 提供（示例 `${HOME}/.android/debug.keystore`）；本地可选 `.env` 另有 `STS2_PAYLOAD_ZIP`、`STS2_EXTERNAL_PROJECTS_ROOT`。
- `build_importer_apk.sh` / `build_direct_apk.sh` 在复制稳定产物前调用 `tools/package/VerifyApkSignatures.java` + Build Tools 35.0.0 apksig 校验三种方案；已有稳定 APK 时先验旧包并核对同一签名证书（旧包可仅 v2），失败不覆盖稳定产物；复制后清理旧 `.idsig`。
- **更新身份红线**：更新必须沿用原 keystore 的同一私钥/证书（含曾用 debug key 发布的版本），禁止为补方案直接换 key 或重建 `debug.keystore`（同 alias/password 不代表同证书）。
- 回归：`python3 tools/package/test_apk_signatures.py -v`（加载本地环境后运行，详见 `doc/build/building-and-packaging.md` §3.1）。

## 3. 运行时二进制同步与定点修补

使用 `tools/android/sync-runtime-from-references.sh` 同步 `android/assets/dotnet_bcl/`、`android/libs/`、`android/gradle/wrapper/gradle-wrapper.jar`（严禁手写维护或提交）：

- `HarmonyForwarders` 在双运行时计算身份前，只向已锁定的 `0Harmony` 副本添加指向公共 MonoMod / Cecil 类型的转发，必须沿用原有 AssemblyRef，不替换 Android 后端、不改写 MOD。更新依赖要用 `tools/android/tests/HarmonyForwarders.Tests` 核对两个运行时视图和合并版 TypeRef，并运行 `CompatPackBundledDowngradeProtectionTest` 覆盖同版本安装。

1. **FMOD 2.03.06 同步与 Java Shim**：同步 Godot template AAR/libs、`.NET/Godot` BCL、crypto native jar 与 2.03.06 FMOD core/Studio/Godot bridge（从 AAR 旁 `arm64/` 或 `STS2_FMOD_ANDROID_LIBS_DIR`/`runtime.fmod_android_libs_dir` 读取，按 SHA 拒绝 2.02 或混搭）。Java shim 同时提供 `getDevices` 与 `getAudioDevices`，替换全部 `FMOD*.class` 并写回后校验 `libs/fmod.jar`；jar 或任一 class 缺失必须 fail closed。
   - [16 KiB 构建](../build/building-and-packaging.md#fmod-16k) 仅替换固定 SHA 的 release 桥，不接受本地任意摘要。只有原版桥及其已知 strip 结果可例外且必须提示；打包前后桥须对应。两种 APK 复制前用 `tools/android/native/verify-libs.py` 检查 ARM64 LOAD/RELRO、JNI 与桥入口、动态依赖和 ZIP 对齐。禁止独立 `libzstd.so` 或残留 NEEDED。严格验收不传 `--allow-upstream-bridge`，另测两种页大小的启动、音频与 Steam 本体/创意工坊 VZstd。
   - `build-fmod.sh` 在固定提交上依次应用 `fmod-audible.patch`、`fmod-io.patch`。`dual` 优先 `local-inputs/fmod-16k/playback-io/arm64`，显式目录优先、不覆盖旧版。只有原版 Bank 可直读，短读/失败清游标。排队/出队/取消/停止共用锁，读和 `done` 不能持锁。每个已接收请求仅完成一次，取消等待在途完成；回调后禁止再读请求。用 2.03.06 公共头跑 `test-fmod-io.cpp`（`-std=c++17 -pthread`，包括失败打开和空关闭），同版 Linux Core 跑 `test-fmod-audible.cpp` 核对字节、游标与采样；保留旧桥和 APK 严格校验。
2. **Godot 输入池修补（默认启用）**：对 staged debug/release Godot 4.5.1 AAR 运行 `tools/android/patch-godot-input-pool.py`，包装 `GodotInputHandler` 在分配 `InputEventRunnable` 前过滤 `ACTION_BUTTON_PRESS/RELEASE` 及未处理 mouse action（不修改参考 AAR）。回归：`tools/android/test-godot-input-pool.sh`。
   - 手柄沿用 Godot 分配的设备 ID 和原始轴事件池。按设备实际的非帽轴列表识别 LT/RT，优先 `LTRIGGER/RTRIGGER`，其次 `BRAKE/GAS`，同侧无轴才转换 L2/R2。不能把按钮 15 一律当 LT（与 Share 共用），不能用右摇杆猜测。仅开放已核对的两个设备表和虚调用轴入口给同包包装类，未知 ABI 拒绝。回归：`GodotInputSourceHostTest` 与兼容层 `FramePreparation.Tests -- --triggers-only`。
   - `GodotInputHandler` 仅在手柄接入时按启动快照匹配描述符，移除即清 Android 设备 ID。交换 A/B 和 X/Y 只转换原手柄派发的键码参数，按下和松开必须成对；不改原始事件、不二次注入、不按机型猜布局。回归：`GodotInputSourceHostTest`（双手柄、插拔复用 ID、长按、键鼠和扳机）。
3. **MonoMod 原生布局修补（默认启用）**：调用 `tools/android/patch-monomod-corlib.py`，只更换已锁定 SHA 的 `MonoMod.Utils.dll` 中 `SetMonoCorlibInternal` 方法体（保留 runtime/null gate 与 `ReflectionHelper.AssemblyCache` 语义，删旧私有字段探查与错位 `+0x7b` 写入——ARM64 Mono 9 的 `+0x7b` 是 `ignores_access_checks_assembly_names` 而非 `corlib_internal`）。构建核对 debug/release 原生库 SHA（只接受锁定原库或下述内存总量实验副本，未知组合 fail closed），参考输入不可变，程序集 identity/MVID 不变，诊断以 SHA 为准。回归：`tools/android/test-monomod-corlib.py`、`tools/android/tests/MonoModCorlib.Tests`、`CompatLaunchReadinessTest`。
4. **实验性 Mono 内存总量修补（默认 `0` 关闭）**：由 `MONO_MEMORY_STATS_FIX` / `runtime.mono_memory_stats_fix` 控制；显式置 `1` 时 `tools/android/patch-mono-memory-stats.py` 只接受锁定 SHA 的 Ekyso ARM64 9.0.7.0 原库及其修复副本，把 `0x1f2444` 从 `_SC_AVPHYS_PAGES` 改为 `_SC_PHYS_PAGES`（只改 `android/libs/{debug,release}/arm64-v8a/` staged 副本，不改参考输入，支持 `--restore`；ELF build ID 不变，以 SHA 为准）。交付实验包同时保留同签名回滚 APK。回归：`python3 tools/android/test-mono-memory-stats.py /path/to/original/libmonosgen-2.0.so`。
5. **可选源码构建 Godot/Mono（`STS2_NATIVE_MODE=template|godot|full`，默认 `template`）与 `PatchGodotSwap.java`**：
   - `PatchGodotSwap.java` 只增强 staged AAR，核对 debug/release 的 `GLThread`/`VkRenderer` 摘要及调用点；普通 `template` 也支持性能记录采集，但不得注入仅自编引擎支持的 JNI 限帧回调。GLES 只统计成功 swap，Vulkan 统计 step，均非实际呈现或 GPU 完成时间。
   - 仅 `STS2_NATIVE_MODE=godot/full` 显式替换 release ARM64 工件，`template` 为默认和同签名回滚路径；不得与 `MONO_MEMORY_STATS_FIX=1` 混用。必须先过引用库、输入补丁、MonoMod 校验再按整组 SHA 导入自编包，只提交构建脚本/补丁/说明，不提交仓库外源码/产物。
   - 文件映射要求 `GameLaunchPreparationManager` publish DLL 时同目录写临时文件再原子 `rename`，**禁止**截断活动映射。
   - 自编 Godot 着色器词法/重载表保持区分大小写、原顺序与 `dus_` 还原，不跨材质保留失引用着色器；信号查询只遍历指定槽且返回独立可变字典；GLES 2D 属性缓存单块 ≤16 KiB、总上限 256 KiB，仅整段重写可换存储、完整更新后才按字节跳过。自编 `mono_sts2_collect_step_v1` 仅用于成功资源加载原本的完整回收，起止持 SGen 锁、按序号拒迟到轮询、忙/无入口回退同步回收，不得全局替换 `GC.Collect()`。自编 GLES 仅对成功交接的普通帧把剩余限帧等待移到 swap 后（`debug.sts2.pre_swap=1` 对照）。回归：`CompatLaunchReadinessTest`、`AndroidRuntimeEnvironmentTest`、`PerformanceRecordingSettingsTest`。

   - `apply-series.sh` 只接受原版树或与补丁序列前缀精确一致的源码；新补丁同时进入构建与 staging 配方。`frame-stages.patch` / `vm-trace.patch` 在首次加载时解析进程内录制接口，不在 GC 暂停区查找符号。`uid.patch` 仅给同 UID 同路径的已验证回退消重，不修改用户 PCK。
   - `pck-directory.patch` 仅缓冲普通独立 Android 文件的未加密、非稀疏目录，V2 截至数据起点，V3 截至文件末尾，上限 8 MiB；跨 2 GiB 偏移不截断。短读续同一游标，读错或条目越界须在发布路径前失败。`startup-timing.patch` 使用启动凭据绑定的日志，原生初始化、主包挂载、项目配置、渲染线程第二阶段均记录 begin 和单调耗时。跑 `test-pck-directory.cpp`、`test-pck-read-batch.cpp`；真机核对 `pck_mount` / `project_config` 是 `godot_setup` 子段，不可相加，另测关日志、冷启动和 MOD 覆盖。
   - 所有自编 Godot 模式都要带 `refcount-unreference.patch`（[上游 #118678](https://github.com/godotengine/godot/pull/118678)），不依赖 FMOD 直读、优化开关或托管运行时。保留引用降至 1 和 0 的回调及其否决语义。重编后用 `bash tools/android/native/test-refcount-unreference.sh "$STS2_NATIVE_ROOT" SERIAL` 在 ARM64 真机验证：倒数第二个释放线程仍在回调时，最后一个线程不能获准销毁对象。
   - 同一真机入口也跑 `test-runtime-lifetime.cpp`。`managed-binding.patch` 先发布 owner；Dispose 读取 Target 期间保护句柄，旧包装器不能撤销新绑定。绑定在原生引用交回前解除，之后不再查询对象。语言锁内不可调用原生增减引用。`pck-open.patch` 不得发布打开/解密失败的流；测试普通及稀疏包缺失、截断、寻址与边界。
   - `setup2-failure.patch` 适用于全部自编模式。`window-lifecycle.patch` 在旧窗口终止后禁止继续操作，不能在渲染设备仍存活时销毁 Vulkan 上下文。`joy-lifecycle.patch` 在输入初始化完成前按设备留存连接状态，销毁前停止接收并等待在途回调。重编后运行 `test-window-lifecycle` 与 `bash tools/android/native/test-joy-lifecycle.sh "$STS2_NATIVE_ROOT"`，另以真机锁屏/旋转、蓝牙及 USB 重连覆盖实际驱动。
   - `powervr-cache.patch` 按 GLES `GL_RENDERER` 识别 PowerVR，全系列跳过变换反馈程序缓存，沿用 `_can_cache()` 统一约束读、写与预热键。不要覆盖用户偏好或删除旧缓存。回归：PowerVR DXT、Rogue 与非 PowerVR 对照，保留旧缓存重启并连续进两场战斗，检查粒子效果和普通画布缓存。
   - `power-saving.patch` 由配套完整兼容包显式开启。CPU 粒子只插值选定发射器的显示坐标，不回写模拟状态。普通背景/特效大图缩小限本体 `.import` 与实际 `.ctex`；`spine-atlas.patch` 另按 Spine 加载来源处理原版和 MOD。保留逻辑尺寸，不能为省电从 GPU 回读、额外解开硬件支持的压缩纹理、改变屏幕分辨率或帧率。回归 `test-power-saving.cpp`、`test-spine-atlas.cpp`、`FramePreparation.Tests`，真机复核卡面文字、图层位置与 MOD 覆盖。
   - `spine-mesh.patch` 只为实际 `SpineMesh2D` 原生绘制创建的私有动态表面保留 CPU 快照。沿用 2D 位置与属性预算，16 位索引单独限 128 KiB。按相邻顺序合批，不跨材质、纹理、裁剪或变换；透明剔除只允许已知 alpha 混合，无光照且所有顶点 alpha 为零或整体完全透明。自定义材质、乘法、预乘、容量不足或拓扑改写回原 VAO 前必须补齐最近姿态。回归 `test-spine-stream.cpp`、`SpineWarmup.Tests`；Mesa 像素不能代替手机实机功耗。
   - `spine-stream-cache.patch` 分开 XY、颜色/UV 与索引，只在相同基址和索引内容下复用重定位；颜色变化、换肤、空提交、换槽及溢出必须实测。`canvas-static.patch` 仅按 VBO、偏移与完整实例字节复用静态指令，CPU 镜像限 1 MiB；换存储或映射失败即失效，不缓存外部纹理或裁剪状态。`alpha-geometry.patch` 只在已有 CPU 像素时量取透明边界，按实际过滤和材质准入，更新或转入外部使用立即失效。回归 `test-spine-stream.cpp`、`test-canvas-static.cpp`、`test-alpha-geometry.cpp`。
   - `canvas-replay.patch` 只在当前纹理、采样器和裁剪已就绪后重放单页矩形列表（另限 128 KiB 实例），追加/清空命令必须失效，变换、尺寸或颜色不匹配走原录制。`card-direct.patch` 只直绘无效果且单一可见的普通卡面，遮罩、模糊、额外子层和灯光保留合成，覆盖 RGB10_A2 与 RGBA8。`particle-draw.patch` 仅为本地坐标的标准 2D 发射器存速度，保留固定步长余量；同一帧改用特殊材质或灯光时恢复普通实例，不覆盖先前提交。跑 `test-canvas-static.cpp`、`test-card-direct.cpp`、`test-particle-draw.cpp`，后者须传实际已打补丁的 `drivers/gles3/shaders` 目录。
   - `clear-transition.patch` 仅在 GLES 省电开启、原版选角转场的 `RenderingServer.shader_get_code` 预处理后指纹匹配（不是 `FrameMask` 读到的资源原文）、实际 UBO 阈值恰为零且遮罩是归一化纹理时跳过无灯光普通混合的纯色矩形批次。不能按路径、输入状态或视觉近似值判定，不隐藏父节点或房间遮罩。跑 `test-power-saving.cpp`，真机记录核对 `skipped 120 transparent character transition batches`、重新淡出/淡入及关档。
   - `astc-bounds.patch` 直接读已有压缩流，只把 LDR 4×4/8×8 内无区域限制且 alpha 两字节为零的常量块视为透明；其他编码全部保留。沿用 `alpha-geometry.patch` 的过滤、材质、边界与失效规则，不解压或回读 GPU。`test-alpha-geometry.cpp` 覆盖尾块、透色、混合、翻转和非标准块，Android 真机核对 `first large ASTC trim`。
   - `canvas-coverage.patch` 仅在完整贴图、线性过滤、轴对齐且实例容量足够时按列排除透明区（最近邻等距采样不得分带）；每列最多两段，保留双线性邻域，沿用原 UV 和裁剪，容量不足走原单矩形。字形、LCD、UV 限制、灯光、自定义材质或重放命令不能使用普通矩形片元特化。`test-alpha-geometry.cpp` 运行时同 `test-particle-draw.cpp` 一样传已打补丁的 `drivers/gles3/shaders`，比对真实 GLES 模板像素；真机核对 `120 sparse rectangles` 和关档。
   - `spine-pose.patch` 在私有网格更新中逐次比较实际 UV 与整槽颜色，跨多次姿态更新保留未提交的变更，换拓扑重新打包；不能按附件 ID 或顶点数复用。槽节点仍按当前子节点身份处理，特殊材质和形变继续走原绘制路径。跑 `SpineWarmup.Tests/run-native.sh --gpu-skinning` 的同尺寸镜像 UV、换色、变形与原版骨骼对照。
   - `frame-work.patch`：不透明 RGB10_A2 的普通单图卡面可以继承变暗/淡出，顶点色须在组采样后再乘一次。标准血条只合并同向、同裁剪、无材质的两层拉伸填充及九宫格遮罩，其他剪裁组、嵌套、灯光和读屏不合并。等尺寸窗口直拷贝保留原屏幕纹理，恢复读绑定，缩放、MSAA、HDR、多视图、透镜均走原路径。回归 `test-card-direct.cpp`、`test-alpha-geometry.cpp`、`test-window.cpp`，真机检查血量拖尾、护甲、手牌变暗和关档。
   - `spine-empty.patch` 只能在空附件已经清除画布命令且没有脚本或 draw 监听时跳过自动重绘，不能取消处理、跳过动画或吞掉重新挂载。用 `SpineWarmup.Tests/run-native.sh --gpu-skinning` 验证 CPU、GPU 附件移除、动态监听和恢复首帧。
   - `spine-retain.patch` 与 `canvas-idle.patch` 配套：只复用已绘制且无脚本/监听的普通插槽命令，CPU 顶点、GPU 骨骼与裁剪边界继续更新。网格、贴图、拓扑、GPU 调色或可见性变化须重新录制；单网格离屏后仍需读取新 AABB。真实像素回归增加有附件时动态接入/移除监听及显隐。检查 `Spine: retained live slot command`，禁止以停手为由暂停处理或降帧。
   - 仅在已核对原版 HSV 编译指纹、布局和实际三标量均为 1 时将无光照矩形/九宫格当普通图片；不得以路径或上次取值判断。画布 uniform 的值按实际程序特化保存，重链必须失效。`test-power-saving.cpp` 覆盖同一材质由中性变为非中性及恢复，真机核对 `120 neutral tint draws`、变色和省电关档。
   - `selection-clip.patch` 只融合不透明目标下的单个 HSV 头像和原版遮罩，不绕过 HSV 变色。解锁双图、旋转、非标准混合或读屏回原组。`dock-mask.patch` 只在已核对的混合灯组按上传透明范围缩小父图与合成，不缩小背景复制，不裁粒子。`reduced-coverage.patch` 在已降采样的大图上传时按原面积判断分带资格，实际采样边界仍用上传尺寸。跑 `test-alpha-geometry.cpp`、`test-dock-mask.cpp`，真机检查 `120 direct character icons`、`sparse dock mask` 及血条回归。
   - `card-ripple.patch` 必须校验实际上传的单层 SDF、编译后程序、当次 UBO 与调制。仅原版隐藏端点跳绘；活动态只对无继承剪裁的单实例临时设 scissor 并立刻恢复，禁止重映射旋转光圈的 UV。`test-card-ripple.cpp` 传已打补丁的 GLES shaders 目录与本地 115 解包工程，真机检查 `120 hidden card ripples` / `120 cropped card ripples`、耗尽费用、恢复和快速点牌。
   - `particle-alpha.patch` 仅无灯标准 mix/add 和匹配的翻页模板可剔除打包 alpha 恰为零的粒子。`particle-lifetime.patch` 只按模拟相位复用正向寿命排序的局部速度快照，换材质、重生、换序和历史复制不能覆盖已提交数据。跑 `test-particle-draw.cpp`、`test-particle-lifetime.cpp`。`group-clear.patch` 在 Android RD 将透明组 mip 0 的清屏并入首次绘制，分批续画不得重清，HDR、待生成 mip 和剪裁组用原路径；Vulkan 核对卡面边缘、空组残影和遮罩切换。
   - `stock-layers.patch` 等首个菜单确认 MVID、无 MOD 与 GLES 后才额外开启窗口直出、云雾和缩略采样。`direct-window.patch` 只接受单线程、等尺寸、不透明、无 MSAA/HDR/3D 的主窗口，组与纹理保持原朝向，普通、光圈及遮挡剪裁均须翻转。导出根纹理后不用直出；已交换时只重绘当前 2D 画布，不重入游戏帧。跑 `test-direct-window.cpp`，真机核对 `120 direct EGL frames`、截图、旋转恢复、色差和缩放回退。
   - `opaque-tiles.patch` 从已有上传数据证明不透明，逆序只处理同一批次段的普通矩形；自定义材质、剪裁和读屏是屏障。`adaptive-mips.patch` 每帧至多构造一条独立纹理链（总预算 8 MiB），图集单格必须改用整张私有 UV，不能以原图证明遮挡或沿用透明裁边。代理、更新、接管和原生访问同步使各类纹理信息失效。跑 `test-opaque-tiles.cpp`（正反两个方向）、`test-adaptive-mips.cpp`（缩放、复用及变图）。
   - `particle-contour.patch` 在提交前复核真实四帧材质、当前 UBO、上传内容和网格，动态改单帧不能残留切角。`fx-buffer.patch` 仅在主窗口对已核对的大面积同混合云雾做半宽高合成，目标 ≤6 MiB，恢复读写绑定、混合、程序和视口。跑 `test-particle-contour.cpp`、`test-fx-buffer.cpp`，真机查看无厌沙虫、普通战斗及前后画布。
   - 功耗优化沿用 `textures` 启动位；依赖原版画布的路径还需 `stock_layers`。合批不可跨越采样、遮挡、读屏及实例缓冲边界，粒子仅复用显示结果，动态文字与外部 Spine 监听不得停更。`build-godot.sh`、`build-spine.sh` 和 `stage-runtime.py` 保持补丁顺序一致。跑对应 `test-{richtext-idle,spine-cpu,line-reuse,canvas-dispatch,gles-multitex-batch,occlusion-budget,cpu-particle-display,shader-variants-cpu,power-shader-warmup}.cpp`，真机区分无 MOD 和 autoplay 场景；主线程 CPU 不等于电量。
   - `gles-multitex-runs.patch` 只合并同裁剪、同采样、连续驻留的未照明普通图片。倾斜和多实例共享原顶点变换，不改顺序或覆盖判断。跳过的批次数与绘制的实例数不能混用；遮挡裁剪或程序失败仍用原区间。空余纹理槽只在当前 pass 内复用，材质采样或特效合成后重置。`test-gles-multitex-batch.cpp` 对照旋转、交叠、纹理更新、容量边界及回退像素，真机查 `120 multi-row texture runs`。
   - `canvas-z-buckets.patch` 仅在首次插入时标记实际使用的 Z 桶；按原升序串接，下一张画布之前清掉头尾。切换到优化路径的第一帧必须先完整初始化。用 `test-canvas-dispatch.cpp` 在双态真实视口检查 Z 极值、同层换序、隐藏、移动与释放。
   - `opensl-idle.patch` 仅在无播放器、回调、效果或输入时休眠，首次播放与焦点恢复必须唤醒。`mp3-batch.patch` 不跨解码缓冲或循环边界；`pck-read-batch.patch` 限主包普通 JNI 文件的已知连续头字段。跑 `test-{opensl-idle,mp3-batch,pck-read-batch}.cpp` 并真机测后台恢复与跨房读取。
   - `spine-contour.patch` 仅用原版同包直通 alpha 图集的实际上传像素，掩码与轮廓共限 8 MiB，非仿射四边形或流容量不足原绘。`spine-balance.patch` 按影响数、骨骼、顶点与相邻可合批绘制选路，不更改动画。跑 `test-spine-contour.cpp`、`test-spine-stream.cpp` 和 Linux 扩展 `SpineWarmup.Tests/run-native.sh --gpu-skinning`，包含剪裁、反射、临界网格、重生及附件切换。
   - `dual` 除 `out/dual-godot` 和 `out/mono` 还要 `out/spine`。用 `build-spine.sh` 从锁定的上游与绑定修订生成；验证 SHA、NDK 对齐、`spine_godot_library_init` 与 APK 内两份许可，禁止提交原生库。GLES 仅在完整兼容包显式启用后对可用的普通加权网格做 GPU 蒙皮。保留三个最强影响须覆盖至少 99% 权重，每骨骼有独立局部坐标，不可对整套动画复用骨骼姿态。保留 CPU 剪裁、序列、变形、特殊槽和自定义材质。`SpineWarmup.Tests/run-native.sh --gpu-skinning` 以两种权重、120Hz 步进、命中、换材质、变形和真实像素对照；可指定 `STS2_SPINE_PCK` 为本地 v0.115.0 参考。
   - `spine-wrapper-lifetime.patch` 不依赖省电或 GPU 蒙皮。Godot Node 没有信号互斥锁；托管动画回调的 track、event 等临时包装器不得在终结线程断开 `SpineSprite` 信号。骨架重建（含同资源重设）及销毁时失效旧代，保留外部失效通知和资源端原有约定。双平台重编扩展，`SpineWarmup.Tests/run-native.sh --gpu-skinning` 覆盖连续事件、GC、重建与晚释放；实机复核 CoreCLR 和 Mono 的首战、连续出牌与离房。
   - `text-fallback.patch` 有界复用 Android 字体候选、确认所有字面均缺失的字符及短整段 HarfBuzz 输出；字体重建换代，保留 BiDi、换行和控件重建。`mod-pack-scope.patch` 只对跨包同 UID 且显式路径自证的依赖消歧，其他情况沿用真实 UID 表；按当前生效的 PCK 路径区分 GLES 输入，含覆盖与 remap。`material-remap.patch` 对场景内确认来自其他包、头部类型匹配的二进制材质只留给正常加载，不在私扫中解码 MOD 二进制图；本体或缺失依赖仍按真实结果处理。以上补丁在可选 CoreCLR 补丁后追加，build 和 staging 配方须同步。真机保留动态面板，核对单局 `mod-load.json`、解析错误、预热持久化和重启命中。
   - `particle-batches.patch` 只合并 GLES3 标准材质、连续、分数增量、名义步数 ≥60 的合格 2D 初始化；新纳入的固定步长需保留含端点循环的结束相位、帧序号和常规固定步长。一次性、爆发、碰撞、拖尾、子发射器、手动推进、自定义 shader 不改。跑 `audit-particle-costs.py --old-source <旧解包根> --new-source <新解包根>`、`test-particle-preprocess.cpp` 与 `test-frame-trace.c`，统计不等于实际 GPU 时间。
   - `particle-variants.patch` 仅合并 GLES disable-Z、无湍流/碰撞/子发射且其余采样器 ≤5 的标准材质。变体键、预热键与生成代码同步；开关在同键早退前更新，随机采样留在条件内。`shader-trace.patch` 通过可选 `sts2_trace_shader_v1` 同步描述最慢缓存/编译，不保留指针。`shader-learning.patch` 重建后匹配实际程序键和受支持特化，不能把学习文件当 Shader 输入。跑 `test-frame-trace.c` 和兼容层 GLES 回归，检查曲线增删、同键不同材质、驱动拒绝与旧引擎退避。
   - `noise-jobs.patch` 只在支持线程的 Android 游戏模板上异步生成原生 FastNoiseLite 纹理。不可后台读取共享可变资源，不能在析构或消息队列中等待未完成任务。主线程保留 RID、合并变更、丢弃过期结果；脚本和私有加载队列不能误走该分支。检查首次加载、重入修改、离树释放和关闭。
   - `tree-trace.patch` 只细分性能记录，不逐节点发 ATrace。单节点计时不跨子树递归，复用原生独占栈；`sts2_trace_tree_v1` 缺失时保留外层。按 ObjectID 仅为新最慢样本取详情，不持有节点、不读动态名称。跑 `test-frame-trace.c`，真机核对深树、Ready 内同步挂载、重入和退树、关闭记录；[字段口径](../build/adb-automation-debugging.md#performance-recording)。

   - `vulkan-descriptors.patch` 仅在碎片化或池容量不足时隔离失败池并换同类池，最多再建一个；真实内存不足和设备丢失直接返回。普通池成功释放集合后可重试，释放失败则只回收至最后一个持有者退出；线性池仅在重置成功后清零并恢复。跑 `test-vulkan-descriptors.cpp`，另查新池创建失败、首次分配失败回收、不可变采样器计容量但不写入、缺失集合不提交绘制。真机用 Mali 连续跨战斗，分开记录 `-12` 与退出栈。
   - `deferred-release.patch` 不改变 GodotSharp 回调表。只接收 Mono 终结线程转交的有所有权的 Variant，或最后一个非脚本包装器解除对应弱绑定后的原生引用；不得暂存失效指针、GCHandle 或推迟脚本解绑。队满同步退回，析构不得持队列锁，关闭入队后在清理绑定前排空。跑 `test-deferred-release.cpp` 和 `AndroidRuntimeEnvironmentTest`；真机对照看[GC 实验](../build/adb-automation-debugging.md#gc-trials)，覆盖切后台、跨房、退出和 MOD 重入。

   - `gc-schedule.patch` 仅在无显式堆预算的并发并行 SGen 上复用成功的分配型小回收。保留最低增长额度、强制、溢出与退化分支；仅在恢复世界后发事件。跑 `test-gc-schedule.c`、`test-frame-trace.c`、`PerformanceRecordingSettingsTest`。启动试验不覆盖已有 `MONO_GC_PARAMS`；不能用 `GetTotalAllocatedBytes(true)` 或逐帧 `GetTotalMemory` 做采样。
   - `jit-trace.patch` 仅通过可选 `sts2_trace_jit_v1` 在录制线程上拆分最慢编译；不保留指针、不在编译区格式化托管签名。`jit-learning.patch` 对 CoreLib 异步实例只传当前注册游戏映像的状态机 TypeDef，禁止回放外部 token 或地址。回归 `test-frame-trace.c`、双版本 `FirstRunJitProfile.Tests` 和更新学习补丁的 Release Mono 宿主 `--mono`。

6. **[双运行时](../build/building-and-packaging.md#coreclr)**：`dual` 和 `coreclr` 只用 ARM64 release 和配套兼容包。`coreclr.patch` 接在完整主线补丁之后，`out/dual-godot` 独立验配方；`dual` 还要 `out/mono`。单进程只按 `STS2_MANAGED_RUNTIME` 加载一套 VM，只有 Mono 注册预加载/终结线程钩子，Mono 原生 PAL 别名保留 SONAME 并在 P/Invoke 前预载。两版 TLS JNI 的构造签名和证书校验回调不同，均需保留。共用 `dotnet_bcl`，`dotnet_mono` 只存差异，`mono.files` 定义 Mono 的完整视图。切换前持久失效旧缓存，新增 CoreCLR BCL 在同级 `publish/coreclr`。打包只清理最终 package 任务，保留编译缓存；核对双集合散列、原生库及签名。回归：`LaunchProfileRuntimePersistenceTest`、`LaunchProfileEditorRuntimeUiTest`、`CompatPackBundledDowngradeProtectionTest`、`CompatLaunchReadinessTest`、`AndroidRuntimeEnvironmentTest`、`PerformanceRecordingSettingsTest`、`test-frame-trace.c` 和 `DOTNET_BIN=/path/to/dotnet11 port-mod/tools/test-coreclr-harmony.sh`。Linux 宿主不能代替 Android ARM64 真机。

   - Android 原生库目录不属于 Godot 的文件存储作用域。CoreCLR/JIT 必须使用本次安装的 `ApplicationInfo.nativeLibraryDir`，通过系统加载器校验，禁止 `FileAccess::exists()` 预判原生库或从可写 publish 目录加载。初始化失败时 `Main::setup2` 必须在资源加载前返回，JNI 不得推进启动帧或清理尚未创建的主循环。
   - `CoreClrAndroid` 对锁定的 prerelease.4 保留 `PlatformTriple.TryDisableInlining`、`Compile`、`GetNativeMethodBody` 的 `MethodBase` 单参数重载，转发到真实双参数方法的默认 handle；不要伪造内联保护成功或替换新版后端。用 .NET 11 的 `test-coreclr-harmony.sh` 验证精确反射绑定、先编译再打补丁、JIT 事件和入口地址。

## 4. APK 打包与本体重导出关键红线

- [x86_64](../build/building-and-packaging.md#x86-64) 仅由 `tools/package/build_importer_x86_64.sh` 显式启用。不得将目标 ABI 写入共用 `.env`、`gradle.properties` 或修改默认 ARM 输出。只在 `.agent/x86_64/project.*` 运行隔离的 runtime 同步、兼容包构建和 Gradle，原生缓存位于 `.agent/x86_64/native`。`native_recipes.py` 的公共补丁清单与 ARM 构建脚本保持一致，x64 单独追加宿主 RID 和早期 FMOD 扩展选择；不得改用户 PCK。Mono 的 CoreLib/PAL 和 CoreCLR/JIT 取各自 Android RID；不能把 ARM 原生补丁或桌面辅助库打进 x64 包。跑 `python3 tools/package/test_x86_64_importer.py` 和两种 ABI 下的 `CompatLaunchReadinessTest`、`CompatPackBundledDowngradeProtectionTest`、`BionicSteamModeTest`、`BionicSteamRuntimeTest`、`AndroidRuntimeEnvironmentTest`。不改真机 ARM 性能基准限制。

- CoreCLR / dual：`pack_runtime.py` 只生成构建目录中的资产视图；共用、CoreCLR 和 Mono 分组 XZ，APK 中不得二次压缩。`MonoMod.Utils.dll` 与 `STS2Mobile.dll` 必须独立以支持热启动修复。命中缓存只读索引、不解压；缓存失效只顺序释放所选组，校验末尾后才能提交缓存标志。`verify-libs.py` 用实际解压内容核对原始运行时 SHA。回归 `CompatPackBundledDowngradeProtectionTest`、`CompatLaunchReadinessTest`。

- **导入版 APK**：`tools/package/build_importer_apk.sh` → 依次执行 `sync-runtime-from-references.sh` → `build-port-mod.sh` → `stage-bundled-compat-artifacts.sh`（默认验签内置官方 ZIP + offline bootstrap）→ `assembleMonoRelease` → 签名与证书连续性校验 → 输出 `android/build/outputs/apk/mono/release/sts2-re.apk` 与稳定副本 `dist/sts2-re-importer.apk`。
- **直装版 APK**：`tools/package/build_direct_apk.sh "/path/to/SlayTheSpire2.zip"` → 临时复制到 `android/assets/payload/SlayTheSpire2.zip`（带 trap 清理，不提交），启动器按内置 zip SHA-256 判断首装或升级自动解压到 payload store → 输出 `dist/sts2-re-direct.apk`。
- **MSBuild 属性转义红线**：本地 compat / offline bootstrap 脚本把 Git branch/commit/subject 写入 build metadata / manifest；传给 MSBuild 的 branch/subject 必须先转义 `,`、`;`、`%`，否则提交标题含逗号会被 MSBuild 拆成多个 `-p:` 属性导致打包失败。已签名官方 ZIP 不做任何改写。
- **Android 优化本体重导出（`tools/package/build_android_body_zip.sh`）**：用匹配 Godot 源码/反导出工程重导资源 PCK，DLL 保留 PC 原版。**严禁删除**脚本内的四项关键步骤：① 在临时工程合成缺失 `.uid` sidecar；② 同时 patch `project.godot`/`project.binary` 的旧 `SentryInit` 与 v0.110.0+ `SentryBootstrap` autoload；③ managed DLL keep-list 从原版 deps 推导以保留 `Sentry.Godot.dll`；④ 从源工程 `.godot/imported` 注入 Spine `.spatlas`/`.spskel` 与 `.atlas.import`/`.skel.import` remap 并强制校验（否则重导出 PCK 会首帧 native crash 或主菜单/战斗黑屏）。

## 5. 常用检查与回归命令汇总

```bash
# Payload zip 校验
tools/package/validate_payload_zip.py "/path/to/SlayTheSpire2.zip"
python3 tools/package/test_payload_zip.py

# 只编译 Java/Gradle 或跑全量 Android 单元测试
tools/android/gradle-with-s2-env.sh :compileMonoDebugJavaWithJavac
tools/android/gradle-with-s2-env.sh testMonoReleaseUnitTest

# 兼容层合成回归（无商业代码 / 只读原版引用）
port-mod/tools/test-deferred-mod-patch-queue.sh
port-mod/tools/test-harmony-method-reference-importer.sh
port-mod/tools/test-modeldb-shadow-placeholder.sh
port-mod/tools/test-extended-multiplayer-rooms.sh
port-mod/tools/test-resource-safety.sh
offline-bootstrap/tools/test-offline-contract.sh
python3 tools/android/test-stage-signed-compat-release.py -v
python3 port-mod/tools/test-compat-release-signing.py

# 游戏版本更新后做 C# AST 差异审计（输出到 ignored 的 .agent/reports/）
tools/port_mod_ast_audit.py \
  --old-source ../s2_original/s201090 \
  --new-source ../s2_original/s201091 \
  --port-mod port-mod/STS2AndroidPortCompat \
  --out .agent/reports/vX-port-mod-ast-audit

# 刷新并校验 Material Symbols vector drawable（需 Python fontTools，可装在 .agent/ 临时 venv）
tools/android/generate-material-symbol-vectors.py
tools/android/generate-material-symbol-vectors.py --check

# 巡检父仓库与 submodule 状态
tools/git/report-heads.sh
tools/git/report-heads.sh --fetch
```

## 6. Git / 生成产物维护注意

- `.gitignore` 已排除：`dist/`、`*.apk`/`*.aab`/`*.apks`、`.env`、`local.properties`、`.agent/`、`.pi/`、`local-inputs/`、`*.zip`、keystore/jks/p12、`android/assets/compat_packs/*.zip`、`android/.gradle/`、`android/**/build/`、`android/assets/dotnet_bcl/`、`android/libs/`、`android/assets/payload/`、.NET `bin/`/`obj/`。切勿 `git add -f`。
- 改 `port-mod/overlay` 后需用 `tools/android/make-port-overlay-pck.py`（或 `build-port-mod.sh`）重生成 `port_compat.pck`，用 `matrix` 模式测本地改动；官方内置包须先发新签名 tag 再改 pin。
- 改 `tools/android/make-bootstrap-pck.py` 后需重生成 `android/assets/bootstrap.pck`。
- 改图标 glyph 映射或新增 `MaterialSymbols.drawable(..., "glyph", ...)` 后必须运行 `generate-material-symbol-vectors.py` 与 `--check`。

## 7. ADB 自动化调试与 Smoke Test 清单

```bash
tools/debug/sts2-adb-debug.sh build-install
tools/debug/sts2-adb-debug.sh status --pull
tools/debug/sts2-adb-debug.sh prepare --mode compat --clear publish --pull
tools/debug/sts2-adb-debug.sh launch --mode perf --preload aggressive --logcat-duration 45 --perfetto 45 --pull

# 安装后快速检查
adb install -r dist/sts2-re-importer.apk
adb shell run-as com.megacrit.sts2re ls files files/compat-packs files/payloads files/instances files/.godot/mono/publish/arm64
adb shell run-as com.megacrit.sts2re cat files/launcher/selected_instance.json
```

自动化调试脚本会通过 `run-as` 写 `<files>/automation/token.txt` 并推文件到 `files/automation/inbox/<run_id>/`，结果拉回到 ignored 的 `.agent/debug/runs/<run_id>/`。`--preload` 支持 `aggressive`/`tree_warmup`/`vfx_full_tree`/`animation_full`，需最高明细日志时传 `--settings-json '{"preload_debug_enabled":true}'`。

### 真机无人值守基准

- 专用测试机可在本地登记 `android.autoplay.sync_compat_serial`。只允许精确匹配的 `autoplay.py run` 在双隔离选定后逐局导入 APK 自带的同名 full family；不可借场景文件开启、顺带重绑 target 或削弱启动器自动安装防降级。导入保留，临时 ZIP 随事务清除；核对已安装 ZIP SHA 和实际发布的 DLL、PCK，不能只看版本名或 MOD 勾选。

- [整局工具](../build/adb-automation-debugging.md#autoplay) 使用普通 importer、专用双隔离配置和独立普通 MOD；保留 `benchmark-gameplay.sh` 的 `.perf` 双战基准隔离限制。不能以启动 Activity 成功替代局内握手、动作进展、终态和录制完整性。调试命令须先选档、切换存档/MOD 模式，再写入设置或清理目标 MOD。旧 APK 的 `run` 顺序相反，自动游玩仍先单独选中并核对路径，再带 `require_isolated_profile` 配置和启动；断言不能用于切档或清理。`performance_recording` 只改设备偏好，不是存档字段或 `--mode perf`。
- 断线/异常恢复必须校验事务归属，保留应用私有目录中的存档原件，不能清除应用数据或解锁安全锁屏。结束时先切后台，等 `paused` 尾标，不把 `rotated` 当整局结束；长局边跑边拉取，不能假定设备上还留有全部分段。实显与 swap/step 必须分开统计。`light` 只跟踪本轮新增的唯一游戏 BLAST 图层，Android 17 的十六进制前缀和空格属于 `--latency` 参数。历史可能只有 63 帧，采样循环留在设备端，每份完整记录单独去重、检测断档；不能把背景层、其它包或历史断档算成游戏帧。
- 回归：`python3 -m unittest discover -s tools/debug -p 'test_autoplay*.py'`，`python3 tools/debug/autoplay.py build-mod`，Android `OptimizationSettingsTest`、`PerformanceRecordingSettingsTest`。按需在授权专用真机跑一次 `--goal first-fight`，核对 MOD 集合、首张牌完成、奖励推进、性能尾标、熄屏和恢复，再测整局、连续两局及断线恢复。
- 自动游玩场景：`--goal card-screens` 要区分删牌、锻造与奖励选牌，验证触屏二次确认、首次取消未消费、重开后游戏回报购买成功；`first-upgrade` 需要实际升级。`isolated` 模式逐轮回滚学习文件及着色器目录，已存在和原缺失两种状态都要覆盖；`repeat` 模式不能让完全相同的自动游玩 MOD 因重新部署丢失学习上下文。更新驱动时用 `tools/debug/AutoPlayMod/check` 校验本地各版本引用，真机只用指定的双隔离配置。

### 重点 Smoke Test（11 项）

1. **首次入口**：首次打开进入欢迎向导/附加设置，而非直接进游戏。
2. **内置包与 OTA 防降级**：断网新装按当前 pin 构建的发行 APK，“版本”页显示内置官方 full family `v0.8.5` 的 12 个 target（含 v0.115.0），核对 `installed_source.kind=bundled_asset` 与 ZIP SHA；联网同 SHA 显示已安装。另用已发布的 v0.1.16（内置 v0.8.2）和 v0.1.16-fix（内置 v0.8.4）在线升级到 v0.8.5，核对 `github_release`/tag/ZIP SHA，冷启动与默认“安装内置”不降级。
3. **Payload 导入与多配置**：本地 PC zip 或 Steam 下载后 `files/payloads/<id>/game/.payload_manifest.json`（Steam 含 `source.kind=steam_depot`）与 `SlayTheSpire2.pck` 存在并创建 `instance.json`；切换版本不复制回 `files/game/`。
4. **兼容包推荐与在线切换**：新建配置按版本填推荐包，无全局选中包；删 payload 或 compat 后配置保留并标缺失；缺包 Sheet 优先 full 再 offline；移除本地 full 包后，手动绑定 offline 的配置在风险弹窗可见在线匹配，点“下载、切换并启动”后才改写该 profile，核对两份 selected JSON 与 staging 文件。
5. **启动与日志采集**：`files/instances/<profile_id>/logs/android-launch.log` 可见 selected compat pack 与 `Loading imported game PCK`；全局 `files/logs/sts2.log` 含应用内采集 logcat（`Sts2Re`/`GODOT`/`[STS2Mobile]`）。
6. **Staging 一致性**：`files/.godot/mono/publish/arm64/STS2Mobile.dll` 来自当前选择兼容包，`files/port_compat.pck` 已 staging。
7. **图形与旋转设置**：修改图形/输入/MOD 后写入当前 profile 的 `settings.save`；新装/新隔离档案默认 `msaa=0`、`vsync=off`、`android_screen_rotation_mode=user_landscape`；旋转切换 `auto`/`landscape`/`reverse_landscape`/`portrait` 同步 `android_flip_screen_180`；竖屏模式游戏用 portrait 且 full compat 在已保存横屏比例时仍用竖屏画布，切回横屏恢复（原生 Godot smoke 覆盖 resize/resume、渲染预设切换后输入映射与迟到 MOD 横屏画布恢复）。
8. **附加页面稳定性**：从游戏内开附加设置、退出回设置、crash/log/file browser 页不崩溃。
9. **MOD 启停与目录**：master switch / 单 MOD disable 在启动日志或游戏内反映；普通 MOD 从当前 profile 的全局/隔离 MOD 目录扫描，不走 Steam Workshop。
10. **多版本目标匹配与联机**：`v0.113.0`/`v0.113.1` 精确命中 `v0.113.0`（显示 v0.113.x）；`v0.111.1` 命中 stable/public `v0.111.1`，`v0.111.0` 命中 beta/public-beta `v0.111.0`；`v0.110.x`、`v0.109.x`、`v0.114.0`、`v0.115.0` 按各自 SHA 精确命中；无 Steam 来源归档时 Workshop `auto` 回落各自 target `steam_branch`（有来源分支优先）。同版本 Android/未修改 PC 实测 LAN host/join/load/rejoin、模式路由、MOD/ModelDb mismatch 与失败提示，不承诺跨版本互联。
11. **Steam 登录、云存档与快照**：Steam 手机确认立刻出现前台通知并轮询，实测切后台、Activity 重建、CM 断线重连、未过期进程恢复、Guard 动态码、取消与 4 分钟超时，确认密码/本次 Guard code 不落盘不入日志；Steam Cloud / WebDAV 使用当前 profile account root 且拉取前建备份；本地快照在 `files/save-snapshots/profiles/<profile_id>/` 默认留 5 个，支持自动与手动恢复。
