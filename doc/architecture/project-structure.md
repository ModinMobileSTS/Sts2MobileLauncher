# 项目结构与版本模型

## 1. 分层定位

本仓库把 Slay the Spire 2 Android 侧拆成三层：

1. **Android shell / launcher / 附加设置**：位于 `android/`，负责 UI、导入、版本/兼容包管理、启动 Godot、日志和文件管理。
2. **原版游戏 payload**：用户本地提供 PC zip 或 libarchive 支持的常见归档，导入到应用私有目录；仓库不包含游戏本体。
3. **Android 兼容包**：位于 `port-mod/` submodule。legacy mode 仍可按游戏版本分支编译独立 `STS2Mobile.dll` / `port_compat.pck`；flat matrix mode 从同一 checkout 的 target 配置构建 schema 2 family 包，每个 target variant 拥有自己的 dll/pck。
4. **通用离线启动层**：位于 `offline-bootstrap/`。它独立于 `port-mod`，不静态引用 `sts2.dll`，构建 `sts2-android-offline-bootstrap.zip` 作为最低优先级 fallback；只有导入 payload 没有任何已安装 full compat 包按 SHA/version 命中时才会被自动推荐。它按运行时 API 形状解析已知 `ModelDb.Init` 合约，未知语义 fail closed；probe v2 只有在真实 two-phase 完成后才标记 `ready`，已知失败的 pack/version/SHA tuple 不再自动匹配。

## 2. 仓库目录职责

```text
s2_re/
  AGENTS.md                        # 编码代理/维护者全局总纲与文档路由，不是用户手册
  README.md                        # 普通开发/测试入口与用户可见说明
  LICENSE                          # 本仓库原创代码 MIT License
  THIRD_PARTY_LICENSES.md          # 第三方来源与许可证摘要
  android/                         # Android shell + Godot Gradle 工程
  port-mod/                        # git submodule: Android 兼容 patcher 与 target matrix
    STS2AndroidPortCompat/         # full compat C# / Harmony patch 源码
    tests/DeferredModPatchQueue.Tests/ # 合成 sts2 fixture；回归 PatchAll 过早 UI cctor，不含商业代码
    tests/ExtendedMultiplayerRoom.Tests/ # 合成 Godot/STS2 shape；回归超过四人的宝箱/休息点 UI，不含商业代码
    tools/test-deferred-mod-patch-queue.sh # 运行上述 #33 Ekyso Harmony 回归
    tools/test-extended-multiplayer-rooms.sh # 运行超过四人房间 UI 合成回归
  offline-bootstrap/               # 通用离线启动层、反射契约解析/测试；输出 schema 2 offline fallback compat pack
  tools/android/                   # runtime 同步、Gradle 环境、compat pack staging
  tools/package/                   # importer/direct APK 打包、payload zip 校验
  tools/debug/                     # ADB 自动化调试、安装、导入、启动、日志/性能采集脚本
  tools/deps/                      # GitHub 外部参考项目清单与自动准备脚本
  tools/git/                       # 父仓库/submodule HEAD 巡检
  doc/                             # 公开项目文档入口（doc/agent/ 为代理专题护栏）
  dist/                            # 本地构建输出，gitignore
  .agent/                          # agent 临时计划/报告/工作树/参考 clone/changelog/历史备份，gitignore，不追踪
    agent-docs/changelog/          # agent-only changelog，不提交
    historical-backup/docs/        # 旧 docs/ 历史 diff/validation 本地备份，不提交
```

## 3. Android shell 主要组件

- `GameSettingsActivity`：默认 launcher，承载欢迎向导、游戏主页、设置页、版本页、MOD 页，负责启动前检查；桌面图标默认打开附加设置，也可在设置页切换为完成向导后自动直接启动游戏；启动器更新检查可在关于页手动触发，手动无新版本时用 snackbar 提示，手动失败会弹窗显示原因，启动时自动检查无更新或失败仍保持静默日志。手机保持竖屏启动器，平板/大屏允许系统方向并在横屏时使用左侧 Navigation Rail、居中最大宽度内容、首页双栏与设置/关于双列卡片；游戏本体 `GodotApp` 保持横屏，旋转模式可在普通横屏、反向横屏和横屏传感器自动切换之间选择。游戏主页采用 MD3 深色仪表盘：顶部 Steam chip、动态渐变启动卡、未导入空状态、MOD/存档双状态卡和 4 列维护/高级工具快捷入口；MOD 页 Chip 操作组提供创意工坊入口；启动器图标统一通过 bundled Material Symbols Rounded 字体渲染。
- **启动游戏**：首页和首次向导的启动按钮在准备文件时原位显示进度。百分比反映准备阶段，不是剩余时间；复用已准备的文件时会跳过相应进度段。校验通过后，圆形波纹从按钮中心展开，再进入游戏启动画面。关闭系统动画时跳过转场。
- **关于 → 检查启动器更新**：点自动检查开关旁的刷新图标可立即检查；图标与按下时的反馈区域居中对齐，手动检查不改变开关状态。
- **关于 → 贡献者**：首次展开时从 GitHub 获取启动器与兼容包两个仓库的贡献者，排除机器人，同一账号只显示一次。点用户名可打开 GitHub 个人主页。如果只加载了部分名单，可保留已显示的结果并点“重试”。
- **设置 → 系统 → 存储空间管理**：按文件大小汇总所有配置的私有文件和应用缓存，不含安装包。导入与工坊模组分开统计，存档、快照、云同步备份也分别列出。点分类或「查看空间分布图」逐层查看，方块面积表示占比，列表按大小降序。文件和目录可在文件管理中定位并预选，缓存仅供查看。快捷清理只包括工坊首页缓存、超过 24 小时的分享副本和临时预览；归档日志须另行勾选。卸载模组和本体请使用对应管理页。
  - 「其他文件 → tmp」是共用的临时目录。MonoMod 在 Mono 上会为动态补丁生成 `MonoMod_DMD_<32 位小写十六进制数>.dll`。冷启动时，启动器会在后台清理这个目录顶层的旧补丁文件。本次运行新生成的文件留到下次冷启动再清理，不影响 `launcher/preload-jit*.json` 预热记录。快捷清理不会清空 `tmp`。
