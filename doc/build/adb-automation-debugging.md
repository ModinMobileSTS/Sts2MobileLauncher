# ADB 自动化调试

`tools/debug/sts2-adb-debug.sh` 用当前连接的 ADB 设备执行安装、配置、导入、启动准备、游戏启动、日志拉取和性能采集。它面向兼容包、普通 MOD、启动器状态、预加载和性能问题的本地复现。

## 基本用法

```bash
# 构建导入版 APK、安装到当前设备，并写入一次性 automation token
tools/debug/sts2-adb-debug.sh build-install

# 查看当前 launcher/profile/payload/compat/MOD 状态，并拉回结果
tools/debug/sts2-adb-debug.sh status --pull

# 只运行启动准备，常用于验证 compat dll / overlay / publish 目录 staging
tools/debug/sts2-adb-debug.sh prepare --mode compat --clear publish --pull

# 启动游戏并采集 logcat / perfetto
tools/debug/sts2-adb-debug.sh launch \
  --mode perf \
  --preload aggressive \
  --clear texture,publish \
  --logcat-duration 45 \
  --perfetto 45 \
  --pull
```

多设备时用 `-s <serial>`；需要尝试 root 时加 `--root`。默认包名是 `com.megacrit.sts2re`，可用 `--package` 覆盖。

## 精确测试

脚本会把本地文件先推入 app 私有目录 `files/automation/inbox/<run_id>/`，再由应用内普通导入逻辑处理。

```bash
# 测试某个兼容包 target
tools/debug/sts2-adb-debug.sh prepare \
  --compat dist/sts2-android-compat.zip \
  --compat-pack sts2-android-compat \
  --compat-target v0.108.0 \
  --clear publish \
  --pull

# 测试某个 MOD，只启用本次导入的 MOD
tools/debug/sts2-adb-debug.sh run \
  --mode mod \
  --mod ~/Downloads/ExampleMod.zip \
  --mods-only-imported \
  --launch \
  --pull

# 测试预加载开关组合
tools/debug/sts2-adb-debug.sh launch \
  --mode preload \
  --preload off \
  --clear texture,publish \
  --collect-logcat \
  --pull

# 直接合并 settings.save 中的 Android-only 或实验字段
tools/debug/sts2-adb-debug.sh configure \
  --settings-json '{"preload_shader_mode":"load_resources","preload_combat_code_enabled":true}' \
  --pull

# 在 Android app 进程内诊断创意工坊网络路径
tools/debug/sts2-adb-debug.sh --timeout 160 workshop-diagnostics \
  --query BaseLib \
  --collect-logcat \
  --pull
```

## 窗口生命周期 / 点击失灵压力回归

GitHub Issue #31 的日志在前后台/焦点切换后出现了根 viewport render target 创建失败，触屏与蓝牙鼠标同时表现为无响应。回归时应使用无普通 MOD 的启动配置，分别覆盖下列初始设置组合；进入游戏后还必须通过游戏内设置即时往返切换分辨率，不能只测试冷启动：

| run id | `fullscreen_render_size` | `android_display_refresh_rate_mode` |
| --- | --- | --- |
| `issue31-native-60` | `0x0` | `60hz` |
| `issue31-native-high` | `0x0` | `high` |
| `issue31-native-system` | `0x0` | `system` |
| `issue31-1280-60` | `1280x720` | `60hz` |
| `issue31-1280-high` | `1280x720` | `high` |
| `issue31-1280-system` | `1280x720` | `system` |

以风险最高的自定义渲染分辨率 + 高刷新组合为例，终端 A 启动 90 秒采集：

```bash
tools/debug/sts2-adb-debug.sh --run-id issue31-1280-high launch \
  --mods-enabled false \
  --aspect-ratio auto \
  --settings-json '{"fullscreen_render_size":{"X":1280,"Y":720},"android_display_refresh_rate_mode":"high"}' \
  --clear-logcat \
  --collect-logcat \
  --logcat-duration 90 \
  --perfetto 90 \
  --pull
```

游戏进入主菜单后，先在游戏内“渲染分辨率”依次切换 `1280x720 -> 1920x1080 -> 自动(0x0) -> 1280x720`，每次停留数秒并立即验证触控命中；切换不应要求重启。然后在终端 B 连续执行 20 次 HOME / 回前台，并在若干次恢复后继续执行同一轮游戏内切换：

```bash
for _ in $(seq 1 20); do
  adb shell input keyevent KEYCODE_HOME
  sleep 0.5
  adb shell am start -W \
    -n com.megacrit.sts2re/com.godot.game.GodotApp >/dev/null
  sleep 1
done
```

其他五组只需改变 run id、`fullscreen_render_size` 的 `X/Y` 与刷新率模式，例如用 `--settings-json '{"android_display_refresh_rate_mode":"60hz"}'` 选择 60Hz。游戏内设置还需实际往返切换高刷 → 60Hz → 跟随系统，确认 Window/Surface 请求更新或撤销且触控不漂移。若测试设备是超宽屏，再额外记录一次 native attachment 与请求 `1280x720` 的结果；例如 native `2400x1080` 时 effective target 应为 `1600x720`。每组至少验证：

