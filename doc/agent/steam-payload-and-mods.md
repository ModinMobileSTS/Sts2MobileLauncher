# Payload、私有目录、Steam、云存档、Workshop 与 MOD 安装护栏

本文件面向修改本地归档/Payload 导入、启动配置存储、私有目录/原生 HOME、Steam 登录/下载/云存档、WebDAV、本地快照、创意工坊（含尖塔补给站）或 `ModInstallStore` 的代理与维护者。

## 1. 本地归档、加密 ZIP 与 Payload 导入

- **加密 ZIP（`ZipImport` / `ZipPasswordDialog`）**：本地 SAF 导入游戏本体、MOD、兼容包、存档、完整备份共用 Zip4j 2.12.0。只按 ZIP 加密标志询问密码（兼容首项未加密的混合包），普通包不弹窗；仅 `WRONG_PASSWORD` 允许重试。密码仅在单包导入期间驻留内存，不写日志/偏好/Intent/清单；后台线程等待输入，取消/销毁须解除等待。本体及兼容包重用已复制源文件，存档先在账号扫描目录外解压成功再替换。**禁止**给内置包、自动化、下载或 OTA 引入密码交互。回归：`ZipImportTest`、`ZipPasswordDialogTest`、`LocalSaveSnapshotSafetyTest`。
- **Payload ZIP 归一化读取**：payload ZIP 工具必须用归一化名称对应的原始 `ZipInfo` 读取校验、依赖与重打包内容，兼容反斜杠与单顶层目录，不得归一化后再用新字符串查原 ZIP；重名归一化条目拒绝歧义。回归：`tools/package/test_payload_zip.py`。
- **`PayloadManager` 导入链**：
  - 支持 SAF 选择常见归档（ZIP 及 libarchive 支持的 RAR/RAR5/7z/tar 等）与直装版 assets 内置 `payload/SlayTheSpire2.zip`。
  - 普通 ZIP 仅在 `ZipFile` 打开中央目录时报 `ZipException` 时尝试流式读取。开始处理条目后不得因解压失败、路径拒绝、写入错误或取消而从头重读；由导入事务清理临时文件。回归：`ZipImportTest`。
  - 必需文件：`SlayTheSpire2.pck`、`release_info.json`、`data_sts2_windows_x86_64/sts2.dll`、`data_sts2_windows_x86_64/sts2.deps.json`、`data_sts2_windows_x86_64/sts2.runtimeconfig.json`。
  - 流程：复制私有临时文件算 sha256 → 安全解压到 staging（Zip Slip canonical path 防护、单顶层目录展平、backup/rollback、取消控制）→ 校验 PCK magic 与必需文件 → 对私有 PCK copy 做 length-preserving Sentry metadata patch → 写 `.payload_manifest.json` → 原子安装到 `<files>/payloads/<payload_id>/game/`。
  - **Sentry PCK patch schema 2**：同时识别旧 `SentryInit` 与 v0.110.0 的 C# `SentryBootstrap` autoload；旧 APK 留下的 schema 1 记录在升级后必须重新扫描并刷新 manifest PCK SHA，不能仅因已有 `pck_patches` 对象就跳过。
  - 导入后调用 `LaunchProfileManager.createOrSelectDefaultProfileForPayload()`（默认全局存档/MOD、按 `CompatPackManager.findBestMatch()` 填入推荐兼容包并标 `compat_selection_source=auto`，复用配置仅按规则升级 `auto` offline 绑定）。bootstrap 时尽量通过 rename 迁移旧 `<files>/game/` 与 `<files>/game-versions/<id>/game/`。
- **管理器职责边界**：`GameBodyVersionManager` 仅作 legacy facade 委托给 `LaunchProfileManager`；切换配置只改 `selected_instance.json` 指针，不复制 PCK；删除游戏本体或兼容包不删除启动配置，也不静默改写其他配置的 `compat_pack_id`/`compat_target_id`。`DebugAutomationActivity` 承载 ADB 自动化入口，`DebugAutomationReceiver` 只作兼容转交，长任务不得放 Receiver 生命周期内。

## 2. 应用私有目录约定与原生 `HOME` / `tmp`

