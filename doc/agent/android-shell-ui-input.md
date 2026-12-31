# Android Shell UI、输入、工具页与 GodotApp 护栏

本文件面向修改 `android/src/com/godot/game/` UI、输入控件、工具页、`GodotApp` 生命周期、设置协议或应用内快捷面板的代理与维护者。Steam/Workshop/Payload/MOD 存储见 [`steam-payload-and-mods.md`](steam-payload-and-mods.md)。

## 1. 包名、入口与通用弹窗/布局规范

- 双运行时在启动配置中选择，`instance.json.use_mono` 缺省为 false，单运行时包隐藏选择但编辑不清除偏好。准备令牌必须绑定选择，游戏启动通过校验后才设置进程级 VM；不可在 Application 初始化时锁定。测试 `LaunchProfileEditorRuntimeUiTest`、`LaunchProfileRuntimePersistenceTest` 和 `CompatLaunchReadinessTest`。

- **Java package vs `applicationId`**：Java package 保持 `com.godot.game`（C# helper 和 patched runtime 默认找 `com.godot.game.GodotApp`）；实际 `applicationId` 在 `android/gradle.properties` 中为 `com.megacrit.sts2re`。改 `applicationId` 须同步 shortcuts、FileProvider、manifest、Gradle 与所有硬编码包名。
- **默认入口**：`GameSettingsActivity` 是默认 `LAUNCHER`；设置页“桌面图标启动后”偏好可在向导完成且 payload 就绪后自动走 `launchGame()` 直启游戏，默认打开附加设置。
- **Edge-to-Edge 与响应式布局**：
  - 手机启动器锁竖屏，平板/大屏启动器使用系统方向；横屏时主 shell 从底部导航切到左侧 Navigation Rail，内容经 `ExtraSettingsUi` 响应式最大宽度容器居中（首页双栏、设置/关于双列、其余页至少居中限宽）。
  - launcher/工具页统一使用 `SystemBarInsetsHelper.enableEdgeToEdge()`（`decorFitsSystemWindows=false`）按 scaffold 分区直接消费 `WindowInsetsCompat` 的 `systemBars|displayCutout`（输入页用 `applySystemBarPaddingWithIme`）；**禁止**用几何 overlap 测量或 `status_bar_height` dimen。工具页顶栏优先布局内 `MaterialToolbar`/自定义 View，不再依赖 `action_bar_container` 内部 id。
- **Material Symbols 图标**：统一使用 `tools/android/generate-material-symbol-vectors.py` 从 bundled `android/res/font/material_symbols_rounded.ttf` 离线生成的官方轮廓 vector drawable（`android/res/drawable/ic_ms_*.xml`），运行时由 `MaterialSymbols` helper 加载；**禁止**恢复运行时 icon font ligature 渲染（MIUI 关闭优化等 ROM 会显示原始 glyph 名称）。改 glyph 映射后须重跑生成脚本与 `--check`。
- **普通长内容 Bottom Sheet**：统一通过 `ScrollableBottomSheet.setContent(dialog, content)` 展示。短内容按内容高度，长内容由窗口约束下的单个 `NestedScrollView` 滚动，48dp 顶部手柄固定在滚动区外；正文关闭 nested scrolling 且 sheet `draggable=false`，到顶/到底拖动与 fling 不得降下或关闭面板。只有从手柄开始的纵向下拉才取消（取消/横向/多指不关闭），手柄支持点击与无障碍取消。**禁止**叠加固定 420dp/屏幕百分比子滚动区或在 `OnShow` 重开 body dragging。预加载详情保留首次上滑展开协议。覆盖版本详情、配置编辑、缺包推荐、设置单选、Steam 云模式、MOD 分组/告警、文件操作。回归：`ModalScrollingTest`。
- **自定义 Material 输入/列表 Dialog**：统一使用 `ExtraSettingsUi.scrollableDialog(context, [message,] content)`，说明与表单在同一有界滚动区，标准标题/确认/取消按钮留在区外，`create()` 设 `ADJUST_RESIZE`，上下背景 inset 为 24dp（避免默认 80dp 在大字体 + IME 下挤空正文）。**禁止**叠加固定高度列表或把长说明单独放进 `setMessage()`。普通内建 message/items 对话框和已有完整滚动正文不重复包裹；检查器继续使用 Material theme wrapper，不启动 native Godot 做宿主回归。回归：`ModalScrollingTest`（覆盖英文 200% 字号、窗口缩小、末项/末行光标、过滤保留勾选及无效配置反馈）。