- 触屏、蓝牙/有线鼠标在每次游戏内分辨率切换和每次恢复后都可点击；同一按钮/卡牌的命中区域不漂移，游戏动画/音频不停滞。
- `godot.log` / `logcat-live.txt` 中不出现 `texture_allocs_cache`、`Could not create render target`、`duplicate FocusOut` 或 `HighRefresh{state=apply_failed`。
- 任何 `HighRefresh{state=applied...}` 都同时记录 `resumed=true` 与 `focused=true`；`onPause`、`onDestroy` 和 `surfaceDestroyed` 会记录 cancelled，不应有旧 generation 在取消后继续 apply。
- Android 12+ 的同一有效 Surface、未变的刷新率模式只投票一次；后续 generation 应显示 `surface-existing-vote`，三挡切换允许更新 vote。同尺寸精确 mode 使用 `exact-mode-set` 或 `exact-mode-already-set`；alternative-only 使用 `refresh-rate-only-*` 且 `preferredMode=0`。约 1.2 秒后读取实际 mode/Hz；显式 mode 不符或 60Hz 下仍是 90/120Hz 不得报告 verified。`verification_mismatch` 需保留完整 logcat 与 `dumpsys display` 继续排查，不代表系统必定采纳。
- `system` 应记录撤销旧 Surface vote 且 Window 的 mode ID/Hz 都清零。没有兼容 60Hz 目标时应输出 unsupported/fallback=system，不能替代请求 50/90/120Hz；60Hz 设备本身也可能没有可用 high target。这里测的是显示请求，不是游戏 FPS/VSync。
- 游戏内分辨率切换不得触发 Android Surface 重建或新的 surface epoch；high/60hz 模式的已验证目标不应仅因 RT 尺寸变化失效。
- 同一画面比例、UI scale 和 `global_scale` 下，各分辨率的 `[Display] ContentScale` `owner` / `logicalContent` / `mode=CanvasItems` / `aspect` 必须相同，不得出现 `CustomRender` 或 `mode=Viewport`。`[Display] RenderTarget` 应立即记录新 `request` / `effective`，而 `surface` 尺寸保持不变。
- 切回 `0x0` 后 `[Display] RenderTarget` 必须显示 `custom=False`、`effective=native`、`serverScale=(1, 1)`（格式可随 Godot 向量打印略有差异），即同时恢复 native RT 尺寸和原始 canvas transform。
- 非零 target 的 effective 尺寸必须保持 native attachment 宽高比，并以 Expand 语义覆盖请求矩形；超过限制时 `clamped=True`。自定义目标长边上限为 `max(4096, native 长边)`。
- 除首次初始化或合法 UI scale/画面比例变化外，`[Display] ContentScale ... reason=deferred-application-resumed` 应为 `changed=0`。根 Window `SizeChanged`、resume 或 repair 后应重新出现对应 `[Display] RenderTarget` 投递，且卡牌、控件、文字等内容的相对大小和触控命中位置仍与切换前一致。
- 每个 resume generation 应出现 `Resume ContentScale consistent`；若出现 `repair applied once`，后续终检必须恢复一致，不能出现 `remains inconsistent after one repair`。

快速筛查：

```bash
rg -n 'texture_allocs_cache|Could not create render target|duplicate FocusOut|HighRefresh\{state=apply_failed' \
  .agent/debug/runs/issue31-*

rg -n '\[Display\] (ContentScale|RenderTarget)|HighRefresh\{' \
  .agent/debug/runs/issue31-*

rg -n 'verification_mismatch|mode=Viewport|owner=CustomRender|surface=surface-always|Dynamic render target failed' \
  .agent/debug/runs/issue31-*
```

如果复现时仍能看到画面但无法点击，立即补充完整输入/窗口快照：

```bash
adb shell dumpsys input > .agent/debug/runs/issue31-current-dumpsys-input.txt
adb shell dumpsys window > .agent/debug/runs/issue31-current-dumpsys-window.txt
adb shell dumpsys display > .agent/debug/runs/issue31-current-dumpsys-display.txt
```

常用选项：

- `--payload <zip>`：推送并导入 PC payload zip。
- `--compat <zip>`：推送并导入兼容包 zip。
- `--mod <zip-or-file>`：推送并导入 MOD，可重复。
- `--profile <id>` / `--payload-id <id>`：二选一。新版 APK 的 `configure`、`prepare`、`launch`、`run` 和 `open-settings` 先选档，再按指定的存档和 MOD 模式写入。找不到目标时失败，不回退到原配置。普通调试命令会保留选档；旧 APK 请先单独执行 `run --profile <id>`，核对 `details.status.selected_profile_id`，再发设置命令。
- `--save-mode global|isolated`、`--mods-mode global|isolated`：调整所选配置。使用 `global` 仍会影响共用该目录的其他配置。`--clear mods` 清理目标 MOD 目录，而 `--clear payloads` 会删除全部配置，不可与 `--profile` 混用。
- `--settings-json '{"fps_limit":60,"vsync":"off"}'`：只在本机 Shell 引用一次，整个对象作为一个参数传入。不要在 JSON 外再嵌入给手机 Shell 的引号。空格、中文和引号按原值传递。
- `--mods-only`、`--mods-enable`、`--mods-disable`：精确控制 MOD 启用状态。
- `--preload default|off|aggressive|tree_warmup|vfx_full_tree|animation_full|runtime_only|startup_only`：快速切换预加载组合；`aggressive` / `tree_warmup` 会打开保护 warm cache、实战资源补全包、VFX retain cache、漏载学习、实际播放 VFX 预热、当前房间安全战斗动画预热、战斗命中特效/受击音效预热，适合“尽量全热完”的高内存测试。`vfx_full_tree` 会把 VFX 播放范围切到 `all`，逐个尝试让 `res://scenes/vfx/**/*.tscn` 全部临时进树跑帧，单项失败会记录并跳过；`animation_full` 在此基础上进一步对当前战斗房间先走原版 `SetAnimationTrigger()` 路径，再做所有 Spine clip 短帧采样，并跳过死亡、复活、逃跑、睡眠/醒来等危险 trigger。日志中的 `resource_only` / `tree_warmed` / `tree_ineligible` / `tree_failed` 可区分这些路径；战斗房间日志中的 `hit_effects` / `hit_audio` 可确认伤害数字、命中火花和 FMOD 受击事件是否已预热。VFX warmup 完成日志还会输出 `<files>/shader_cache` 前后文件数和字节数；miss 学习文件写入 `<files>/launcher/preload-learned-assets.json`。需要逐资源 miss 分类、phase enter/leave 或逐动画明细时，可额外用 `--settings-json '{"preload_debug_enabled":true}'` 打开隐藏诊断。
- `--renderer opengl_es3|vulkan`、`--log-level info|debug|very_debug|off`、`--performance-overlay true|false`：调整运行诊断开关。
- `--clear texture,publish,logs,mods,compat,payloads,automation`：清理对应 app 私有状态。
- `--logcat-duration <秒>`、`--collect-logcat`、`--perfetto <秒>`：采集设备日志和系统 trace。
- `workshop-diagnostics --query <关键词>`：在设备上的 app 进程内分别测试 Steam Community 原始路由、创意工坊兼容访问路由、published file details 和页面实际搜索路径；结果写入 `details.workshop.public_browse_original`、`public_browse_direct`、`details` 与 `catalog_search`，用于排查“同设备同网络参考项目正常但本应用超时”的问题。

完整参数见：

```bash
tools/debug/sts2-adb-debug.sh --help
```