```text
<files>/payloads/<payload_id>/game/               # 不可变导入游戏 payload（含 .payload_manifest.json）
<files>/instances/<profile_id>/instance.json      # 启动配置（payload/compat/compat_target_id/compat_selection_source/save/mod 模式）
<files>/instances/<profile_id>/default/<account>/settings.save # 隔离存档/设置目录
<files>/instances/<profile_id>/mods/              # 隔离普通用户 MOD 目录
<files>/instances/<profile_id>/logs/              # profile 日志：godot.log / android-launch.log
<files>/steam/downloads/payload-<fingerprint>/    # SteamPipe 本体稳定任务目录与 *.steam.part 续传数据
<files>/steam/downloads/locks/payload-download.lock # 本体下载+安装全局独占锁
<files>/workshop/downloads/                       # Workshop 下载 staging/metadata/download.log（导入成功或每日静默清理）
<files>/workshop/library/index.json               # Workshop 已导入条目索引（PublishedFileId/分支/解析来源/item 根目录/更新时间/MOD ID）
<files>/steam/cloud/<profile_id>/                 # Steam Cloud manifest、baseline、备份与诊断
<files>/webdav/cloud/<slot>/                      # WebDAV manifest、baseline、备份与诊断
<files>/automation/                               # ADB 自动化调试 token、inbox、runs/result
<files>/save-snapshots/profiles/<profile_id>/     # 本地存档快照 zip（默认保留最近 5 个未保护快照）
<files>/compat-packs/<pack_id>/                   # 已安装兼容包（schema 2 在 variants/<target_id>/ 下）
<files>/launcher/selected_instance.json           # 当前启动配置解析结果
<files>/launcher/selected_game_version.json       # legacy 兼容诊断记录
<files>/launcher/selected_compat_pack.json        # 当前启动配置兼容包诊断记录
<files>/launcher/mod-installs/<scope_sha256>/     # 按实际 MOD 根隔离的安装归属、WAL 与 preserved 备份
<files>/default/<account>/settings.save           # 全局存档/设置目录（默认 account=1）
<files>/mods/                                     # 全局普通用户 MOD 目录
<files>/.config/                                  # HOME=<files> 下的应用级共享 MOD 配置/日志，不自动按 profile 隔离
<files>/tmp/                                      # 原生 TMPDIR/TMP/TEMP 与 Java java.io.tmpdir
<files>/.godot/mono/publish/arm64/                # Godot/Mono publish 目录
<files>/port_compat.pck                           # 启动前 staging 的兼容包 overlay
<files>/logs/                                     # legacy/global 日志 fallback 与应用内 logcat：sts2.log
```

- **原生 `HOME` 与 `tmp` 红线**：`AndroidRuntimeEnvironment.configure()` 在 `Sts2Application.onCreate()` 中、Godot/Mono 之前初始化，启动准备与 `GodotApp.onCreate()` 保留同一兜底。`HOME` 固定为 `<files>`，先创建并写探测 `.config`；HOME 与 temp 初始化独立且串行幂等，失败部分可重试，HOME 失败不得阻断既有 Harmony temp。当前 Mono `ApplicationData` 使用 `HOME/.config`（不读 `XDG_CONFIG_HOME`）且缓存环境与特殊目录；**禁止**仅改 Java system property、等用户 MOD `.cctor` 失败后再改 HOME，或在同一进程按 profile 反复切换 HOME。不修改 Colorless Run 等普通 MOD DLL；MOD 自有 `.config` 应用级共享，不自动进入隔离存档/快照/云同步。回归：`AndroidRuntimeEnvironmentTest`。

- **MonoMod 临时程序集**：启动器就绪与直启准备共用 `MonoModTempCleanup`，每进程只在后台、VM 加载前取一次文件名清单，再异步删除。不要从 `Application.onCreate()`（也在崩溃页进程执行）、存储扫描或运行中的 VM 触发重新枚举。只处理 `<files>/tmp/` 顶层 `MonoMod_DMD_[0-9a-f]{32}\.dll` 普通文件，不递归、不跟随链接，不依赖修改时间。回归：`MonoModTempCleanupTest`、`CompatLaunchReadinessTest`。

## 3. Steam 登录、SteamPipe 下载与 Manifest 选择

