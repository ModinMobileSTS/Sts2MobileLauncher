# 兼容层 (`port-mod`) 运行时加载、Harmony、ModelDb、MOD 与联机护栏

本文件面向修改 `port-mod/STS2AndroidPortCompat` 核心启动加载、Harmony/MonoMod 桥接、ModelDb 初始化、普通 MOD 加载、LAN 联机或 Bionic Steam 联机的代理与维护者。渲染/预热/输入/音频/显示约束见 [`port-mod-rendering-input-audio.md`](port-mod-rendering-input-audio.md)；完整加载流程见 [`doc/runtime/compat-pack-loading-flow.md`](../runtime/compat-pack-loading-flow.md)。

## 1. `port-mod` Submodule 与 `legacy 注入` 工作方式

- `port-mod/` 是独立 submodule（`ModinMobileSTS/sts2-android-compat`），**禁止**把它当父仓库普通目录混合提交：先在 `port-mod` 内（默认 `main` 分支）提交，再在父仓库更新 submodule 指针。
- 常用巡检：
  ```bash
  git submodule status
  git -C port-mod status --short --branch
  tools/git/report-heads.sh
  ```
- flat matrix 模式下，共用源码改动只在当前 checkout 维护，版本差异优先放入 `port-mod/targets/active/<target_id>/target.json`、target capabilities/adapter 或极少量条件编译，必须通过 `port-mod/tools/build-compat-matrix.sh` 全部 active target compile gate。
- **统一的 `legacy 注入` 清单红线**（真源在 `tools/android/stage-bundled-compat-packs.sh`）：仅在 `COMPAT_PACK_BUILD_MODE=legacy` 时为旧分支创建 `.agent/worktrees/compat-packs/` 临时 worktree 并注入跨版本热修（当前 checkout 若正好是某 legacy 分支且 dirty，直接用 dirty worktree 构建便于诊断）。凡新增 `ModEntry.cs` 直接引用的共享源码文件或跨版本热修，都必须同步维护到该脚本的注入列表，当前覆盖：
  - 核心/设置/工具：`AndroidSettingsBridge.cs`、`AndroidSettingsMerge`、`DevTools/*.cs`、`BaseLibCompatPatches.cs`
  - 联机：`LanMultiplayerBootstrapPatches.cs`、`LanLobbyCapacity.cs`、`LanMultiplayerPatches.cs`、`BionicSteamApi.cs`、`BionicSteamMultiplayer.cs`（schema 1 不宣称支持 Bionic Steam）、`ExtendedMultiplayerRoomPatches.cs`
  - 历史/热路径/输入/UI：`RunHistoryPatches.cs`、`IntentAnimationPatches.cs`、`TouchInputPatches.cs`、`AndroidBackDispatch.cs`、`AndroidTriggerBindings.cs`、`AndroidInputCompatPatches.cs`、`MobileInputPolicy.cs`、`MobileInputPolicyPatches.cs`、`MobileTapPreviewPatches.cs`、`MobileSelectionConfirmationPatches.cs`、`MerchantSelectionConfirmationPatches.cs`、`MerchantLayoutPatches.cs`、`BackdropLayoutPatches.cs`、`CardViewLayoutPatches.cs`、`AndroidFontSizeScaler.cs`、`MobileReactionButtonPatches.cs`、`MobileReactionVisibilityPolicy.cs`、`MobileReactionPointerState.cs`、`MobileReactionWheelPlacement.cs`、`MobileReactionSurfaceTracker.cs`
  - 资源/预热/Shader/音频：`UiScalePatches.cs`、`CombatBackgroundPatches.cs`、`EventLayoutPatches.cs`、`MobileLayoutPatches.cs`、`LifecycleAndPerformancePatches.cs`、`AndroidStartupLoadingScreen.cs`（不再注入已删除的 `AndroidResourcePreloader.cs`）、`LearnedWarmAssetStore.cs`、`AndroidAssetCacheLifecyclePatches.cs`、`AndroidParticlePreprocessPatches.cs`、`CombatVfxPoolPatches.cs`、`RuntimeAssetLoadingPatches.cs`、`CombatAnimationWarmupPatches.cs`、`SpineWarmupPreview.cs`、`RenderReplicaWarmup.cs`、`RenderWarmupPatches.cs`、`ShaderCompatibilityPatches.cs`、`AndroidAudioLifecyclePatches.cs`