## 2. 内置全键盘、悬浮键盘与悬浮鼠标

- **外设操作（PC 模式）**：`android_input_mode` 仅 `peripheral` 启用，其余按 `auto`。`GodotApp` 与 full compat 各自启动时取快照，不随恢复/热设置改变。仅暂停内置键盘、自动弹出与悬浮键鼠，保留手动系统键盘入口；操作预设、触控选项和表情置灰但不改值。回归：`PeripheralInputSettingsTest`。

- **交换手柄 A/B 和 X/Y**：与 PC 模式和预设独立。仅对已连接手柄提供开关，按 Android 设备描述符记在本机 `sts2_extra_settings.android_swapped_gamepad_descriptors`，默认空，不写入存档。操作页挂载期间监听插拔，离开时注销。`GodotApp` 创建引擎前传入启动快照。回归：`PeripheralInputSettingsTest`、`GodotInputSourceHostTest`。

### 2.1 内置全键盘（`android_builtin_full_keyboard`）

- 默认关闭，位于“设置 → 操作”，写入当前 profile 的 `settings.save` 且必须保留在 `AndroidSettingsMerge` 白名单。
- 组件：`BuiltinKeyboardLayout` / `BuiltinKeyboardState` / `BuiltinKeyboardView` / `BuiltinKeyboardDispatcher` / `BuiltinKeyboardController` / `GodotKeyboardHost`（`GodotPlugin`，经 `GodotApp.getHostPlugins()` 注册，用于感知游戏主动请求文本输入）。
- **物理按键路径硬约束**：104 键 PC 布局按键必须构造 `KeyEvent`（带当前 `metaState`）后调用 `GodotInputHandler.onKeyDown/onKeyUp`，**禁止**改 AAR、调包私有方法或自行注入 Godot `Input`；游戏忽略的键不额外适配。
- 功能键行固定显示 Esc 与 F1–F12，无 Fn 折叠按钮/隐藏状态；测量、绘制与命中共用 `allRows()`。方向键显示 `↑ ↓ ← →`，仍发原 `KEYCODE_DPAD_*`，不作文本输入。
- Ctrl/Alt/Shift/Win 必须经同一 handler 发送独立按下和松开，保留虚拟键盘来源；Godot 4.5.1 的 `GodotLib.key` 不传 `metaState`，只带数字键标志不能触发组合键。单击锁存一次，长按锁定；长按前与另一指组合不得在松手时再锁存。按 pointer ID 分别管理按键和定时器。Caps Lock 独立切换大小写；`LOCKED` 与开启的 Caps Lock 使用更深背景。
- 切换、关闭、取消、失焦和暂停须清手势与锁定，先松目标键再松修饰键。已绑定输入来源时失焦和暂停会丢弃旧队列，须在新的活动期补齐释放，不重放按下。`GodotInputSourceHostTest` 经真实 Java 输入处理器核对原生边界的 Alt+1～5、一次性快捷键、来源与失焦恢复。
- 与系统键盘共用键盘上方居中分段切换器（`BuiltinKeyboardView.KeyboardTabs`，系统键盘显示时常驻 IME 上方），任一时刻只显示一种；切回系统键盘经 `GodotKeyboardBridge.showSystemKeyboard()` 走原 `GodotIO.showKeyboard()` 路径，不改其 `GodotEditText` 代理与 `maxLength`/选区语义。返回键优先关闭内置键盘并切回系统键盘。
- 音量上键与快捷面板的软键盘入口统一经 `GodotKeyboardBridge` 复用 Godot AAR 已创建并绑定 `GodotTextInputWrapper` 的透明 `GodotEditText`；**禁止**对渲染 `SurfaceView`、普通焦点 View 或 DecorView 直接调 `InputMethodManager.showSoftInput()`。只有 resumed + focused + Godot input ready 时才消费音量上键。软键盘发出的 F1–F12 非文本 `KeyEvent` 由 `GodotEditText` 窄监听器直交 `GodotInputHandler`，不伪装字符串、不新建 `TextEdit`/`EditText`。
- `android_block_automatic_keyboard`（默认关闭）只抑制 Godot 主动请求时的自动键盘显示，同时保留音量上键、快捷面板和键盘悬浮按钮的显式打开路径；不得在 `GodotKeyboardBridge` 或 `BuiltinKeyboardController.showKeyboard()` 中全局拦截，否则会破坏手动入口。
- 回归：`BuiltinKeyboardStateTest`、`BuiltinKeyboardViewTest`、`BuiltinKeyboardSettingsTest`、`BuiltinKeyboardControllerTest`（含实际键帽像素亮度比较）。