- **首次安全提示**：`SteamAccountActivity` 首次打开显示带 5 秒倒计时的账号安全提示，页面底部常驻“安全说明”按钮。
- **加密存储不可用**：当前清单自动加载、手动刷新、下载及云同步共用可滚动的完整恢复提示，不能把重置指引放进两行 Snackbar。「前往账号安全」只选中账号页；只有另行确认重置才允许清理凭据。取消后可重试，恢复可读后不能沿用不可读时的清单状态。回归 `SteamSignInTest`。
- **可恢复认证事务（`SteamAuthForegroundService` / `SteamAuthTransactionManager`）**：
  - 密码与本次 Guard 动态码仅经进程内 binder/内存传给服务，**禁止**写入 Intent、Bundle、磁盘、通知或日志。
  - BeginAuth 成功后把短期 transaction handle（transaction id、client/request id、轮询间隔、challenge/phase、deadline、reusable guard data）写入 `EncryptedSharedPreferences`，默认 4 分钟过期。
  - 以 `dataSync` 前台服务持有轮询：手机 App 确认 challenge 选中即刻轮询，用户可直接切 Steam App 批准，无需点“已批准”或依赖小窗/WakeLock；`SteamAccountActivity.onStop()` 只解绑观察者不取消事务。
  - CM WebSocket 断开时新建未认证连接，复用加密保存的 `client_id`/`request_id`（及轮换的 `new_client_id`）续接 `PollAuthSessionStatus`；Activity/可恢复进程重启后从同一 handle 恢复。
  - 成功仅在 transaction generation 匹配时原子写 refresh token 并删 pending handle（迟到旧结果不得覆盖新登录）；取消/超时/无效 handle 只清 pending，不清既有已登录账号。
  - 密码和扫码 Begin、Guard code 更新一律禁止传输层或服务层自动重放；动态码送达不明先查原事务。只展示 Steam 提供的验证方式，切换在串行 worker 排在当前 poll 后，保留原 deadline；邮箱确认不是手机批准。常驻卡在切应用后重新绑定，不隐藏尚未完成的确认。
  - 扫码仅从 Steam 返回的官方挑战地址在本机生成；轮换地址与 client ID 同步保存到加密 handle，完成前不假设账号身份。禁止把地址、账号、标识符或原始异常写进复制诊断。诊断仅含应用/系统版本、验证方式、阶段、耗时、连接/轮询次数、网络类型和 EResult。
  - 登录 CM 使用独立 25 秒发现/建连预算，单节点 5 秒，按当前网络隔离成功候选；不使用工坊兼容域名。已保存不代表已验证，Steam 中心 / 工坊显式验证必须在线且绑定账号代次，断网、加密存储暂时失败和云操作错误不得清账号。回归：`SteamLoginCmTest`、`SteamAuthTransactionHandleTest`、`SteamSignInTest`、`SteamAuthPanelTest`、`SteamAuthDeadlineTest`、`SteamAuthTerminalActivityTest`、`ModalScrollingTest`、`SteamPayloadResumeTest`。
- **SteamPipe 本体下载**：
  - 提供 1 / 2 / 4 个 chunk worker（默认 2），复用 prepared manifest，单 writer 按 offset 落盘，结果通道与在途数据受 16–64 MiB 自适应内存预算约束，`.payload_manifest.json` 的 `source.steam` 记录 `concurrent_chunks`。
  - 任务目录稳定为 `<files>/steam/downloads/payload-<fingerprint>/`：同 branch/depot/manifest 重试校验 `*.steam.part` 续传；旧 `staging-*`/`failed-*` 直接清理，其他 fingerprint 超 7 天清理。
  - 同一次本体下载复用一个已登录 Steam CM session，避免 appinfo、depot key、manifest 和 chunk 阶段重复建连；每个 app/depot 建独立 CDN pool，先按 Steam weighted load 和历史健康排序，再用真实 chunk 的吞吐/延迟 EWMA 动态选择不同节点，最多保留 4 个活跃节点。节点失败冷却后自动换候选，仍保留 proxy → origin、token 刷新、chunk 重试和完整性校验。
  - “继续下载”使用 `sts2_steam_payload_downloads` 中的选择与进度提示，单 Windows depot 固定原 ManifestID，保留原选择模式和手动 ID 的空来源分支。必须重新授权、核对指纹、逐块校验（不能按稀疏文件长度跳过），本地校验不计网速。安装失败保留下载目录；本地归档仍清理临时解压目录。回归：`SteamDepotResumeTest`、`SteamPayloadResumeTest`、`ZipImportTest`。
  - 下载与安装全程持 `<files>/steam/downloads/locks/payload-download.lock` 全局独占锁（Activity 重建不可并写）。
  - **代理/重定向/token 边界**：Steam 目录返回 `use_as_proxy` 须保持显式 proxy → origin fallback 顺序（HTTP-only proxy 也优先于 HTTPS origin）并遵守 bypass 类型；允许跟随区域内容节点的 HTTP(S) 重定向；Workshop 使用 `25/75/75/120s` 超时、本体保留独立策略，共享 transport 不覆盖二者；depot auth token **仅发给** Steam 返回的 origin/proxy 及其区域内容重定向目标，**严禁**发给 rmbgame 兼容访问。网络请求须 coroutine-aware，取消下载须向下取消 OkHttp Call。