## 2. 启动前 Java Staging 红线（Runtime 步骤 1–4）

- 默认路径仍为 `publish/arm64`；独立 x86_64 导入版使用 `publish/x86_64`，保留游戏和 MOD 的原始 x64 IL 标记。启动、诊断和离线兜底都按实际 publish 路径定位 files。x86_64 禁止激活原版 Steam 联机：旧授权不生效，不加载 `sts2_steam`，不签发 `--sts2-bionic-steam`，保留 `--force-steam off` 和 LAN。

1. **BCL 与 `MonoMod.Utils.dll`**：复制 APK `dotnet_bcl` 到 `<files>/.godot/mono/publish/arm64/`。`MonoMod.Utils.dll` 必须在 BCL 缓存命中返回前按 APK **实际内容**校验并原子刷新（不可只看 versionCode/compat stamp/长度/mtime）；同版本覆盖安装也必须清除旧原生布局写入，兼容包关闭时同样执行；内容相同不重写。
2. **`STS2Mobile.dll`**：兼容包开启时按当前 profile 的 `compat_pack_id`/`compat_target_id` 复制到 publish 目录；复用判断必须比较**实际文件内容**（schema 2 不同 target DLL 可能同尺寸且 publish 副本时间更新），复制后校验内容一致。关闭兼容包时删除该 dll，`GodotApp` fallback 不可再从 selected pack 或 APK asset 强制补回。
3. **`port_compat.pck`**：兼容包开启时复制到 `<files>/port_compat.pck`，关闭时删除；无选择时 fallback 到 `android/assets/port_compat.pck`（正常 launcher 启动已拦截缺包）。
4. **Payload Assemblies**：复制 `<files>/payloads/<payload_id>/game/data_*/*` 到 publish 目录，保护 BCL/System/GodotSharp 等 runtime DLL 不被覆盖；切换 profile/payload 清理旧游戏 assembly 残留。

## 3. Early Bootstrap、Harmony、Cecil 与 BaseLib 护栏

- **Early Init（`STS2Mobile.ModEntry.InitializeGodotSharp` / `Apply`）**：
  - 早期初始化**严禁**调用 Godot C# API。
  - `Apply` 先配 Android 私有 temp（最终兜底 `AppPaths.DataDir/tmp` 只能在环境、runtime temp、publish、HOME、ANDROID_DATA 候选全部失败后惰性解析并经写探测），再由 `HarmonyAndroidCompat` 强制 Android 平台，防止 HarmonyOS 等 ROM 被误判为 Posix/Linux。只在实际 Mono VM 上强制 Mono 后端；CoreCLR 保留真实运行时检测、禁止调用 SGen/Mono 预编译入口。`ManagedRuntime.cs` 同步进入 legacy 注入清单，offline 保持独立。
  - 默认走贴近 `../s2` 的 minimal bootstrap，不启用旧 native resolver / `DMDType=cecil` override；`monomod_android_libc_shim` 由 AndroidSystem 按需用于 icache 刷新和 `/proc/self/mem` executable-page patch fallback。诊断开关：`<files>/launcher/enable_harmony_selftest.flag`、`<files>/launcher/enable_old_harmony_compat_bootstrap.flag`。