- **游戏悬浮入口共用约束**：快捷面板、鼠标、键盘入口的拖动、贴边、恢复和安全区重排统一走 `FloatingOverlayPosition.moveTo`。`SurfaceView` 所在窗口在布局后才收集透明区域；布局外只改 `setX/Y` 会留下旧位置的合成边界。坐标改变时请求更新透明区域，不改变游戏 Surface、扩大触摸拦截或让整屏常驻不透明。回归：`FloatingOverlayPositionTest`，真机横跨左右半屏和上下边缘检查拖动与松手显示。

### 2.2 键盘悬浮入口（`android_floating_keyboard_enabled`）

- 默认关闭，须保留在 `AndroidSettingsMerge` 白名单；`FloatingKeyboardOverlayView` 仅游戏内显示 56dp 可拖动按钮，不申请系统悬浮窗权限、不接管游戏触摸，位置按安全区比例保存在独立 `floating_keyboard_overlay` 偏好。
- 点击经 `GodotApp.showSoftKeyboardForGame()` 复用交互/输入就绪检查；切换条右侧 48dp 关闭按钮关闭当前键盘、切换条并清空修饰键，但保留悬浮入口；键盘 View 默认 `GONE`，隐藏不能只改布尔状态。
- 系统键盘模式通过本 View 非消费 `WindowInsets` 观察 IME `true→false` 后同步隐藏切换条（首次 show 的初始 `false` 不算关闭）；切回全键盘后迟到的 IME 隐藏不得关闭全键盘，系统键盘模式不得拦截 Back 重开 IME。回归：`FloatingKeyboardOverlayViewTest`。

### 2.3 悬浮鼠标（`android_floating_mouse_enabled`）

- 默认关闭，保持当前 profile settings 协议并同步 `AndroidSettingsMerge`（已在 legacy 注入列表）；按钮位置独立按安全区比例保存。
- `FloatingMouseInputController` / `FloatingMouseOverlayView` 提供 56dp 圆形（30dp 自绘图标、锁标记、1.5 秒闲置淡出，参考 SlayTheAmethystModded 设计但不复制其代码/资源），按 **LEFT → RIGHT_ONCE → RIGHT_LOCKED → LEFT** 切换：单次右键手势结束复位，使用前再点锁定（非限时双击），拖动/取消不切换。
- **输入派发硬约束**：仅在 Godot render View 新开始的手指流上转换 `SOURCE_MOUSE/BUTTON_SECONDARY` 并通过真实 `GodotInputHandler.onGenericMotionEvent` 派发（且经 `onSyntheticTouchMouseEvent()` 标记为 Touch，避免被 `MobileInputPolicy` 误判为实体鼠标）；**禁止** Activity 全局拦截触屏、重复传原始左键/双指流或改 Surface/ContentScale。主指离开后吞掉全部残余指针，失焦/暂停/解绑补释放，普通前后台保留锁定，关闭/销毁重置；main-loop 绑定在 UI 线程，未就绪不调 native。回归：`FloatingMouseInputTest`。

## 3. 启动器主要页面与工具页

