# 兼容层 (`port-mod`) 输入、UI、预热、Shader、音频与窗口显示护栏

本文件面向修改 `port-mod` 中键鼠触屏输入策略、移动端 UI/布局补丁、预加载与性能预热、Shader 兼容、Android 音频/FMOD 或窗口显示生命周期的代理与维护者。

## 1. 键鼠与触屏自动切换（`MobileInputPolicy`）与指针输入

- **启动策略**：`android_input_mode=peripheral` 仅启动时读取，跳过自动观察器、触摸出牌、预览、二次确认、Tooltip、手牌与表情补丁；不处理双指或菜单手指拖动，不阻断原版输入。必须独立保留光标恢复、Android Back、手柄扳机、菜单滚轮与焦点跟随。回归：`MobileHotPath.Tests -- --peripheral`、`FramePreparation.Tests`、`AndroidSettingsMerge.Tests`。
- **自动模式（默认）**：由 full compat 的 `MobileInputPolicy` / `MobileInputPolicyPatches` 按实际输入自动切换，不按设备连接切换、不轮询或每帧扫描。真实硬件键首按、鼠标按键/滚轮或累计 4 逻辑像素净移动恢复 PC 交互；下一次手指按下恢复触屏设置。虚拟全键盘/IME、系统音量/Back 与手柄不得冒充实体键盘；浮动触屏鼠标经 `onSyntheticTouchMouseEvent()` 显式标 Touch，引擎仿真 `Device=-1` 同属触屏。实体 Escape 保留真实可重绑定按下/松开，Android Back 才走 cancel/pause。
- **Android Back**：Godot 4.5.1 的物理 `KEYCODE_BACK` 每次按下（含 echo）先入队一个延迟窗口通知；Android 在 `Main::iteration` 前派发按键，`SceneTree.GetFrame()` 可能在通知前随物理步进变化。`AndroidBackDispatch` 按 `Engine.GetProcessFrames()` 在同一轮逐个抵消配对通知，不能按时间或帧整体限流。仅窗口通知、普通 `back_button` action、实体 Escape、同轮第二次主动按下必须独立。回归：`MobileInputPolicy.Tests`。
- **来源 ABI**：固定为 `GodotInputSourceHost` singleton + `android_input_source(int)`（`Unknown=0`、`Touch=1`、`HardwareMouse=2`、`HardwareKeyboard=3`、`Virtual=4`）。先 `Connect` 再 `bindInputSource(long)` 传 plugin 的 `GetInstanceId`；staged pooled runnable 携带 source/epoch，native 派发前在 Godot 主线程同步发边界，C# 先 flush 旧来源再更新。`NGame` Ready 后通过 root 最后一个 sibling 的 plain Node + GDScript `_input` 信号先于游戏/GUI 观察（不得依赖无胶水的 C# 节点 override，不得用 UI 线程瞬时全局 bool 推测来源）。
- **手柄选牌**：原版手柄选择与指针点击最终共享回调。只在 `NCardHolder.EmitPressed` 的同步信号范围（103 直接在 `_GuiInput` 处理 `MegaInput.select`）按 holder 区分，不以最近一次输入、设备连接或方向导航推测来源。战斗与奖励/单卡选择走原版，不把手柄当作实体键盘、不中断指针锁。`MobileHotPath.Tests` 默认与 `-p:LegacyIntent=true` 分别覆盖延迟和直接发信号。
- **手柄 LT / RT**：Godot 4.5.1 默认 Android 全轴映射会把松开值 0 转到 0.5，动作判定为 `>= deadzone`。`AndroidTriggerBindings` 仅在 Android 进树时调高对应正向扳机的单一默认轴绑定，兼顾旧 `controller_*_trigger` 与新 `raw_*_trigger`，保留更严格死区与自定义映射。不能再从右摇杆推断扳机或经 `_controllerInputMap` 二次派发。回归：`FramePreparation.Tests -- --triggers-only`、`GodotInputSourceHostTest`；实机在自动/外设模式分别连续开抽弃牌堆、改键和双键交替。
- **手势锁与 Reset 区分**：
  - 已按下指针手势锁定策略，待相关触点/仿真鼠标/多按钮全松开且 GUI 收尾后才提交待切换；竞争来源的指针流与残余释放必须吞掉，键盘热键仍传递。
  - 切换后调五组 consumer 的 `ResetForInputModeChange()` 清 pin/hover、pending 奖励/购买与 tooltip 旧 timer，不自动执行行为、不取消原版已开始的 cardplay。pause/focus epoch 丢弃旧队列但保留原池回收，恢复自动投递 `Unknown`。
  - **手牌预览区分两类 reset**：`ResetForInputModeChange()` 保留普通 hover 重算（含设置热关闭）；`ResetForFocusLoss()` 供暂停/失焦、Detach 与 `Unknown` 重置，只释放 pin/suppressed holder/hitbox 焦点并 hover-off，**不读旧鼠标坐标重建 hover**，不取消已开始的 cardplay。`NativeSourceChanged(Unknown)` 仍按旧来源 `Input.FlushBufferedEvents()`，但让生命周期清理优先于待提交模式切换，不得在 `Reset()` 前触发 hover 恢复。
  - 模式切换/暂停/失焦/Detach 同时清理 `AndroidInputCompatPatches` 的两指触点/次指吞噬集合，并用 generation 失效已排队 inspect；Android Back 平台判断必须接受 `OS.GetName()=="Android"`（不单靠 PC PCK 可能缺的 mobile feature）。
- **鼠标瞄准光标恢复（`TouchInputPatches`）**：在 `NTargetingArrow.StopDrawing()` 及该类型自己声明的 `_ExitTree()` 后处理：仅在原版鼠标瞄准从 `Hidden` 恢复到 `Visible` 的边界失效 `NCursorManager._lastSetCursor` 并调原版 `UpdateCursor()`（修 Godot 4.5.1 Android 同 shape 恢复仍不可见的问题）。不改 MouseMode/native runtime/不做逐帧刷新；触屏/手柄/主动隐藏/仍 Hidden 或 Captured 不强显；旧 target 未自己声明 `_ExitTree()` 时跳过，**禁止** patch 继承的 Godot 方法。
- **回归**：`port-mod/tests/MobileInputPolicy.Tests`、`port-mod/tests/MobileHotPath.Tests`（默认与 `-p:LegacyIntent=true`，含 `NativeSourceChanged()` 与光标路径）、`tools/android/test-godot-input-pool.sh`、`GodotInputSourceHostTest`（宿主测试不代替蓝牙/USB 键鼠与真机 vivo/Vulkan 验证）。

## 2. 移动端 UI、布局、表情、Tooltip 与快速重开补丁