- **自定义分支 / Manifest 选择**：
  - “自定义”卡片展开后切“分支名 / Manifest”，Manifest 再切“当前清单 / 手动输入”。自动列表只从 appinfo 读 Windows x64 depot `2868841` 的可见分支当前清单（非历史目录，不抓 SteamDB）。
  - 精确 Manifest 请求不得回退最新版或混入其他 depot 快照，保留无符号 64 位完整 ID、必要文件检查、续传/取消/独占锁。
  - `source.steam.selection_mode` 区分 `branch`/`manifest`，`request_branch` 仅表授权上下文；手动 ID 的 `source.steam.branch` 必须留空，避免误导 Workshop 自动选分支。UI 查询绑定 generation，账号变更/销毁/开始下载取消旧请求，列表刷新不静默替换已选快照。回归：`SteamPayloadManifestSelectionTest`。

## 4. 本地快照、Steam Cloud 与 WebDAV 云存档安全基线

- **Profile Account Root 约束**：本地快照、Steam Cloud 与 `WebDavCloudActivity` 必须使用当前 profile 解析出的 account root（`save_mode=global` 为 `<files>/default/<account>`，`save_mode=isolated` 为 `<files>/instances/<profile_id>/default/<account>`），不得写死全局 `<files>/default/1`。
- **本地存档快照（`LocalSaveSnapshotManager`）**：启动前创建 `before-launch`，干净退出回设置后创建 `clean-exit`，恢复前创建 `before-restore`。时间线的手动收藏和锁定相互独立，任一有效都不计入默认 5 个滚动名额。schema 1 扩展的游戏版本与 MOD 环境不得反推旧档。写 `.part` 后校验发布；预览校验中央目录、清单、长度、CRC 与存档，恢复前复核选择再可回滚替换；staging/rollback 不得放在账号扫描目录内，失败不裁剪旧恢复点。回归：`LocalSaveSnapshotSafetyTest`、`SaveTimelineTest`。
- **比较与重试**：`SavePreview` 只解析已知存档和每档最近的数字时间戳 `.run`，单文件 8 MiB；`build_id` 是历史版本，账号 `mod_settings` 不是关卡依赖。`CloudSaveSession` 固定配置、账号根、服务和目标；旧基线无归属不可作为共同祖先。只读预览不写远端、不推进基线。强制选择要重新核对双方文件，禁止持久化覆盖授权。`CloudSyncQueue` 只保存不含凭证的作用域摘要、操作、结果与待重试指纹。干净退出两项服务单独处理，仅全自动、无待处理拉取、写入前断线的上传可在前台网络验证后重试一次；重读配置/指纹和远端清单，开始新游戏撤销自动许可，部分写入、手动操作和冲突不自动重放。回归：`SavePreviewTest`、`CloudManagementTest`、`CloudSyncSafetyTest`。
- **双云同步共同基线规则**：baseline 只能推进已确认内容相同的文件；跳过上传/拉取或部分成功时保留未同步文件的共同祖先；旧 `local_sha1 != remote_sha1` 记录不可信，须按无共同基线要求显式选择；非强制拉取不得覆盖仅本地变化的文件。拉取前分别在 `files/steam/cloud/<profile_id>/backups/` 与 `files/webdav/cloud/<slot>/backups/` 建备份。
- **已结算对局**：普通拉取仅在本机同档位的当前局和备份均不存在、远端文件逐一匹配已绑定的共同基线、校验后的 `start_time` 与 `rng.seed` 对应本地同目录 `history/<start_time>.run` 内的 `start_time`、`seed` 和布尔 `win` 时，才跳过该局存档或备份的安装。单人、联机和 `.backup` 均需检查；不得根据文件缺失、传入的历史、文件时间或其他档位的历史推断删除。保留远端文件、备份、冲突确认和显式强制拉取。回归：`CloudManagementTest`、`CloudSyncSafetyTest`、`SavePreviewTest`。
- **白名单与命名空间**：Steam/WebDAV 白名单均含 `profile.save` 与 `modded/profile.save`；普通与 MOD namespace 不合并（纯 UI MOD 也可能切 modded）。WebDAV 远端路径 `<base>/SlayTheSpire2/saves/<slot>/`（`.sts2re/manifest.json` 存 SHA-1），不做远端删除镜像，`settings.save` 仅在显式开启实验开关时同步。
- **Steam Cloud 路径与上传批处理**：新上传使用裸 RemoteStorage SDK 文件名，**禁止**自动加 `%GameInstall%/`（真实请求返 `NoMatch`）；若远端清单返回该前缀，本地映射大小写不敏感并兼容斜杠，更新保留原始远端名。非空上传计划必须在 `BeginAppUploadBatch.files_to_upload` 声明实际文件名，再逐文件 begin/transfer/commit，不保留空声明别名。回归：`SteamCloudPathMapperTest`、`CloudSyncSafetyTest`（`tools/android/gradle-with-s2-env.sh testMonoReleaseUnitTest`）。
- **上传核对**：清单须区分缺省 `path_prefix_index` 和显式 0，删除、遗忘和增量记录不能证明已同步。重复请求带块照常传输提交；无块不重发，按新清单核对路径、明确的原始大小和 SHA-1。批次完成后复核全部目标，未确认不得标为成功或推进基线。冲突首屏只展示相关档位，保留损坏警告、详情入口和覆盖前确认。回归：`SteamCloudUploadTest`、`SteamCloudPathMapperTest`、`CloudManagementTest`。
- **Steam Cloud CM 与文件传输**：保留目录候选 → 成功缓存 → 默认端点，在 Steam 候选内复用 `SteamNetworkRoutes` 健康记录。DNS 预解析后经 `ServerRecord.createServer(host, port, WEB_SOCKET)` 分开传地址与端口；禁止用 JavaSteam 1.6.0 `createWebSocketServer(String)` 把 NAT64 `ff9b` 当端口。`last-websocket-cm-endpoint.txt` 保持 `[IPv6]:port` / `IPv4:port`，由 URI authority 解析。只对 Steam 授权文件主机做 DNS 择优、快速回退和受限重定向；禁止把文件链接、头、授权转发到工坊兼容访问或通用 depot 镜像。下载失败仅瞬时读取可重取授权；限长、解压与摘要校验后才发布。CM 断线不等于登录事务失败，上传批次开始后不重放。回归：`SteamCloudEndpointTest`、`SteamCloudHttpTest`、`CloudManagementTest`。