- **`HarmonyMethodReferenceImporterShim`（Custom Modifiers）**：
  - 在大批量 patch 前分别探测 `DamageResult.set_UnblockedDamage` 与 `JsonPropertyInfoValues<T>.set_IsProperty`；任一探针发现 `MMReflectionImporter` 丢失 custom modifier 即启用 postfix，只对 `sts2` 与 `System.Text.Json` 中带 modifiers 的方法引用原地修正。
  - 必须保留原 `MethodInfo`、`call`/`callvirt`、instance/struct calling convention 与 Cecil generic parameter，同时守住 `MMReflectionImporter.ImportReference(MethodBase, ...)` 与 `CecilILGenerator` 的实际导入 helper，且两层重复经过保持幂等。**禁止**把 init-only setter 全量换成运行期反射 shim（破坏 callvirt 并在热路径引入反射/装箱/分配）。
  - 回归：`port-mod/tools/test-harmony-method-reference-importer.sh`（覆盖 JSON 探针、direct importer、独立 Cecil emitter fallback、class/struct、closed generic、parameter modifier 与可执行 setter；不代替 Android 真机验证）。
- **`EarlyLocalizationFallbackPatches`**：在普通 MOD 加载前保护 `LocString.GetFormattedText()`，当 Android/Mono 在 `PatchAll` 阶段提前跑 UI `.cctor` 而 `LocManager.Initialize()` 尚未执行时临时返稳定 fallback 文本，初始化完成后停止吞异常，避免 `NPotionHolder` 等被永久标为 cctor 失败。
- **性能补丁与普通 MOD 的边界**：主菜单初始化后再按实际 Harmony owner 逐目标判冲突；预 JIT 的模块与方法号必须配对，不能用一个 DLL 的 token 排除另一个 DLL 的同号方法。禁止把扫描 MOD DLL、触发模型构造、生成遭遇前移到启动预热。范围、预算与验证见[预加载护栏](port-mod-rendering-input-audio.md#3-预加载热身vfx-池与资源生命周期)。
- **`DeferredModPatchQueue`**：
  - 在 MOD initializer 窗口拦截 direct `PatchProcessor.Patch()`、Ekyso Harmony `PatchAll()` 的逐目标 `PatchClassProcessor.ProcessPatchJob()`，以及读取 `ModelDb` 的 `HarmonyTargetMethods`/`HarmonyTargetMethod` 工厂。
  - 将目标为 `sts2` Godot/UI 类型（如 `MegaCrit.Sts2.Core.Nodes.*`、`MegaCrit.Sts2.addons.*`）、带静态初始化器的模型、以及 `AssetSets` 等静态初始化经辅助方法/字段/构造器/迭代器读取模型内容或消费 MOD 池的资源 target 排队，等 `ExecuteEssential` 中 `LocManager.Initialize()`、`ModelDb.Init()`、`ModelIdSerializationCache.Init()`、`ModelDb.InitIds()` 及原版网络 `MessageTypes.Initialize()`/`ActionTypes.Initialize()`（不可漏掉，否则单人战斗写 `CombatReplay` 会因 `INetAction` 缺 ID 失败）完成后按原全局顺序重放一次。
  - 必须保留原始 processor/job（维持 Harmony ID、prefix/postfix/transpiler/finalizer/inner patch、逐目标 prepare/cleanup），同一 patch class 的安全 target 立即应用；ID 计算、类型发现与安全注册立即应用，不放宽迟到注册检查；单个失败只记录不阻断后续，重复 flush 幂等。
  - 回归：`port-mod/tools/test-deferred-mod-patch-queue.sh`（真实 Loadout 三个工厂既有 smoke 覆盖 1205 个目标，见 `doc/modding/offline-mod-validation.md`）。
- **`BaseLibCompatPatches`**：
  - 只保留 `AsyncMethodCall.Create` 的异步状态机 hook 屏蔽；`ExtendedSavePatches.Patch(Harmony)` 必须按 BaseLib 原时序注册 JSON 扩展字段，**严禁**恢复历史全局 no-op 或延迟到序列化元数据缓存之后，否则 `CardModifier` 等字段会在保存时丢失；不另写 ZoneTheSpire 专用存档。
  - 回归：`port-mod/tests/BaseLibExtendedSave.Tests`（边界见 `doc/modding/offline-mod-validation.md` §3.3）。

## 4. `ModLoaderPatches` 与 `ModelDbInitPatch` 三阶段不变式

- **`ModLoaderPatches`**：
  - 接管 `ModManager.Initialize()`（v0.107.0 起返回 `Task`，v0.107.1 起保留 `ModManager.State` 与 debug build 让帧，兼容旧 `_initialized`）。`nomods`/未授权测试模式在扫描前退出；v0.115.0 即使跳过也先记录原版 `ModHelper` 日志路径，复用 `_initializeCalled` 防重复初始化，`ResetForTests()` 保持原版语义。回归：`port-mod/tests/ModManifestAlias.Tests`。
  - 扫描当前 profile 的 `AppPaths.ModsDir`（全局或隔离），跳过 Steam Workshop，处理 `mod_manifest.json` → `<ModId>.json` alias。
  - `CoreClrModImages` 仅在 ARM64 CoreCLR 按 `AssemblyLoadContext.LoadFromAssemblyPath` 的实际请求适配当前 MOD 根内的无签名 AMD64 纯 IL DLL；不遍历未启用的包，不跟随链接，不改 manifest、原 DLL、PCK 或原加载上下文。按绝对路径隔离 `cache/coreclr-mods`，复用前核对完整内容，原子替换；`Assembly.Location` 须保留原件路径，不能提供时不重定向。Mono 不注册。同步 legacy 注入列表，跑 .NET 11 `port-mod/tools/test-coreclr-harmony.sh`；另在 ARM64 真机验证多层依赖、启停、更新及切换运行时。
  - `ModLoadEvidence` 仅在原版实际探测当前 MOD 的本地入口和额外 DLL/PCK 时修正大小写；完整根、路径组件和歧义检查不可放宽，禁用包不扫描、不得复制文件或全局拦截 I/O。`[ModLoad]` 只记录实际证据，不将注册成功视作初始化器成功；须保留原版异常、ALC、Harmony 和 PCK 调用顺序。回归 `ModManifestAlias.Tests` 合成及各原版引用模式。
  - Harmony 导入只可按弱引用缓存方法有无修饰符，不能复用 Cecil 目标。延迟队列只在启动窗口缓存声明类型判定，入队和顺序号在同锁内完成，交接后按原顺序逐项重放并释放。ModelDb 的 `_all*` 非公开引用字段按声明类型收集（含私有基类），构造前后均读取实时值；构造结束释放临时注册索引，不清 canonical 对象。
- **`ModelDbInitPatch` 三阶段**：
  1. **早期原版 shadow 占位**（加载 MOD 前由 `ModLoaderPatches` 触发）：仅 `AbstractModelSubtypes.All` 原版模型进入兼容层 shadow registry，**不写入** canonical `ModelDb._contentById`。vanilla `Get<T>()`/`Get(Type)`/`GetById<T>`/`GetByIdOrNull<T>` 及类别 getter 可读到同一 shadow 对象（已有 canonical 优先，保留原版 ID/转换/错误语义）。禁止逐个 patch 引用类型共享 native 方法体的闭合泛型方法；临时字典 prefix 只接受 canonical 实例并在 phase 1 发布后移除。**不对 MOD 模型提前算 ID**，避免污染 YuWanCard/BaseLib `GetEntry` 前缀缓存或把 `ModHelper.AddModelToPool` 误判为 too late。
  2. **MOD initializer shield**（每个 `TryLoadMod` 期间）：`ModelDb.Contains(Type)` 对非原版程序集类型且只命中早期原版 shadow 占位时返 `false`（防止 RitsuLib/Valencina 构造与原版同名模型如 `Taunt` 时误报 `DuplicateModelException`）；不隐藏原版类型、同一 type 重复或 phase 1 之后。同期开启 `DeferredModPatchQueue` 捕获。若 MOD 误判 ModelDb 已初始化而过早调 `AbstractModel.InitId()`，只在 `ModelIdSerializationCache.Init()` 前跳过，后续 `ModelDb.InitIds()` 统一排序初始化。
  3. **phase 1**（`ExecuteEssential` 中 `ModelDb.Init()` 调用前）：先发布早期 shadow，再在所有 MOD patch 应用后按最终 `ModelDb.GetId(Type)` 补齐全部模型（含 MOD 自定义类型）占位，解决 MOD 间静态构造引用（如 `wuwancients.HiddenSeaRecord..cctor -> RELIC.LONG_SNAKE_NECKLACE`）。
  4. **phase 2**（`InitPrefix` `Priority.Last`）：在占位上原地执行真实静态/实例构造器并跳过原版 one-pass body；因部分 MOD 的 `ModelDb.Init` prefix 返回 `false` 会跳过后续 prefix，必须同时装 `Priority.First` postfix 与 `ExecuteEssential` 后置兜底。自定义前缀 ID 由原版 `ModelDb.Init` + MOD `GetEntry` 自然产生，不人为迁移 key。
  - `ModelDb.Init(Type[]? injectedModelTypes = null)` 经 Harmony `__args` 兼容无参及 v109+ 带参版本（仅默认 null 走 two-phase，显式注入集合走原版）。
  - `UnlockStateCompatPatches`：ModelDb 完成前让 `ModelDb.AllEncounters` 返空列表，完成后修复可能提前创建的 `static readonly UnlockState.all`。
  - 回归：`port-mod/tools/test-modeldb-shadow-placeholder.sh`。

## 5. 多人联机（LAN、超过四人房间与原版 Bionic Steam）

- **`LanMultiplayerPatches`**：
  - 受 `lan_multiplayer_enabled` 主开关控制；延迟到主菜单后应用；检测到普通 MOD 已加载 `sts2_lan_connect` / STS2 Game Lobby 时整组自动跳过。
  - **协议红线**：只接管 Android 必需的 transport/UI/settings/player/save 兼容，**严禁** patch `MessageTypes.ToId`、`MessageTypes.TryGetMessageType`、`NetMessageBus.TryDeserializeMessage` 或维护 Android 固定消息表。v0.110 仅保留 `GetGameplayRelevantModNameList` postfix 自然进入 `PeerVersionInfo.LocalDefault`；v0.111+ 构造 host/client service 传 `PeerVersionInfo.LocalDefault()` 后完全交由原版 `HandshakeManager` 校验；v0.113+ 直接复用原版 `NJoinFriendScreen.JoinGameAsync` 并保留模式语义及 `IsCustomGame`。
  - 内置 LAN 新局：`StartRunLobby` 单人不能开局；`ClientLobbyJoinResponseMessage` 和 `LobbyBeginRunMessage` 均用 3 位写入含房主的名单长度。`LanLobbyCapacity` 统一设置显示、ENet 与新大厅容量（2–7，关闭或每日挑战为 4），让原版在写入前拒绝满员加入。禁止全局改写设置、限制加入端或裁剪旧存档；续局用独立的 `ClientLoadJoinResponseMessage`，按存档名单保留连接数。新版本放宽前须同时核对两条新局消息的读写及大厅流程。
  - 多人读档玩家 ID 对齐：`RunSaveManager.LoadAndCanonicalizeMultiplayerRunSave()` 优先当前 ID，其次隐藏 Android-only 字段 `lan_multiplayer_save_player_id`（须保留在 merge 列表）、旧自动 LAN peer ID 或单玩家唯一 `NetId`。
- **`ExtendedMultiplayerRoomPatches`**（`max_multiplayer_players > 4` 实验容量）：只补已确认的四槽断点——宝箱按同步器遗物数动态建/排 holder、保第五人焦点并分散奖励/猜拳手势（v113 保留 1–6 预置与 Large reveal，仅更大容量补布局），休息点在原版 `_Ready()` 按玩家索引前建有序角色容器；不改宝箱生成、投票、归属、玩法或协议。回归：`port-mod/tools/test-extended-multiplayer-rooms.sh`。
- **原版 Steam 联机（`BionicSteam`）**：
  - 与 LAN 共用 `sts2-android-compat`，保留 `--force-steam off`；同版本覆盖测试用 `COMPAT_PACK_BUILD_MODE=matrix`，将 `COMPAT_MATRIX_VERSION` 设为设备当前内置包的版本号（不带 `v`，不声明 revision，不动签名 pin，见 `doc/build/building-and-packaging.md#bionic-steam`）。
  - 旧 `sts2-android-compat-bionic` 只迁移 `bundled_asset` 且主线有同 target 完整联机支持时合并（保留 target、来源和旧文件，不隐藏手动导入包或绕过同版本外部包保护）。
  - 设备偏好按 profile id 存获准 SteamID（默认关，不写入存档或 `instance.json`，删配置时清除；旧设备授权仅首次 bootstrap 前迁给已选现存配置）；授权 SteamID 绑定一次性启动凭据，`--sts2-bionic-steam` 只由启动器签发，不接受外部指定。
  - 仅匹配的 schema 2 full `bionic_steam_api=1` + 锁定 `Steamworks.NET` + 私有导入五库可用；严禁打包 Valve 原生库或重用他人/未许可会话。JNI 全局登录管道与游戏单线程回调管道分离；不伪造 PC 平台、不跳订阅、不用 LAN 伪装、不重写消息/握手。
  - 开关先后台校验五库，缺失/损坏才提示下载（不可用“已提示”偏好替代）；用户确认后直连 `https://downloads.gamenative.app/steam-androidarm64-20260709.tzst`（不带 Steam 凭据、不跟随重定向），与本地导入共用固定长度/SHA-256/白名单/原子安装；取消/销毁中止请求；安装不等于授权，仍须按 SteamID 确认。
  - 绑定游戏 pipe 后必须创建原版 `SteamJoinCallbackHandler`，并保留 Steam `GameLobbyJoinRequested_t`（333）/`GameRichPresenceJoinRequested_t`（337）回调及 16/264 字节布局，不能再像未知回调一样释放；状态发布只使用已校验 `SteamFriends` 接口，不启用桌面 Overlay、Stats、Workshop 或 RemoteStorage。
  - 回归：`BionicSteamModeTest`、`BionicSteamRuntimeTest`、`CompatLaunchReadinessTest`、`tools/android/test-bionic-steam.sh --matrix`（`tools/android/tests/BionicSteam.Tests/pipe.c` 仅模拟接口边界，严禁入 APK；公网联机仍须真机验证在线状态、Lobby 邀请、同版本 PC 好友双向加入和会话时长）。

## 6. 跨版本杂项与 MOD 兼容性排查规范

- `ProgressState.TotalUnlocks` 在新版本改为 Epoch 派生值，“全部解锁”只对旧 target 可写 property 反射写 legacy counter。
- 排查普通 MOD 兼容性时：
  1. 可把常用前置仓库 clone 到 `.agent/reference-repos/`（不提交），checkout 到与目标游戏/MOD 匹配的 commit/tag 对照排查。
  2. 优先对照对应版本 PC 原版/解包代码（尤其 `ModManager`、依赖排序、manifest 解析、assembly resolve、资源加载与初始化回调时序），排查 Android 兼容层是否漏步、错序或破坏假设。
  3. 对闭源 MOD 可本地反编译程序集仅作诊断，不得提交反编译源码或违反其许可。
  4. 常用前置仓库：RitsuLib (<https://github.com/BAKAOLC/STS2-RitsuLib>)、BaseLib-StS2 (<https://github.com/Alchyr/BaseLib-StS2>)。