- **主菜单触控滚动（`MainMenuTouchScrollPatches`）**：保留 `MainMenuTextButtons` 和直接子节点路径。原版 VBox 按原生排序后的可见行与逻辑视口计算越界，不改容器锚点；已有滚动宿主（如 RitsuLib）只转交局部平移或滚轮，不依赖 MOD 程序集或叠加布局。按钮和空隙通过 Godot GUI 命中捕获同一触点；仿真鼠标释放早于触摸释放，越过阈值时就要取消原按钮按下态。禁止全局注入滚轮或修改通用 `NScrollableContainer`。回归：`FramePreparation.Tests/Main.MenuTouchScroll.cs`。

- **字体 Fallback（`AndroidFontCoveragePatches`）**：`NGame._Ready` 后通过原版 `FontManager` 追加游戏自带本地化字体，并覆盖独立 Window/PopupMenu 主题字体（含 `OptionButton.GetPopup()` 下拉项与分隔行，修三星 ROM 中文方框）。后续节点仅走 `SceneTree.NodeAdded`，**禁止**在热 `Node.AddChild` 加递归扫描，不打重复 CJK 字体进 overlay。
- **字体缩放（`AndroidFontSizeScaler`）**：固定缓存 `StringName` 元数据键，默认 100% 不加无用 override，相同值不重写；保留字号基准/恢复/自动字号/语言 fallback。
- **移动端表情入口（`MobileReactionButtonPatches` & `MobileReactionSurfaceTracker`）**：
  - 平台判断同时接受 `OS.HasFeature("mobile")` 与 `OS.GetName()=="Android"`。
  - 因 `STS2Mobile.csproj` 用普通 `Microsoft.NET.Sdk` 无自定义节点虚回调胶水，动态按钮必须显式连接 `Control.gui_input`、原生 `Timer.timeout`，并由 `NGame._Input` postfix 转交拖动与释放，**禁止**依赖 C# `_GuiInput`/`_Input`/`_Process` override。
  - 坐标严禁混算：按钮中心用 `GetGlobalTransformWithCanvas()`；轮盘把目标中心逆变换到父 CanvasItem 修正 `Position`；发送时先逆变换到 `NReactionContainer` control-space 再调原版 `DoLocalReaction`（不新增 Android 私有网络消息）。首次显示捕获八项实时中性 `Position`/尺寸/anchor/默认颜色并写回 `_defaultPosition`，显隐终止旧 tween 立即复位，保留 25px 径向选中动画。
  - 监听 `NReactionContainer.InitializeNetworking()`/`DeinitializeNetworking()`；`MobileReactionSurfaceTracker` 仅在按钮生命周期初建一次大厅/等待控件索引，之后通过候选进树信号与候选自身的 `TreeExited` 增量维护（初次用 `GetChildCount`/`GetChild` + 缓存 `StringName`，**禁止** 250ms 递归扫描或 `GetChildren()` 分配）；禁用 `show_mobile_emoji_button`/非 mobile/退出树清引用并停止追踪。回归：`port-mod/tests/MobileReactionButton.Tests/MobileReactionButton.Tests.csproj`。
- **Tooltip（`MobileTooltipPatches`）**：`mobile_tooltip_mode=immediate`（默认）/`long_press`（~1 秒）/`hidden`。默认模式在逐帧追踪前返回，长按用弱引用，详情祖先分类在 owner 退树后失效，显示切换按 owner/tip 身份幂等；原版按压期频繁 `Clear()`/重建时保留当前 owner 与计时；切 hidden/long_press 立即清已有普通 hover tooltip；显式详情页豁免。
- **意图动画（`IntentAnimationPatches`）**：Harmony 字段注入，优先复用原版帧列表，旧 API 仅惰性缓存当前实例当前动画；不改 24 FPS/浮动效果、不把纹理缓存永久静态化。
- **快速重开（`QuickRestartPatches`）**：等待当前 run save，淡出后调原版恢复入口（`SetUpSavedSinglePlayer()` / v0.107.0+ `SetUpSavedSingleplayer()`，返回 `Task` 时 await）完整初始化 `NetService`/`MapSelectionSynchronizer` 等再 `NGame.LoadRun()`；淡出后失败尝试 `FadeIn()` 防黑屏。
- **商店布局与确认（`MerchantLayoutPatches` / `MerchantSelectionConfirmationPatches`）**：打开动画按商品面板 `AnchorTop` 与商店当前 Control 高度插值锚点偏移，**禁止**用根窗口 `ContentScaleSize.Y` 或恢复固定绝对 Y；v0.113+ 沿用可取消 tween 等待，确认按钮仅在商店打开可操作且在树中时提交，同商店 `OnSelected()` Task 完成前阻断再提交（关重开或输入模式切换不解除）。回归：`MobileHotPath.Tests -- --merchant-only`（`MerchantV113=true` 与旧版形状）。
- **低游戏缩放修正（`BackdropLayoutPatches` / `CardViewLayoutPatches`）**：横屏 `global_scale < 1` 时主菜单/选角/先古按原版窗口回调后的逻辑可见区域等比覆盖，只变换背景层（切角色沿用同动画父层，不改根窗口/对话选项/全局触控）；牌组/选牌/图鉴返回按钮沿用父容器底边，单卡详情缓存及动画以当前中心定位，不移动已锚定的“查看升级”。回归：`FramePreparation.Tests`。
  - 先古背景在 `NAncientEventLayout.InitializeVisuals` 挂载后和首次绘制前补查，不能仅依赖 `NAncientBgContainer.OnWindowChange` 首次命中。已覆盖不得二次放大，不接管未知场景，不逐帧纠偏。`FramePreparation.Tests -- --scale-only` 用真实 GLES 覆盖 16:10 Auto、80% 首进、重复挂载和恢复正常缩放。

## 3. 预加载、热身、VFX 池与资源生命周期