- **完整应用数据备份与 Steam 加密登录**：`exportFullDataBackupZip` 跳过 `files/tmp` 中 CoreCLR 管道/套接字等非普通文件，并排除与本机 Keystore 绑定的 `shared_prefs/sts2_steam_auth.xml`（含 `.bak`）；恢复会替换应用数据或偏好设置目录时，剔除旧备份中的该文件并清对应的 `SharedPreferences` 缓存，避免卸载重装后旧密钥失效把加密存储堵死；仅恢复旧版 `files/` 时保留当前 Steam 登录。`SteamAuthStore` 暂时读不到加密存储时，`SteamAccountActivity` 保留「重置本机 Steam 登录数据」入口（复用 `SteamAuthStore.clear` 的显式清除不可读 prefs 路径），`EXTRA_ACCOUNT_IF_NEEDED` 入口、清单刷新和云同步操作均给出重置指引而非误走未登录分支。回归：`ZipImportTest`、`SteamAuthHealthTest`、`SteamSignInTest`、`CloudManagementTest`。

## 5. Steam 创意工坊、尖塔补给站与 NexusMods

- **浏览与登录（`SteamWorkshopActivity`）**：
  - 列表/详情/已下载/设置四屏。公开列表不等待账号或预热；空查询仅在首次进入时可读相同语言/排序/时间/页大小的公开首页（5 分钟内复用，5 分钟至 24 小时仅展示带提示的旧列表并后台刷新，单页 ≤512 KiB），刷新、搜索、作者、账号结果及订阅不读该缓存。用户已操作的列表不直接重排；失败保留旧列表并可重试，错误页不当成合法空结果。默认周热门的文本搜索有账号时优先 CM，限时回落公开；空查询的周热门可在公开请求失败时用等价 CM 条件，不能用来替代其他筛选。工坊 CM 建连总预算 7 秒，不改变登录事务/本体超时。回归：`SteamWorkshopCatalogParsingTest`、`SteamNetworkRoutesTest`。
  - 默认开启“创意工坊兼容访问”：公开社区/媒体/API 可在原站和 `steamcommunity.rmbgame.net`/`steamstore.rmbgame.net` 间择优，关闭不探测第三方线路。社区预热只接受无凭据 HEAD 2xx，API 按先返回可用 WebSocket 目录的线路预热一次匿名 CM 握手；不等待慢线路、不按语言猜地区。未知线路保留兼容优先，真实成功按当前网络和接口记忆，迟到的探测不能覆盖已验证的详情回退。带 `Authorization`、`Cookie` 或 `SteamContentRequest`（直链/manifest/chunk/内容探测）的请求均不得改写到兼容线路。分块保留 Steam 指定 proxy → origin、区域重定向及授权刷新语义。
  - 公开详情 POST、目录和工坊列表/条目页要为第二条线路保留时间，首条限时覆盖重定向和正文。仅对这些公开读取处理无效正文及兼容线路的 403/429；不重试原站授权拒绝、合法的 Steam 条目错误、取消或中断。`STS2WorkshopDirect` 不写 URL、响应、凭据或原始异常。回归：`SteamWorkshopDirectAccessTest`（本地双向限时、错误页、目录探测、查更新及下载）、`SteamWorkshopCatalogParsingTest`、`WorkshopImageCancellationTest`。
  - **已订阅 MOD**：仅 Steam 中心已登录时在侧栏显示，与普通浏览/已下载分离；用当前账号 CM 会话调 `PublishedFile.GetUserFiles#1`（`type=mysubscriptions`、`appid=2868840`、`sortmethod=subscriptiondate`），失败不得回落公开列表，禁用旧 UCM 或公开订阅页；按服务端 total 和已请求页结束分页；注销/切换账号清空旧结果并用 generation + 账号身份拒迟到回调。回归：`SteamWorkshopSubscriptionsTest`。
  - 侧栏记住普通排序、时间、内容语言及自定义标签（按完整标签忽略大小写过滤，按未过滤分页位置继续，不过滤前置检查）；作者按 Steam 身份查本游戏作品；三页分开保存自动/列表/网格布局。
  - 作者页返回复用进入前的结果、查询、翻页边界与首个可见条目的偏移，不重查首页；切换列表代次拒绝迟到的作者页。订阅返回状态只在同一有效登录下复用，不进 Bundle。回归：`SteamWorkshopManagementTest`、`SteamWorkshopSubscriptionsTest`。