- **主页/设置/MOD/版本**：
  - `WelcomeSetupPage`：首次向导。
  - `AboutPage`：“贡献者”首次展开才请求两个 GitHub 仓库，分页结果按账号 ID 与不区分大小写的登录名去重，排除 `Bot` 和 `[bot]` 后缀；收起不重复加载或被回调重新展开，离开页面取消请求。回归：`AboutPageTest`。
  - `GamePage` / `SettingsPage` / `ModsPage` / `GameVersionManagerPage`：主页/设置/MOD/版本与兼容包管理。
  - `GamePage`：MD3 深色仪表盘（顶部 Steam chip、渐变 hero 启动卡/空状态卡、MOD/存档状态卡、4 列维护/高级工具，其中高级工具入口打开“启动配置”而非全局兼容包）。
  - `SettingsPage`：顶部“画面 / 操作 / 存档 / 系统”分段切换，下拉改为 BottomSheet 单选；首次/默认推荐图形设置为 OpenGL ES、`msaa=0`、`vsync=off`、`android_screen_rotation_mode=user_landscape`（`android_flip_screen_180` 仅兼容同步）；新建配置在支持高刷（> 60 Hz）的设备默认 `fps_limit=120`，否则 `60`。系统分区默认开启 `android_low_level_optimization_enabled` 及其四个细项（`gles`/`combat_code`/`vfx`/`learning`），并提供默认关闭的独立「降低战斗渲染分辨率」开关与比例选择（`android_combat_render_scale_enabled=false`、`android_combat_render_scale_percent=80`）、默认关闭的设备偏好「性能记录」（`sts2_extra_settings.android_performance_recording_enabled`，不写入存档）。
  - `ModsPage`：MOD 总开关、搜索框、横向滚动 Chip（Nexus 入口当前隐藏）、折叠卡片与本地备注显示名（只用于 UI）、自动依赖/版本/文件与平面 `mod_list` 顺序告警（可一键按 `ModManager.SortModList` 重写）、纯展示分组（仅存 `sts2_mod_profiles`，不移动真实文件、不参与加载顺序，旧 `.sts2_mod_group` 仅兼容读取）。
  - **MOD 列表首帧**：扫描前不插加载行，首批分组和卡片仅在列表容器做一次入场，不给回收行加动画。页内重扫保留旧列表供浏览，不允许用旧快照编辑；同一清单也要刷新备注、开关和历史。回归：`ModsPageOrderingTest`。
  - **MOD 搜索快照性能护栏**：搜索快照包含归一化搜索文本、manifest mtime、展示分组与保存顺序 rank；**禁止**每次输入重算依赖告警、读文件时间或扫描分组目录；拖拽同步内存顺序/分组并失效旧扫描。