- **底层优化模式（`PreloadPolicy`）、后台 JIT 与热路径补丁**：
  - `PreloadPolicy` 按启动选择唯一模式：`android_low_level_optimization_enabled` 与 `android_optimization_{gles,combat_code,vfx,learning}_enabled` 均缺省开，不覆盖旧 `preload_*`；仅旧模式允许旧开关热更新。GLES `2d-v5` 私扫非 debug 场景、材质与独立 shader，不能在失败时退回完整场景解码；额外常驻 VFX 仅限 `WarmAssetPolicy.CombatEffects`，不得经学习列表或通用启动快照重新锁死房间专属资源。主菜单根直接持有背景；不要把整个 `MainMenuSet` 固定。房间收集成功后仅在单人遮罩内周期性 purge，不恢复独占 Dispose。
  - `FloorParticlePatches` 仅 114/115 的 Android GLES，`NTreasureRoom` 与 `NVfxParticleSystem` 分别核对自有 Ready、场景与 shader 指纹、节点和子资源；宝箱 18 位全关，其他七场景仅缩放位开。预热与发射共用同一检查和三采样器程序；不要给原始 `particles_floor_collision.gdshader` 放开独立扫描、替身或学习通路。`FramePreparation.Tests` 用 `STS2_FRAME_FLOOR_PCK` 指向相应原版 PCK。
  - `preload-gles.json` 仅同一预热指纹、GLES 和学习同时开启时重放。最多 32 条经过校验的 2D 材质键或本体独立着色器，启动完成后才采集；后台仅处理字符串和文件。禁止重放外部源码、资源指针或盲信旧 mask。回归 `CombatHotPath.Tests`、`RoomWarmup.Tests`，真机复查冷启动、重启、换 MOD、开箱及首次战斗。
  - 图鉴分帧不得在创建单个节点或 `AddChild` 中间让帧；取消后仍要收取已接受的 threaded request，禁止发布过期选择。验证快速切换/重开、全锁首屏、滚动筛选、方向导航中途接管、语言和缩放改变、普通 MOD 及性能记录开关。球池与普通 VFX 池分离，只复用已完成原版淡出和退订的视觉；手牌首战仅补池缺口。遮挡时只控制本次暂停的原生 Spine 更新模式，不禁用整棵子树。回归：`CardHotPath.Tests`、`AndroidSettingsMerge.Tests`、`CombatHotPath.Tests`、`FramePreparation.Tests`。
  - 后台 JIT 仅在主菜单与 ModelDb 就绪后运行。Mono 仅允许配套 `mono_sts2_prejit_method_v1`；CoreCLR 只对已闭合的安全候选调用 `RuntimeHelpers.PrepareMethod`，启动/总预算 3072/5500；不调用游戏、不在工作线程调 Godot/Harmony、不执行 `.cctor`。主线程按 `(Module, MetadataToken)` 快照 Harmony 排除和实际 owner 类型；学习只针对 `sts2.dll`，不得绕过声明方法和状态机排除。仅使用已冻结的存档元数据，不冻结配置或写模拟存档。
  - CoreCLR 复用现有 MonoMod `OnMethodCompiled`，只收游戏线程完成的编译，排除后台预热与分层重编译线程；仅用原生代码字节数估计优先级，不当耗时。`preload-jit-coreclr.json` 独立保留 1024 条；同上下文在 3072/5500 基础上等额增加实际准入的最多 1024 个热点和 384 个异步辅助，不挤掉原首回合和房间预算。回调禁止 IO、Godot 调用或保存原生地址。`FirstRunJitProfile.Tests` 需覆盖双宿主冷静态初始化和跨版本回放，`test-coreclr-harmony.sh` 用实际后端检查前后台隔离与重编译。
  - 单人 `characters=`、`Act=` 和本房快照只投喂当前角色/卡池、幕中怪物与本局/本房模型；先读活动实例，不冷生成 MOD 遭遇或卡池。MOD 白名单只来自 `GetLoadedMods()` 的 `assembly` / `assemblies`，不收动态或可回收程序集，不全扫 DLL。仅展开模型自己声明的实例构造器、方法与对应状态机 `MoveNext`，不为 MOD 闭合本体泛型族。MOD 上限为总预算的 1/5 且最多 1000 次，每个选择批次最多一半。
  - 普通 MOD 下 `TextLayoutPatches` 独立安装，卡牌 `ReadyPaths` / `Colors` / `Portrait` 按方法退避；`CanPlay` 查询复用继续关闭。原生 Spine 的生物 `_Ready` 与 `SetAnimationTrigger` 唤醒成对退避，其他 `_Ready` 独立检查；不动脚本化 Spine。手牌批处理、球复用、VFX 池不扩大准入。回归同时跑有 MOD、无 MOD 和已有 Harmony owner。
  - `CombatJitPlan` 1–2 个低优先级线程；启动最多 5000，选角/换幕每批 500、当前房间每批 200，进程累计最多 7000 个唯一尝试。房间资产优先，类型快照不能抢占加载时间片。实际能力/球依赖只解析当前模型自己的 IL；不要把泛型宿主当作该模型的引用。`preload-jit.json` 最多 2560 个真实游戏主线程 miss，沿用学习上下文签名；检查同配置重启、换包、补丁过滤、重复房间、并发提交和预算耗尽。`FirstRunJitProfile.Tests` 双版及配套宿主 `--mono` 均需通过。
  - 只统计成功启动的工作线程。资源不足时第二个线程失败保留第一个，此后单线程；没有可用线程则取消、清队列，不再接单或占用遮罩时间，也不能阻断 `StartupMemory.TrimAsync()`。`FirstRunJitProfile.Tests` 必须覆盖两槽创建和启动失败、重提、取消、其他异常传播；不能用后台准备失败推断整场战斗 OOM 的原因。
  - `LibraryGridPatches` 的 `NCardGrid.InitGrid` 在 111–114 无 `_lastFocusedHolder = null`，115 有；两种均须按真实 IL 验证，续行不得执行首轮清空。`HandBatchPatches` 在 1110/1130 的安装与转场调用条件须一致。缺费气泡只缓存场景，含延时释放和 `OwnerFreeingTween` 的活节点不加入池。
  - `IdleFramePacingPatches` / `IdleFramePacingPolicy` 在主菜单/可操作地图静置 5 秒后临时降至 24 FPS，输入恢复用户上限。`RunScenePatches` 只在已核对的 v0.115.0 单人路径增加绘制机会（不在 AddChild/Ready 中间让帧或跨线程操作场景）；地图路径流式查重保持原顺序和 RNG。`CombatListenerSnapshots` 仅在已核对 v0.115.0、首次主菜单 MOD 初始化后启用，线程槽最多留一份容量 ≤512 空列表，遇既有补丁/布局不符/Harmony 重建 `MoveNext` 时退回原版。
  - 选牌仅在已核对 111+ 单人原版界面准入。`DeckGridPatches` 共享 `LibraryGridPatches` 的原版行循环，限原版首次 Ready 的绑定窗口；重排、关闭、滑动和方向焦点不能看到半个 Holder。已经显示的牌可点选，方向导航启用时保持同步。外部枚举当前窗口或查询未就绪的牌时须同步补齐，性能探针不能触发这条路径。升级副本只可推迟到原版首次请求，不改 `CardModel` 或公开 `Create` / `RefreshOptions` 契约。`RewardDisplayWarmup` 不可调用奖励生成、重抽、绑定真实模型或提前标记已见，优先退避其他 owner、外部树观察者和替换场景。双版 `CardHotPath.Tests`、`RoomWarmup.Tests`、`FirstRunJitProfile.Tests`、`PerformanceRecordingSettingsTest`；真机对比首开/重开、重抽、取消再选、二次确认与可交互时刻。
  - 所有性能补丁文件同步维护在 `tools/android/stage-bundled-compat-packs.sh` 的 legacy 注入列表。回归：`AndroidSettingsMerge.Tests`、`CombatHotPath.Tests`、`FirstRunJitProfile.Tests`、`IdleFramePacing.Tests`、`AsyncSave.Tests`、`CardHotPath.Tests`、`MapSegment.Tests`。
  - `CardInterop` 与 `CardHotPathPatches` 一起加入 legacy 清单。手牌枚举必须保留独立有序快照和 MOD 派生对象；输入信号只释放调用方创建的临时 Variant，不释放事件或借用节点。重入回调不得覆盖外层参数。回归：`CardHotPath.Tests`、`MobileHotPath.Tests` 双形状、`FramePreparation.Tests/Main.CardInterop.cs`（真实 GLES）。
  - `CombatQueryLists` 仅合并已核对的手牌与角色查询末尾两次 LINQ 调用；保留原谓词、逐次 getter、独立结果和自定义序列路径。`CombatListenerSnapshots` 仅在原版迭代器正常耗尽后归还私有存储；运行中、提前释放、异常均不可提前归还。底层优化允许外层工厂仅有 postfix 的包装，不能改写包装本身或跳过 MOD 的容量查询；run 与 combat 的 `MoveNext` 各自判冲突，禁止跨调用复用任何模型或可出牌结果。性能记录只观测无外部 owner 的方法，不挂载到 `CanPlay`、`UpdateCard` 或 `UpdateVisuals`。回归：各版 `CombatHotPath.Tests -- --queries-only` 与完整 `CombatHotPath.Tests`、`CardHotPath.Tests`。
  - `RitsuHookFilter` 只在首次主菜单、底层优化启用、已知游戏和已激活的 RitsuLib 索引形状下安装。保留 `CanFilterQuery` 的原始拒绝分支；仅游戏线程、在原 `DetourGate` 下确认未完整加载集合非空且全为静态程序集时省去动态扫描。动态或混合待检查、阻断解除、其他线程及外部补丁须走原逻辑；不缓存过滤结果，不改程序集注册、BaseLib 或监听器。
  - RitsuLib 版本只用于诊断，不能以版本表代替行为检查。仅跳过 `CanFilterQuery` 中拒绝判断前的动态集合重扫，不跨过相邻回调；若上游已提前拒绝或重扫本身增加静态恢复，保留原逻辑。用官方变体包与相应原版引用，逐 ABI 独立进程跑 `CombatHotPath.Tests -- --ritsu <compat/基线/STS2-RitsuLib.Runtime.dll> <原版引用目录>`。真机双隔离对比仅 RitsuLib 与加 BaseLib，核实初始化及 `RitsuLib static listener filter fallback enabled.`；`pending_at_install` 仅为主菜单快照，不代表永久阻断。按相同出牌序列比较可见战斗 P99、超 50 ms 帧和主线程分配，不能只看启动器勾选或整局平均 FPS。
  - 场景 GC 只在成功加载且 `AbstractRoom.Enter` 成功后、单人当前房间且遮罩仍不透明时补判增长。拒绝过期房间和已发生大回收的窗口；沿用 VM 票据，80 ms 是请求收尾的阈值而非暂停上限。不可在 VM 拒绝时补一次同步 Full GC。回归：双形状 `FramePreparation.Tests`（含 `STS2_FRAME_REFERENCE_DLLS`）和 `CardHotPath.Tests`。
  - 战斗代码扩展只能取真实 IL 的直接调用、闭包与原版值类型异步状态机对应的白名单 CoreLib builder；跳过已有 Harmony owner，按实际 handle 去重，不凭 token 合并泛型。学习文件 schema 2 可记录游戏状态机 TypeDef 提示，必须反查声明并重新过补丁过滤；同游戏 MVID 跨上下文只排序，不增加根或重存旧记录。入手提权每型一次最多 32 个。等待按绘制让帧、检查任务实际退出而非队列已空，限启动进度及 `Opaque()` 单人战斗，禁止在游戏线程 Join。
  - `Engine._sts2_gles_input_owner` 只有明确外包（2）才排除启动私扫和独立 shader 重放，未知（0）、本体（1）、旧引擎仍要求验证，不放行失败。指纹包含必需输入集合和 MOD 上下文。首次战斗观察者仅从实际已装的 prefix/postfix 取 MVID 和方法号，按可用 MOD 白名单和原预算筛选，禁止预执行或为取补丁做全域反射。回归 `CombatHotPath.Tests -- --gles-only`、`RoomWarmup.Tests`、`FirstRunJitProfile.Tests` 及同配置 GLES 真机冷/热启动。
  - 学习上下文同时计入实际大小写回退文件、附加入口的文件名、长度和时间。`canvas-primitive.patch` 补齐默认画布 `USE_PRIMITIVE`，默认画布须在同键延迟材质之后、发布票据之前准备，不对任意材质批量扩展；重启需见 `GLES precompile cache hit`，只看 `source=0` 不能证明跳过私扫。CoreCLR 另按首击实测的预测和统计类型查本模块声明方法，限启动预算 1/8 和 MOD 预算 1/2，不遍历 DLL、不读外部 token、不执行方法，仍排除已有补丁与初始化器。