- **分支解析与下载队列**：
  - “下载分支”默认 `auto`（优先 payload 的 `source.steam.branch`，其次兼容包 target 的 `steam_branch`，都无才询问），也可固定或“每次询问”。
  - 普通 Steam 下载和 Steam 来源记录检查更新在公开详情不可用时才用已登录 CM；校验 app、条目 ID、结果和内容身份，拒绝与取消不重试。分支选择跨队列传递时只在内存保留此次解析所需详情并复查账号；不能让补给站请求或它的前置查询打开账号。回归：`SteamPublishedFileClientTest`、`PublishedFileResolverReuseTest`、`SteamWorkshopCatalogParsingTest`。
  - 普通更新保留安装来源和分支。条目详情与下载记录状态均可显式重选来源；站点须已开启，旧站点默认分支改用 Steam 时询问。切源不是覆盖授权，不复用同源更新豁免；索引提交前核对作用域、安装身份与冲突。缺失时间时只凭已验证的同内容详情恢复安装基准，未知单列，不拿当前时间、其他分支快照或不匹配的默认清单填充。回归：`SteamWorkshopManagementTest`、`SteamWorkshopTransferServiceTest`、`SteamWorkshopUpdateWatermarkTest`、`SteamWorkshopInstallVersionTest`。
  - 解析顺序：`PublishedFile.GetItemInfo#1` author snapshots → `PublishedFile.GetChangeHistory#1` saved snapshots → 默认 manifest（可派生目标分支的按分支请求默认 manifest 候选并标 fallback 原因）→ 公开 WebAPI `hcontent_file`/`file_url`。固定分支或 `auto` 已推断时直接进后台任务内部解析，避免串行阻塞一键队列；选定 branch 传给 `ContentServerDirectory.GetManifestRequestCode#1`。
  - 下载前检查 Steam 依赖：普通条目同版本、5 分钟内的 `num_children` 才可用，显式零或数量一致且 ID 有效、唯一、非自身的 `children` 才是完整结果；`children=[]` 但数量大于零必须继续查，旧预览不得作依据。校验社区页身份、完整性和 `RequiredItems`，失败再用匿名 `PublishedFile.GetDetails#1`；批量先按 ID 去重，最多 100 项一批，仅缺项再分组并发取页面。同一条目/更新时间/语言的成功详情可复用 60 秒。每次仍结合 `<files>/workshop/library/index.json` 与当前作用域 item 目录内真实 manifest 核查，失败不自动排队，重试重新核查。回归：`SteamPublishedFileClientTest`、`SteamWorkshopCatalogParsingTest`、`SteamWorkshopManagementTest`。
  - 安装边界为 `<group>/<branch>/<published_file_id>/`，索引按 `published_file_id@workshop_branch` 记录，更新沿用已安装分支并覆盖清理旧 legacy 索引。`.download_identity` 等下载辅助文件不能参与单归档判断或进入导入目录。
  - 后台传输由 `dataSync` 前台服务持有（不把 Activity、令牌或冲突审批交给通知）；UGC 分块非计费网络默认 6、计费/未知默认 2（手动 1–8 优先），进程内共享 8 分块预算。元数据超时与大文件分开；CM 失败走公开 CDN 时不再逐项重连请求 code/key/token。导入成功即刻静默删 staging，每天最多一次清理残留 `downloads/`；下载管理按当前 MOD 根、工坊 ID、分支和安装身份选中，不能按标题或单独 ID 批删；默认只删记录，勾选才按事务删本地条目，清理缺失记录须后台重排除其他作用域/未解析路径/非空异常目录/已恢复文件。回归：`SteamWorkshopManagementTest`、`SteamWorkshopReadinessTest`、`SteamWorkshopDownloadQueueTest`、`WorkshopUnsignedManifestTest`、`ModImportSafetyTest`。