从旧设置升级时默认启用「使用底层优化」。显式传 `--preload` 会切回旧模式以便对照，单独设置 `--mode preload` 不切换；最终以 `--settings-json` 中明确给出的键为准。测试新模式时可传 `--settings-json '{"android_low_level_optimization_enabled":true}'`，四个独立细项与日志标记见[启动说明](../runtime/compat-pack-loading-flow.md#performance-preloading)。

<a id="performance-recording"></a>
## 无需 ADB 的性能记录

「设置 → 系统 → 性能记录」默认关闭，只对本机生效，与性能面板、日志等级及存档独立。打开后启动或返回游戏，复现问题，返回设置关闭开关。点「查看性能记录」打开内置文件浏览器的 `performance-records` 目录，点文件右侧菜单选「导出」或「分享所选文件」。也可以长按多选文件后从「更多」分享。不会自动上传。反馈时请注明复现步骤及大致时间。

点选记录或从菜单选「打开」，启动器会在本机用只读**性能分析器**打开这一段。三页分别用于：

- **概览**：看平均 FPS、各档帧间隔和超过阈值的帧数。图中每个点代表一批中耗时最长的帧，时间从本段开始计算；点按或横向拖动选峰值，左右箭头逐批移动，点「帧详情」看该帧。纵向滑动可继续查看分位数和平均耗时。
- **慢帧**：按耗时列出最慢的 20 帧及实测阶段排行。点某帧，对照前一帧与当前场景、渲染和等待、阶段独占耗时、可用的 GC 暂停和最近的系统采样。概览和慢帧共用「仅看确认可见帧」开关，开启后只统计 `visible`，不把遮罩、转场、边界或未知帧当作可见帧。
- **设备**：查看本段的机型、渲染设置、内存与电池等采样范围，点「原始记录头」展开完整配置。系统采样不随可见帧筛选变化。末行不完整的记录仍可查看已读数据；提示丢失样本不等于游戏掉帧。

「设备 → 整机功耗（估算）」使用已有电流和电压，旧记录也能分析。功耗包含屏幕、系统和其他应用。帧详情显示最近系统采样的估算值，不表示该帧独占功耗。

- **电流单位与方向**：不同设备可能用正值或负值表示放电，也可能实际返回毫安而非微安。分析器只用明确未接电且正在放电的采样推断本段的单位和方向，结果显示在「原始电流（推断）」。电流卡片统一用 mA，保留原始正负号。读数不一致或没有有效采样时会说明原因。单位推断不是硬件校准。
- **有效时段**：峰值和 P95 取有效放电样本。平均功耗按实际时间加权，累计耗能只计算相邻有效采样之间的时段；外接供电、读数异常或间隔超过 3 秒时曲线断开，不补算。覆盖率表示有效时长占本段首末帧或系统采样跨度的比例。每帧能耗和每瓦帧率只计这些时段内的 swap/step 返回，不代表屏幕实显；没有对应帧或本段有丢帧样本时不显示这两项。

每次进入前台新建一份 JSONL，后台约每秒写入，约 16 MiB 分段，保留最近 8 份。暂停结束当前段；崩溃或被杀时末尾可能不完整。文件头包括设备、系统、渲染设置、时钟基准和列名，不包含存档正文或账号。`frames.samples` 依次是开机以来的时间、与上次返回的间隔、渲染耗时、渲染线程 CPU 耗时、EGL 交换耗时（均为纳秒）。首帧、交换失败后的首帧没有有效间隔，记为 `-1`。`fps` 按有效间隔总时长计算，`p99_ms` 是本批次的第 99 百分位，`max_ms` 为最大间隔；`dropped_samples` 指写盘跟不上时丢失的样本，不是屏幕掉帧。`system` 包括进程 CPU 时间、内存、显示刷新率和设备可提供的电池、温控状态；电流不能直接当作游戏功耗。

仅当间隔严格超过 16.67 ms 时，`frames.slow_attribution` 才有该帧记录，按 `elapsed_ns` 对应原样本；没有慢帧的批次不写这个字段。没有有效间隔时使用本帧墙钟 `frame_wall_ns` 判定，帧间等待 `inter_frame_wait_ns` 记作 `-1`。`cpu_gap_ns` 为本帧墙钟减去渲染线程 CPU 时间（下限为零），可能包含交换阻塞、锁等待和调度延迟，不代表 GPU 时间。

- 文件头 `frame_trace_available` 表示原生采集器可用；具体游戏阶段还需要匹配的性能兼容包。schema 2 另外记录 `selected_compat_target`、`game_version`、底层优化开关和 `mask_flag_bits` / `game_flag_bits` 位定义。`context` 是最近的场景标记（如 `combat` 和遭遇类型），不是耗时证据。
- 每个 `frames` 批次都有 `first_frame_id` 和 `state_runs`。`state_runs` 用 `sample_index`/`end_sample_index`（以及对应 frame id）无损压缩连续帧状态；因此每个 `samples` 行都能对应到一个遮罩、焦点、启动原生 loading、当前房间/界面/动作、幕、层数、回合和游戏状态位。批次边界会重复状态起点，不能把不同批次的 `sample_index` 直接拼接。
- `state.mask`：`unknown`（没有可靠的 pre-draw 状态）、`clear`（确认无遮罩）、`transition`（可见的部分淡入淡出或扫掠）、`covered`（已验证覆盖整个 viewport 的黑色 transition）、`startup`（启动器/游戏启动预热遮罩）。`visibility` 是按相邻帧推导的体验口径：`visible`、`transition`、`covered`、`startup`、`boundary`、`unknown`、`unfocused`。长帧用前一帧与当前帧的状态比较；揭幕边界不会被错误归入完全黑屏或完全可见。`InTransition`、`MouseFilter.Stop`、输入禁用不是黑屏证据。
- `mask_flags` 记录证据位：fade/fight shader、SimpleTransition、gradient sweep、已验证 shader/backdrop 黑屏，以及 Android startup、战斗动画预热、离树渲染预热遮罩。预热黑屏单独标记，不能算游戏过程卡顿。`character_transition`（8192）表示识别到选角后保留的角色转场着色器，不代表正在转场。阈值归零且其他遮罩消失后记为 `clear`；连续两帧均确认无遮挡且焦点稳定时记为 `visible`。旧记录的 `mask_flags=2` 仅表示节点可见，不能据此补判。
- `state.game_flags` 记录 run/combat room/战斗进行中、玩家/敌方回合、战斗暂停、玩家操作禁用、enemy turn、结束玩家回合、ActionExecutor/card action、地图旅行、overlay/capstone、前景战斗和 combat manager 是否绑定当前房间。`room` 使用 encounter/event ModelId（未知时房间类型），`screen` 使用活动界面类型，`action` 使用正在执行的卡牌 ModelId 或动作类型；不会把敌方动画伪造为某个动作。
- `frame_id` 跨文件段单调递增；`process_frame` 是 Godot process frame counter。slow attribution 还包括 `frame_start_ns`、`pre_draw_ns`、`visibility`、当前 `state` 和 `previous_state`。`previous_state` 是定位“这段间隔实际显示了什么”的关键字段，缺失表示首帧/暂停/换渲染器/无前一状态。
- `phases` 只统计该渲染线程本帧实际执行的区间。每项 `exclusive_ns` 已扣掉嵌套区间，`count` 是调用次数，`slowest_ns` 和可选 `detail` 是最慢的一次及其资源路径、卡牌类型或阶段。`asset.miss` 是同步缓存未命中，`warmup.load` 是转场补载，`gc.start/step/full` 是显式回收，`scene.attach` 是场景挂载，`game_over.*` 是结算，`godot.draw` 是引擎绘制信号之间扣除嵌套探针后的时间。异步函数按同步执行段计时，不计等待其他帧的时间。
- 配套自编引擎记录 `engine.message_queue`、`engine.instantiate`、`engine.text_shape`、`engine.particles_update`、`engine.particles_preprocess`、`engine.shader_compile`、`engine.shader_binary`、`engine.texture_upload` 等；`full` 另有 `mono.jit`、`mono.gc_minor`、`mono.gc_major`。只计当前渲染线程发起的工作，不含其他线程发起的暂停或后台编译。图鉴按页面记录，各次续步不包含让帧等待。
- GLES 的 `engine.shader_compile` 和 `engine.shader_binary` 分别计源码编译与缓存加载。`detail` 仅描述该阶段本帧最慢一次，不代表全部 `count`：程序族、`key`、`v`、`mask`、`cache`（`missing` 缺文件、`malformed` 格式不符、`rejected` 驱动拒绝、`missing_mask` 缺特化、`hit` 命中、`disabled` 不用缓存）、`origin`（`startup`/`transition` 为显式准备，`runtime` 为其他调用）、`compile_us`、`link_us`、`ok` 和可用时的资源或 `sts2-ppm:` 材质键。`?` 表示未测得，路径前的 `~` 表示只保留尾部。二进制加载成功时显示最慢链接，拒绝时显示被拒程序。遇卡顿请同时核对画面遮罩与时间戳，勿将父阶段墙钟与子阶段独占时间相加。
- 新版 `full` 的 `mono.jit.detail` 只描述本帧独占耗时最大的一次，例如 `0x0600abcd ICS w=0 il=410 us=4/3/2 sts2!<Play>d__3::MoveNext`。依次为方法 token、标志（G 泛型定义、I 泛型实例、C 泛型类、S 共享、D 动态、E 失败）、包装类型编号、IL 字节数、前端到 IR / 优化 / 后端三段独占微秒、程序集与类型方法。重试计入最终前端；未知为 `?`、截断为 `~`。泛型与包装器不能仅按 token 定位；不要把这一次的时长当作全帧 JIT。对照时分开统计首战、首次出牌、后续战斗的可见帧和黑屏时间，比较同配置首启及再次启动。
- 配套兼容包将战斗状态变化后的手牌刷新记为 `hand.refresh`，资源检查、允许出牌、能量费用和关键词查询分别记为 `combat.resources`、`combat.should_play`、`combat.energy`、`combat.keywords`。这些查询也可能发生在手牌刷新之外；看同帧的 `count` 和独占耗时，不能把所有查询算到一张牌上。`detail` 文本中的 `inclusive_bytes=…`仅在该阶段独占耗时最长的那次调用分配至少 64 KiB 时输出，包含子调用，不能相加，也不是整帧总量。版本缺少该方法或其他 MOD 已接管时不安装对应探针。
- `measured_ns` 为独占耗时合计；`unattributed_ns` 为剩余渲染时间。`dropped_spans` 表示超出容量或未闭合的计时段，不是丢帧。最多保留 40 类，详情截断到 192 个 UTF-16 单位。后台 JIT、异步读盘和驱动内部等待不能由这些时间直接推断。
- `dominant` 比较各时间段，取 `measured`、`swap`、`inter_frame_wait`、`cpu_gap` 或 `unknown`。先比较 `phases` 中的独占耗时，再看未覆盖时间；`cpu_gap` 与现有时间段有重叠，不能再次相加。首次开启记录安装探针的开销单列 `trace.install`。每个慢阶段还保留 `slowest_start_ns` / `slowest_wall_ns`，可与 `frame_start_ns` 对齐；不抓调用栈，不记录存档内容。

自编引擎的入树耗时按下表拆分。对照旧版 `engine.enter_tree`，应将同帧 `engine.enter_tree` 和以下 `engine.tree_*` 的 `exclusive_ns` 相加；已单列的资源加载、JIT 等仍不计入。`slowest_ns` 是各阶段独立的最大值，不能相加还原一次挂载。若 `dropped_spans` 非零，汇总可能不完整。

| 阶段 | 统计内容 |
|---|---|
| `engine.enter_tree` | 挂载、遍历及其余未细分工作；`count` 是挂载次数 |
| `engine.tree_enter` | 每个节点的入树注册、原生通知、`tree_entered` 和父节点的 `child_entered_tree` 信号；看 `count` 判断节点量 |
| `engine.tree_script_enter` / `engine.tree_script_ready` | `_enter_tree` / `_ready` 虚调用，含查找与分发，不代表一定有脚本实现 |
| `engine.tree_node_added` | `SceneTree` 的节点加入通知及同步监听器 |
| `engine.tree_ready` | 每个节点的入树后通知、Ready 通知及信号剩余耗时；重入树可能不再调用 `_ready` |
| `engine.tree_hook_probe` | Ready 时检查并启用输入、处理和物理处理回调 |
| `engine.tree_changed` | 本次挂载结束时的场景树变更通知 |

`engine.tree_*` 的 `detail` 对应本帧该阶段独占耗时最长的一次，包含原生类型、能取得的脚本文件名和节点自身的 `res://` 场景路径。节点已释放时可能为空。它不是所有节点的列表，也不能用同一帧不同阶段的 `detail` 拼出调用链。

例：按时长列出超过 100 ms 的帧及最耗时的实测阶段：

```bash
jq -s '[.[] | .slow_attribution[]? | select(.duration_ns > 100000000) | {elapsed_ns,duration_ns,context,dominant,top:(.phases | max_by(.exclusive_ns)),unattributed_ns}] | sort_by(-.duration_ns)' performance-*.jsonl
```

GLES 以成功的 EGL swap 返回为边界，渲染耗时从渲染回调前算到交换前，交换等待单列，交换后限帧等待只计入下次间隔。Vulkan 以 Godot 引擎 step 返回为边界，渲染耗时包含引擎内等待，`swap_ns=-1`。CPU 耗时覆盖渲染与交换，不能和墙钟耗时相加。两种口径都不是 GPU 执行时间或屏幕实际呈现 FPS；定位合成器、系统调度或 GPU 完成延迟仍需下方真机追踪。

<a id="gc-trials"></a>
### 区分 GC、分配和原生清理

用本地 `matrix` 兼容包配套 `full` 运行时录制。原五列 `samples` 不变，文件头的 `mono_gc_params` 是启动参数，不是实际堆大小。每批可选 `managed_samples[i]` 与 `samples[i]` 对齐，列名见 `managed_columns`：主线程相邻 pre-draw 间分配字节数（不连续或首次为 `-1`）、进程累计分配近似值（可能滞后）、两代累计回收计数。缺样本为 `null`，整批没有则省略。累计分配不是存活内存，也不能据此确定分配来自哪个 MOD。

`gc_events` 按 `frame_id` 或批内 `sample_index` 对齐，含 `start_ns`、`end_ns`、`generation`（0 小、1 大）、`stage`（0 同步、1 并发启动、2 收尾）、`cycle` 和 `reason`。按同一进程、代次与周期号配对，不能把一轮并发回收的首尾暂停算成两轮；收尾与强制同步合并在一次暂停时沿用收尾编号。只记录本渲染线程发起的暂停，每帧最多 8 条、每批 256 条，超出见 `dropped_gc_events`。`heap_before_bytes` / `heap_after_bytes` 是 SGen 计入的空间（含预留新生代、老年代块和大对象），不是回收掉的字节数或 RSS。暂停已计入 `mono.gc_*`，不要重复相加。`engine.deferred_release` 是引擎主线程后续清理原生对象的时间，不属于暂停。

按暂停耗时列出同一轮录制的事件和对应帧状态（同一周期中间的后台标记时间不是暂停时间）：

```bash
jq -s '[.[] | select(.event=="frames") as $b | $b.gc_events[]? as $g |
  $b.state_runs[] | select(.sample_index <= $g.sample_index and .end_sample_index >= $g.sample_index) |
  {room, visibility, frame:$g.frame_id, gen:$g.generation, cycle:$g.cycle, stage:$g.stage,
   reason:$g.reason, pause_ms:(($g.end_ns-$g.start_ns)/1e6), alloc:$b.managed_samples[$g.sample_index][0]}]
  | sort_by(-.pause_ms)' performance-*.jsonl
```

**同机对照**：先不写试验文件录一轮。之后每次只换一个变量，使用相同 MOD、画质、战斗路线和缓存条件，强行停止进程后重新启动。仅在允许 `run-as` 的本地包上使用，文件对该应用的所有配置生效，不能覆盖进程继承的 `MONO_GC_PARAMS`。

```bash
adb shell am force-stop com.megacrit.sts2re
# 将 16 换为 8 或 32 可测另外两档，单位 MiB。
adb shell "run-as com.megacrit.sts2re sh -c 'mkdir -p files/automation && echo 16 > files/automation/gc-nursery-mib'"
# 对照完成后恢复原容量策略，再重启进程。
adb shell run-as com.megacrit.sts2re rm -f files/automation/gc-nursery-mib
```

本版 SGen 的 `simple-par` 需新生代至少 16 MiB 才能用并行小回收。比较可见战斗每分钟暂停次数、最长单次暂停、帧间隔 P99 和峰值 RSS，同时检查加载遮罩时长，不按次数单独选档。允许设置调试属性的设备还可分别用 `adb shell setprop debug.sts2.gc_early 0` 关闭提前标记，或 `adb shell setprop debug.sts2.defer_release 0` 关闭延迟释放；改为 `1` 并重启进程恢复。旧引擎或旧包缺失字段不代表没有 GC。

<a id="autoplay"></a>
## 真机无人值守自动游玩

**仅限专用测试机**：在本地 `local.properties` 写 `android.autoplay.sync_compat_serial=设备序列号`（或用 `STS2_AUTOPLAY_SYNC_COMPAT_SERIAL` 指定），仅当 `-s` 完全匹配时，每局从设备实际安装的 APK 导入 `sts2-android-compat`，不切换配置绑定。**所有配置共用这份包，较新的包也会被覆盖，测试结束不回滚。** 相同 ZIP 由启动器复用。启动前检查所选 target 和安装来源的 ZIP SHA-256，启动后逐字节比对实际发布的 DLL 和 PCK；不匹配即停止。`launcher.json` 的 `bundled_compat` 记录目标、包摘要及清单提供的提交号。要求已绑定同名 full 包，手机上有 `unzip` 和 `cmp`。不配置时沿用原选择；`init`、`pull`、`recover` 不触发覆盖。

`tools/debug/autoplay.py` 面向**专用测试机**，默认一局，死亡和胜利均是正常结算。主机需要 Linux、Python 3.10+、ADB、Android Build Tools 35、.NET 9 和[本地配置](local-configuration.md)。使用已有 `dist/sts2-re-importer.apk` 或 `--apk 路径`，不调用 APK 构建。检测包名、可调试性和本体资源，按实际 APK SHA-256 跳过相同安装；不同则覆盖安装，不降级、不卸载。首次单独编译普通 MOD `Sts2AutoPlay`，编译参考为本地 `STS2_ORIGINAL_V1150_REFERENCE_DIR`，后续按源码及引用内容复用；`python3 tools/debug/autoplay.py build-mod` 可提前准备，不连接设备。MOD 不打包进 APK 或兼容包，不修改原版 DLL。

**首次准备**：使用已授权且不设安全锁屏的 ARM64 真机（Android 主用户），保持电脑运行、ADB 连接、电量和存储充足。先导入本体，绑定匹配的 full 兼容包，创建**存档和 MOD 均隔离**的专用配置；手动完成首次向导、游戏声明及必要 MOD 确认，退出游戏，不留未结束对局。关闭 Steam 原版联机及 Steam/WebDAV 自动云同步，不在测试中操作手机或并发运行其他调试任务。`adb devices -l` 查序列号，`tools/debug/sts2-adb-debug.sh -s SERIAL status` 的 `profiles[].id` 是配置 ID，不是显示名。导入版 APK 不包含本体，不能把一台从未初始化的手机直接当作测试机。

```bash
# 仅远程 ADB 需要：改成自己的转发端口。传输中断后重跑同一命令会校验并续传同一 APK。
# export ADB_SERVER_SOCKET=tcp:127.0.0.1:15037

# 已完成游戏声明，但只有日常配置时：基于当前选中的本体和兼容包新建双隔离配置。
# 每次 init 新建一个，保留输出的配置 ID 供后续复用；只沿用语言与已确认的声明，不复制存档或 MOD。
python3 tools/debug/autoplay.py init -s SERIAL

# 一次快速验证：进入战斗、正常出牌、战后奖励与推进。默认不加载额外用户 MOD。
python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID --goal first-fight

# 双选牌：两次奖励选牌，商店预览删牌后取消，重开并确认一次。只用隔离账号工作副本。
python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID --scenario tools/debug/scenarios/card-screens.json

# 在休息点真正强化一张牌，或在完成指定楼层并回到可走地图后停止。
python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID --scenario tools/debug/scenarios/first-upgrade.json
python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID --goal floor --floor 3 --shop buy --reward last

# 单局跑到自然结算，指定已安装 MOD、渲染器和启动器配置。
python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID \
  --character ironclad --seed 1 --mods-only BaseLib,MyMod \
  --renderer opengl_es3 --display-refresh-rate-mode high --performance-overlay-mode off \
  --set fps_limit=120 --set vsync=off --set android_low_level_optimization_enabled=true

# 使用测试配置当前启用的 MOD，排除一个，连续跑五局，每局间熄屏两分钟。
python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID \
  --mods current --mods-disable MyMod --seed random --runs 5 --cooldown 120

# 按 JSON 场景执行，可用命令行覆盖同名选项。
python3 tools/debug/autoplay.py -s SERIAL --profile PROFILE_ID --scenario tools/debug/scenarios/overnight.json

# 只读取设备最近的录制和日志，不安装、不启动、不改变前台或电源状态。
python3 tools/debug/autoplay.py pull -s SERIAL --profile PROFILE_ID
```

**场景目标**：除 `full` 外，均须完成指定操作并返回可继续旅行的地图；提前死亡、胜利或丢失动作证据均不算达标。`--floor` 按整局累计楼层计数；不会自动跳过房间或修改金币、血量。

| `--goal` | 通过条件 |
|---|---|
| `first-fight` | 真正出牌、获胜、处理战后奖励 |
| `first-shop` | 收到游戏的购买成功事件，不能只点亮商品 |
| `card-screens` | 完成至少两次奖励选牌和两次商店删牌界面，先预览取消再确认购买 |
| `first-upgrade` | 休息点锻造后牌组实际升级，不把普通选牌算作升级 |
| `floor --floor N` | 完成第 N 层，在下一个可旅行的地图停下 |

`--shop buy|leave|remove|preview-remove` 分别为买首张可负担的卡、离开、购买删牌、先预览取消再重开删牌；`--rest heal|smith` 优先休息或锻造；`--reward first|last` 选第一或最后一张可见卡。买不起或没有所需选项时继续找下一个合适房间。`card-screens` 自动选 `preview-remove`，`first-upgrade` 自动选 `smith`。上面的两个 JSON 预设使用铁甲战士、种子 1、120 FPS、高刷、GLES、VSync 关闭、独立冷缓存。v0.115.0 空进度测试配置的种子 1 前两层为战斗、第三层为商人，其他版本、进度和 MOD 不保证相同路线。

`summary.csv` / `summary.json` 汇总战斗、交易、锻造、奖励和卡组选牌次数。`stats.json` 的 `coverage` 列出实际房间、弹层和操作；`selections` 只计已进入、就绪且退出的选牌，`enter_to_ready_ms` 是节点入树至 Ready 的时间，**不是**触控至首个呈现帧的延迟。可用 `actions.jsonl` 的 `open_reward_selection`、`confirm_deck_service`、`selection_enter/ready/exit` 和录制内的设备纳秒时间对齐。

`--cache isolated` 每局独立隔离并恢复 Godot 着色器、GLES 预热、资源学习、Mono / CoreCLR 战斗学习文件（包括原先不存在的状态）。测学习重启请用 `--cache repeat`，它保留学习结果。工具仅在 DLL 和清单两个摘要均相同的情况下复用原部署时间，避免反复安装探针误触发学习失效。测试结束仍会移除探针并**保留测试 APK**。

- **基线与先古**：`init` 新建的是空进度。原版首局可能使用固定房间顺序、跳过先古或只开放铁甲战士。每轮恢复同一份进度，循环本身不会解锁。如果要测先古决策、其他角色或正常地图，请先在该隔离配置的 **MOD 存档**准备好对应解锁进度并结束当前对局，再运行脚本。驱动按实际出现的房间操作，不强制解锁。
- **MOD**：`--mods none|current|all` 分别为不启用其他 MOD、沿用配置当前开关、启用全部。`--mods-only ID,ID` 从空集合指定白名单，`--mods-enable` / `--mods-disable` 增减；只接受已安装 ID，缺失、重复、冲突或实际启用集合不符则中止。请自行包含依赖。自动游玩 MOD 始终启用，**不是纯无 MOD 基准**；其它 MOD 可访问共享配置和应用数据，只使用信任的 MOD。
- **加载诊断**：`run` 每局的 `mod-load.json` 将 `launcher.json` 勾选的普通 MOD 与本局 `sts2.log` 的 `[ModLoad]` 事件对照，排除测试驱动。`summary.csv` 的 `mods_selected/observed/degraded/unobserved` 分别统计勾选、已观察加载、明确降级和证据不足。`error_lines` 指向带对应 ID 的明确功能安装失败或延迟补丁重放失败。旧包、截断、日志关闭或重名时不能按勾选推断成功。诊断不改对局结算，未观察到错误也不等于验证了全部功能。
- **配置**：`--graphics-preset`、`--display-preset`、`--operation-preset`、`--preload`、`--aspect-ratio`、`--log-level` 等沿用本页自动化语义。显式 `--preload` 会关闭底层优化模式。`--settings-json '{"fps_limit":60}'` 或 `--settings-json @patch.json` 覆盖预设，再由可重复的 `--set 键=值` 覆盖同名键。`--scenario` 示例见 `tools/debug/scenarios/first-fight.json` 和 `overnight.json`；用下划线键，`settings` 为对象，MOD ID 列表可用数组，不从场景文件选择设备或配置 ID。
- **游戏行为**：按指定角色或 `--character random`、固定种子或 `--seed random` 开标准单人局。选先古选项、路线、奖励和后续房间；战斗按手牌顺序尝试首张可用牌，遵守费用、目标和回合。不保证胜利、同种子跨版本一致或支持任意 MOD 新界面。未知 API、卡住、超时或游戏进程消失不算正常结算。首次使用新版本先跑首战；`first-fight` 必须完成首战目标，提前死亡不算通过。此工具不是触控响应测试。
- **采集**：`--record standard` 自动开启内置记录，逐段拉取，结束时先 HOME 等 `session_end: paused`，再停止应用。旧 APK 不支持自动开关时，按提示在设置中先打开记录。`light` 关闭内置记录，采集实际呈现时间、RSS 和温度。支持 Android 17 带十六进制前缀的游戏 SurfaceView，转发 ADB 时也在手机端连续采样；仍需 ROM 提供唯一可识别的新 BLAST 图层和连续的呈现历史。缺失或断档时标记为不完整，不用内置记录替代实显。`deep` 另开独立 Perfetto（最多 256 MiB，限时，需设备支持），长局可能只有前段系统 trace。使用旧调试脚本时 `--performance-recording true|false` 是独立设备开关，`--mode perf` 只开启详细日志和面板。
- **循环**：`--runs N` 和 `--duration 8h` 二选一，后者到时不再开新局，当前局正常收尾。`--cache repeat` 默认复用缓存；`cold` 临时移开应用级 Godot `shader_cache` 后恢复，不清驱动、JIT 或学习缓存。屏幕唤醒后只解除非安全锁屏；结算后关闭应用、还原屏幕超时并熄屏。默认每局最多 45 分钟，启动、心跳、进度超时分别为 300、30、60 秒；电量低于 15% 停止，电池温度达到 42°C 停局降温，连续失败 3 次停止。`--help` 列出调节参数。

**结果**：每批存到 `.agent/debug/autoplay/<批次>/`（可用 `--out` 改上级目录）。先看 `summary.csv` / `summary.json`，再看 `run-0001/` 的 `launcher.json`（生效的配置和 MOD）、`result.json`（结局与错误）、`actions.jsonl`、`state.json`、`stats.json`、`performance/` 及本局更新的 `android-launch.log`、`godot.log`、`sts2.log` 和游戏 PID 的 logcat 尾段。失败时仅在游戏仍位于前台时截图。日志开关关闭时可能没有应用日志。记录不完整仍保存可用数据，退出码非零。`pull` 获取设备尚保留的最近录制，`--profile` 指定的是日志目录，不是录制筛选；若旧段已轮转清除，请使用主机原始批次目录。日志和截图可能包含私人信息，不提交或直接公开。

**中等长帧**：`standard` / `deep` 在有对应帧时输出 `medium_33_50_ms`（大于 33、至多 50 毫秒），战斗看 `by_stage.combat`。按超过整个帧间隔一半的部分分组：`swap`、`between_frames`（两帧之间）、`render_off_cpu`（即使扣除整帧线程 CPU，渲染段仍有过半时间未在 CPU 上运行）、`thread_cpu`；其余为 `mixed` 或 CPU 缺测 `unknown`。**不剔除任何帧**。粒子更新等阶段计的是墙钟时间，不能把其中的阻塞当成粒子计算。要定位周期性停顿，可在 `deep` 记录中对齐渲染线程调度、唤醒者、SurfaceFlinger 的 Binder 请求与显示超时；只有时间重合不能证明是哪一方造成阻塞。

**恢复**：每轮都用测试账号的工作副本，未完成对局、符号链接、已有同名探针目录或遗留事务均不自动覆盖。正常退出恢复账号目录、原选中配置、调试 token 和启动器偏好；不回滚 APK 更新、兼容包自动迁移和第三方 MOD 生成的共享文件。强杀主机进程或断线无法自动收尾时，先重新连接同一手机，**不要先进入应用或更改存档**，可先 `pull` 导出，再执行 `python3 tools/debug/autoplay.py recover -s SERIAL --profile PROFILE_ID` 恢复本次测试前的原件。不要手动删除 `files/automation/autoplay-active`。

<a id="gameplay-benchmark"></a>
## 两层实战基准（独立测试包）

为避免误跑日常存档，实战基准脚本默认只面向独立侧载包名 `com.megacrit.sts2re.perf`（在隔离工作树或临时打包中单独配置）。安装本地 matrix 导入版，单独导入 v0.115.0，创建并选中**存档和 MOD 都隔离的空测试配置**，确认首次游戏提示已完成。测试会启用测试 MOD、写入该配置、创建真实对局并退出；不会自动覆盖既有 modded 存档。不要用日常配置。使用转发 ADB 时先设置 `ADB_SERVER_SOCKET` 和 `ANDROID_SERIAL`。

```bash
COMPAT_PACK_BUILD_MODE=matrix tools/package/build_importer_apk.sh
adb install -r dist/sts2-re-importer.apk
# 确认导入、隔离与提示后，传入所选配置 ID。可选 TRACE_PROCESSOR_SHELL 提供 RSS、交换量和断电整机功率。
TRACE_PROCESSOR_SHELL=/path/to/trace_processor_shell tools/debug/benchmark-gameplay.sh PROFILE_ID 110
```

`GameplayProbe` 用本地 PC 引用单独编译，不随 APK 发布；只有一次性授权文件与当前隔离配置匹配才运行。标准模式种子 `1`，等加载结束再留 12 秒菜单样本。原版 AutoSlay 负责选角、路线、奖励，战斗改走 `TryManualPlay`、能量和正常回合结束，不使用测试增益或免费出牌。这不是触屏输入延时测试。两场战斗后检查 `game.godot` 的楼层、实际出牌序列和 `complete` 标记。重复时换一个同条件的空配置，并保持缓存、渲染器、亮度和热状态可比。

首战冷缓存对照：停掉性能包，先备份隔离存档、设置和 MOD，移走性能包私有 `files/shader_cache`（应用级，不是单配置级），不要清应用数据。每包每角色分别从同一份空测试配置和空着色器目录开始；脚本默认拒绝非空缓存，不代为删除。原版选角界面选择指定角色，正常抽牌和换回合，先打打击、防御，再打战士的痛击或猎手的中和。只统计收到实际出牌完成事件的动作。二次进程冷启动复用首次缓存、同一测试配置和相同 MOD 文件，仅还原空存档与设置，再指定 `repeat`。

```bash
# 每条命令前按上文准备测试状态，不要连续覆盖同一个存档。
tools/debug/benchmark-gameplay.sh PROFILE_ID 180 ironclad
tools/debug/benchmark-gameplay.sh PROFILE_ID 100 ironclad repeat
tools/debug/benchmark-gameplay.sh PROFILE_ID 180 silent
```

比较 `stats.json` 中各牌从调用前至确认完成后约 2.1 秒的实显间隔、`game.cache` 的文件时间和大小、日志中同窗口的资源漏载。`source` 为源码编译次数，`binary` 为驱动接受的程序数，不是缓存文件数；旧引擎没有这些字段。`request_to_menu_s` 从设备端发起自动化前算起，包含启动准备；提供 trace processor 时另给启动 RSS 采样峰值。冷启动时进程名可能仍是 `zygote64`，优先按实际游戏 SurfaceView 的 FrameTimeline 归属取 RSS；未记录该图层时才按唯一测试包进程名匹配。对照只清 Godot 磁盘缓存，不能声称清空了厂商驱动缓存。测完还原隔离数据和原有缓存，移除测试 MOD 与一次性授权。

性能版本与主应用不共用数据。复测结束后切回主应用即可；若不再使用，先导出想保留的测试数据，卸载 `com.megacrit.sts2re.perf` 会删除测试包的本体副本、隔离存档和设置。不要卸载 `com.megacrit.sts2re`。

`tools/debug/game-frame-stats.py <结果目录>/game` 读取 `game.surf` 和 `game.godot`，可用 `--processor` 读取 `game.pftrace` 的进程 RSS。SurfaceView 的实际呈现时间来自 SurfaceFlinger `--latency` 第二列，不用面板 Hz、`FramePostDraw` 或系统合成帧代替；按启动时钟和单调时钟配对，历史窗口断档或缺少完整两战时报错。`run` 包括开局、转场、奖励和两战，`idle_tail` 只取开始前 5 秒。KGSL 忙碌比是设备计数器；CPU 秒、GPU 忙碌比和渲染器内存都不是瓦数，USB 充电中的电池读数不能当作应用耗电。部分 ROM 不提供该图层或 KGSL 计数器。

`game.power` 记录采集前后的供电状态。提供 trace processor 且两端都在放电、没有外接供电、采样电量没有回升并且窗口内功率采样连续时，`device_battery_w` 为 Perfetto 电池功率的时间加权均值（瓦），包含屏幕和系统，不是应用独占功耗。保持亮度与温度相近，短窗口不宜推断续航。`swap_mean_mib` / `swap_peak_mib` 是进程换出量，不是压缩后占用；同时阅读 RSS。探针不在出牌时遍历 Mono 堆。

开启「功耗优化」并重启后，`Spine atlas: first reduced page` 记录首张已实际缩小的图集页尺寸。配套 OpenGL ES 引擎另记 `Spine GLES: first 120 active passes`：`slots` 为走合批路径的可见部件数，`merged` 为合入前一个批次的部件数，`transparent` 为省略的透明绘制。统计从进程首次命中开始，120 次有效画布提交不等于 120 帧，也不限定战斗。两行仅用于确认路径命中，不是耗电量或帧率测试结果。

`Spine GLES cache` 还会分别报告颜色与 UV、索引复用所省的上传字节。`Canvas GLES` 的 `hits` 表示整批实例复用，`partial` 表示只上传变化的范围，`replay` 为重放的静态指令列表数，`saved_bytes` 为省下的上传字节数与请求量。`Spine GPU skinning: first weighted attachment` 记录首个符合 GPU 蒙皮条件的网格规模，不代表所有角色都走该路径。以上均不是设备功耗读数。

`windows.combat` 合并两段战斗的真实呈现间隔，FPS 按总帧数和两段总时长计算，百分位从两段合并样本计算，不将奖励和地图的时间算成一帧。通常先跑上述无详细追踪基准。另用[配套原生构建](building-and-packaging.md#native-perf) `full` 的 GLES 版本和独立空测试配置诊断慢帧：

```bash
STS2_TRACE_FRAMES=1 TRACE_PROCESSOR_SHELL=/path/to/trace_processor_shell \
  tools/debug/benchmark-gameplay.sh PROFILE_ID 110
```

`game.counters` 在采样结束后一次性写入。`game-frame-stats.py <结果目录>/game --native --processor /path/to/trace_processor_shell` 可离线重算 `game.frames.csv`。每行是相邻两次 EGL 返回之间的 GLThread 时间，按开局、战斗、奖励和出牌进度定位，包含托管线程分配增量、绘制调用数、编译次数与各阶段独占墙钟时间。动作标记仅覆盖提交调用，不包含其后整个异步动作。跨线程 GC 的重叠单列，不能再加到帧时长上。`native` 摘要统计超过 12.5 ms 的区间及其中耗时最多的游戏方法令牌；令牌只对同一程序集有效。缺交换、缺帧或时序不一致时不做归因。**EGL 返回不是 GPU 完成或屏幕呈现**；开启追踪会增加开销，不混入普通对照组。

## 产物位置

本地结果默认写入：

```text
.agent/debug/runs/<run_id>/
  result.json
  am-start.txt
  logcat-live.txt
  logcat.txt
  perfetto-trace
  app-files/automation-run/
  app-files/launcher/
  app-files/logs/
  profile-logs/
```

设备侧结果写入：

```text
<files>/automation/token.txt
<files>/automation/inbox/<run_id>/
<files>/automation/runs/<run_id>/request.json
<files>/automation/runs/<run_id>/result.json
<files>/automation/last_result.json
```

这些都是本地调试数据，不应提交。

## 安全边界

自动化入口由 `DebugAutomationActivity` 承载，`DebugAutomationReceiver` 只负责把广播转交给该 Activity。脚本安装后会用 `run-as` 写入 app 私有 token；每次 `am start` 必须携带同一 token，否则应用会写入失败结果并拒绝执行。

当前 release 构建仍是 `debuggable=true`，所以获得 ADB 授权的主机可以通过 `run-as` 读取 app 私有数据。只在可信电脑上启用 ADB，测试完成后可撤销设备授权或卸载测试 APK。