- **普通 MOD 的转场边界**：
  - 只读当前模型、逐模型隔离异常。原版 slug 和硬编码推断不用于 MOD；卡牌只在 `_pool` 已有值时读 `AllPortraitPaths`，不解析 `Pool`。怪物只看声明视觉，严禁读 `MonsterModel.AssetPaths` 构建招式；只用已生成槽位、声明的可能怪物与 `_backgroundAssets`，不生成房间或消耗 RNG。MOD 角色等共享资源随 `Reset` 清掉保留标记，房间资源走原版淘汰。每局计划最多 128 个 MOD 共享类型、本房 64 个，声明路径序列最多 64 项，遵守单人、遮罩和微秒截止时间。
  - 通用路径准入与学习准入分离：安全 Unicode `res://` 允许 `mods/` 和独立包根，拒绝控制字符、反斜杠、穿越、`user/`、`scenes/debug/`；两种模式学习读写均只放行 `WarmAssetPolicy.CanPin` 的通用本体路径。GLES 冷扫只限 `scenes`、`materials`、`shaders`。选角、幕、房间原版集合完成后最多 35 ms，战斗缓存优先段也受转场前 35 ms 限制，补加载只用剩余预算。按实际缓存实例去重，不持有资源，不得把被截断的延迟材质标为完成。
  - `RoomVisualWarmup` 只看房间计划中已缓存的场景及已挂载角色，不执行 MOD 脚本；`AnimatedSprite2D` 从活体或 `SceneState` 读取当前动画第 0 帧，不改播放位置、不给替身附脚本、不做跨房间 pin。回归：`RoomWarmup.Tests`（同版原版引用与 target 编译常量，默认及 `--no-vfx`）、`ResourceSafety.Tests`、`AndroidSettingsMerge.Tests`、两种形状 `FramePreparation.Tests`、`SpineWarmup.Tests`。