- `ScrollableBottomSheet`：启动配置编辑、缺少兼容包推荐、版本/兼容包详情、设置单选、Steam 云模式、MOD 分组/告警和文件操作共用有界滚动面板。短内容按内容高度显示，长英文/大字体内容随窗口可用高度滚动，底部操作可滚动到达；顶部 48dp 手柄独立固定。正文滚到顶部或底部后继续拖动不会收起或关闭面板，关闭使用顶部手柄下拉/点击、系统返回或允许时点击遮罩；取消、横向及多指手势不会触发手柄关闭。预加载详细面板保留原有首次上滑展开规则。回归：`ModalScrollingTest`。
- `ExtraSettingsUi.scrollableDialog`：自定义输入/列表对话框将说明与正文放进同一滚动区，标准标题和确认/取消按钮独立；软键盘弹出时重新约束视口，并收紧上下留白。Steam 登录/Guard、WebDAV 连接、Nexus Key/NXM、LAN 兼容 MOD 列表、MOD 分组选择/命名/备注、配置/文件命名、LLM 配置、导入/Steam 进度和检查器输入/结果使用同一规则，不以固定高度子列表挤占长说明和搜索框。内建的消息/选项对话框及已有完整滚动正文保留原有滚动机制。回归覆盖长英文、200% 字号、窗口缩小后的末项和脚本末行光标、搜索保留勾选及配置校验反馈。
- `FileBrowserActivity` / `LogViewerActivity` / `LogFileViewerActivity`：启动器工具页使用独立 `Theme.Sts2Tools`，统一顶栏、Bottom Sheet、对话框和列表点击的深色 Material 3 样式；选择模式标题为白色。文件页固定在应用私有 `files` 根目录内，用面包屑、剪贴板横幅、名称/时间/大小排序、底部新增/导入抽屉和选择模式底栏承载复制、导入、导出、重命名、删除与文本编辑；关闭选择模式立即取消底栏动画并移除底栏。日志列表多选仅提供分享和导出，右下角“一键打包最新”独立选择修改时间最新的 live `godot.log` 和 `sts2.log`，不打包归档。详情页保留行号、等级筛选、菜单搜索和跳尾；未选择时底栏为复制全部、分享、导出、所在位置，选择时改为复制、分享片段和上下各扩展 20 行。换行约束实际内容宽度，关闭后允许横向滚动；双指连续调整字号为 10–30sp，并保留阅读锚点、筛选、搜索和行范围。创意工坊页面不随工具页改造变更。
- 日志列表先在后台检查内、外部存储的全局和各启动配置的运行日志，再无排序迭代遍历其他目录中的 `.log`，以及 `logs/` / `sentry/reports/` 内的无扩展名文件。首批结果立即发布，后续 UI 最多每 150ms 合并刷新一次。未发现条目时居中显示加载动画和扫描文字，发现任意条目后改为顶栏下方的 4dp 进度条；即使筛选没有可见结果也保持进度条，扫描完成或失败时隐藏。页面销毁时取消扫描和待投递批次。
- 扫描中即可搜索、筛选、打开或长按选择已发现的日志。“一键打包最新”在找到任一运行日志后即可使用，按点击时已发现的每类最新文件打包，不受筛选影响。点“全选”会继续选中新发现且符合当前筛选的日志；手动调整勾选后不再自动追加，修改筛选或退出多选则清空选择。分享和导出以点击时的选择为准。
- Android 11+ 重启启动器后可在“崩溃报告”查看应用异常退出、信号、低内存或无响应记录。Android 12+ 可附系统保留的原生栈，取不到时仍显示退出原因；非零退出、信号和低内存不等同于代码崩溃。“一键打包最新”还附上本次游戏启动后最近 24 小时内最新的退出报告；已重新进游戏时请从列表单独选择旧报告。仅保留本机可读摘要，不转存原始内存、文件描述符或系统日志缓冲，关闭日志可停用收集。
- 启动时无响应或闪退，请重开启动器后先分享日志，再重进游戏。若最近一次异常发生在游戏主循环开始前，“一键打包最新”和顶部最近报告的分享按钮会在可用时附上该次启动的 `android-launch.log` 片段，即使 `godot.log` 还没生成。引擎初始化、本体挂载、项目配置读取分别记开始和耗时（微秒）；只有开始标记说明采集到的最后进度，不能单凭它断定原因。手选分享和导出不会追加文件。
- **游戏画面卡住但没退出**：开着日志即可，不必开启性能记录。前台游戏连续 5 秒没新帧先记警告，10 秒仍未恢复会在“日志 → 运行日志”留下 `hang-*.log`（识别到资源加载时放宽至 30 秒）。不弹窗、不强退、不自动重启；同一次前台停顿只记一份，恢复出帧后补记。报告含可用的渲染线程 CPU、Java 栈、启动配置和日志中已出现的场景、遭遇及 MOD 标识，不是 Android ANR 或 C# 调用栈，最后发消息的 MOD 不一定是原因。“一键打包最新”会独立附上最近一次游戏启动后 24 小时内的新近报告；重进游戏后请手选旧文件。
- **应用无响应**：Android 11 及以上开启日志后，如果最近 24 小时内最新的退出报告是系统确认的 ANR，且之后没再启动游戏，下次打开时会先显示一次报错页。点“查看 ANR 报告”读详情，“导出日志”保存 ZIP，分享图标直接发送。只包含本次报告和可用的对应启动片段；系统没保留堆栈也能导出。返回启动器这一次不会自动进入游戏，不改变直启偏好。应用卡住时仍由 Android 显示系统提示。
- `TextEditorActivity`：从文件浏览器点开不超过 4 MiB 的 UTF-8 文本。基于 [Sora Editor](https://github.com/Rosemoe/sora-editor/tree/0.23.7) 核心，按扩展名高亮 JSON/`.save`、YAML、INI 类配置、XML/HTML 与常用代码；未知格式按纯文本打开。点文件名查看详情，点语法名称切换模式，点行列号跳行。“更多”提供自动换行和只读模式。特别长或符号密集的行只高亮前段，超长行文件默认不换行，不截断正文。底部符号栏可横向滚动；查找替换在文件内进行，不发送文件内容。保存保留 UTF-8 BOM 与既有换行符；保存期间的新修改仍标为未保存。交给其他应用编辑前须先保存，返回后重新读取。二进制、无效 UTF-8 或超大文件不可在内置编辑器中改写。
- `llm/`：通用 OpenAI-compatible Chat Completions 连接、加密配置、可取消 HTTP 与内存多轮工具会话，不依赖日志页面或 Steam 账号。
- `loganalysis/`：独立 `LogAnalysisActivity` 与只读 `LogTools`，日志列表、详情都可打开。文件发现复用列表的 `LogFileScanner`，不使用打包分享的 latest-only 规则。
- `SteamAccountActivity`：Steam 中心，负责展示 Steam 登录/Guard/refresh token 状态、SteamPipe 下载 STS2 payload，以及当前 launch profile account root 的 Steam Cloud 手动/自动同步。游戏本体下载可选择 1 / 2 / 4 个 chunk worker，默认 2；该设置只改变有界下载 worker 数，不改变单 writer 落盘和完整性校验。credential auth 的网络生命周期不再由 Activity 持有：Activity 只绑定并观察认证服务，切到 Steam App 时触发的 `onStop()` 只解绑，不取消事务。
- `CloudSaveDialog`：设置 → 存档、Steam 中心、WebDAV 中心共用同一存档对比和待处理入口。`SavePreview` 按普通/MOD、档位和单人/联机展示；`CloudSyncQueue` 分开记录两项服务的结果，强制覆盖选择不入队。详见[存档对比、重试与恢复](../plan/steam/steam-login-download-cloud-plan.md#124-存档对比重试与恢复)。
- `Sts2SteamCloudClient`：Steam Cloud 仅对 Steam 返回的 CM 候选和授权文件主机的地址择优，支持 IPv4 与 IPv6/NAT64，服务器列表优先于本机缓存和默认端点。下载使用流式校验，不经工坊第三方兼容访问线路，写入开始后不自动重放。
- `Sts2SteamPayloadDownloader`：下载页“自定义”卡片展开后支持分支名或指定 Manifest；Manifest 模式可读取 Steam 可见分支的当前 Windows x64 depot `2868841` 清单，也可手动输入无符号 64 位 ManifestID。列表不是历史目录，查询失败仍可手动输入。精确模式不查询最新版来替换目标、不用其他清单补齐缺失文件，继续复用 prepared manifest、稳定任务目录与 payload 安装流程。来源记录的 `selection_mode` 为 `branch` / `manifest`，`request_branch` 仅表示授权请求分支；手动输入时 `source.steam.branch` 留空，防止 Workshop 把请求参数误当内容归属，按原逻辑回落到兼容包 target 分支或询问用户。
- `SteamAuthForegroundService` / `SteamAuthTransactionManager`：Steam credential auth 的事务所有者。服务以 `dataSync` 前台任务持续轮询并发布通知；手机 App 确认 challenge 选中后立即轮询，因此可直接切屏批准且不依赖小窗。BeginAuth 返回后，manager 把短期 transaction handle 加密保存；CM 断开时使用新连接复用原 `client_id` / `request_id`（以及已轮换的 `new_client_id`）恢复 PollAuthSessionStatus。Activity 重建或可恢复进程重启后从 handle 恢复；成功仅在 transaction generation 匹配时原子提交 refresh token，取消/过期只清除 pending handle。
- `SteamDepotDirectoryDownloader` / `SteamCdnTransport`：SteamPipe manifest/chunk 传输层。上层在筛选 depot 时把已解析的 prepared manifest 直接交给目录下载器，避免正式下载前重复拉取 manifest。chunk 下载使用 1 / 2 / 4 个 worker、容量受限的结果通道和单 writer；在途压缩包与解压结果按 JVM 最大堆的约 `1/12` 计预算，并限制在 16–64 MiB。本体文件最终按 manifest SHA-1 严格校验，不能只凭 chunk Adler32 放行。一次本体任务复用已登录 CM session；每个 app/depot 的 CDN pool 先按 Steam weighted load/历史健康排序，再按真实 chunk 吞吐与延迟 EWMA 动态分配节点，失败节点短暂冷却并自动切换。Steam 目录返回 `use_as_proxy` 时，传输层始终先尝试 proxy route，再回落 origin route，即使 proxy 仅支持 HTTP 而 origin 支持 HTTPS；同时遵守 `bypass_proxies_of_type`。SteamPipe manifest/chunk 会跟随 Steam 区域内容节点返回的 HTTP(S) 301/302 等重定向；Workshop 下载调用方采用连接/读取/写入/整次请求 `25/75/75/120s` 的折中超时，本体下载保留自己的独立策略，共享 transport 不覆盖二者；depot auth token 只会发给 Steam 返回的 origin/proxy 及其区域内容重定向目标，不会交给 Steam Community 图片/API 使用的 rmbgame 兼容访问。OkHttp 使用 coroutine-aware 异步 Call，取消下载会向下取消正在执行的网络请求；CDN token 按过期时间缓存，403 刷新按 host 合并并发请求。payload 下载/安装还用 `<files>/steam/downloads/locks/payload-download.lock` 做全局独占，避免 Activity 重建或不同 branch 任务同时进入 staging/import。
- `SteamWorkshopActivity`：Steam 创意工坊页面，采用列表、详情、已下载、设置四屏结构；侧栏支持“热门 / 最新发布 / 最近更新 / 最多订阅”排序和“本周 / 30 天 / 3 个月 / 6 个月 / 一年 / 全部”时间筛选，内容可滚动，并在顶部显示 Steam 中心登录账号/SteamID64 或匿名状态。公开首页优先使用 Steam 社区数据，5 分钟内可复用相同筛选的首页，一天内可在刷新时显示上次结果。已登录时默认周热门下的关键词搜索优先通过 Steam CM 查询，超时回落公开浏览；侧滑菜单底部提供按 Workshop ID/URL 直接打开已知条目的入口，搜索框粘贴纯数字 ID 或 Workshop URL 时也会直接进入应用内详情；列表预览图、详情截图和前置 MOD 均从真实 Steam 页面/API 读取，列表靠近底部自动加载下一页并追加条目，图片仅在开启兼容访问时可在原站和兼容线路间重试。默认开启“创意工坊兼容访问”，对 `steamcommunity.com`、常见 Steam 图片媒体域和 `api.steampowered.com` 使用与 WorkshopAndroidDownloader 相同的 rmbgame 转发路径，并允许参考项目同款 SteamPipe HTTP-only CDN endpoint 及区域内容节点重定向，以处理部分网络下原始 Steam Community/API 直连超时、UGC manifest/chunk 的 301/302 跳转失败和 Android 明文策略拦截。下载条目通过 MOD 导入 staging 流程安装到当前 launch profile MOD 根；创意工坊设置页提供“下载分支”：默认 `auto`，自动优先使用 Steam 下载 payload 时记录的 `source.steam.branch`，其次使用当前启动配置兼容包 manifest target 上的 `steam_branch`，两者都没有时才在下载前询问；也可固定为 `public`、`public-beta`、自定义分支或“每次询问”。下载器会通过 Steam CM `PublishedFile.GetItemInfo#1` 探测 author snapshots；若该接口没有返回 snapshots，则继续用 `PublishedFile.GetChangeHistory#1` 从 saved snapshot 历史中提取 branch min/max 与 manifest；固定分支或 `auto` 已能推断分支时会直接进入后台下载，manifest/depot/request code 在下载任务内部解析，避免一键队列被 UI 级分支解析串行阻塞；设置为“每次询问”或自动无法推断时才弹出分支/manifest 候选 Dialog。候选项显示 branch、manifest、depot、snapshot 时间、branch min/max、解析来源与 fallback 原因，用户选择后才开始下载；选择的 branch 会传给 `ContentServerDirectory.GetManifestRequestCode#1`；当 Steam 只暴露默认 manifest 而没有分支快照时，Dialog/自动解析会额外派生目标分支的“按分支请求默认 manifest”候选并明确标注 fallback 原因；CM snapshot、change history 和默认 manifest 都不可用时仍提供 WebAPI `hcontent_file` / `file_url` fallback 候选。最终目录为设置中的导入分组（默认 `workshop`）下的 `<branch>/<published_file_id>/` item 目录；匿名状态会尝试公开/匿名下载路径，部分受限条目仍可能需要登录；下载前核对 Steam 声明的前置数量、子项 ID 或详情页 `RequiredItems`，不完整时可重试，用下载记录和对应 item 目录中真实存在的 MOD manifest 判断前置覆盖情况，缺失时弹出前置列表并可排队一键下载。下载支持后台任务，列表/详情按钮点击后立即变成圆形进度环和居中的方形停止按钮，已下载且当前版本按钮显示“详细信息”并打开该 item 目录内的本地 MOD 详情；已下载页条目卡片和条目图标按钮进入应用内 Workshop 详情而不是跳转 Steam App；后台下载线程使用低优先级，直链与 UGC 路径会合并进度事件，UGC 分块下载非计费默认 6 路、计费默认 2 路（手动 1–8 优先）；导入成功后立即静默删除原始下载 staging，启动器/创意工坊页每天最多一次静默清理残留 `<files>/workshop/downloads/` 条目；若只有下载记录但 item 目录找不到对应本地 MOD，则显示本地文件已删除并提供重新下载。已下载页分为“下载中 / 已下载”，手动检查更新位于 AppBar；可删除单条下载记录，并可勾选同时删除对应 `published_file_id` item 目录。下载后在 `<files>/workshop/library/index.json` 按 `published_file_id@workshop_branch` 记录 `published_file_id`、`workshop_branch`、resolved manifest、解析来源、匹配 branch min/max、远端更新时间、导入的 MOD ID、item 安装根目录和安装摘要，用于后续更新检查；更新任务会沿用已安装记录的分支，导入完成后直接覆盖旧项并清理同一条目的 legacy 索引记录，避免分支迁移前的旧记录继续提示更新。页面内包含创意工坊网页入口、已下载列表、导入分组、兼容访问开关和 UGC 分块并发设置。
- `WebDavCloudActivity`：WebDAV 云存档中心，负责 WebDAV URL/用户名/密码/远端槽位配置、连接测试，以及当前 launch profile account root 的 WebDAV 手动/自动同步。
- `LocalSaveSnapshotManager`：启动前和干净退出后自动创建当前配置存档目录的 ZIP 快照；存档时间线支持手动创建、收藏、锁定和校验后恢复。默认保留最近 5 个未保护快照，收藏或锁定的快照另计。
- `GodotApp`：真正的 Godot Activity，拼接 Godot 命令行，加载 imported PCK 或 bootstrap PCK，暴露 Java bridge 给 C#；干净退出回设置时写入云存档/本地快照自动处理 marker。Java 不再把 `fullscreen_render_size` 追加为 Godot `--resolution`；动态渲染分辨率由 compat 在根 renderer viewport 内处理。窗口焦点变化只更新 Java 侧生命周期状态，不再直接调用 `GodotLib.focusin/focusout`，避免与 Godot Activity 自身 pause/resume 焦点派发重复。附加设置启用“音量上键打开软键盘”后，音量上键与应用内快捷面板统一通过 `GodotKeyboardBridge` 复用 Godot runtime 已创建的透明 `GodotEditText` / `GodotIO.showKeyboard()` 输入代理，不再把 IME 请求发给没有 `InputConnection` 的渲染 `SurfaceView` 或 DecorView；代理会保留当前文本、光标/选区和键盘类型，并把软键盘实际发送的 F1–F12 `KeyEvent` 交给 Godot `GodotInputHandler`，普通文本仍由 Godot 自带 `GodotTextInputWrapper` 转换为游戏输入事件。
- `PayloadManager`：导入 PC zip/常见归档或 SteamPipe 下载目录、校验必需文件、patch 私有 PCK copy、写 `.payload_manifest.json` 并安装到 payload store。
- `LaunchProfileManager`：维护 payload store 与 launch profile，支持同一游戏本体多套全局/隔离存档和 MOD 配置，profile 保存 `compat_pack_id`、schema 2 family 的 `compat_target_id`，以及 `compat_selection_source=auto/manual/unknown`。仅明确自动选择的 offline 绑定可在出现匹配 full target 时升级，手动选择、旧配置来源不明及已有 full 绑定不重选；详见 [Payload 导入与版本匹配](../runtime/compat-pack-loading-flow.md#4-payload-导入与版本匹配)。旧 schema 1 bundled 包仍按既有规则迁移到 flat family target；切换时不复制 PCK。
- `GameBodyVersionManager`：legacy facade，版本选择委托给 `LaunchProfileManager`。
- `ModInstallStore`：Android shell 的 MOD 安装归属与文件事务层，不参与 C# MOD 加载。按实际 MOD 根目录将文件路径、长度/SHA-256、manifest 身份/版本和共享归属持久保存在 `<files>/launcher/mod-installs/<scope_sha256>/`；全局与各隔离 profile 分开。完整更新清理未修改的独占旧文件，补丁导入保留缺失文件，历史无记录安装只清理已知主文件。未知/生成文件不纳管；更新保留修改过的旧文件，卸载先备份到记录目录的 `preserved/<uuid>/`。本地/Nexus 与 Workshop 复用写前日志和独占锁，Workshop 仍整 item 替换。进程中断后恢复文件与安装记录，损坏日志或不安全路径阻止继续启动；不改游戏 DLL、MOD 布局、启用状态与展示分组。用户规则见 [MOD 安装记录与安全更新](../modding/mod-and-compat-notes.md#31-安装记录完整更新与卸载)。
- `CompatPackManager`：安装/选择/删除兼容包，从 APK assets 安装内置包；支持 schema 1 单目标包、schema 2 family 包和受限的 schema 2 offline bootstrap 包，并按 payload `sts2_dll_sha256` / version 匹配具体 target variant。`sts2_dll_sha256` 同时兼容单字符串和数组，同一 API-compatible variant 可记录多个原版 DLL SHA，精确匹配会检查全部元素；版本页和 ADB 状态会展示完整 SHA 列表并保留 legacy 主 SHA 字段。同等精确命中时优先推荐 schema 2 family 包；offline bootstrap wildcard 只在没有任何 full compat 包命中时作为最低优先级 fallback。当前 profile 未选择包、包已删除或 schema 2 target 缺失时，启动页 Bottom Sheet 会先在内置/已安装 full targets 中推荐，再按上述规则尝试 offline fallback；只有用户点击使用推荐才写回 profile，另一个入口直接打开兼容包管理。schema 2 解析要求 `compat_target_id` 真实存在，不得回落到 family 第一个 target。它读取 probe v2 并按 pack id、target、compat version、source zip SHA、payload version 与 DLL SHA 校验状态：终态失败不再参与自动推荐，手动选择时显示失败详情并允许诊断重试。安装 bundled 包后触发旧 bundled 选择到 flat family target 的迁移。
- `GameLaunchPreparationManager`：启动前准备 Mono publish 目录、兼容包 dll、overlay pck、游戏 assemblies、纹理缓存。
- `HighRefreshRateController`：每个 `GodotApp` Activity 自持有的 Android 显示刷新率请求器，由当前 profile 的 `android_display_refresh_rate_mode` 选择 `high`（默认最高兼容刷新率）、`60hz`（同尺寸 60Hz，容许 59.94Hz）或 `system`（清空 Window 偏好并撤销 Surface vote）。旧 `android_high_refresh_rate_enabled` 仅用于迁移，true/false 分别变为 high/system；新字段优先，迁移后移除旧字段。没有暴露兼容 60Hz 目标时撤销既有请求并交回系统，不选 50/90/120Hz，也不改变游戏 FPS 上限或 VSync。启动、恢复、焦点与主循环请求以 generation 合并；实际 apply 必须满足 resumed、有焦点、render `SurfaceView` attached 与有效 Surface。唯一 `SurfaceHolder.Callback` 维护 surface epoch，以 100/500/1500ms 有限重试等待 Surface；失焦、pause、destroy、Surface 销毁或模式切换使旧延迟任务失效。Android 12+ 对同一 Surface 的未变模式只投票一次，切换模式允许更新/撤销 vote；有精确 mode 时设置 mode ID，否则清空 ID 并使用 refresh-rate-only。延迟观测实际 mode/Hz，mode 不符不得报告 verified。不使用 `SurfaceControl`，不改 Surface/viewport 尺寸。启动器“系统”与游戏内 Android 设置均提供三挡单选。
- `DisplaySettingsPatches` / `UiScalePatches`：compat 根 Window 的逻辑缩放统一为 `CanvasItems`，前者是 `ContentScaleMode` / `ContentScaleAspect` / `ContentScaleSize` 的唯一协调者。自动比例使用原版 UI scale target，固定比例使用对应 fixed target，`global_scale` 独立作为 `ContentScaleFactor`；`fullscreen_render_size` 不参与逻辑 owner 选择，而是在游戏内修改后立即调整根 renderer render target。compat 会先完成所有高层 `ContentScale*` setter，再只通过 `RenderingServer.ViewportSetRenderDirectToScreen(false)`、`ViewportSetSize()` 与 `ViewportSetGlobalCanvasTransform()` 写入 renderer 侧目标；scene `Window`、输入变换和 Android `Surface` 都保持不变，也绝不调用 `SurfaceHolder.setFixedSize()` 或 `ViewportAttachToScreen()`。`0x0` 会恢复当前 native attachment 尺寸与原始 canvas transform。非零预设按当前 native attachment 宽高比以 Expand 语义覆盖请求矩形，例如 native `2400x1080` 选择 `1280x720` 时实际 render target 为 `1600x720`；自定义目标长边上限为 `max(4096, native 长边)`。根窗口 `SizeChanged`、应用 resume 和一致性 repair 后都会重投 renderer 状态，避免高层 setter 或窗口重建覆盖动态分辨率。
- `ExtendedMultiplayerRoomPatches`：只处理超过四人的客户端房间 UI 四槽限制，不改变玩法或网络状态。宝箱按同步器当前遗物数动态实例化 holder、用可见槽位保护本地默认焦点并按玩家数分散奖励/剪刀石头布手势；休息点在原版 `_Ready()` 的玩家索引循环前创建有序角色容器。四人及以下保持原版布局；其他原版界面仍可能包含四人假设，因此 `max_multiplayer_players > 4` 仍标记为实验功能。
- `CombatVfxPoolPatches`：当前战斗房间内的显式白名单池，仅正常完成后保留伤害数字/命中火花/小刀/大斩击/火焰爆发，空闲上限 16/8/8/2/2；超额并发仍完整创建。新增两族均为已核对的 Node2D/粒子树，复位位置/缩放/颜色/可见性后重新 Ready、Restart 粒子并使用新 CTS；未知节点/子脚本及其他 owner 的工厂、生命周期或 tint 修改走原版路径。保留逐播放租约、外部移除销毁和离房释放，不全局枚举 VFX、不保留启动预热备件、不改预加载或 GC。
- `godot-debug-menu` overlay：打包进 `port-mod/overlay/addons/debug_menu/`，由设置页“系统 → 性能面板”四档单选控制：关闭（默认）、极简（FPS 数字）、简洁（FPS 数字与曲线）、完整（帧时间、CPU/GPU 图表与渲染器/硬件信息）。下次启动生效。

### 3.1 日志分析模块

在日志列表右上角打开“日志助手”，或在某个文件的详情菜单选择“LLM 分析”。配置支持 Chat Completions 工具调用的服务后直接提问，不必勾选文件。Base URL 支持服务根地址、带 `/v1` 的基址或完整 `/chat/completions`；可选 Thinking Effort 原样发送为 `reasoning_effort`。

- 从居中引导页点示例或输入问题即可开始。提供方会收到问题及按需检索的文件信息和日志片段，因此应使用可信服务。助手不能写文件、执行命令或读取日志范围以外的文件；打开页面本身不会传输日志。
- `LlmSettings` 使用 `EncryptedSharedPreferences` 保存配置，不明文回退、不清除读取失败的既有配置；密钥不进入 Intent、日志或模型消息。问题、回答与工具会话只在内存中持有，页面销毁结束会话。
- `search_logs({})` 实时列出日志元数据：当前打开的文件优先，其余按修改时间由新到旧。用 `query` 匹配相对路径或文件名（不分大小写），用 `next_offset` 翻页；包括当前及历史启动配置的日志、轮转文件与崩溃报告。列目录不扫描正文或统计行数。
- `search_logs({file_id, keyword, start_line?, limit?})` 类似 `grep -Fn`，从指定行按大小写敏感的单行字面词定位。`read_lines({file_id, start_line?, end_line?})` 按原文件 1-based 闭区间读取；`file_id` 是带存储根的相对 ID（如 `internal/logs/sts2.log`）。每次重新打开文件；追加、截短和轮转不使会话失效，文件被移走时可再查目录。单次只返回一页，用 `next_line` 继续；长行片段标注起始列与截断情况。
- `ChatSession` 关联标准 `tool_call_id` 并保留追问历史。`OpenAiClient` 发送 `stream: true`，按 SSE 增量消费文本和工具参数；仍能接收服务直接返回的完整 JSON 消息。助手使用 Markwon 渲染 Markdown，等待工具、生成中、错误和停止都在对话内显示。
- HTTP、日志扫描与加密配置读写在后台执行。停止、打开新对话、保存新配置或离开都会取消当前请求；旧回调不会写入新回答，失败或中断的提问不会污染后续请求。HTTP 不跟随重定向，不复用 Steam 凭证或 Workshop 代理。

回归：`tools/android/gradle-with-s2-env.sh testMonoReleaseUnitTest --tests com.godot.game.loganalysis.LogToolsTest --tests com.godot.game.llm.OpenAiSessionTest --tests com.godot.game.llm.ChatSessionTest`。覆盖活跃日志、轮转、目录范围、分页以及流式工具调用、取消和追问；使用合成日志和本地 HTTP 服务，不评估真实模型的诊断质量。

## 4. 版本矩阵

| 通道 | 游戏版本 | 原版引用配置 | legacy port-mod 分支 | ReferenceFlavor | flat target id | legacy 兼容包 id |
| --- | --- | --- | --- | --- | --- | --- |
| 正式/稳定 | `v0.103.2` / `v0.103.3` | `.env` 的 `STS2_ORIGINAL_V103_REFERENCE_DIR` 或 `STS2_ORIGINAL_V103_ROOT` | `compat/v0.103.2` | `original` | `v0.103.x` | `sts2-android-compat-v0.103.x` |
| Beta（旧测试） | `v0.106.1` | `.env` 的 `STS2_ORIGINAL_V1061_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1061_ROOT` | `compat/v0.106.1-beta` | `original-v0.106.1` | `v0.106.1-beta` | `sts2-android-compat-v0.106.1-beta` |
| Beta（旧测试） | `v0.107.0` | `.env` 的 `STS2_ORIGINAL_V1070_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1070_ROOT` | `compat/v0.107.0-beta` | `original-v0.107.0` | `v0.107.0-beta` | `sts2-android-compat-v0.107.0-beta` |
| 正式/稳定 | `v0.107.1` | `.env` 的 `STS2_ORIGINAL_V1071_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1071_ROOT` | — | `original-v0.107.1` | `v0.107.1` | — |
| 正式/稳定 | `v0.108.0` | `.env` 的 `STS2_ORIGINAL_V1080_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1080_ROOT` | — | `original-v0.108.0` | `v0.108.0` | — |
| Beta（旧测试） | `v0.109.0` / `v0.109.1` | `.env` 的 `STS2_ORIGINAL_V1090_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1090_ROOT`（历史名，指向最新 v0.109.1） | — | `original-v0.109.0` | `v0.109.0`（稳定 id，显示 v0.109.x） | — |
| Beta 旧测试 | `v0.110.0` / `v0.110.1` | `.env` 的 `STS2_ORIGINAL_V1100_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1100_ROOT`（历史变量名，指向 v0.110.1） | — | `original-v0.110.0` | `v0.110.0`（显示 v0.110.x） | — |
| Beta 旧测试 | `v0.111.0` | `.env` 的 `STS2_ORIGINAL_V1110_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1110_ROOT` | — | `original-v0.111.0` | `v0.111.0` | — |
| 正式/稳定（当前） | `v0.111.1` | `.env` 的 `STS2_ORIGINAL_V1110_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1110_ROOT`（复用现有 v0.111.0 引用） | — | `original-v0.111.0` | `v0.111.1` | — |
| Beta 旧测试 | `v0.113.0` / `v0.113.1` | `.env` 的 `STS2_ORIGINAL_V1130_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1130_ROOT`（历史名，指向 v0.113.1） | — | `original-v0.113.0` | `v0.113.0`（稳定 id，显示 v0.113.x） | — |
| Beta 旧测试 | `v0.114.0` | `.env` 的 `STS2_ORIGINAL_V1140_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1140_ROOT` | — | `original-v0.114.0` | `v0.114.0` | — |
| Beta 当前测试 | `v0.115.0` | `.env` 的 `STS2_ORIGINAL_V1150_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1150_ROOT` | — | `original-v0.115.0` | `v0.115.0` | — |

v0.109.1 与 v0.109.0 的托管 API/方法 IL 相同，资源变化仅为繁体中文本地化，因此共用同一个 variant；保留 target id 与 ReferenceFlavor 历史名称可避免已有 launch profile 失效。v0.110.0 修改了输入、联机版本信息、存档与部分玩法 API，因此使用独立 target；v0.110.1 的 compat 源码 IL 与 v0.110.0 等价，因此复用 `v0.110.0` target id 并显示为 v0.110.x。v0.111.0 再次使用独立 target：它把版本、ModelDb hash 与 MOD 校验移到 transport-level handshake，并要求构造 host/client service 时提供 `PeerVersionInfo`；其原版 DLL SHA-256 为 `0861bfa1df347538d932f22d580e75420f08082792eb914e53b4882764acdbe9`。

默认发行构建内置的官方 full family `v0.8.5` 与本地 matrix 都有 12 个 target。v0.111.1 stable / `public` 和 v0.111.0 beta / `public-beta` 仍是独立记录，共用 `original-v0.111.0`、现有 V1110 引用、`STS2_TARGET_1110`，无 V1111 变量。两版 API、运行时 IL 与依赖等价，但各有原版 DLL SHA、release 身份及 PCK；归档导入未记录 Steam 分支时，Workshop `auto` 仍分别回落到 `public` / `public-beta`。共享实现不保证 MOD 或跨版本 LAN 兼容。

v0.113.x 使用独立于 v0.111.0 的共享 target（稳定 id `v0.113.0`、`STS2_TARGET_1130`）：v0.113.0 新增 Blitz/Dread 模式与独立自定义标记，改变商店购买入口、宝箱 holder 布局与 atlas-aware blur；v0.113.1 虽修改玩法、存档及 tooltip 对齐 API，但兼容层使用的合约与所有 scene/material/shader 条目不变，因此两版共用 variant，不改运行时补丁。两版 DLL SHA-256 分别为 `a6cc282c52b96ad2e01d5692b1144b33aa8e3ba4e969582f648ecb13b2f751d7` / `62ecbe91093e1fa862de4329aac865209dcb297804caf0f0520d92d8c0b4a9c3`。编译引用使用 v0.113.1，保留历史 V1130 变量/flavor 和既有 profile；LAN 始终使用各自 payload 的原版握手与消息表，共享 target 不代表两版可互联或普通 MOD API 完全相同。

v0.114.0 使用同一 family 包中的独立 target、DLL SHA 与 `original-v0.114.0` 原版引用。它复用 `STS2_TARGET_1130` 的 Android patch 路径，但不合并到 `v0.113.x`：原版热键 API、宝箱投票消息及 PCK 均有变化，继续由实际 payload 实现。

v0.115.0 也保留独立 target、DLL SHA 和原版引用，沿用 `STS2_TARGET_1130` 的宝箱布局、LAN 路由与 atlas-aware blur。原版新增 `WongoPoints` 联机序列化字段，继续由原版处理；不支持以 v0.114.0 联机互测代替同版本验证。

`port-mod` 默认跟踪 `main`。APK 打包统一调用 `stage-bundled-compat-artifacts.sh`，默认验签并原样内置 [`bundled-compat-release.json`](../../tools/android/bundled-compat-release.json) 固定的官方 schema 2 ZIP，另 stage `offline-bootstrap/` 生成的 `sts2-android-offline-bootstrap.zip`。本地调试用 `COMPAT_PACK_BUILD_MODE=matrix`，从当前 checkout 的 `port-mod/targets/active/*/target.json` 编译 full family；compile gate 引用目录由 `.env` 解析后以 `CompatReferenceDir` 传给 MSBuild，不需要提交个人 symlink。legacy 内置兼容包列表仍由 `tools/android/bundled-compat-packs.json` 控制，仅在 `COMPAT_PACK_BUILD_MODE=legacy` 时为各分支构建 schema 1 zip。

升级到有 schema 2 family 的 APK 后，启动器会将旧 bundled schema 1 pack id（如 `sts2-android-compat-v0.103.x`、`sts2-android-compat-v0.106.1-beta`、`sts2-android-compat-v0.107.0-beta`）迁移为 `sts2-android-compat` + 对应 target id。所有 ZIP 都是 gitignored 的本地产物。打包与发布详见[构建文档 §6](../build/building-and-packaging.md#6-构建内置兼容包)。

## 5. APK assets 与私有运行时目录

APK assets：

```text
android/assets/bootstrap.pck                 # 无 payload 时的最小 bootstrap
android/assets/port_compat.pck               # legacy fallback overlay
android/assets/compat_packs/*.zip            # 构建时生成的内置兼容包 assets，gitignore
android/assets/dotnet_bcl/                   # 同步的大型 runtime，gitignore
android/assets/payload/SlayTheSpire2.zip     # 直装版临时 payload，gitignore
```

Android Gradle 子模块：

```text
android/steam-protocol/                       # Steam CM/auth/content protobuf 协议子模块
android/steam-content/                        # SteamPipe depot manifest/chunk 下载子模块
```

应用私有目录：

```text
<files>/payloads/<payload_id>/game/         # 不可变导入游戏本体，切换版本不复制 PCK
<files>/payloads/<payload_id>/game/.payload_manifest.json # payload 身份与 patch 记录
<files>/instances/<profile_id>/instance.json # 绑定 payload/compat/save/mod，含可选 compat_target_id 与 compat_selection_source
<files>/instances/<profile_id>/default/1/settings.save # 隔离存档/设置模式使用
<files>/instances/<profile_id>/mods/        # 隔离 MOD 模式使用
<files>/instances/<profile_id>/logs/        # 当前配置日志：godot.log / android-launch.log
<files>/steam/downloads/payload-<fingerprint>/ # SteamPipe 本体稳定任务目录；同 branch/depot/manifest 可校验续传，其他任务 7 天后清理
<files>/steam/downloads/locks/payload-download.lock # Steam payload 下载与安装全局独占锁
<files>/workshop/downloads/                 # Steam Workshop 条目下载 staging / 任务日志；导入成功或每日维护会静默清理
<files>/workshop/library/index.json         # 已导入 Workshop item 的 PublishedFileId / 分支 / manifest 解析来源 / item 根目录 / 更新时间 / MOD ID 记录
<files>/steam/cloud/<profile_id>/           # Steam Cloud manifest、baseline、备份与诊断
<files>/webdav/cloud/<slot>/                # WebDAV manifest、baseline、备份与诊断
<files>/automation/                         # ADB 自动化调试 token、inbox、run result；本地测试数据
<files>/save-snapshots/profiles/<profile_id>/ # 本地存档快照 zip，默认保留最近 5 个未保护快照
<files>/compat-packs/<pack_id>/             # 已安装兼容包；schema 2 在 variants/<target_id>/ 下放 dll/pck
<files>/launcher/selected_instance.json     # 当前启动配置与解析后的运行路径
<files>/launcher/selected_game_version.json # legacy 兼容诊断记录，指向当前 payload
<files>/launcher/selected_compat_pack.json  # 当前启动配置解析出的兼容包诊断记录
<files>/default/1/settings.save             # 全局存档/设置根，profile 选择 global 时使用
<files>/mods/                              # 全局普通用户 MOD 根，profile 选择 global 时使用
<files>/.config/                           # 原生 HOME=<files> 下的应用级共享 MOD 配置/日志，不自动按 profile 隔离
<files>/tmp/                               # 原生 TMPDIR/TMP/TEMP 与 Java java.io.tmpdir
<files>/.godot/mono/publish/arm64/          # Mono publish 目录
<files>/port_compat.pck                    # 启动前 staging 的 overlay
<files>/logs/                              # legacy/global 日志 fallback 与统一应用内 logcat：sts2.log
<files>/exit-reports/                      # 最近 7 天最多 5 份 Android 异常退出摘要（如有）
<files>/hang-reports/                      # 独立保留最近 7 天最多 5 份前台游戏停帧报告
```

Steam 认证状态另存于 Android 加密偏好 `sts2_steam_auth`，不作为普通文件协议暴露。已登录账号仍按既有策略加密保存 refresh token 和 Steam 返回的 reusable guard data；尚未完成的登录只短期加密保存 `pending_auth_transaction` handle，默认 4 分钟失效。handle 包含事务 generation、账号名、Steam client/request 路由 ID、轮询间隔、challenge/phase、创建/截止时间和可能已有的 reusable guard data，但不包含账号密码、加密密码或用户本次输入的 Guard 动态码。密码和 Guard code 只在 Activity 到 bound service 的进程内调用期间驻留内存，不得放进 service Intent、Bundle、通知、诊断文件或日志。

认证服务是 transaction 的唯一网络 owner：手机确认进入等待态前先持久化 phase，随后立刻轮询；Activity 离开前台只解除 UI 观察。普通后台切换、配置重建或系统可恢复的服务重建不会要求“小窗保活”。若 CM transport 断开，服务建立新的未认证 CM 连接并用 handle 中的 ID 续接旧事务，而不是重新提交密码。成功提交采用 generation compare-and-commit，同时写入 refresh token 并删除同一 pending handle；用户取消、deadline 到期或 handle 损坏只删除对应 pending 状态，迟到的旧事务结果不能覆盖较新的登录。

## 6. 版本选择模型

当前实现是“payload store + launch profile”的完整多实例模型：

- 导入 PC zip 或 SteamPipe 下载完成后，payload 安装到 `<files>/payloads/<payload_id>/game/`，`payload_id` 由版本、commit 与 payload hash 派生；同一 payload 不再复制到固定 active 目录。Steam 来源会在 `.payload_manifest.json` 的 `source.kind=steam_depot` 与 `source.steam.*` 中记录 app/depot/manifest/branch、`concurrent_chunks` 等诊断信息。Steam 本体任务目录由 branch、已选 app/depot/manifest 与下载布局版本生成稳定 fingerprint；未完成文件保存在同目录的 `*.steam.part`，重试时逐 chunk 校验后只补缺失内容，完整文件也会先校验再复用。成功导入前所有 part 文件都会完成校验并原子改为正式文件名；旧 `staging-*` / `failed-*` 会清理，其他 fingerprint 任务超过 7 天才清理。
- 版本页以 Material 3 分段页呈现三类对象：`启动配置`、`游戏本体`、`兼容包`。列表项点击后从底部抽屉查看路径、版本、文件统计等详情；兼容包页只负责安装/导入/删除，具体使用哪个兼容包只能在创建或编辑启动配置时选择。schema 2 family 兼容包在兼容包页按 `pack_id` 分组显示，组标题展示兼容层版本和目标数量，组内子项展示各 target 的名称、支持游戏版本与通道；折叠只影响界面显示，不改变匹配或启动配置。
- 版本页维护 `<files>/instances/<profile_id>/instance.json` 启动配置。一个 profile 绑定一个 payload、一个可选 compat pack，并分别记录 save/settings 与 MOD 使用 `global` 还是 `isolated`。schema 2 family 包会额外记录 `compat_target_id`，因此未来停止内置某个旧 target 时，可以只移出该 target 配置，不影响其他 target；`compat_selection_source` 区分自动推荐、手动选择与旧配置未知来源，自动 offline 绑定才能升级到后续命中的 full target。旧 bundled schema 1 选择仍在新版内置 family 包安装后自动改写为 family pack + target。
- 切换游戏版本/配置只更新 `<files>/launcher/selected_instance.json` 与 SharedPreferences，不复制 `SlayTheSpire2.pck` 或解压目录；删除游戏本体或兼容包不会删除启动配置，配置会保留缺失引用并在启动前提示。
- 同一个 payload 可以创建多个 profile：例如同一 beta 本体分别使用全局 MOD、独立 MOD、独立存档等。
- Java 侧 `GodotApp` / `GameLaunchPreparationManager` 根据当前 profile 动态解析 PCK、assembly、settings、mods 与 logs 路径，并写入 `selected_instance.json`；C# 兼容层 `AppPaths` 从 Mono publish 目录或 Android 进程包名推导 `<files>` 后读取该 JSON（避免兼容层早期初始化时调用 Godot API/Java bridge），并由 `SavePathPatches` 将原版 `UserDataPathProvider` 重定向到当前 profile 的 account root。
- 旧 `<files>/game/` 与 `<files>/game-versions/<id>/game/` 会在启动器 bootstrap 时尽量通过 rename 迁移到 payload store，避免大文件复制；`selected_game_version.json` 保留为 legacy 诊断文件。

## 7. 不提交内容

禁止提交：

- 用户 PC 游戏 zip、解压 payload、原版/参考 runtime DLL 或压缩包。
- `android/assets/dotnet_bcl/`、`android/libs/`、`android/assets/payload/`。
- keystore/jks/p12 等签名私钥。
- `android/assets/compat_packs/*.zip`：脚本生成的兼容包 assets，构建时刷新，不入库。
- `.agent/`：agent 草稿、计划、报告、临时 worktree、agent-only changelog、历史备份与外部参考 clone。
- `.agent/debug/runs/`：ADB 自动化调试结果、logcat、Perfetto trace 和拉回的 app 私有诊断文件。
- `dist/`、APK/AAB/APKS、.NET bin/obj。

允许提交但需区分用途：

- `AGENTS.md` 与 `doc/agent/`：编码代理/维护者专用操作约定与专题护栏（根 `AGENTS.md` 保持精简总纲，子系统防回退约束放 `doc/agent/*.md`）；用户可见说明仍应沉淀到 `README.md` / `doc/`。
- `doc/plan/`：长期设计计划或已落地方案的维护 checklist；一次性 agent 上下文/审查记录不要放入项目文档。
- `.agent/agent-docs/changelog/`：agent 修改流水与验证记录，仅本地保存，不提交。