- **设置 → 系统 → 存储空间管理**：`StorageActivity` 后台只读扫描 `files` 和 `cache`，跳过链接。按全局/隔离 MOD 安装归属与工坊索引分类，不按目录名猜来源，不触发事务恢复或索引迁移。空间图与列表同层同序，仅 `files` 条目能跳转文件管理预选。快捷清理严格限定可重建的工坊首页、旧分享/临时预览和单独勾选的归档日志，删除前复核路径、长度和修改时间，不递归删除缓存目录。回归：`StorageUsageTest`、`StorageCleanupTest`、`StorageTreemapTest`、`StorageActivityTest`、`FileBrowserSelectionTest`。
- **文件浏览器与日志查看器（`FileBrowserActivity` / `LogViewerActivity` / `LogFileViewerActivity`）**：
  - 独立 `Theme.Sts2Tools`（选择态标题固定白色）；文件页关闭选择态须取消底栏动画并立即移除。
  - 日志列表多选仅分享/导出，“一键打包最新”经 `RuntimeLogFiles` 选每类最新 live `godot.log`/`sts2.log`（不含归档）；详情页未选时复制全部/分享/导出/所在位置，按行号选择后改为复制/分享片段/上下各扩 20 行，菜单提供搜索和 LLM 分析。
  - `LogViewportCanvas` 在 `HorizontalScrollView` 无限宽探测下守住换行宽度，关换行允横向滚动；双指按每帧合并 typography payload 连续调 10–30sp 并保持阅读锚点/选择/搜索状态。
  - **异常退出报告**：Android 11+ 仅在主进程后台回收本应用 `ApplicationExitInfo`，不抢占 native 信号处理，不从当前设置推断上次会话。Android 12+ 原生 trace 是 protobuf；缺失、损坏也要保留退出元数据。只保存筛选后的文本，不导出原始 tombstone、命令行、内存或凭据。日志关闭时停止收集。最多保留 7 天 5 份；一键打包额外带上上次游戏启动后、24 小时内的最新内部报告，手选不追加。回归：`ExitReportsTest`、`ExitTraceTest`、`ExitLaunchContextTest`、`LogViewerActivityTest`。
  - **前台停帧**：`GameHangWatchdog` 复用 GLES / Vulkan 实际渲染线程的帧入口，不能依赖性能录制、Activity 帧或日志是否滚动。暂停、失焦、Surface 销毁要撤销旧观察期。5 秒警告，10 秒（已识别加载 30 秒）由独立线程发布 `hang-reports/`，恢复后补记；不要暂停、向游戏发信号、结束或重启进程。只保留白名单标识和有界栈，Java 栈不是 C# 栈。停帧作为运行日志，不得抢占退出横幅或 ANR 页；一键打包与退出报告独立筛选，手选不追加。回归 `GameHangWatchdogTest`、`LogViewerActivityTest`、`PerformanceRecordingSettingsTest`。
  - ANR 每线程原生帧和 Java 帧分开限额，防止 ART 解释器栈挤掉 Java 调用点。后台准备时绑定 `android-launch.log` 路径、起始偏移和会话，主循环开始后记 `game_running`。一键打包和最近报告横幅仅在匹配 `game_launch` 内部报告时附该次启动段（最多 64 KiB）；路径、标记或时间不符宁缺勿错，禁止用当前配置或最新 mtime 补选。手选、普通运行期退出、关闭日志不自动带入。回归另含 `CompatLaunchReadinessTest`。
  - `AnrReportActivity` 仅处理主进程近期最新、可读且未提示的 ANR 退出，不把其他退出中附带的旧 ANR 栈当退出原因。启动器和 `GodotLaunchRetryActivity` 在准备新会话前从 readiness 后台等采集完成，前台交接才记已提示，返回不重放桌面直启。导出和分享经 `LogArchive` 固定到这份内部报告，不扫日志树；详情另开，首页不放原始日志。回归 `AnrReportActivityTest`、`ExitReportsTest`、`LogViewerActivityTest`、`ModInstallReadinessTest`。
  - **后台日志扫描**：先探测两处存储的全局和配置 live 日志，再无排序迭代遍历（不得缩小发现范围或跟随链接），首批立即发布，后续最多每 150ms 合并刷新 UI；未发现任何日志时居中显示加载动画，发现任意日志后切为顶栏下 4dp 横向不确定进度条（筛选暂时隐藏全部条目也不能退回居中加载态），完成/失败隐藏全部指示器。销毁取消扫描与未投递批次。
  - **扫描中操作**：按批次在后台更新最新 live 候选，不等待全树完成，不在主线程重查文件。手选跟随带存储根的路径，列表重排/扫描结束不得退出多选；显式全选跟随当前筛选的新增结果，手动勾选停止追加，分享/导出固定点击时的清单。回归：`LogViewerActivityTest`、`LogFileScannerTest`、`RuntimeLogFilesTest`、`FileBrowserSelectionTest`、`LogViewportCanvasTest`。
  - **性能分析器**：默认打开性能记录走 `FileBrowserActivity.openEntry` → 私有只读 `PerformanceAnalyzerActivity`，外部打开、普通 JSONL 和分享路径互不替代。后台按段统计，不把全部帧 JSON 留在内存；下钻仅重读所选批次。无有效间隔时墙钟耗时仅用于峰值/慢帧判定；`visible` 按批内状态区间筛选，不靠遮罩猜测。回归：`PerformanceReportTest`、`PerformanceTimelineTest`、`PerformanceAnalyzerActivityTest`、`FileBrowserSelectionTest`。
  - **分析器整机功耗**：只用已有 `system` 采样，勿改录制协议。仅未接电且明确放电的读数参与本段电流单位与方向推断；支持正负放电、µA/mA 和 mV/µV，不能按品牌猜、逐点取绝对值或随异常值改单位。设备、帧详情和趋势共用本段判定；相邻有效读数间隔在 (0, 3 s] 内才做梯形积分和连线。能效只计同一时间窗内的帧返回，不套用整段 FPS 或可见帧筛选。回归 `PerformanceReportTest`、`PerformanceAnalyzerActivityTest` 覆盖旧记录、单位冲突、插拔、断档与趋势图留白。
- **内置文本编辑器（`TextEditorActivity`）**：
  - 基于 Sora Editor 核心，按扩展名增量高亮，未知文本可手动切换语法；保持 4 MiB 上限、严格 UTF-8、原 BOM/换行符与 MOD 清单缓存失效。
  - 编辑缓冲区与撤销栈仅在配置变更时留内存，不塞 Bundle、不逐键复制全文；保存用独立快照写同目录临时文件完成后再替换，不清除写入期间新修改；外部编辑返回须重载，销毁释放搜索与编辑器。升级 Sora 时同步 `android/res/raw/sora_license.txt` 与 `THIRD_PARTY_LICENSES.md`。回归：`EditorSyntaxTest`、`TextEditorActivityTest`、`FileBrowserManifestTest`。