- **同步启动预热与帧预算**：
  - Vulkan 的常用命中粒子在主菜单启动遮罩内分帧准备，不依赖战前 Spine 采样剩余时间、GLES 开关或功耗档。仅在战斗特效缓存开启时遍历已缓存的标准命中场景，子场景默认值与父级覆盖都要处理；不实例化场景、不发射粒子、不改动共享材质。回归 `FramePreparation.Tests` 与 Android 首次打击帧、奖励和跨房，核对 `vulkan.particles` 与 `engine.instantiate`。
  - 通用/主菜单与学习/实战补全资源在 Godot 主线程用 `ResourceLoader.Load`，通用/主菜单按约 2 ms 时间片让帧；VFX 同步加载/实例化/释放并逐项让帧；**禁止**加 `Task.Run` 场景操作。
  - `RuntimeAssetLoadingPatches` 的时间、总数和各阶段配额由所有 `AssetLoadingSession` 共享（约 2ms 协作时间预算，各阶段最多 8 项），VFX 在途轮询与逐项出队分别计费；不伪造空队列、不改错误处理/在途上限/VFX 串行语义。已核对版本成功加载 run/act/room（含同步缓存命中）留出绘制机会，失败和取消直接传递。
- **开关协议（`LifecycleAndPerformancePatches`）**：
  - 默认开启：`preload_enabled=true`（总开关不改写细分项；关预加载时只在 `PreloadManager.LoadAssets` 拦截返回空完成态 session，**不能**跳过外层 `LoadAssetSets` 淘汰）、`preload_startup_common_enabled=true`、`preload_startup_main_menu_enabled=true`、`preload_runtime_enabled=true`、`preload_protect_warm_cache_enabled=true`（过滤 `AssetCache.UnloadAssets`/`UnloadMissedCacheAssets`，卡牌 banner/frame 与 blur/mask `ShaderMaterial` 额外固定 pin）、`preload_learned_assets_enabled=true`。
  - 默认关闭：`preload_menu_hotspots_enabled`、`preload_vfx_mode=off`、`preload_vfx_tree_warmup_enabled`（`scope=safe|all`，`safe` 含 `vfx_shiv_throw`/dagger，小刀/匕首至少跑 12 帧覆盖 ~0.15s impact，`all` 遍历 `res://scenes/vfx/**/*.tscn` 填充 `<files>/shader_cache/**.cache`）、`preload_vfx_retain_cache_enabled`、`preload_combat_animation_warmup_mode=off`（`off/safe/all`）、`preload_combat_hit_effect_warmup_enabled`（0 音量触发受击 FMOD 加载 sample data，日志输出 `hit_effects`/`hit_audio`）、`preload_combat_code_enabled`、`preload_shader_mode=off`、`preload_gameplay_assets_enabled`、`preload_render_warmup_enabled`。摘要日志区分 `resource_only`/`tree_warmed`/`tree_ineligible`/`tree_failed`；隐藏诊断字段：`preload_debug_enabled`。
  - **学习缓存（`LearnedWarmAssetStore`）**：写入 `<files>/launcher/preload-learned-assets.json` schema 2 单一快照，最多 512 条，绑定 profile/game/mod 路径、游戏与 compat MVID、已加载 MOD 顺序/版本与文件长度/mtime，同目录临时文件原子替换；上下文不符重新学习。
- **VFX 池（`CombatVfxPoolPatches`）**：
  - 仅当前战斗房间正常播放结束的原版白名单：伤害数字(16)/命中火花(8)/小刀(8)/大斩击 `NBigSlashVfx`(2)/火焰爆发 `NFireBurstVfx`(2)；超额照常创建，不扩通用白名单、不自动枚举其他 VFX、不接管卡牌/角色/Spine/AnimationPlayer/启动预热备件。
  - 租约靠原版 async `ExecutionContext` 隔离（旧 continuation 不释放新租用）；外部移除走原版销毁，离房释全部空闲；带未知子脚本或其他 Harmony owner 改工厂/生命周期/tint 时 opt-out；小刀材质每实例独立，斩击/火焰维持 `SelfModulate`；归还停发射关旧 CTS，重租复位视觉后重 Ready/Restart/新 CTS。Godot `StringName` 必须到 `NGame` Ready 后创建。
- **战斗动画副本预热（`CombatAnimationWarmupPatches` / `SpineWarmupPreview`）**：
  - 逐角色构造新原生 `SpineSprite`（共享只读 skeleton data/material，复制 skin attachment map 与渲染属性），在临时全屏遮罩后采样（`all` 每角色上限 128 项）；**禁止** `Duplicate()` 后剥离子树，清理只释预览根节点；所有 native 调用与专属 binding 释放在主线程，借用 binding 不得 Dispose，`TreeExiting` 先释专属 binding 并拒后续采样；**禁止**调活体 `SetAnimationTrigger()` 或修改活体状态；缺 Spine 合约跳过不回落活体。
  - 回归：`port-mod/tests/SpineWarmup.Tests/run-native.sh`（Godot 4.5.1 .NET + .NET 9 + Spine 4.2 GDExtension，真实 OpenGL/Xvfb）。
- **实验性离树绘制替身预热（`RenderReplicaWarmup` / `RenderWarmupPatches`）**：
  - 开关 `preload_render_warmup_enabled=false` 只依赖 `preload_enabled`，不隐式互锁其他项。
  - 从离树静态 VFX 与当前战斗只读抽纯原生替身，每批最多 8 项在不透明遮罩后真实绘制；源节点不进树、不改活体、不复制脚本；材质与采样器继承止于非 CanvasItem、CanvasLayer 与 top-level 边界，隔离 `GPUParticles2D` 默认 3D process material 归一化；保留进程级渲染资源 pin，跳过骨骼/未知几何；日志提交/post-draw 不得报告为 GPU 完成或缓存落盘。