- **尖塔补给站（`SpireSupplyStationClient`）**：
  - 开关 `sts2_steam_workshop.supply_station_enabled`（默认 `false`，非 `settings.save`/C# 协议），排队时锁定下载源和分支推断结果。
  - 授权刷新后以新描述的节点和主机凭证为准，旧节点全部撤销也能重选；每轮有限次刷新，内容身份变化立即拒绝。站点 401/403 处理、跨主机凭证隔离与站点请求超时不得改动普通 Steam 下载策略。回归：`SpireSupplyStationClientTest`、`SteamCdnTransportTest`。
  - DIRECT 直链授权过期或 401/403 时只向原站点有限次刷新，核实同条目、分支和内容版本，不能复用身份不明的残片。两种来源都要校验 206 范围与总长度、416 或失效断点的有界全量恢复、发布前长度和取消。回归：`DirectWorkshopDownloaderTest`、`SpireSupplyStationClientTest`、`WorkshopDownloadIdentityTest`。
  - `STS2Workshop` 区分前置、分支、检查、下载和导入失败；两种下载源均写任务 `download.log` 的最终阶段与脱敏原因。重试行、最终提示、metadata 和日志不得拼接原始网络异常、响应或签名链接，导入失败不误报为 Steam 授权错误。回归：`WorkshopDownloadFailureTest`、`SteamWorkshopManagementTest`、`SteamWorkshopTransferServiceTest`。
  - 用 `/api/workshop/versions` 的 `MATCH` 候选支持询问；条目未启用多分支匹配（`enabled=false`）时回退提供 `public`/`public-beta` 默认分支选项并记录 `fallbackReason`（`enabled=true` 但无 `MATCH` 不回退）；用 `gameBranch` 请求 descriptor/CDN 授权，拒绝分支或 manifest 不符的响应，不回退未验证默认内容或 Steam。
  - **禁止**读 Steam refresh token 或先走 CM 分支解析；复用 `UgcWorkshopDownloader.downloadAuthorized` 与现有导入流程。新记录用实际分支和 `resolution_source=spire_supply_station`（`supply-station-default` 只留给旧记录）。仅 Steam 授权失败才提示开启站点（普通网络/权限失败不提示）；关于图标保留在开关左侧含说明/鸣谢/版权/外链；浏览/前置/更新元数据仍用 Steam，前置失败须显式确认才可只下当前项；凭证不写日志/metadata。回归：`SpireSupplyStationClientTest`、`SteamWorkshopDownloadQueueTest`。