- **日志助手（`llm/` 与 `loganalysis/`）**：
  - 通用 `OpenAiClient` / `ChatSession` / 加密 `LlmSettings` 与只读 `LogTools` 分开维护；用户保存启用并主动提问后才发请求，不恢复逐文件选择或重复弹窗；首轮不带日志正文。
  - `search_logs({})` 复用 `LogFileScanner` 实时发现，带 `file_id`/`keyword` 按字面词搜索，`read_lines` 按 1-based 行号分页；只读应用日志、不执行 shell、不因长度/mtime 变化拒读。
  - HTTP/扫描/加密读写全在后台；SSE 参数片段按 index 重组、结果按 `tool_call_id` 关联，流式 Markdown 渲染；取消/销毁/配置变更隔离旧请求，失败回滚本轮。不复用 Steam 凭证或 Workshop 代理，不静默去掉 tools/effort 或改全文模式。回归：`LogToolsTest`、`OpenAiSessionTest`、`ChatSessionTest`。

## 4. `GodotApp` 启动、显示控制、快捷面板与设置协议

### 4.1 `GodotApp` 命令行与引擎前初始化

- 首次向导未完成时重定向回 `GameSettingsActivity`。
- **GLES Shader 缓存隔离**：`configureGameBeforeGodot()` 在引擎初始化前读取设备级偏好 `sts2_extra_settings.gles_shader_cache_disable_mode`（`off` 默认、`particles`、`all`）；`GlesShaderCache` 仅在选择 OpenGL ES 时隔离对应路径，已有目录 rename 到 `<files>/.sts2-gles-cache/`，关闭或切 Vulkan 先恢复，不能删除玩家手动放置的普通空文件。**禁止**在运行中清缓存或改不可变 payload 的 `override.cfg`。
- **原生启动画面**：`StartupLogBackground` 仅在挂载期间接收 `Sts2LogcatCollector` 已通过会话和等级检查的实时行，禁止重读文件、另开 logcat 或逐行投递 UI 消息。背景缓存有界，绘制不占用采集锁，退出取消待刷新任务。回归：`StartupLogBackgroundTest`、`Sts2LogcatCollectorTest`。
- **`getCommandLine()`**：
  - 拼接 renderer/log 参数并固定追加 `--force-steam off`；**禁止**把 `fullscreen_render_size` 转为 `--resolution`（由 full compat 动态 RT 协调器应用）。
  - `log_level`（`off`/`info` 默认/`debug`/`very_debug`）转为 STS2 `-log <LogType> <LogLevel>`（覆盖 Generic/Network/Actions/GameSync/VisualSync）；选择 `off` 时完全禁用 `godot.log` 与 `sts2.log` 且不追加 `-log`。
  - 有导入本体 PCK 时先传双参数 `--main-pack <abs_path>`，并在其后追加单个 `--main-pack=<同一绝对路径>` 供普通 MOD 的 `OS.GetCmdlineArgs()` 读取（Godot 4.5.1 会消费原双参数；不得用等号形式替代原双参数，不暴露 bootstrap PCK，不改写 `OS.GetExecutablePath()`）。无本体时使用 `assets/bootstrap.pck`。
  - `android_performance_overlay_mode=off/minimal/compact/full`（默认 `off`，下次启动生效；两种轻量档不走 CPU/GPU 帧时间与硬件查询；旧值 `1` 读作 `full`；自 `v0.8.1` 起支持，旧 `v0.8.0` 显示完整，offline bootstrap 不含面板），启动时清理或写入 `<files>/launcher/enable_debug_menu.flag`。回归：`PerformanceOverlaySettingsTest`。overlay 源自 `godot-extended-libraries/godot-debug-menu`（MIT），位于 `port-mod/overlay/addons/debug_menu/`。