- **资源生命周期纵深防护**：
  - `AndroidAssetCacheLifecyclePatches`：后置拦截私有 `AssetCache.RemoveAndGetResource()` 返回值，保留原版索引移除与 missed set 清理，阻止 `UnloadAssets`/`UnloadMissedCacheAssets` 显式 `Dispose()`，让无引用对象交 Godot `RefCounted`/GC 自然释放；不改变预加载范围或 512 上限。
  - `UiScalePatches`：静态缩放订阅在 `TreeExiting` 立即退订、重进树恢复、重复 Ready 不重复订阅；不得为掩盖滞留恢复全局强 Dispose。
  - `AndroidParticlePreprocessPatches`：仅战斗背景/先古初始化后遍历已知瀑布巨人与欧罗巴斯背景，缩短标准材质、非 burst/one-shot/trail/sub-emitter 持续环境粒子超过两周期的 preprocess（保留至少一周期与原相位），不全局 patch 粒子。回归：`port-mod/tools/test-resource-safety.sh`。
  - `TransitionMaterialPatches`（复制 `NTransition` fade/fight `ShaderMaterial`）与 `MapDrawingSceneCachePatches`（`v0.107.0-beta`/`v0.107.1`/`v0.108.0` 自持 `map_line_draw`/`map_line_erase` 的 `PackedScene`）作为 owner 纵深防护保留。
- **性能记录遮罩**：选角后 `RoomFadeIn` 只归零 `threshold`，不会移除角色内嵌 shader。`FrameMask` 只在 shader 切换时核对代码指纹，逐帧读取阈值、背景和扫掠；不能凭子资源路径、`InTransition` 或房间类型推断透明。`FrameMaskPolicy` 证据位与 `FrameState.describe` 顺序一致，只追加。回归时将 `STS2_FRAME_TRANSITION_MATERIAL` 指向解包的 `materials/transitions/fool_transition_mat.tres` 或其他原版角色转场文件，检查实际像素与遮罩端点。
- **`FramePreparation.Tests` 回归注意**：使用官方 Godot 4.5.1 .NET 真实 renderer（RenderWarmup/GLES 像素/CrystalSphere/Particles 检查**不能**用 `--headless`，无显示器用 Xvfb/Mesa）；Linux Ekyso Harmony 需 `LD_PRELOAD=libgcc_s.so.1`；`STS2_FRAME_REFERENCE_DLLS` 可传分号分隔原版 DLL 仅做只读 Cecil 合约检查；v0.113+ 宝箱/渲染加 `-p:Sts2Target1130=true -p:TreasureHolderLayoutShape=true`（普通旧形状仍须通过）。

### 功耗优化

- `PowerOptimizationPolicy` 读取同一启动快照，按实际程序集 MVID 和实时 MOD 状态判断。`PowerTextCpu` 只注册原版共享的九种纯色效果，核对 IL 与脚本；未知、动态、脚本变更均须保留时钟。先装 `HandAnimationSteps` 再装 `PowerHandCpu`；`PowerTweenCpu` 不得跨其他监听器合并等待。`PowerIntentCpu` 只在同一次 v115 普通攻击意图刷新里复用，收到状态通知立即丢弃。`PowerMapPathCpu` 只合绘不动的原版地图点，不拦截创建、手绘、旅行或随机数。格子共享检查不取代逐牌着色和交互验证。用 `CombatHotPath.Tests` 核对原版，`FramePreparation.Tests` 两布局、缺省/关/开和原版 PCK 核对像素、失效、重入与事件顺序。
- `PowerShaderWarmupCpu` 保留 GLES 主包来源、正文、宿主和实际生成程序键检查，不按路径放宽。特效私有材质只能在原节点与发射器均销毁、源和参数一致后复用。后台静音提交成功且应用暂停后才允许暂停确认归属的普通音乐总线，恢复只释放自己的暂停；战斗、外接、未知路由不操作。`TYPE_TELEPHONY` 是通话端口，不计作媒体输出；仍须至少一个已知内置输出。`AndroidAudioLifecycle.Tests` 覆盖失焦、暂停、恢复顺序与路由，真机还要观察首声与恢复。
- 地图合绘不能因开场章节横幅自行退树而永久失效；进入绘图工具、地图父层迁移或路径变化时须恢复原绘制。检查 `Main.PowerMapPathCpu.cs` 及无 MOD 真机 `map dots` 日志。

- `PowerShaderCatalog` 仅接收实际 `Shader.Code`（LF）的 SHA-256；VisualShader 用 Godot 生成结果，`#include` 还要核对实际 `ShaderInclude.Code`。跨版本共用正文、按混合模式区分变体；来源与宿主结构独立检查，禁止用路径代替内容、改写共享资源或订阅全树来补覆盖。`PowerSavingArt` 仅遍历已审计工厂、宿主和原版嵌套场景，不能遍历真实卡牌所在的子视口、改写 Spine 槽或就地修改粒子过程材质。`PowerSavingUi` 保留菜单输入拦截、原版补间和受伤重播；`PowerSavingScreens` 与 `PowerSavingEffects` 对显式拷贝和消费者一并处理，灰度层移至已存在的子视口合成，额外内容恢复原边界。
- 省电变体优先于普通兼容替换；原版和省电程序分别按实际画布用途准备，GLES 缓存和学习指纹包含启动省电开关。`FramePreparation.Tests` 可用 `STS2_FRAME_POWER_PCK` 指定本地各版原版 PCK（缺省复用 `STS2_FRAME_FLOOR_PCK`），真实 GLES 对照菜单、红边、读屏、嵌套卡牌、MOD、内容修改、预热与实例隔离。无原版输入时仍验证变体绘制与错误正文拒绝。实机核对菜单开合和点击、低血重播、攻击与异常卡、不同暗港图层及瀑布、兼容开关切换、冷缓存重启。