- **工坊性能与图片取消护栏**：
  - 前置检查、入队和服务接手只合并同帧的界面刷新，不推迟取消、分支或冲突决策。浏览与详情只替换变化的主操作，重新绑定须核对列表代次、本地会话与安装记录；队列变化不重提交已安装列表。并发进度共用一次定时投递，只更新已挂载、可见且为同一次任务的控件；回收或切页后按最新任务恢复，旧停止按钮不得取消同 ID 的新任务。回归：`SteamWorkshopTransferServiceTest`、`SteamWorkshopManagementTest`、`SteamWorkshopBusyDownloadTest`。
  - 搜索列表用 `RecyclerView` 回收；图片 4–16 MiB 字节 LRU、最多 3 加载任务、同 URL/尺寸合并并按目标采样、离屏取消、回收阻迟到结果。安装索引/目录扫描仅后台刷新 generation 快照，前置与详情操作仍后台核查真实文件；`SteamWorkshopLibrary.recordInstall` 的内容 hash 不得放回索引锁内。
  - `WorkshopImageViewerActivity` 压缩响应先落 cache 临时文件再采样解码，分享走 FileProvider。
  - **OkHttp 5.3.2 取消红线**：图片取消必须用 `Call.cancel()` + 线程池 `shutdown()`，**禁止** `shutdownNow()` 中断 fast-fallback 建连等待。`SteamWorkshopDirectAccess` 用公开 `EventListener.canceled` + 每 Call 私有 tag 把取消传到当前内部请求（逐重定向 attach，成功返回后继续支持 body 取消；发布 child 后复查 parent cancellation，禁止在 listener factory 创建期间读尚未初始化的 Call tags）；取消/中断不触发原域名回退，建连 `InterruptedException` 恢复中断标记后转 `InterruptedIOException`。回归：`SteamWorkshopDirectAccessTest`、`WorkshopImageCancellationTest`（沿用 `AndroidLinuxTestShadow`）。
- **`NexusModsStoreActivity`**：入口在 MOD 页暂时隐藏但 Activity 保留；Personal API Key 浏览/搜索/下载，复用同 ID 冲突和路径覆盖确认，非 Premium 支持 NXM `key/expires`。

## 6. 普通 MOD 安装事务（`ModInstallStore`）与 Manifest 路径安全

- **归属记录与事务**：当前普通 MOD 目录由 launch profile 决定（`mods_mode=global` 为 `<files>/mods`，`mods_mode=isolated` 为 `<files>/instances/<profile_id>/mods`）。`ModInstallStore` 按实际 MOD 根在 `<files>/launcher/mod-installs/<scope_sha256>/` 持久化文件路径、长度/SHA-256、manifest 身份/版本与共享归属（全局与各隔离 profile 分开）。
- **替换策略**：本地/Nexus 完整归档/目录默认完整更新（冲突 Dialog 可取消勾选改补丁导入），单文件仅覆盖。完整更新只删未修改且归属完全被替换的旧记录文件（跨目录同 ID 也清）；补丁保留未提供文件及原有归属；多 MOD 辅助文件按最近 manifest 目录归属，歧义路径共享。未知/运行时生成文件不自动纳管，无记录历史安装只处理已知主文件并提示；修改过的旧文件更新时保留并提示，卸载先备份到 scope 下 `preserved/<uuid>/` 再移除。更新保留原单 MOD 启用、分组、备注和顺序（不得再调卸载清偏好）。非独占/修改过目标需另行明确覆盖确认并转移归属。
- **并发、作用域与崩溃恢复**：准备与提交绑定 MOD 根，切换隔离 scope 拒绝旧 staging；哈希/冲突检查在后台逐项重查。使用独占锁、写前日志（WAL）及幂等进程中断恢复；损坏记录/符号链接/目录类型冲突 fail closed，启动前必须恢复（不承诺断电持久性）。Workshop 仍以 `<group>/<branch>/<published_file_id>/` 整 item 替换并按记录清理 item 外同 ID 文件，library 记录成功后才 finalize 文件事务。路径规则不改变 C# `AppPaths`/ModLoader 或普通 MOD 布局。
- **Manifest 路径安全红线**：manifest 的 `id`/`pck_name` 及其受支持拼写只能是文件基名；导入预检必须在别名生成前拒绝路径分隔符、控制字符和单独 `.`/`..`。Java/C# 别名创建与删除校验同目录边界，不跟随清单/别名符号链接；**不可**把 ZIP Slip 检查当 manifest 路径安全检查。
- **已安装 MOD 导出**：单项与多选共用 SAF 创建文档；返回后在当前 MOD 根锁内按原清单绝对路径、ID、载荷名和版本重新核对。只打包所属文件和已知主文件，保留相对路径；禁止递归打包父目录或因载荷名推断夹带同目录其他 MOD。多选多个时流式嵌套独立 ZIP，外层不重复压缩。回归：`ModsPageOrderingTest`、`ModInstallReplacementTest`。
- **回归**：`ModInstallReplacementTest`、`ModInstallStoreTest`、`ModImportSafetyTest`（`android/test/com/godot/game/ModImportSafetyTest.java`）、`port-mod/tests/ModManifestAlias.Tests`。