- **游戏分类、旋转与刷新率**：
  - Manifest 默认声明 `android:appCategory="game"` / `android:isGame="true"`、`GodotApp` 默认 `sensorLandscape`。
  - `android_screen_rotation_mode`：`user_landscape`（默认）、`auto`（`SCREEN_ORIENTATION_SENSOR_LANDSCAPE` + 重力计强转）、`landscape`、`reverse_landscape`、`portrait`（“竖屏，需配合竖屏 MOD”，Java 设 `SCREEN_ORIENTATION_PORTRAIT` 并停横屏重力强转，full compat 同步 `ScreenOrientation.Portrait` 与竖屏画布，不检测/下载/自动启用 MOD）。回归：`ScreenRotationSettingsTest`。
  - `GodotApp.onWindowFocusChanged()` 只更新 Java 焦点状态和刷新率请求，**禁止**直接调用 `GodotLib.focusin/focusout`。
  - `HighRefreshRateController` 由 `android_display_refresh_rate_mode=high/60hz/system` 三挡控制（旧 `android_high_refresh_rate_enabled` 迁移为 high/system 并移除旧字段；无兼容 60Hz 目标时撤销旧请求交回系统，不选 50/90/120Hz，不改 FPS/VSync）。Activity 级 generation + surface epoch 控制器仅在 resumed + focused + render View attached + `Surface.isValid()` 时 apply（100/500/1500ms 有限重试，暂停/失焦/销毁/Surface 销毁/切模式取消旧回调）；Android 12+ 使用 `CHANGE_FRAME_RATE_ALWAYS` 且同 Surface 未变模式只投票一次，精确 mode 设 `preferredDisplayModeId`、alternative-only 清 ID 仅设 `preferredRefreshRate` 并有界验证实际 mode/Hz，**禁止**使用 `SurfaceControl` 或改 Surface/viewport 尺寸。回归：`HighRefreshRateControllerTest`、`DisplayRefreshRateSettingsTest`。
- **暴露给 C# 的静态桥**：`launchGameSettingsFromGame()`、`restartToSettingsFromGame()`、`showSoftKeyboardFromOverlay()`、`getGodotDataDir()`、`getSelectedGameDir()`、`getSelectedAccountRootDir()`、`getSelectedModsDir()`、`getSelectedLaunchContextJson()`、`getSelectedCompatPackDir()`、`getSelectedCompatOverlayPck()`。

- `GodotMixerHost` 仅在 Android 9+、开启功耗优化且关闭声音兼容模式时注册，仅在 full compat 订阅且前台有焦点时于 Android 主线程读取媒体状态。必须确认媒体音量 0、零档增益为负无穷、内置扬声器且无外接/远程输出、录音及通话；空枚举、固定音量和查询异常放弃。音量加/静音键提前释放，不消耗按键，不抢悬浮键盘。`GodotMixerHostTest`、`GodotInputSourceHostTest`、`PowerSavingSettingsTest` 验证。

### 4.2 应用内快捷面板与开发者检查器

- `android_in_game_overlay_enabled`（默认关）在 `GodotApp` 内叠加可拖动、避开 system bars/cutout 的“快捷”胶囊（非系统悬浮窗，不需 `SYSTEM_ALERT_WINDOW`）；点击滑出约 40% 宽无标题左侧抽屉，右侧暗区与 Back 先关抽屉，触控目标 >= 48dp；开发者工具开启时快捷页用 MD 卡片展示 profile/payload/compat。
- 实时日志页优先 `godot.log` 其次 `sts2.log`，使用 `RecyclerView` 按等级着色，后台按 256 KiB 分批 tail（保留 UTF-8 半行、隔离旧会话）；`sts2.log` 复用 16 KiB writer、250ms flush（E/F、停止和轮转立即 flush，旧 generation 不污染新日志），每次启动归档旧 `sts2.log`。回归：`InGameLogTailerTest`、`Sts2LogcatCollectorTest`。
- 开发者工具 `android_dev_tools_enabled` 开启检查器：Runtime 页浏览 C# 根对象；Scene 页默认全折叠、树连线自绘、仅超宽时横向滚动，进入 Node/Godot 对象后强制父容器宽不可横向滚动、不显示长 Path，支持嵌套下钻与点击/图标复制。`android_dev_inspector_writable` 控制简单值写入与临时 GDScript（变量 `root`/`tree`/`node`，非 Nil 返回值在可选中可复制 Dialog 展示），操作审计到 `<files>/logs/dev-tools.log`；不提供独立 Node 方法调用入口。
- **重要主题与协议红线**：在 `GodotApp`（`DeviceDefault` theme）创建 Material 对话框必须用 `Theme.Sts2ExtraSettings` 的 `ContextThemeWrapper`，不可直传 activity。检查器只由当前 full compat 的 `DevToolsHost` 提供（独立于其他 feature patch 启动，使用 `<files>/launcher/devtools/host.json` 与 protocol 2 原子 `response-<uuid>.json`，Java 兼容读旧 `response.json`，只读请求在 host 存活超时最多重试一次）。