- `PowerSavingBackgrounds` 只处理原版背景工厂、菜单和先古背景。`PowerParticles*` 按宿主、贴图、发射器和过程材质形状选择跨版 CPU/GPU 密度或运动变体。只在首次播放前调整实际 `Amount`，既有 Spine、背景和复用发射器不得叠减；持续环境 GPU 配合插值，CPU 仅有原生插值时限频，极短寿命及一次性效果不改步长。所有者和素材来源须校验，漂移/弹道仅浅复制匹配的过程材质，不动共享曲线、原版控制器缓存和回能兼容。GLES 准备两类程序，不改变原生粒子批量预模拟资格。
- 不得全局 patch 粒子 setter；喷射、蒸汽仅替换形状验证通过的事件赋值，保留次数变化、信号与重启顺序。卡牌拖尾只调整初值，金币、治疗、蓄力、动态宽度、子发射器链、轨迹、等待 `Finished` 的命中/格挡/地火/仪式兽等必须跳过。`FramePreparation.Tests` 的 `--power-only` 配合原版 PCK 检查粒子模拟、动态赋值、原生绘制、共享隔离与重复入树；手测沙瀑水花、喷油、事件与卡牌。
- `PowerSavingEffects` 按已知场景和材质减少非必要读屏，不依赖着色器兼容开关，不改共享资源。上述文件都需在 legacy 清单中。用 `FramePreparation.Tests` 两种形状分别在未设置 `STS2_FRAME_POWER_SAVING`（缺键默认开）、`0`（显式关）和 `1`（显式开）下跑真实 GLES。真机对照同帧率的普通战斗、无厌沙虫、帝皇蟹、攻击特效和关闭后重启。
- `PowerSavingLights` 仅简化暗港已核对的原版反射，Soul Fysh / Lagavulin Matriarch 仅在对应房间槽位复用 01_a、04_a/b。粒子混合组不能去裁剪，保持原水光 UV 与时间，拒绝的组不能再被通用火焰路径改写。`PowerSavingScenery` 复用密林连续三层静态底图，同一目标可合入 03_a/b 的静态绘制，不隐藏父节点或冻结实时雾层；增删子节点、换图、缩放和显隐变化必须失效，失败回前三层或原绘，离房释放唯一目标。两项随真实 GLES 回归核对像素、绘制数、资源隔离和退出。
- `PowerMapDrawings` / `PowerCardIntent` 只调度原版子视口，不暂停上层逻辑、不遍历卡牌场景。未知版本、MOD 或额外消费者保留原路。`FramePreparation.Tests` 需覆盖载入、多人同步与擦除，预览切牌、父级显隐、重新入树和恢复后首帧。两文件同步 legacy 注入清单。
- `PowerWorldLayers` 只重挂暗港普通房间远景 00 的画布 RID，01 只取底图，灯光和角色仍实时绘制。以 `PowerSavingScenery.EffectiveSize` 计算 75% 目标，稳定时 24 Hz；换图、显隐、移除或脚本变化还原。`PowerCardFaces` 仅缓存静止格子中连续的普通插画和卡框，最多 24 张、8 MiB、每帧两张；滚动、费用/文字覆盖、缩放、着色与回池不可留下旧内容。
- `PowerUnderlay` 仅在无 MOD 单人战斗已经暂停且背板稳定时复用战场，不冻结处理、输入、前景或整个根视口。只在实际捕获期间持有房间 `_sts2_combat_snapshot`，`CombatSpineVisibility` 不把暂时退出画布当成离屏。关闭、过渡、失焦、尺寸或归属变化必须恢复。三类文件同步 legacy 清单；`FramePreparation.Tests -- --power-only` 覆盖两种布局、真实场景和像素、模拟输入及重入，另跑 `CombatHotPath.Tests -- --visibility-only`。
- `PowerSavingSpine` 覆盖原版与普通 MOD，精简的是随角色挂载的装饰效果，不动骨骼时间轴、槽顺序或攻击信号，不可批量清空 `SpineSlotNode` 材质。开关与预热、遮挡暂停独立；`FramePreparation.Tests` 需覆盖 MOD 效果与重复挂载，`SpineWarmup.Tests` 需检查多插槽前后遮盖、完全透明后重新显现、120 Hz 姿态、一次命中/完成及材质切换。原生合批另看 [构建护栏](build-runtime-and-verification.md)。
- `SteppedFireMix_dark` 的逐像素扭曲决定火焰轮廓，不能被 Spine 装饰简化、普通功耗材质或预热替身替换。保留原版或完整 `stepped_fire_dark_compat`；`FramePreparation.Tests` 带 `STS2_FRAME_POWER_PCK` 对照战斗与商店两相位像素。不要因此停掉粒子、骨骼或其他火焰变体。

## 4. Shader 兼容与 Maleoon 降级（`ShaderCompatibilityPatches`）

- 仅在 `shader_compatibility_mode` 开启时生效：`NGame._Ready` 后按开关订阅单节点 `SceneTree.NodeAdded`，同批节点在父子 `_Ready` 栈结束后的 idle 回调合并处理；关闭退订清队列；设置变更由 canonical display apply、游戏内开关、DevTools apply 同步刷新；**禁止**恢复 `Node.AddChild`/`AddChildSafely` 双重递归扫描（仅初始/启用允许一次遍历）。
- 独立 shader 按 `res://` 精确路径替换，内嵌 VisualShader 按审计代码 SHA-256 且限定 `res://scenes/`、`res://images/`、`res://shaders/`（`res://mods/`、`res://user/` 不命中）；原版材质不原地修改，每节点副本隔离；**明确排除** `canvas_group_mask_blur.gdshader`（古卡遮罩）与 Spine material slot。
- 非 v113 target 同步修 `NMainMenu`、`NEpochSlot`、`NRadialBlurVfx` 缓存材质及 `NCard.Reload` 赋值边界（v113 保留原版 atlas-aware `uv_region/radius_scale` blur）。
- `NCrystalSphereMask` 必须在 deferred `NodeAdded` 中沿用 `ReplaceCachedField` 同时重绑 `_material` 缓存与自身 `Material`（否则 `_Process`/`UpdateMat` 继续写旧材质致已揭示内容仍被遮挡）。回归：`FramePreparation.Tests/Main.CrystalSphere.cs`。
- **Maleoon 回能火星降级**：同受 `shader_compatibility_mode` 控制，**仅限** Android + `RenderingServer.GetCurrentRenderingMethod()==gl_compatibility` + adapter 含 `Maleoon`。在 `NEnergyCounter.Create()` 返回首次进树前按原版铁甲能量计/front/embers 完整场景路径/内嵌材质/one-shot/无自定义脚本核对，只浅复制该发射器的 `ParticleProcessMaterial` 关 `TurbulenceEnabled`；禁止原地改共享材质、深复制曲线/纹理、全局关 turbulence 或停用 VFX；Vulkan/非 Maleoon/MOD 场景/offline bootstrap 不应用。回归：`FramePreparation.Tests/Main.Particles.cs`（桌面 OpenGL 不代替 Maleoon 真机验证）。

## 5. Android 音频约束

- **正常播放**：仅 `GodotMixerHost` 可用、原版音频代理及 `Master.bank` 命中且有 `_sts2_audible_v1` 的组合启用播放桥。`bus:/master/music` 上仅允许跳过固定形状、精确 0 dB 的 A 低架，不动 B 高通、Limiter、其他音效或播放时间轴。不能以静音路径数据作为有声收益。测量需核实 FMOD 总线非零、非 mute、音乐和环境事件未虚拟化，并按首章分支比较。退树或晚加载 MOD 释放自身优化；缺旧接口时保留原音频。

- **系统外放静音时的 FMOD Mixer**：仅 `PowerAudioCpu` 原版准入通过后订阅 `GodotMixerHost`。信号 `android_silent_speaker(int)` 只有 `1` 可以接管 `bus:/master` 的独立 mute 位。不得通过暂停、写 volume、跳过事件、停 Studio 更新或改变采样率/缓冲区实现。不可接管已静音、已暂停、非原总线；未知输出、失焦、退树、脚本替换、MOD 接管时只撤销自身持有的 mute。保留后台静音和音乐暂停的独立归属。`Main.PowerAudioCpu.cs` 测重入和退出；真机 `Android mixer:` 配合两条首章音乐分支、Perfetto 的 `FMOD mixer`/`FMOD stream` 分线程核算，不将不同曲目的单次比较当作节电比例。

- **前台 FMOD（`PowerAudioCpu`）**：首菜单、已知版本、无 MOD、功耗开启、原包 `audio_manager_proxy.gdc` 和 remap 匹配才可安装。原生单监听器须已经提交相同变换且未被锁定；移动、退树和换脚本时只撤销自身持有的锁。仅无参数 `PlayOneShot` 省去空字典和参数遍历，保留原音量（含静音预热）、缺失事件诊断、每次创建/播放/释放、参数重载及循环语义。不得限频 `FmodServer.update()`，不得跨 bank 缓存事件或描述。回归 `FramePreparation.Tests` 的 `--power-only`、`AndroidAudioLifecycle.Tests`；真机以 `Android foreground audio` 与 FMOD 线程 Perfetto 对照核实。

- **FMOD 2.03.06 三件套**：core、Studio 与 Godot release 桥必须作为配套单元同步（构建前 SHA 校验，拒绝 2.02 或混搭，移除依赖未打包 `libfmodL` 的旧 debug 桥）。
- **JNI 合约（`tools/android/fmod-shim/org/fmod/FMOD.java`）**：同时提供 `getDevices(int)` 与旧 `getAudioDevices(int)`，一致过滤 remote-submix（type 25）；USB/蓝牙/有线输出增删须**同时**通知 `SetOutputEnumerationChanged` 与 `OutputAAudioHeadphonesChanged`（输入通知失败不挡输出通知）；保留默认媒体路由，不强扬声器、不启通话 SCO；BLE/助听禁用低延迟；重复 `FMOD.init` 幂等，close 后旧 callback 不影响新会话。
- **`audio_compatibility_mode`**：`GodotApp.onCreate()` 在 native FMOD 初始化前读当前 profile settings 写入 shim；开启后 `supportsAAudio()`/`supportsLowLatency()` 返 `false`，需重启生效，不控制后台静音。
- **后台静音（`AndroidAudioLifecyclePatches`）**：独立注册，`NGame._Ready` 后仅 patch 原版 `NMuteInBackgroundHandler` 自己声明的 `_Notification`（不得提前 patch 继承的 `_Ready/_Process`）。按 `PrefsSave.MuteInBackground` 立即设 FMOD/Godot 音量并调 `FmodServer.update()` 提交命令（不依赖停帧后无法完成的 Tween/deferred）；仅 application resumed + application focused + window focused 全满足才恢复最新 `SettingsSave.VolumeMaster`。不改用户音量、不恢复固定音量、不手调 `GodotLib` 焦点、不重建 viewport；offline bootstrap 不含此 patch。回归：`port-mod/tests/AndroidAudioLifecycle.Tests`（`HarmonyReferenceDir` 指向 `android/assets/dotnet_bcl`）。

## 6. 窗口显示与生命周期硬约束

- **完整性能面板**：`Render` 使用 `DisplaySettingsPatches` 提交后的实际目标（含战斗、恢复与 native 回退），尺寸无效或恢复失败显示 `unknown`；不能取窗口、逻辑视口或设置预设代替，也不能逐帧回读。`Window` 单列。Godot 4.5.1 回归：`"$GODOT_BIN" --headless --path port-mod/overlay --script ../tests/PerformanceOverlay.gd`。

- **唯一写入者（`DisplaySettingsPatches`）**：根 Window 的 `ContentScaleMode`/`ContentScaleAspect`/`ContentScaleSize` 唯一写入者，始终 `CanvasItems`；逻辑 owner 优先级 `PortraitCompat > FixedAspect > UiScaleAuto`。仅显式 `android_screen_rotation_mode=portrait` 启用 `PortraitCompat`（`Expand`、1080 宽按 native 短/长边算高，不改写画面比例与 `user://ui_scale.cfg`）。owner 必须在任何 Window setter 前发布，setter compare-before-set，保留 `_isApplyingDisplaySettings` 重入保护与 single-flight deferred 队列；**禁止**其他 patch 直接写 `ContentScale*`。
- **动态渲染分辨率（`fullscreen_render_size`）与战斗降分辨率（`android_combat_render_scale_*`）**：不接管逻辑 `ContentScale`。所有高层 `CanvasItems` setter 完成后，从 `GetVisibleRect().Size × abs(GetStretchTransform().Scale)` 重算 native attachment `A`，按 uniform Expand 换算同比例实际目标 `R`（自定义边长上限 `max(4096, native 长边)`），再且只再调 `RenderingServer.ViewportSetRenderDirectToScreen(false)`、`ViewportSetSize(R)` 与 renderer-side `ViewportSetGlobalCanvasTransform` 补偿；**禁止**写 `window.GlobalCanvasTransform`。`0x0` 必须显式恢复 `A` 与原 server canvas transform。`android_combat_render_scale_enabled` 默认关闭，配套比例 `android_combat_render_scale_percent`（默认 `80`，范围 `50–100`）；仅在开启、横屏、自动 `0x0` 且实际战斗同时满足时按比例缩放 renderer 目标，战斗结束/Reset/离房按战斗归属恢复，resize/resume 重算，不改变 Window/输入/Surface/显式预设/特效或动画。Window `SizeChanged`/resume/Ready/resume repair 后幂等重投（缓存仅用于日志，不跳过生命周期重投）。回归：`ScreenRotationSettingsTest`、`AndroidSettingsMerge.Tests`、`test-resource-safety.sh`。
- **Java / Surface 隔离红线**：Java **禁止**传 `--resolution`，**禁止**调 `SurfaceHolder.setFixedSize()`、`DisplayServer.WindowSetSize()`、`ViewportAttachToScreen()` 或 `GodotLib.focusin/focusout`。`global_scale` 独立为 `ContentScaleFactor`，`ui_font_scale_percent` 独立。
- **`UiScalePatches` 与 `NGame._Notification`**：`UiScalePatches` 只供 `UiScaleAuto` 目标 Size，`NGlobalUi.OnWindowChange`/`NMainMenu.OnWindowChange` prefix 只抑争写并请一次 deferred 重算。`NGame._Notification` 显示路径仅响应 `NotificationApplicationResumed`（**禁止**把 `NotificationWMWindowFocusIn`/`NotificationApplicationFocusIn` 加回同步 viewport 重建），`ApplyRuntimeDisplaySettings()` 只允许一次 `NGame.ApplySyncSetting()`，每个 resume generation 最多 compare-before-set 修复一次并只读终检，禁止循环重建 viewport。