### 4.3 `settings.save` 协议与启动主路径

- **功耗优化**：画面页唯一开关 `android_power_saving_mode` 同时控制 CPU 和绘制优化，性能分析页沿用同一名称。新建或缺键默认开，不覆盖已保存的 `false`；保留在 Android-only 合并集合，按游戏启动快照生效。不能随画质预设、底层优化、着色器兼容、刷新率或分辨率自动切换。回归 `PowerSavingSettingsTest`、`PerformanceAnalyzerActivityTest`、`AndroidSettingsMerge.Tests`。

- **Android-only key 维护协议**：改动 `settings.save` 的 Android-only key 须同步 `ExtraSettingsRepository`、页面 UI、`AndroidSettingsMerge`、`AndroidSettingsBridge`（或 `GodotApp.getCommandLine()`）及对应 patches，并记入 `.agent/agent-docs/changelog/`。`log_level`、`android_performance_overlay_mode`、`android_display_refresh_rate_mode` 额外同步到 SharedPreferences 防游戏保存时丢失；旧布尔值只在读旧配置时迁移，不双写旧 key。`<files>/default/<account>` 多账号/自定义 platform player id 改动需同时核对 Java 与兼容 MOD。
- **性能记录（`PerformanceRecorder` & `sts2_frame_trace`）**：设备级偏好 `sts2_extra_settings.android_performance_recording_enabled`（默认关，不写入存档）；渲染线程不做文件 IO、统计排序或等待写盘，暂停即断开采样；只在用户分享时为选中接收方授予临时只读 URI。回归：`PerformanceRecordingSettingsTest`、`FileBrowserSelectionTest`、`OptimizationSettingsTest`。
- **`AndroidSettingsBridge` 缓存**：以不可变快照支持安全 `JsonElement` 生命周期，metadata 检查间隔 250ms；`InvalidateCache` 必须绕过间隔与相同 metadata，前台恢复/热设置失效入口不可删。
- **启动主路径**：
  1. `GameSettingsActivity.launchGame()` 检查当前 profile payload 就绪（缺失不 fallback 到 `<files>/game/`）。
  2. 兼容包开关关闭时弹窗风险确认，确认后准备流程删除 staged `STS2Mobile.dll` 与 `<files>/port_compat.pck` 按无兼容层启动；选开启则写回 `android_compat_pack_enabled=true` 并取消本次启动。
  3. 兼容包开关开启时只读当前 profile 的 `compat_pack_id`/`compat_target_id`，缺失或工件不完整先等 bundled 安装再弹推荐 Sheet；版本不匹配弹窗提示。
  4. 后台执行 `GameLaunchPreparationManager.prepareForLaunch()`（事务恢复、工坊清理、别名、程序集准备）。
     仅日志开启时由准备线程按固定文件名记录一次发布快照，`GodotApp` 仅补阶段，不重启 logcat、不扫描 DLL 目录。准备凭据校验日志等级及兼容策略；入口共用一次最新 `GameHostSettings`，恢复时重新读取，不跨配置缓存。回归 `LaunchDiagnosticsTest`、`CompatLaunchReadinessTest`、`Sts2LogcatCollectorTest`。
     首页和向导共用 `LaunchProgress`。按准备阶段、所选运行时已发布字节和已处理游戏文件更新，不为进度额外读盘；只有前台就绪才填至 100%，波纹结束后才交接启动凭据。保留 MOD 忙碌取消，失败、取消或转场中退到后台不能触发启动。回归：`GamePageTest`、`CompatPackBundledDowngradeProtectionTest`、`ModInstallReadinessTest`、`CompatLaunchReadinessTest`。
  5. 以绑定配置和实际 MOD 根的一次性进程内凭据启动 `GodotApp`。直启、进程重建或凭据失效走私有 `GodotLaunchRetryActivity` 后台准备；**禁止**在 Activity 主线程跑全树维护。仅 `ModInstallStore.BusyException` 触发可取消自动重试；准备后若发现未恢复事务，引擎入口返回后台处理，不在主线程回放日志。`GodotApp` 同步创建引擎时必须持有当前 MOD 根的干净锁；UI 清单快照仅展示，不可代替最终检查/覆盖/卸载前的真实文件核对。
