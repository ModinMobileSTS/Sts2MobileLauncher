# MOD 与兼容包加载流程

本文记录 Android 兼容包、`STS2Mobile.dll`、`port_compat.pck`、原版 payload 和普通用户 MOD 的加载顺序。各正式版和 beta target 见[版本矩阵](../architecture/project-structure.md#4-版本矩阵)；当前 stable 为 `v0.111.1`，当前 public-beta 为 `v0.115.0`，保留 `v0.114.0` 与共享 `v0.113.x`。

默认发行构建内置的官方 full family `v0.8.5`（revision 805）包含 12 个 target，支持 CoreCLR 和 Mono。`v0.115.0` 使用独立 DLL SHA、版本及 `original-v0.115.0` compile gate。v0.111.1 stable / `public` 与 v0.111.0 beta / `public-beta` 保留独立记录，仍共享 `original-v0.111.0`、V1110 引用与 `STS2_TARGET_1110`；共享实现不保证跨版本联机。

## 1. 术语

- **payload**：用户导入的 PC 版游戏 zip 解压结果，安装到 `<files>/payloads/<payload_id>/game/`；切换版本不再复制到固定 active 目录。
- **compat pack**：Android 移动端兼容包，安装到 `<files>/compat-packs/<pack_id>/`。当前兼容两种 manifest：
  - schema 1 legacy 单目标包：根目录包含 `compat_manifest.json`、`STS2Mobile.dll`、`port_compat.pck`、`SHA256SUMS`。
  - schema 2 family 包，根目录包含 `compat_manifest.json`、`SHA256SUMS`，并在 `variants/<target_id>/` 下为每个目标版本放置 `STS2Mobile.dll` 与 `port_compat.pck`。
- **offline bootstrap**：`offline-bootstrap/` 构建的通用离线启动层，pack id 为 `sts2-android-offline-bootstrap`。它也是 schema 2 包，但 manifest 必须声明 `pack_kind=offline-bootstrap`、target `match_mode=offline-wildcard`、`versions=["*"]`；启动器只在没有 full compat 包按 SHA/version 命中当前 payload 时自动推荐它。它不静态引用 `sts2.dll`，只做 GodotSharp bootstrap、Android temp、反射式平台/存档保底补丁、原版 `ModelDb` two-phase 初始化保护和 runtime probe。wildcard 只表示未知 payload 可以尝试保底，不代表已认证支持任意未来版本；probe v2 会把实际运行结果绑定到离线包版本、target、安装 source zip SHA、payload version 与精确 DLL SHA。
- **compat fallback**：APK assets 中的 `android/assets/dotnet_bcl/STS2Mobile.dll` 与 `android/assets/port_compat.pck`，主要用于兼容旧启动路径或无已选包的兜底；正常 launcher 启动会先检查当前启动配置的 compat pack，缺包时不静默 fallback。
- **launch profile / 启动配置**：安装在 `<files>/instances/<profile_id>/instance.json`，绑定一个 payload、一个可选 compat pack，并决定存档/设置与 MOD 使用全局目录还是 profile 独立目录。schema 2 family 包会同时记录 `compat_pack_id` 与 `compat_target_id`；兼容包选择属于启动配置，不再有运行时全局选中包 fallback。
- **普通用户 MOD**：默认放在全局 `<files>/mods/`；当当前 launch profile 的 `mods_mode=isolated` 时放在 `<files>/instances/<profile_id>/mods/`。由游戏原版 `ModManager` 在被兼容层 patch 后扫描加载。

Compat pack 不是普通用户 MOD。它必须早于原版 `ModManager.Initialize()` 加载，否则无法 patch Steam/Sentry/platform、路径、MOD 扫描、输入、shader 等 Android 必需行为。

## 2. 构建期流程

```text
release mode（默认）:
  固定官方 GitHub Release tag（或显式 latest）
    -> 同 APK 公钥验签 + 检查 launcher code/schema、完整 ZIP SHA-256 和包内校验
    -> ZIP 原样内置: sts2-android-compat.zip

legacy mode:
  port-mod branch
    -> dotnet build STS2Mobile.csproj
    -> STS2Mobile.dll
    -> make-port-overlay-pck.py
    -> port_compat.pck
    -> compat_manifest.json
    -> zip: sts2-android-compat-*.zip

flat matrix mode:
  port-mod/targets/active/*/target.json
    -> dotnet build STS2Mobile.csproj per target ReferenceFlavor
    -> variants/<target_id>/STS2Mobile.dll
    -> variants/<target_id>/port_compat.pck
    -> schema 2 compat_manifest.json targets[]
    -> zip: sts2-android-compat.zip

offline bootstrap:
  offline-bootstrap/src/STS2OfflineBootstrap
    -> dotnet build without sts2.dll reference
    -> variants/offline-any/STS2Mobile.dll
    -> minimal variants/offline-any/port_compat.pck
    -> schema 2 compat_manifest.json pack_kind=offline-bootstrap
    -> zip: sts2-android-offline-bootstrap.zip
```

相关脚本：

- `tools/android/build-port-mod.sh`
  - 构建当前 submodule checkout。
  - 输出 fallback：`android/assets/dotnet_bcl/STS2Mobile.dll`、`android/assets/port_compat.pck`。
- `port-mod/tools/build-compat-pack.sh`
  - 构建当前 checkout 的 schema 1 独立 zip，主要用于 legacy 包对照或诊断。
  - 写入 build metadata：branch、commit、dirty、timestamp。
- `tools/android/stage-bundled-compat-packs.sh`
  - 默认 `release`：读取 `tools/android/bundled-compat-release.json` 的 tag，验证并原样复制官方 ZIP。固定 tag 缓存或显式本地三件套同样完整重验，失败不回退到 matrix。
  - `COMPAT_PACK_BUILD_MODE=matrix`：调用 `port-mod/tools/build-compat-matrix.sh`，从同一 checkout 的 `targets/active/*/target.json` 生成 schema 2 family ZIP。
  - `COMPAT_PACK_BUILD_MODE=legacy`：按 `tools/android/bundled-compat-packs.json` 构建多个 schema 1 分支包，非当前分支使用临时 git worktree；仅用于回退诊断。
  - 输出到 gitignored 的 `android/assets/compat_packs/*.zip`，随本地 APK 打包但不由 git 跟踪。
- `offline-bootstrap/tools/test-offline-contract.sh`
  - 用合成 API 形状检查安全接受/拒绝规则，并对本机已配置的所有 original `sts2.dll` 做只读反射契约验证；不把任何游戏程序集作为静态编译引用。
- `offline-bootstrap/tools/build-offline-pack.sh`
  - 构建通用离线启动层，不读取 `port-mod/targets` 来生成版本 variant，不接受 `ReferenceFlavor`，不静态引用 `sts2.dll`；构建前运行上述契约测试。
  - 输出 `sts2-android-offline-bootstrap.zip`，当前 `compat_version=0.2.0-dev`、`probe_contract=offline-bootstrap-v2`。
- `tools/android/stage-bundled-compat-artifacts.sh`
  - APK 打包使用的统一 staging 入口：一次清理 assets 后依次 stage full compat family 包和 offline bootstrap 包。

正式发布步骤、tag 覆盖及离线输入见[发布与打包 SOP](../build/building-and-packaging.md#6-构建内置兼容包)。APK 安装内置 full family 后保存原 ZIP SHA-256，因此“在线更新”会把签名索引中同一 ZIP 识别为已安装，不用再下载一次。

## 3. 安装 / 首次进入设置页

1. Android 默认启动 `GameSettingsActivity`。设置页内部使用“画面 / 操作 / 存档 / 系统”顶部 Segmented Button 分区，较长的单选设置（如渲染器、分辨率、旋转模式、日志等级、桌面图标启动后）通过 Bottom Sheet 单选列表修改；预加载详细 BottomSheet 刚打开时可通过内容区上滑完整展开，完整展开后内容滚动区不参与降下/关闭，只能下拉顶部手柄关闭。首次安装和新建隔离档案首次生成设置时，推荐图形默认写入 `msaa=0`、`vsync=off`。画面高级里的“旋转模式”写入 `android_screen_rotation_mode`，默认 `user_landscape`（跟随系统旋转锁定设置，仅在两向横屏间受系统开关约束旋转）；也可选 `auto`（强制自动旋转，即使系统关闭旋转锁定，游戏内也支持双向重力感应旋转）；此外还可固定为 `landscape`（不旋转）或 `reverse_landscape`（翻转 180°）。桌面图标名称/图标使用主应用资源；“设置 → 系统 → 桌面图标启动后”默认打开附加设置，也可切换为向导完成后自动走 `GameSettingsActivity.launchGame()` 直接启动游戏。设置页快捷方式和游戏内返回设置不触发自动直启。

   同一“旋转模式”列表还提供 `portrait`（“竖屏，需配合竖屏 MOD”），默认不启用；请自行安装并启用兼容的竖屏 UI MOD。Java 使用 `SCREEN_ORIENTATION_PORTRAIT`，并停止横屏重力强转；更新后的 full compat 同步 Godot portrait 方向与下述竖屏逻辑画布。启动器不内置、检测或自动启用竖屏 MOD；offline bootstrap 不包含显示布局补丁。

   **禁用 OpenGL 着色器缓存**位于“设置 → 画面 → 画面细项”的“着色器兼容”下方。点击后可选择“关闭（默认）”“仅粒子”或“全部着色器”。新版自编引擎在 PowerVR 上自动跳过使用变换反馈的程序缓存，不关闭粒子，也不改动此偏好。旧引擎或参考模板若在第二次启动或第二场战斗闪退，优先试“仅粒子”；若无效再试“全部着色器”，后者每次启动都需重新编译更多着色器，可能增加卡顿。完全退出游戏再启动生效，无需重装或清数据。

   这是设备上的启动器偏好，不修改存档、预加载或着色器兼容设置。“仅粒子”只隔离 `shader_cache/ParticlesShaderGLES3`，不关闭粒子效果；“全部着色器”让 Godot 跳过本次 OpenGL ES 磁盘缓存。已有缓存目录仅暂存，切回关闭或启动 Vulkan 时恢复。先前手动放置的同名空文件不会被启动器删除。
2. 设置页可在后台调用 `CompatPackManager.installBundledCompatPacks()`：
   - 枚举 APK assets `compat_packs/*.zip`。
   - 复制到私有临时目录。
   - 安全解压、寻找 `compat_manifest.json`。
   - schema 1 校验根目录 `STS2Mobile.dll` 与 `port_compat.pck` 存在；schema 2 校验 `targets[]` 中每个 artifact 指向的 variant dll/pck 存在。
   - 超过当前启动器支持的 manifest schema，或 `min_launcher_version_code` 高于 APK `versionCode`，拒绝安装并提示更新启动器。存在 `SHA256SUMS` 时核对每条路径与 SHA-256；schema 2 必须覆盖 manifest 和全部必需 variant 工件。旧 schema 1 的历史校验文件可仅覆盖根目录 DLL / overlay。
   - 普通 full compat 包不允许在版本或 `sts2_dll_sha256` 中使用 `*`。`sts2_dll_sha256` 可为 legacy 单字符串，也可为同一 API-compatible variant 的 SHA 数组；精确匹配会遍历全部元素。只有 schema 2 且 `pack_kind=offline-bootstrap`、`match_mode=offline-wildcard` 的 target 可以声明完整版本字符串 `*`；`target_id` 和每个 `sts2_dll_sha256` 仍不允许通配符。
   - 安装到 `<files>/compat-packs/<pack_id>/`。
   - 自动安装与管理页“安装内置”使用同一防降级策略：完整已装包的 ZIP SHA 相同则跳过；两包有正 `compat_revision` 时先比 revision，否则用 SemVer（含预发行）。对在线 `github_release` / SAF `saf_zip` / 未知来源，只有内置严格更新才能替换，版本不可比较时保留。对已有内置包拒绝更旧版本，允许同版不同 ZIP 的开发重建。损坏包可修复；`installBundledCompatPacks(true)` 是显式恢复入口，不是启动默认值。
   - 不会把新安装的包设为全局选中包；仅当前 profile 明确记录为自动选择的 offline 绑定可在安装完成后升级到匹配的 full target，详见下节。
   - 从旧 schema 1 bundled 包升级到 flat matrix 包时，会把启动配置中旧 `sts2-android-compat-v0.*` bundled pack id 自动迁移到 `sts2-android-compat` family 包和对应 `compat_target_id`。例如 `sts2-android-compat-v0.107.0-beta` 会迁移为 `compat_pack_id=sts2-android-compat`、`compat_target_id=v0.107.0-beta`；用户手动导入/选择的非 bundled 包不会被覆盖。
   - 即便已有更新包而跳过安装，仍执行旧 ID 迁移与当前自动 offline 绑定重查。
3. 用户也可在“版本”页通过 SAF 导入外部 compat pack zip；导入后进入已安装包列表，并按下节规则重查当前自动 offline 绑定，不替换手动选择。

### 3.1 官方兼容包在线检测与安装

- 启动器只访问 `ModinMobileSTS/sts2-android-compat` 的 `/releases/latest/download/compat-index.json` 与 `.sig`，不调用 GitHub REST。所有请求和最多 5 次重定向都强制 HTTPS，仅允许 `github.com`、`objects.githubusercontent.com`、`release-assets.githubusercontent.com`；ZIP 初始链接必须指向该仓库对应 tag 的固定资产。不添加第三方镜像或改写 URL，访问官方 HTTPS 时遵循 Android 系统网络设置；如已配置 HTTP 代理，使用标准 HTTPS `CONNECT` 隧道。
- `CompatPackReleaseVerifier` 用内置 Bouncy Castle（Android 24 起可用）对原始索引字节验证带域分离的 Ed25519 签名和 `payload_sha256`。`CompatPackReleaseTrust` 未配置生产公钥、未知 `key_id`、验证失败时拒绝该索引；不展示或安装未通过校验的 ZIP。验签缓存放在 `<files>/launcher/compat-release-cache/`，每次从磁盘读取都重验；启动静默检查冷却 6 小时，ETag `304` 只能复用已验证索引，`404` 表示暂无发布。
- 向导完成、兼容包开启且内置包安装完毕后异步静默检查；导入或 Steam 下载完成且没有匹配 full target 时重新检查。不自动下载。管理页“版本 → 兼容包 → 在线更新”可强制刷新、查看上次检查时间、匹配/已安装/所需启动器状态与签名历史，并显式选择安装或回退。索引仅发布 full family，离线兜底仍随 APK 提供。
- 缺包 Bottom Sheet 和离线兜底弹窗打开时，如果没有本地 full 命中，也没有可安装的缓存推荐，就强制重查索引，即使启动检查刚因断网失败或静默检查仍在冷却期。已有检查在进行、已知未配置公钥或有可安装缓存推荐时不重查。同一 Activity 的弹窗强查用单调时钟限制为每 45 秒最多一次，不影响管理页手动刷新。
- 安装要求签名索引中的大小与整包 SHA-256、ZIP 内 `SHA256SUMS`、manifest 家族/版本/revision/schema/最低启动器版本和 target 匹配字段一致。下载写入私有 `.part`，校验通过后用 staging 目录替换正式目录；取消或检验失败不破坏已装包。`installed_source.kind=github_release` 同时记录 tag、revision、URL、签名 key id 与 ZIP SHA。安装后保留旧迁移与 `auto` offline 重查，并同步 `selected_instance.json`、`selected_compat_pack.json`。
- 首发 [兼容包 v0.8.0](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.0)（revision 800）供 OTA 联调；要求启动器 versionCode ≥ 115 **且**内置 `sts2-compat-release-v1` 公钥。首发不包含启动器 APK；使用带公钥的本地 importer 构建验证，原有无公钥 APK 仍拒绝在线安装。
- 使用已发布的 v0.1.16 或 v0.1.16-fix 时，退出游戏，在“版本 → 兼容包 → 在线更新”刷新并安装 [v0.8.5](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.5)，无需重装 APK 或重新导入游戏。此版本修复 CoreCLR 下部分语言的单复数显示和横屏低缩放时先古事件背景露边；战斗预热线程无法启动时改用单线程或跳过预热。

发布和首次信任配置见[本地签名与发布官方兼容包](../build/building-and-packaging.md#61-本地签名与发布官方兼容包)。

## 4. Payload 导入与版本匹配

1. 用户在设置页选择 `SlayTheSpire2.zip`，直装版从 APK assets `payload/SlayTheSpire2.zip` 解压，或在 Steam 中心使用自己拥有 STS2 的 Steam 账号通过 SteamPipe 下载。
2. zip 路径由 `PayloadManager` 复制 zip 到私有临时文件并计算 sha256；Steam 路径先解析并筛选 depot manifest，再把 prepared manifest 直接交给 `SteamDepotDirectoryDownloader`，避免正式下载阶段重复拉取 manifest。下载目录是按 branch、已选 app/depot/manifest 与下载布局版本生成的稳定 `<files>/steam/downloads/payload-<fingerprint>/`，随后调用 `PayloadManager.importPayloadDirectory(...)`。
   - chunk worker 可在 Steam 中心选择 1 / 2 / 4，默认 2。worker 只负责并发请求与解密/解压，结果通过有界通道交给单 writer 按 offset 落盘；在途内存预算按 JVM 最大堆自适应，并限制在 16–64 MiB。
   - 未完成文件写为 `*.steam.part`。同一 fingerprint 重试时，目录下载器会按 manifest chunk checksum 校验已有区间并只补缺失 chunk；完整正式文件也会经过长度和 manifest SHA-1 严格检查后复用。全部文件校验通过后才把 part 原子改为正式文件名并进入 payload 导入。下载至安装完成全程持有 `<files>/steam/downloads/locks/payload-download.lock` 全局文件锁，防止 Activity 重建或不同 branch 并行任务同时修改 staging/payload store。旧 `staging-*` / `failed-*` 会清理，其他 fingerprint 任务保留 7 天后清理。
   - Steam 目录若返回 `use_as_proxy`，CDN 传输按 proxy route → origin route 回退并遵守 bypass 类型；depot auth token 仅用于 Steam 返回的 CDN origin/proxy，不会转发到 Steam Community/API/图片的 rmbgame 兼容访问。取消任务会取消 coroutine，并继续向下取消当前 OkHttp Call。
3. staging 目录统一校验；若用户 zip 顶层只有一个目录且必需文件都在该目录内，导入器会先把该顶层目录展平：
   - `SlayTheSpire2.pck`
   - `release_info.json`
   - `data_sts2_windows_x86_64/sts2.dll`
   - `sts2.deps.json`
   - `sts2.runtimeconfig.json`
4. `PckPatcher` 只修改私有 PCK copy，禁用旧版 GDScript `SentryInit`、v0.110.0 起的 C# `SentryBootstrap` autoload 和 Sentry gdextension 元数据，避免 compat Apply 前启动桌面 Sentry。patch record schema 2 明确表示两种 autoload 都已检查；旧 APK 留下的 schema 1 记录会在升级后第一次 launch preparation 自动重扫并刷新 PCK SHA，保证 v0.110.0 及后续 payload 都能补上新 bootstrap patch。
5. 写入 staging 中的 `.payload_manifest.json`，包含 `release_info`、`version`、`commit`、`sts2_dll_sha256`、PCK patch 结果等。
6. 按 manifest 身份生成 `payload_id`，原子安装到 `<files>/payloads/<payload_id>/game/`；同一 payload 已存在时只替换 payload store 中的该目录，不再复制到 `<files>/game/`。
7. 导入/Steam 下载完成后创建或选择一个 launch profile，profile 会绑定该 payload；新建 profile 时会按 payload manifest 中的 `sts2_dll_sha256` 与 `version` 填入推荐 compat pack。匹配评分顺序为：命中 target 单 SHA 或 SHA 数组任一元素、target 主版本、manifest 显式支持版本、offline bootstrap wildcard。schema 2 family 包在同等精确命中时优先；offline bootstrap 只有在没有任何 full compat 包命中当前 payload 时才会自动填入。若 probe v2 已记录相同 `pack_id + target_id + compat_version + source zip SHA + payload version + sts2.dll SHA` 的终态失败，wildcard 不再为新配置自动匹配该离线包；用户仍可手工选择并从风险对话框重试。schema 2 family 包会写入 `compat_pack_id` 和 `compat_target_id`。
   - `instance.json` 的 `compat_selection_source` 区分 `auto` / `manual` / `unknown`：默认推荐、新建默认配置和“使用推荐并继续”记为 `auto`；用户在兼容包选择器中点选任何项（包括原来自动选中的同一个 offline 包或“不使用”）记为 `manual`。仅修改名称、存档或 MOD 模式保留最新绑定及来源，不能用编辑器打开时的旧快照覆盖后台升级结果。
   - 只有当前绑定是 offline wildcard、来源明确为 `auto`、且现有 SHA/version 评分能找到完整可用的 full target 时，才自动升级该绑定，并同步 `launcher/selected_instance.json` 与兼容包诊断记录。内置包安装完成、外部包导入、重新选择配置、复用同一 payload 的默认配置及启动前都会重查；没有 full 命中或候选缺少 DLL/overlay 时不改写。已绑定 full 包不会因新候选出现而重新选择。
   - 手动选择不自动覆盖。旧配置缺少来源字段或来源值未知时按 `unknown` 处理，不能根据 offline 包 ID 猜测用户意图，因此也不自动升级；用户可在启动配置中手动选用匹配 full target。旧 bundled schema 1 pack id 到 flat family pack 的既有迁移规则保持不变。
   - Steam 来源会在 `.payload_manifest.json` 的 `source.kind=steam_depot`、`source.steam.depots[]` 与 `source.steam.concurrent_chunks` 中记录。v0.109.0/v0.109.1 的 DLL SHA 都由稳定 id `v0.109.0` 的共享 variant 精确匹配；v0.110.0/v0.110.1 按各自 DLL SHA 精确匹配共享 `compat_target_id=v0.110.0`；v0.111.0 的 SHA `0861bfa1...` 精确匹配独立 `compat_target_id=v0.111.0`。
   - v0.111.1 的原版 DLL SHA `3fb1fa1bf0249087b706a5d0f062a60579e2f5b08df4ee477ddd6f2607f654d5` 精确匹配单独的 `compat_target_id=v0.111.1`（`versions=["v0.111.1"]`、`channel=stable`、`source=original_pc_reference_v0.111.1`），而不是把它加进旧 beta target。Workshop `auto` 优先使用 `source.steam.branch`；归档导入未记录该字段时才回落到所选 compat target 的 `steam_branch`。因此 .1 使用 `public`、.0 保留 `public-beta`，共享托管实现不应合并这两个 metadata target。
8. 旧安装中的 `<files>/game/` 与 `<files>/game-versions/<id>/game/` 会在启动器 bootstrap 时尽量通过 rename 迁移到 payload store，避免大文件复制。

## 5. 启动前检查

`GameSettingsActivity.launchGame()`：

1. 检查当前 launch profile 绑定的 payload 是否 ready；配置存在但本体缺失/被删除时不 fallback 到旧 `<files>/game/`，而是提示重新导入/下载、切换配置或编辑配置；没有 payload 时提示导入，直装版可先解压内置 payload。
2. 如果 Android 兼容包开关启用：
   - 先按上一节规则重查当前自动 offline 绑定，再读取当前 launch profile 的 `compat_pack_id` / `compat_target_id` 并解析已安装包；schema 2 family 必须有真实存在的 target，target id 为空或已移除时不得静默回落到 family 第一个 variant。
   - 若配置未选择兼容包、引用的包已删除或 target 缺失，启动请求会先等待本次 APK 内置兼容包安装 bootstrap 完成，再弹出 MD3 Bottom Sheet。推荐分两层计算：先仅在内置/已安装 full 包中沿用 DLL SHA、主版本、显式支持版本与 schema/priority 评分选最佳 target；只有没有任何 full 命中时，才从未记录当前 tuple 终态失败的 offline wildcard 中选择通用离线包。
   - Bottom Sheet 保留 payload 版本/短 DLL SHA、本地推荐来源、target 和管理入口。有本地 full 命中时不以网络推荐取代它；没有 full 命中时在原面板内检查官方已签名索引，并可直接“下载并继续启动”。远端按精确 SHA（400）、主版本（300）、显式支持版本（200）排序，同分选更新的版本；更新的匹配包要求更高启动器版本时给出提示及官方启动器 Releases 入口。只有用户明确选用推荐，才写入 pack/target、`compat_selection_source=auto`，随后重新执行完整启动校验。
   - manifest/target 仍存在但 `STS2Mobile.dll` 或 `port_compat.pck` 缺失，同样属于缺失依赖，走上述推荐入口，不提供“版本不匹配仍继续”绕过。
   - 若选中包 manifest 支持版本列表与 payload version 不一致，弹出风险对话框，用户可取消、去启动配置页或强制启动。
   - 若选中包是 offline bootstrap wildcard，首次启动当前 `pack_id + target_id + compat_version + source zip SHA + payload version + sts2.dll SHA` 组合时弹出风险确认；确认后只记住该组合。offline bootstrap 运行时原子写 `<files>/launcher/offline-bootstrap-probe.json`：`starting -> patches_installed -> modeldb_initializing -> ready` 表示完整成功；`unsupported_api`、`apply_failed`、`runtime_failed` 是终态失败。版本页选择器会区分“未验证 / 已验证 / 探测失败”；相同 tuple 曾失败时每次启动都显示失败详情并只允许显式重试，不把旧确认当成成功认证。ADB 自动化 `status` 也会把原始 JSON 放入 `offline_bootstrap_probe`。
   - 离线风险确认和失败详情对话框只说明当前配置仍绑定离线兜底，不再声称当前一定没有匹配的完整包。若按上述 SHA/version 评分找到 DLL 与 overlay 均完整的 full target，正文下方显示“发现匹配兼容包：<支持版本> / 切换并继续启动”按钮；无 full 匹配时不显示。点击后复用“使用推荐并继续”流程，写回当前 profile 的 `compat_pack_id` / `compat_target_id` 与 `compat_selection_source=auto`，同步启动上下文并重新执行完整启动校验，不为离线包写入确认。旧配置来源为 `unknown` 或用户手选为 `manual` 时，也可通过此显式操作切换；不点击则不改写绑定，原有取消、启动配置和继续离线/诊断重试入口保持可用，既有离线确认频率与 probe 规则不变。
   - 无本地 full 命中时，离线确认或失败详情也可给出“下载并切换启动”或最低启动器要求。本地推荐及原有离线试运行/重试不依赖联网，下载切换路径不会批准旧离线 tuple。
3. 启动前 launcher 会为当前 launch profile account root 创建一份本地 `before-launch` 存档快照（默认只保留最近 5 个）。若 Steam Cloud 模式配置为“启动前拉取”或“完整自动”，且已保存 Steam refresh token，则随后拉取当前 account root 的 Steam Cloud 文件；若 WebDAV 模式配置为“启动前拉取”或“完整自动”，且已配置 WebDAV URL，则继续拉取同一 account root 的 WebDAV 文件。任一同步失败时会弹窗允许取消、打开对应云存档中心或跳过同步继续启动。
4. 启动后台线程执行 `GameLaunchPreparationManager.prepareForLaunch()`。
5. 准备完成后，启动器向 `GodotApp` 交付一次性的进程内准备凭据，绑定本次配置及实际 MOD 根目录。

如果当前 MOD 目录被安装事务占用，启动器在前台显示等待提示，在工作线程重试；取消不会中断安装。如果在准备完成之后才发生竞争，或从快捷方式直接进入 `GodotApp`，引擎不会先行启动：等待页重新准备当前配置，通过最终 MOD 事务检查后才创建引擎。记录损坏等 I/O 失败不作锁竞争处理。

准备复制兼容程序集/overlay 前再次校验已绑定包的两个 artifact；Godot Activity 也不信任单独的 `launch_prepared=true` 标记。缺文件或准备失败会终止启动，不静默进入半兼容状态；用户显式关闭兼容包时仍清理 staged DLL/overlay 并保留无兼容层启动路径。

Steam Cloud 与 WebDAV 的非强制同步使用逐文件的共同基线：仅本地变化时拉取会保留本地文件，仅远端变化时可以拉取，两端分叉或没有共同基线而内容不同时要求用户明确选择。强制拉取/上传仍可按用户选择覆盖。空操作和部分同步都只为 SHA-1 与长度确认一致的文件推进基线；未同步、缺失或分叉文件保留最后共同基线。旧版曾记录的 `local_sha1 != remote_sha1` 条目不再被当作共同祖先，升级后可能需要先确认一次保留哪端，不能静默推断胜方。

本地快照先写 `.part`，关闭 ZIP 并校验 schema 1 元数据、文件数量和路径清单后才重命名发布。恢复列表忽略缺少 ZIP 中央目录或元数据/清单不完整的存档；恢复时还逐文件校验长度和 CRC，全部通过后才创建 `before-restore` 备份并替换账号目录。恢复 staging 与 `.snapshot-rollback-*` 位于当前 profile 的快照目录，不参与账号目录发现；先把原账号目录移入 rollback，再移入完整 staging，第二次 rename 失败则回滚原目录。若回滚本身也失败，保留 rollback 并在异常中记录位置，不删除原存档。只有恢复成功后才执行快照保留数量裁剪；该过程不承诺两次 rename 之间的断电/强杀原子性，可通过保留的目录或安全快照恢复。

## 6. Launch preparation

原生目录环境先由 `Sts2Application.onCreate()` 调用 `AndroidRuntimeEnvironment.configure()` 初始化，早于 Godot/Mono。它将 `HOME=<files>` 并创建/写探测 `<files>/.config/`，让当前 Mono 的 `ApplicationData` 使用私有目录；`TMPDIR` / `TMP` / `TEMP` 与 Java `java.io.tmpdir` 仍为 `<files>/tmp/`。HOME/temp 成功状态独立，同一进程串行、幂等配置，失败部分允许后续入口重试；不在 Mono 缓存已建立后按 profile 改写 HOME。

`GameLaunchPreparationManager.prepareForLaunch()` 顺序：

1. 补齐 Android 私有 HOME/temp 环境，避免普通 MOD 使用 `/data/.config`、Harmony/MonoMod 使用不可写 `/tmp`。
   在同一后台准备流程中，持当前 MOD 根目录的锁恢复事务、处理旧工坊残留并规范化手工复制的 MOD 别名。普通页面不承担这次全树维护。
2. 规范化 Android locale 到游戏支持的语言 key，避免厂商 locale 字符串污染 `settings.save`。
3. 刷新内置 compat packs（如果开关启用）。
4. 绑定本次游戏配置、MOD 和日志目录；仅开启日志时，在后台准备阶段记录选定兼容包及关键程序集信息。关闭日志不为诊断另算摘要。进入引擎时仍核对实际文件、日志等级和兼容包开关，策略已变则回到后台重新准备。
5. 对旧安装的 payload 补做 PCK patch 记录。
6. payload PCK stamp 变化时清理 Godot texture import cache。
7. Stage overlay：
   - 兼容包开关关闭：删除 `<files>/port_compat.pck`；启动前会先弹风险确认，用户选择继续才进入无兼容层准备流程。
   - 有 selected pack：schema 1 复制 `<files>/compat-packs/<pack_id>/port_compat.pck`；schema 2 复制 `<files>/compat-packs/<pack_id>/variants/<target_id>/port_compat.pck` 到 `<files>/port_compat.pck`。
   - 复用已有 overlay 前逐字节比较，内容变化则重新 staging 并校验，不依赖尺寸或时间戳。
   - 无 selected pack：仅在兼容包开关开启但没有 profile 级兼容包选择的 fallback 准备路径中使用 APK assets `port_compat.pck` fallback；如果 profile 明确选择的 pack/target 缺失，会删除 staged overlay 并拒绝 asset fallback。
8. 准备 Mono publish 目录 `<files>/.godot/mono/publish/arm64/`：
   - 复制 APK assets `dotnet_bcl/*`，但 `STS2Mobile.dll` 由 selected pack 决定。
   - 兼容包开关关闭：删除 publish 目录中的 `STS2Mobile.dll`；`GodotApp` 的直接启动 fallback 也不会再从 selected pack 或 APK asset 强制补回。
   - 有 selected pack：复制 selected `STS2Mobile.dll`；schema 2 的来源是当前 target variant。启动器会逐字节比较 selected DLL 与 publish 副本，只有内容完全一致才复用；文件长度相同或 publish mtime 更新都不能代替内容匹配，复制完成后还会再次校验，避免切换同尺寸 target variant 时继续加载旧版本 DLL。
   - 无 selected pack：仅在兼容包开关开启但没有 profile 级兼容包选择的 fallback 准备路径中尝试复制 fallback `dotnet_bcl/STS2Mobile.dll`；如果 profile 明确选择的 pack/target 缺失，会删除 staged DLL 并拒绝 asset fallback。
   - 复制当前 profile payload 目录中 `data_*/*` 的游戏 assemblies，跳过 `.so`，并保护 BCL/System/GodotSharp 等 runtime DLL。
   - 使用 SharedPreferences stamp 避免不必要的大文件重复复制；compat stamp 包含已安装来源 zip SHA-256，用于识别 compat 包内容更新。payload/profile 变化时强制刷新游戏 assemblies，并清理 publish 目录里旧 payload 遗留的游戏 DLL/JSON。

直接启动 `GodotApp`、进程重建、准备凭据已用过或与当前配置不符时，进入私有 `GodotLaunchRetryActivity`，在后台完成相同准备；最终仍需持有当前 MOD 根目录的锁才能同步创建引擎。缺少凭据不在引擎主线程上补做全树扫描。游戏通过 `GodotApp.restartToSettingsFromGame()` 正常退出时，仍写入 `<files>/launcher/expected_clean_game_exit.json`；下次设置页启动创建 `clean-exit` 快照，并按配置上传本地变化。

设置页因方向或其他配置变化重建时，旧实例的进度弹窗在 Activity 销毁时调用 `Dialog.dismiss()` 关闭，即使 DecorView 已不再报告为 attached 也不能跳过关闭，否则可能留下 `WindowLeaked`；已开始的 `clean-exit` 快照和云上传继续完成。旧实例不会再弹出完成/失败提示，新实例也不会重复消费同一退出标记。

## 7. Godot 启动与 runtime 入口

黑底启动画面跟随 Android 语言，支持简体中文、繁体中文和英文。图形环境初始化后，提示会切换到游戏场景初始化；Godot 主循环启动后，画面自动关闭。下方显示本次运行时、所选渲染器和进入该画面后的用时。进度条按启动阶段推进，不代表资源加载百分比。

开启日志时，实时日志从启动画面左下方逐行上移，在主文字背后向上淡出，警告和错误以不同颜色显示。背景只显示新收到的日志，长行在屏幕边缘截断，不影响保存的日志。没有新日志时背景静止，不代表游戏卡死。将日志等级设为关闭可保留纯黑背景。

`GodotApp.getCommandLine()`：

- 添加 renderer/display 参数。
- 不再根据 `fullscreen_render_size` 追加 Godot `--resolution`；该字段由 compat 在游戏运行中动态应用到根 renderer viewport。
- Android 显示刷新率由当前 profile 的 `android_display_refresh_rate_mode` 控制：`high` 默认请求最高兼容刷新率；`60hz` 请求同尺寸 60Hz（容许 59.94Hz）；`system` 清空 Window 偏好并撤销 Surface vote。没有暴露兼容 60Hz 目标时同样撤销旧请求并交回系统，不替代为 50/90/120Hz，也不承诺锁定显示或修改游戏 FPS/VSync。旧 `android_high_refresh_rate_enabled` true/false 迁移为 high/system，新字段优先，迁移后移除旧字段；新字符串同步到 SharedPreferences，并由 `AndroidSettingsMerge` 保留，避免原版保存 settings 时丢失。APK 保持 Android game category。`HighRefreshRateController` 以 generation 合并生命周期请求，只在 resumed、有焦点、render View attached 与 Surface 有效时 apply；唯一 `SurfaceHolder.Callback` 维护 surface epoch，以 100/500/1500ms 有限重试等待 Surface，失焦、pause、destroy、Surface 销毁或模式切换取消旧回调。Android 12+ 使用 `CHANGE_FRAME_RATE_ALWAYS`；同一 Surface 未变的请求不重复 vote，切换模式则更新/撤销。精确 mode 设置 mode ID，alternative-only 清空 ID 并使用刷新率偏好；延迟约 1.2 秒观测实际 mode/Hz，显式 mode 不符不得报告 verified。不使用 `SurfaceControl`，不改 Surface/viewport 尺寸。`GodotApp.onWindowFocusChanged()` 只更新 Java 状态与请求，不手动调用 `GodotLib.focusin/focusout`。
- 默认配置 `--log-file` 到当前 profile 日志目录 `<files>/instances/<profile_id>/logs/godot.log`，没有 profile 时 fallback 到 `<files>/logs/`；若附加设置 `log_level=off`，则不传 `--log-file`，完全禁用新的 `godot.log` 写入。
- `Sts2Application` 会在主进程早期启动应用内 logcat 采集器，统一写入全局 `<files>/logs/sts2.log`；启动准备和 `GodotApp` 进入当前 profile 后也继续使用同一个全局文件，不再写入 `<files>/instances/<profile_id>/logs/sts2.log`。每次启动游戏会像 `godot.log` 一样把旧全局 `sts2.log` 归档为 `sts2YYYY-MM-DDTHH.mm.ss.log` 并只把最新采集写入 `sts2.log`；输出采用紧凑 `level tag message` 格式，例如 `I DOTNET [STS2Mobile] ...`，采集过滤遵循附加设置 `log_level`（`off`→停止采集、`info`→I/W/E、`debug`→D/I/W/E、`very_debug`→V/D/I/W/E）。该文件用于补充 `godot.log` 抓不到的 Java/Godot/Mono stderr/native 顶层日志（例如 `[STS2Mobile]`），但普通 app 只能读取自身 UID/进程可见 logcat，完整设备级日志仍需 ADB。
  采集器复用 16 KiB 输出缓冲，普通日志每 250ms 刷新，E/F 错误日志立即刷新；停止、切换采集 generation 和 16 MiB 轮转前必须关闭并刷新旧 writer，保留当前文件加最多四个归档。正常 logcat 退出先等待管道尾部读完，旧 generation 不能向新会话写入迟到输出。
- 固定追加 STS2 原生命令行 `--force-steam off`，让原版 `NGame.InitializePlatform()` 即使在 Harmony/MonoMod detour 失效的 ROM 上也走内置 Steam 跳过分支，避免继续尝试加载桌面 `steam_api64`。
- 根据附加设置中的 `log_level`（默认 `info`，可选 `off` / `debug` / `very_debug`）追加 STS2 原生命令行 `-log <LogType> <LogLevel>`，覆盖 `Generic`、`Network`、`Actions`、`GameSync`、`VisualSync` 的运行日志等级；`off` 时不追加 STS2 `-log` 参数，Debug/Very Debug 会增加日志量并在下次启动生效。
- 更新后的完整兼容包在完整性能面板中分别报告 `Render` 和 `Window`。前者跟随实际应用的渲染目标，包括画面比例换算、战斗降分辨率和恢复；未确定时显示 `unknown`。切换游戏内分辨率时即使窗口尺寸不变也会更新，可对照 `[Display] RenderTarget` 日志中的 `effective` 核对。
- 当前 profile 的 `android_performance_overlay_mode=off/minimal/compact/full` 默认 `off`。启动前清理标记或把所选模式写入 `<files>/launcher/enable_debug_menu.flag`；`1` 仍表示 `full`（旧启动器）。新版 full compat 加载 `godot-debug-menu`：`minimal` 只读 Godot FPS 数字，`compact` 再绘制 FPS 曲线，两档都不启用 CPU/GPU 帧时间与硬件查询；`full` 保留原面板与 F3 切换。只检查标记存在的旧包仍显示完整，离线兜底包不含该面板。旧布尔配置 `true/false` 迁移为 `full/off`；新字段由 `AndroidSettingsMerge` 保留，并同步到 SharedPreferences。ADB 用 `--performance-overlay-mode off|minimal|compact|full`，旧布尔参数仍可用。
- `android_volume_up_soft_keyboard` 默认关闭；启用后，`GodotApp` 只有在 Activity resumed、有焦点且 Godot render/input proxy 已初始化时才消费音量上键，并在 `ACTION_UP` 通过 `GodotKeyboardBridge` 调用 Godot 自带 `GodotIO.showKeyboard()`。桥接层从现有 View 树复用透明 `GodotEditText`，保留其文本、光标/选区、输入类型与长度限制；文本提交、中文组合、退格和回车继续由 Godot `GodotTextInputWrapper` 送入原生 input pipeline，而软键盘实际产生的 F1–F12 非文本 `KeyEvent` 由该代理直接交给同一个 `GodotInputHandler`。桥不可用时不消费音量键，也不创建无 Godot `InputConnection` 的替代 `EditText`。应用内快捷面板的软键盘入口复用同一路径。
- `android_block_automatic_keyboard` 默认关闭；启用后只阻止 Godot 文本输入请求自动显示系统 / 内置键盘，仍可通过音量上键、快捷面板或键盘悬浮按钮显式打开。该设置保留在 `AndroidSettingsMerge` 白名单中，不能通过全局 IME 拦截实现。
- 在**设置 → 操作**页底部的**键鼠与手柄**卡片中开启**外设操作（PC 模式）**（`android_input_mode=peripheral`）：下次启动起沿用原版键鼠、手柄操作，即使触摸也不再切换。不同于只改变三个选项的“原版操作”预设，该模式暂停全部触控辅助，不改已保存的各项偏好，也不拦截引擎的基础触摸输入。鼠标光标恢复、手柄扳机、Android Back、主菜单滚轮和方向焦点仍可用。启动器暂停悬浮键鼠、内置全键盘和自动弹出，音量上键或快捷面板仍可手动打开系统键盘。游戏内部分需 `v0.8.2` 或更新的完整兼容包，旧版和离线包不支持。关闭后重启恢复自动切换。
- 使用新版 full 兼容包时，Android 返回手势或返回键在游戏内一次只执行一次取消或暂停，连续两次返回仍可分别操作。自动模式和外设操作模式均适用；实体键盘 Esc 的按下、松开和自定义键位不变。
- 如果游戏提示按 A，实际却要按 B，请连接手柄，在**设置 → 操作 → 键鼠与手柄**中找到对应设备，开启**交换手柄 A/B 和 X/Y**，重新启动游戏。默认关闭，按手柄在本机记忆，自动和 PC 模式都可用。只交换游戏收到的两对按键，不修改系统布局、游戏改键或存档。无需更新兼容包。
- 手柄 LT / RT（L2 / R2）按游戏当前键位生效，默认松开 LT 查看抽牌堆，松开 RT 查看弃牌堆。自动模式和外设操作模式均适用。完整兼容包 `v0.8.4` 修复了部分手柄松开后仍被当作按住的问题，右摇杆不再代替扳机。只发按键或扳机轴排列不同的手柄还需配套 `v0.1.16-fix` APK。
- 默认模式（`android_input_mode=auto`）下，**full compat** 的 `MobileInputPolicyPatches` 按实际操作自动切换触屏与键鼠策略，不监听设备连接来切模式。真实实体键盘非重复按下、鼠标按键/滚轮或累计至少 4 个逻辑像素的净移动进入键鼠策略；过大的指针 warp 不计入切换，下一次手指按下恢复用户保存的触屏预览、奖励/商店二次确认与 tooltip 模式。实体键鼠使用原版 PC 语义，不改键位映射；实体 Escape 保留原版可重绑定的真实按下/松开，Android Back 才走 cancel/pause 兼容。内置全键盘、IME、音量/返回键及手柄不冒充实体键盘；浮动右键和引擎 `Device=-1` 触摸仿真仍属于触屏。
  - 手柄按游戏绑定的选择键时，战斗出牌、奖励选牌与其他单卡选择沿用原版流程，不触发触摸抬牌或额外确认。若先点过一张奖励牌再用手柄选另一张，以手柄选中的牌为准。无需开启 PC 模式，手指点牌仍保留原有偏好。
  - 来源 ABI：`GodotInputSourceHost` singleton 的 `android_input_source(int)`，数值为 Unknown=0、Touch=1、HardwareMouse=2、HardwareKeyboard=3、Virtual=4。C# 先 Connect，再调用 `bindInputSource(long)` 并传入 **plugin 自己**的 `GetInstanceId()`；staged runnable 在实际 native 派发前于 Godot 主线程同步发送来源边界，C# 先 `Input.FlushBufferedEvents()` 排空旧来源，再安装新来源。不能用 UI 线程的瞬时全局布尔值标记后续输入。NGame Ready 后在 root 最后一个 sibling 挂 plain Node + 小型 GDScript `_input` 信号观察器，确保策略更新早于游戏后代 `_Input` 和 GUI；不依赖普通 Microsoft.NET.Sdk 缺少的自定义 Godot C# 虚回调胶水。
  - 游戏只有一个共享指针：手指/触摸仿真鼠标或实体鼠标一旦按下，就保持该手势策略，直至全部相关触点与按钮释放、GUI 完成当前释放事件后才提交待切换模式。另一指针来源的竞争流及其残余松开会被吞掉，不能接管原拖拽或造成第二次点击；键盘热键本身仍正常传递。切换时清理预览 pin、suppressed hover、pending 奖励/购买与 tooltip 计时并恢复 PC hover，不自动出牌、发奖或购买，也不取消原版已开始的 cardplay。暂停/失焦、观察器解绑及恢复时的 Unknown 来源重置走独立的手牌预览纯清理：按旧来源排空缓冲事件的同时让生命周期清理优先于待提交的模式切换，释放已跟踪 pin/suppressed 卡的 holder/hitbox 焦点并执行原版 hover-off，不按最后一次触摸留下的鼠标坐标重建 hover；真实输入模式切换和预览设置热关闭仍保留普通 hover 恢复。此修正避免预览记录已清除后单卡仍被旧坐标重新高亮；不修改卡牌材质、Vulkan 或根 viewport，也不能替代具体机型视觉问题的真机确认。暂停/失焦清理策略暂存，Java epoch 拒绝旧排队输入；恢复时自动重置来源，无需重跑 Ready。无 full compat 绑定时保留原输入调度，offline bootstrap 不包含本策略。
  - 模式切换、暂停/失焦与观察器解绑还会清空两指查看的触点及被吞次指，并失效已排队的查看回调；恢复后的首个手指不会和旧触点组成两指手势，新的两指查看仍可用。Android Back 在 `mobile` feature 缺失但系统名为 Android 时同样保留，实体 Escape 不会因此转换为 Android action。
  - 主菜单按钮超出屏幕时，可在选项上单指上下滑动，松手不会选择该项；轻点、实体滚轮和方向键仍可用。无需安装 MOD。若 RitsuLib 等 MOD 已提供滚动菜单，仍由该菜单控制滚动范围与动画。此手势只作用于主菜单按钮列，不接管设置、图鉴或战斗输入。
  - full compat 同时修复 Android 实体鼠标瞄准结束后光标仍不可见、再点击才恢复的问题：仅在原版 `NTargetingArrow.StopDrawing()` 或其自身的退出回调已将鼠标瞄准从 `Hidden` 恢复到 `Visible` 后，通过原版 `NCursorManager.UpdateCursor()` 重新提交当前光标图像与热点。瞄准过程中仍隐藏；触屏策略、手柄接管、主动隐藏及原版仍保持隐藏的结果不强制显示，不改 Godot native runtime、鼠标显示模式或出牌/取消行为。
- “设置 → 操作 → 使用内置全键盘”（`android_builtin_full_keyboard`，默认关闭）启用应用内 PC 布局键盘，保留上方“全键盘 / 系统键盘”切换器；内置按键经 `GodotInputHandler.onKeyDown/onKeyUp` 走物理键盘路径，系统键盘继续复用原 Godot 输入代理。`BuiltinKeyboardLayout.Key` 在构造时将缺失的副标签统一保存为空字符串；空格键虽然有基础文本 `" "`，但没有副标签，不能把这种合法组合视为异常或在绘制时解引用 null。`BuiltinKeyboardViewTest.spaceIsUsableAfterTheFirstKeyboardDraw` 使用原生绘图覆盖面板首次绘制后点击空格的完整路径，避免仅测布局与触摸而漏掉 `onDraw()` 崩溃。
  - Esc 与 F1–F12 始终显示，左上角不再提供 Fn 折叠入口；切换系统键盘或收起重开后仍显示完整功能键行。方向键使用 `↑ ↓ ← →` 标签，继续发送物理方向键事件，不提交箭头字符。
  - 切换器右侧的关闭按钮会收起当前键盘与切换条，清空 Shift/Ctrl/Alt/Win/CapsLock 状态，但记住上次选择的键盘类型。系统键盘模式下，系统 IME 收起后切换条也自动隐藏；IME 尚未显示时的初始隐藏通知不会取消打开请求，切回全键盘后迟到的 IME 隐藏通知也不会关闭全键盘。系统模式的返回键交给 Android 收起 IME。
  - Ctrl/Alt/Shift/Win 可以用一根手指按住、另一根点目标键，也可以单点供下一键使用。长按到键帽变深色后松手即可持续锁定，例如依次点 `1` 到 `5` 发送 `Alt+1` 到 `Alt+5`；再点一次修饰键解锁。快捷键的效果由游戏或 MOD 的绑定决定。Caps Lock 单独切换，开启时也使用深色。切换键盘、关闭面板或游戏失焦会清空这些状态。
- 快捷面板、鼠标左右键和键盘的悬浮按钮可以拖离初始位置，越过原按钮边界时仍完整显示。快捷面板入口松手后会自动贴边，键鼠按钮保留所选位置；按钮外的空白区域仍可操作游戏。
- “设置 → 操作 → 键盘悬浮按钮”（`android_floating_keyboard_enabled`，默认关闭）提供独立的游戏内键盘入口，不申请系统悬浮窗权限，也不要求开启内置全键盘。点击时复用音量键/快捷面板的就绪检查与键盘路径：启用全键盘时打开上次选择的类型，未启用时打开系统软键盘。按钮可拖动，按安全区域比例独立保存位置，拖动/取消不打开键盘，空白区域不阻挡游戏触摸；收起键盘后按钮保留，暂停时拆除，返回游戏后按当前设置重建。开关写入当前 profile 的 `settings.save`，full compat 保存游戏设置时通过 `AndroidSettingsMerge` 保留。
- “设置 → 操作 → 鼠标左右键悬浮按钮”（`android_floating_mouse_enabled`，默认关闭）独立于快捷面板，只在游戏 Activity 内显示，不申请系统悬浮窗权限。56dp 圆形按钮可拖动并记忆相对位置，避开系统栏/刘海；闲置 1.5 秒后淡至 20% 不透明度，操作时恢复。样式参考 [SlayTheAmethystModded](https://github.com/ModinMobileSTS/SlayTheAmethystModded)，输入逻辑和图标独立实现。
  - 按钮依次切换 **左键 → 单次右键 → 锁定右键 → 左键**。单次右键在下一次游戏画面的手指按下/移动/释放结束后恢复左键；在使用前再次点按钮则锁定，不依赖系统双击时间阈值。锁定时高亮背景和锁标记，持续右键，直到再点一次解锁。拖动或取消按钮手势不切换模式。
  - `FloatingMouseInputController` 仅拦截 Godot render View 上新开始的手指右键手势，使用 `SOURCE_MOUSE` / `BUTTON_SECONDARY` 经 `GodotInputHandler.onSyntheticTouchMouseEvent()` 显式标记 Touch，再复用原 `onGenericMotionEvent()` 与 native 队列。原触屏事件不重复传入；额外手指及主指抬起后的残余手指被吞掉，避免双指查看或误发左键。左键模式、已开始的普通左键手势与实体鼠标/触控笔保持原路径；不改 Android Surface 或 Godot 坐标变换。
  - 失焦、暂停、render View 离开窗口及关闭功能时释放已按下右键；锁定选择在普通前后台切换时保留，关闭开关或销毁 Activity 后重置左键。从附加设置返回立即按开关拆除/重建按钮与监听器。开关按当前 profile 的 `settings.save` 保存，full compat 的 `AndroidSettingsMerge` 保留该键；位置独立存入 `floating_mouse_overlay` 偏好。输入流所有权边界回归：`FloatingMouseInputTest`。
- 可选应用内快捷面板（`android_in_game_overlay_enabled`，默认关）：`GodotApp` 用 `addContentView` 叠可拖动、自动贴边并避开系统手势/刘海安全区的“快捷”入口，点击打开从左侧滑入的无标题快捷抽屉，宽度约占可用屏幕 40%，左侧使用竖向图标页签区分功能页，**不**申请系统悬浮窗权限。抽屉右侧暗色空白区和系统 Back 优先关闭抽屉，所有主操作目标至少 48dp；快捷页在开发者工具开启时用带图标的 MD 卡片展示当前 profile / payload / compat，从附加设置返回游戏时会按当前开关拆除或重建入口。开发者工具（`android_dev_tools_enabled`）启用检查器；写入需 `android_dev_inspector_writable`。只有当前的 **full compat** 包包含 C# `DevToolsHost`；offline bootstrap 或旧完整包会明确提示检查器不可用。Host 独立于其余可选补丁启动，轮询 `<files>/launcher/devtools/request.json`，用 `host.json` ready marker 公布就绪状态，并为 protocol 2 请求原子写入各自的 `response-<uuid>.json`（客户端仍兼容旧 `response.json`）；只读检查器请求在 host 已就绪但未响应时有限重试一次。检查器 Runtime 页支持 STS2/compat C# 根对象反射浏览/简单值改写；Scene 页 scene tree 默认全折叠，每行只显示节点名与按类型字符串稳定散列的高对比类型色，自定义类型隐藏 `managed / native` 斜杠后的 native type；缩进区用 Canvas 自绘 Godot/Windows 风格连接线与加减框，仅 tree 列表超宽时启用横向滚动，打开 Node/Godot 对象后列表强制测量为父容器可用宽度且不可横向滚动，左侧按钮和缩进区切换展开，正文进入 Node，右侧不再有进入按钮。Node 标题/固定信息不显示 Path；Node 与其他 Godot 自定义对象属性使用 `ToString()` 风格预览，并可通过对象实例引用继续嵌套下钻。不可编辑且不可下钻的信息会显示复制图标，点击正文或图标都复制值。顶部统一为等尺寸图标按钮且只在存在返回目标时显示返回键。可写模式下可编辑简单属性和执行临时 GDScript（变量 `root` / `tree` / `node`）；非 Nil 返回值通过可选中、可复制的结果 Dialog 展示，无返回值只提示完成，不提供与脚本能力重复的独立 Node 方法调用入口；写入/脚本操作审计写入 `<files>/logs/dev-tools.log`。它还支持重启游戏进程与 companion 设置 runtime apply。实时日志默认 tail 当前 profile 的 `godot.log`，可切换全局 `sts2.log`，日志正文用 `RecyclerView` 按行复用并按等级着色，右侧提供顶部、底部、自动贴底和筛选齿轮按钮；日志源、等级筛选与搜索框默认隐藏，点齿轮后显示。由于 `GodotApp` 仍使用 Godot DeviceDefault theme，抽屉中的 Material confirmation/edit dialog 必须用 `Theme.Sts2ExtraSettings` wrapper 创建。
  快捷面板日志页在独立低优先级线程分批读取，每批最多 256 KiB，最多保留 2,000 行、显示筛选后的末尾 500 行；积压分批追赶，不在主线程扫描文件或逐行解码。UTF-8 半字符跨批次保留；未换行但字符完整的末行仍显示，后续内容延长同一行，不拆成重复记录。inode 变化或文件长度缩短触发轮转/截断重置，换源和停止后丢弃旧会话回调。无新增行时不重复提交；普通追加只通知 RecyclerView 的头部移除和尾部插入，筛选、清屏和自动贴底功能保留。
  同一快捷面板会话切换页签或重新打开日志时，搜索框恢复实际正在使用的查询；清空输入立即撤销文本过滤，不出现空搜索框仍隐藏日志的状态。
- 如果当前 profile payload 的 `SlayTheSpire2.pck` 存在，添加：

```text
--main-pack <files>/payloads/<payload_id>/game/SlayTheSpire2.pck
--main-pack=<files>/payloads/<payload_id>/game/SlayTheSpire2.pck
```

  Godot 4.5.1 使用第一行的两个参数加载本体，不会把它们留在 `OS.GetCmdlineArgs()` 中。第二行是单个参数，供 MOD 读取同一主 PCK 的绝对路径，不替代第一行。

- 否则解压并使用 `bootstrap.pck`，不传供 MOD 读取的 `--main-pack=…`。

patched Godot/.NET runtime 随后在 Mono publish 目录中寻找并加载：

```text
STS2Mobile.dll
STS2Mobile.ModEntry
```

调用入口：

- `InitializeGodotSharp(...)`：初始化 GodotSharp bridge。
- `Apply()`：创建 Harmony 实例并应用 Android 兼容 patches。

<a id="bionic-steam"></a>
### 原版 Steam 联机（按启动配置，默认关闭）

1. 使用[包含联机功能的 arm64 导入版](../build/building-and-packaging.md#bionic-steam)，选择要联机的启动配置。Steam 和本地联机共用完整兼容包，无需切换包。建议先备份存档，使用隔离配置。两端使用同一 Windows 游戏版本和各自拥有游戏的 Steam 好友账号，首次联机建议双方关闭 MOD，不用 `fastmp` 或大厅 MOD。
2. 在“设置 → 系统”开启“原版 Steam 联机”。缺少组件或校验失败时，点“下载并安装”从第三方 `downloads.gamenative.app` 获取约 13.6 MB 的组件。可随时取消，失败后可重试。也可取消弹窗，选择“导入 Steam 原生组件”导入合法取得的 `steam-androidarm64-20260709.tzst` 原文件（[上游格式与来源](https://github.com/mvscottdev/steamclient-android/blob/main/tools/fetch_steam_client.py)，SHA-256 `791f676ffa0fbe49d3ed3095399a9ad7bdba9374b2212f427c92091acb2fc3d6`）。两种方式都只安装校验通过的五个原生库，已验证的组件不会重复下载。下载不发送 Steam 凭据。
3. 下载完成后核对 SteamID 并单独授权。若未登录，先到 Steam 中心登录，再打开开关；手动导入后也需打开开关。原生组件和 Steam 中心登录在本机共享，联机开关只对当前启动配置和已授权账号生效；即使共享存档，其他配置也不会跟着开启。旧实验版的授权仅迁移到升级时选中的配置。换号后须重新授权。完全退出再启动游戏。客户端使用已保存的登录凭据，可能中断其他设备会话，并将在线状态和游戏活动展示给好友。原生组件、兼容包及 MOD 与凭据在同一进程，只能使用可信内容。
4. 手机和 PC 分别尝试创建好友房间，另一端可以从游戏内多人菜单刷新、加入；游戏已经运行时，Steam 的 Lobby 邀请会转交给原版 `SteamJoinCallbackHandler` / `JoinFlow`，在需要时显示退出当前对局确认。没有桌面邀请浮层，未运行游戏时不承诺由 Android Steam App 自动拉起本 APK。登录/许可通过不等于取得联机证书，看到好友房间也不代表握手成功；双方进入选角、准备并开始同一局才有实战证据。失败不自动开本地房。关闭开关、完全重启后恢复原来的本地联机补丁设置；两种身份的多人存档不能互换。

`--force-steam off` 始终保留，授权启动仅增加 `--sts2-bionic-steam`，不启用桌面成就、输入、存档或工坊。主菜单改用原版 `SteamHost`、`SteamClient` 和 `JoinFlow`；全局登录与游戏的回调队列独立。SteamID、AppID 2868840、实际订阅与网络证书必须通过，未改写客户端身份、校验或游戏消息表。`sts2.log` 中 `Sts2Steam` 的客户端状态 `-1/-2/-3/-4/-5/-6` 分别表示组件、登录、管道、账号或许可、断线、终止；`Bionic Steam` / `SNS` 记录证书、中继和房间回调。排查时只分享已脱敏的相关行，勿上传完整凭据、账号目录或令牌。

离线回归：完成上面的本地矩阵构建后，在 Linux 设置 `GODOT_BIN` 为 Godot 4.5.1 .NET，运行 `tools/android/test-bionic-steam.sh --matrix`。测试在独立进程加载本机原版程序集、打包的 Harmony 和各目标兼容 DLL；v0.115.0 还用合成的 SDK 回调与收发队列检查原版建房、取消后迟到入房、握手及不匹配拒绝。测试不登录 Steam，不证明公网、证书或 Android 设备兼容性。

## 8. STS2Mobile patch 顺序

以下长列表描述 **full compat**。offline bootstrap 只应用最小反射补丁；其中 `ModelDbRuntimeContract` 按 API 形状而不是游戏版本解析 `ModelDb.Init`，安全接受无参 `Init()` 和带默认 null 的 `Init(Type[]? injectedModelTypes = null)`，正常 null 路径执行原版模型 two-phase，显式 `Type[]` 保留原方法。它还会在接管前验证模型类型枚举、`GetId(Type)`、可写内容字典、模型 ID storage 与基类构造器；未知参数/返回语义或歧义成员会 fail closed。placeholder 先在内存中完整 staging，再原子写入字典，真实构造完成后 probe 才从 `modeldb_initializing` 进入 `ready`。

当前 full compat `ModEntry.Apply()` 主要顺序：

1. temp 目录配置、build info 日志与 `HarmonyAndroidCompat` 后端准备。Android 上默认贴近 `../s2` 的 minimal bootstrap：不启用旧 native resolver / `DMDType=cecil` override，但会在真正的 `MonoMod.Utils` / `MonoMod.Core` 程序集上强制 MonoMod 使用 Android/Mono 后端，避免 HarmonyOS 等 ROM 被误判为 Posix/Linux 后在 `HarmonyLib.PatchFunctions.UpdateWrapper()` 中抛 `NotImplementedException`；`monomod_android_libc_shim` 仍由 AndroidSystem 按需提供指令缓存刷新和 `/proc/self/mem` executable-page patch fallback。`HarmonyMethodReferenceImporterShim` 在后续大量 Harmony patch 前分别探测 `DamageResult.set_UnblockedDamage` 和 `JsonPropertyInfoValues<T>.set_IsProperty`；任一探针发现 `MMReflectionImporter` 丢失 custom modifier，就启用 postfix 原地修复带 modifiers 的 `sts2` 和 `System.Text.Json` 方法引用，避免生成无法绑定的动态 `MemberRef`。`EarlyLocalizationFallbackPatches` 会在普通 MOD 加载前保护 `LocString.GetFormattedText()`：Android/Mono 若在 MOD initializer 的 `PatchAll` 阶段提前运行游戏 UI 类型静态构造、而 `LocManager.Initialize()` 尚未执行，只临时返回 `locTable.locEntryKey` fallback；`LocManager.Initialize()` 正常结束后该 fallback 失效，后续本地化异常仍按原样抛出。`DeferredModPatchQueue` 会在普通 MOD initializer 窗口同时拦截 direct `PatchProcessor.Patch()` 与 Ekyso Harmony `Harmony.PatchAll()` 实际使用的逐目标 `PatchClassProcessor.ProcessPatchJob()`。对目标为 `sts2` 程序集 Godot/UI 类型（`MegaCrit.Sts2.Core.Nodes.*`、`MegaCrit.Sts2.addons.*` 或 `Godot.Node`/`Control` 派生类，且存在静态初始化器）的用户 MOD patch/job 排队，等 `ExecuteEssential` 完成 `LocManager.Initialize()`、`ModelDb.Init()`、`ModelIdSerializationCache.Init()`、`ModelDb.InitIds()` 以及原版网络 `MessageTypes.Initialize()` / `ActionTypes.Initialize()` 后按统一入队顺序重放。PatchAll 路径保留原始 `PatchClassProcessor` 和它生成的 job 再交还 Harmony 执行，而不是只重建单个 prefix，因此 Harmony ID、prefix/postfix/transpiler/finalizer/inner patch、优先级以及逐目标 `HarmonyPrepare` / `HarmonyCleanup` 都能保留；同一个 patch class 中不危险的模型/普通 target 仍在 initializer 立即安装且不会在 replay 重复。单个 deferred job 失败会记录并继续后续队列，队列只 flush 一次。`ModelDb.Init` 和安全注册 patch 不进入该队列，带危险静态初始化的模型/resource target 则按上述规则延迟，也不能漏掉原版网络类型表初始化，否则单人战斗结束写 `CombatReplay` 时也会因 `INetAction` 无法映射 ID 而失败。若 MOD 在 `ModelIdSerializationCache.Init()` 前误调用 `AbstractModel.InitId()`，兼容层只跳过该早调用，后续 `ModelDb.InitIds()` 仍会统一完成排序 ID 初始化。早期初始化不得调用 Godot C# API（例如 `OS.GetName()` / `ProjectSettings.GlobalizePath()`），避免 Godot `StringName`/JNI 尚未稳定时崩溃；静态/虚方法 Harmony self-test 默认跳过，仅在 `<files>/launcher/enable_harmony_selftest.flag` 存在时运行，旧 bootstrap 仅在 `<files>/launcher/enable_old_harmony_compat_bootstrap.flag` 存在时作为诊断启用。
   - custom modifier 修复同时覆盖 `MMReflectionImporter.ImportReference(MethodBase, ...)` 与 `CecilILGenerator` 实际发射使用的 `MethodBase -> MethodReference` helper；后者是 importer hook 在特定 Android/Mono 组合上未进入时的兜底。修复只重新包裹 Cecil return/parameter type 上缺失的 required/optional modifier，保留原 `MethodInfo`、`call` / `callvirt` opcode、instance/struct calling convention 和已有 generic parameter，不把 setter 换成运行期反射 helper，也不为每次游戏属性写入新增装箱/数组分配。[#130](https://github.com/ModinMobileSTS/Sts2MobileLauncher/issues/130) 的 BaseLib JSON 问题由此恢复 `set_IsProperty(bool)` 的 `modreq(IsExternalInit)`，无需替换 BCL、修改 MOD 或禁用 BaseLib 扩展存档。宿主回归 `port-mod/tools/test-harmony-method-reference-importer.sh` 保留 `sts2` 的 class/struct、closed generic 和参数 modifier 覆盖，并在游戏探针无需修复时，通过直接导入和独立 Cecil emitter fallback 分别实际写入 `IsProperty=True`。这不是 Android 完整玩法验证。
   - 私有 temp 优先使用 Java 已配置环境和标准 Mono publish 路径；两者及 HOME/ANDROID_DATA 全部不可用时，最后才惰性读取 `AppPaths.DataDir/tmp` 并做创建、写入、删除探测。该兜底不得提前缓存 `AppPaths.DataDir` 或覆盖已经可用的 `TMPDIR`。

2. `PlatformPatches` 与 `SavePathPatches` 作为保命 patch 最先独立应用；前者跳过桌面 Steam 初始化，后者重定向当前 launch profile 的存档/设置路径。两组 patch 分别捕获异常，避免后续诊断或 UI patch 在特定 ROM 上失败时导致原版 `steam_api64` 路径重新执行。PC / Steam Cloud 带来的历史记录仍保留原始 `PlatformType.Steam` 元数据；早期本地化保护安装后，`RunHistoryPatches` 只把历史详情 `DisplayRun`、玩家切换 `SelectPlayer` 和玩家图标 `LoadRun` 中的身份查询替换为安全 wrapper：桌面 Steamworks 未初始化或原生库不可用时，本地 ID 回落到 Android/null-platform ID（多人未命中时沿用原版“选择第一个玩家”逻辑），名称回落到 null-platform 已缓存名称或稳定 ID 文本。该补丁不改写历史文件，也不改变 Steam transport、邀请或大厅协议。
3. BaseLib/RitsuLib/ModelDb/UnlockState 兼容。
   - 普通 MOD 的 DLL/PCK 文件名与清单只有大小写差异时，优先精确匹配，否则只尝试同目录唯一匹配，不改包内原件。遇同名歧义、符号链接或越界路径时请修正安装内容。`sts2.log` 中的 `[ModLoad]` 分开列出注册、文件和初始化结果。文件载入或入口返回成功不代表所有功能都可用，还需看 MOD 自己的报错。
   - `BaseLibCompatPatches` 只保留对 `BaseLib.Utils.Patching.AsyncMethodCall.Create` 的异步状态机 hook 屏蔽，不再拦截 `BaseLib.Patches.Saves.ExtendedSavePatches.Patch(Harmony)`。BaseLib 在自己的初始化阶段为卡牌、遗物、药水、奖励、玩家与整局存档注册 JSON 扩展字段，保留原有数据格式与恢复流程；注册不能延迟到首次序列化元数据缓存之后。依赖 `CardModifier` 的永久卡牌修改因此可以写入存档；已经丢失的字段不会自动重建，应从仍含记录的备份恢复。这不表示 BaseLib 异步 hooks 已恢复，也不表示所有 MOD 已完成 Android 验证。真实 BaseLib 的跨进程磁盘回归见[离线验证流程](../modding/offline-mod-validation.md#33-baselib-扩展存档原生回归)。legacy worktree 注入同步包含 `BaseLibCompatPatches.cs`，避免诊断包恢复旧屏蔽。
   - 关键时序不变式：MOD 如 YuWanCard/BaseLib 用 `ModelDb.GetEntry` 的 Harmony postfix 给自定义内容 ID 加命名空间前缀（如 `ENCOUNTER.YUWANCARD-KILLER_ELITE`），并按 type **永久缓存**第一次 `GetEntry` 结果。PC 上每个 MOD 的 `PatchAll` 在 `ModManager.Initialize`（`ExecuteVeryEarly`）期间运行，严格早于 `ModelDb.Init`（`ExecuteEssential`），因此 ID 计算时前缀 patch 早已就位。兼容层必须**在 MOD patch 全部应用前，绝不对任何 MOD 模型类型调用 `ModelDb.GetId`/`GetEntry`**，否则会污染前缀缓存并把模型注册到错误 key。
   - `ModelDbInitPatch` 把 `ModelDb.Init` 替换为干净的 two-phase，并分两层处理占位：
     - **早期原版 shadow 占位**：`ModLoaderPatches` 在加载任何 MOD 之前枚举 `AbstractModelSubtypes.All`（仅原版），只把未初始化对象放入 shadow registry，不写入原版 `ModelDb._contentById`。早期 `Get<T>()`、`Get(Type)`、`GetById<T>` / `GetByIdOrNull<T>` 及各类别 getter 均通过 canonical 字典的按键读取访问同一 shadow 对象；已有 canonical 内容优先，缺失 ID、null key、错误类别转换仍由原版处理。不能逐个 patch 闭合泛型方法：引用类型共享 native 方法体，会把 `GetId<T>()` 和类型转换固化成错误的 T。两个字典 prefix 只接受 canonical 实例，不暴露其他字典的 shadow；phase 1 原子发布同一对象后移除这两个 prefix，不给稳态游戏字典增加 wrapper。
     - **MOD initializer shield**：每个普通 MOD 的 `TryLoadMod` 调用期间，`ModelDb.Contains(Type)` 会对“非原版程序集类型，但当前 id 只命中早期原版 shadow 占位”的情况短暂返回 `false`，还原 PC 上 MOD 初始化时 `ModelDb` 尚未被原版模型填充的行为。该 shield 不隐藏原版类型、不隐藏同一 type 的真实重复，也不会在 phase 1/phase 2 后生效。
     - **phase 1**：`ExecuteEssential` 中、调用 `ModelDb.Init()` **之前**，先把 shadow 占位发布到 canonical ModelDb，再按最终 `ModelDb.GetId(Type)`（MOD GetEntry 前缀此时已生效）补齐全部模型（含 MOD 自定义类型）的占位。这样在 MOD 的 `ModelDb.Init` prefix（在 `Priority.Last` phase 2 之前运行）提前触发 MOD 间静态构造（如 `RELIC.LONG_SNAKE_NECKLACE`）时不会缺失。
     - **phase 2**：`InitPrefix`（`Priority.Last`）在占位之上原地运行真实静态/实例构造器，跳过原版 one-pass body。部分 MOD 的 `ModelDb.Init` prefix 会自己返回 `false` 并让 Harmony 跳过后续 prefix，因此兼容层同时安装 `Priority.First` postfix 与 `ExecuteEssential` 后置兜底，确保构造 phase 一定执行。
   - 真正的模型构造仍保留在 `OneTimeInitialization.ExecuteEssential -> ModelDb.Init`；用户 MOD 的 `ModelDb.Init` prefix/postfix 仍会执行（prefix `Priority.Last`，跑完后返回 false 跳过原版 one-pass body，postfix 照常运行）；构造前后清理早期读取产生的派生缓存。`port-mod/tools/test-modeldb-shadow-placeholder.sh` 使用本机原版程序集验证 MOD 窗口内 canonical 数量不变、跨类别/基类的全部按键查询、对象身份、canonical 优先级、其他字典隔离及原版异常语义；phase 1 才发布。
   - 自定义模型 ID 完全交给原版 `ModelDb.Init` + MOD 的 `GetEntry` patch 自然产生，不再人为迁移 key 或做动态兜底。
   - `EarlyLocalizationFallbackPatches` 是同一类 Android/Mono eager cctor 问题的本地化侧保护：例如 MinionLib patch `NPotionHolder.UsePotion()` 时，Harmony wrapper 生成可能提前跑 `NPotionHolder..cctor -> HoverTip..ctor -> LocString.GetFormattedText()`；此时 `LocManager.Initialize()` 还在后续 `ExecuteEssential` 中，直接抛异常会让 `NPotionHolder` 在整个进程内永久失败。该补丁只覆盖 `LocManager` 完成前的格式化失败，不改变 `LocManager.Initialize` 的生命周期点。若 UI 类型静态字段直接链式读取 `LocManager.Instance.GetTable().GetRawText()`，则由 `DeferredModPatchQueue` 延后用户 MOD 对该 UI 类型的 Harmony patch，避免 `.cctor` 在 very-early 阶段执行。
   - `DeferredModPatchQueue` 拦截 direct `PatchProcessor.Patch()` 和 `Harmony.PatchAll()` 的逐目标 job；除 UI/Godot 与带静态初始化器的模型外，`AssetSets` 等类型的静态初始化若经辅助方法、静态字段、构造器或迭代器读取 `ModelDb` 内容或调用 `ModHelper.ConcatModelsFromMods`，也延迟到模型/network 初始化后。`GetId` / 类型发现 / 注册本身仍立即执行，不能提前消费池，再用放宽 `AddModelToPool` 的方式掩盖冻结错误。目标工厂读取模型内容时在工厂执行前整体排队；原 processor/job 保留 owner、排序、PatchAll 元数据和 prepare/cleanup。合成回归覆盖 eager cctor、前后两次池注册、真实消费后拒绝迟到注册、失败隔离和重复 flush；真实 Loadout 三个关键工厂的既有 smoke 覆盖 1205 个目标。
   - `UnlockStateCompatPatches` 会在 `ModelDb` 初始化完成前让 `ModelDb.AllEncounters` 返回空列表，避免 Android/Mono 因 Harmony patch getter 提前运行 `UnlockState..cctor` 时枚举到尚未构造/注册完成的 MOD encounter；初始化完成后会修复可能提前创建的 static readonly `UnlockState.all`，恢复正常“全部 encounter 已见过”的语义。
4. Release info、settings、display、font/UI scale；其中 `AppPaths` 从 Mono publish 目录或 Android 进程包名推导 `<files>` 后读取 `launcher/selected_instance.json`。`AndroidFontCoveragePatches` 不再把 Godot 的 Android 系统字体枚举当作 CJK 等本地化字形的可靠来源：`NGame._Ready` 时按 `LocManager` 当前语言从原版 `FontManager` 取得 payload 已内置的 Regular/Bold/Italic 字体，为 `ThemeDB.FallbackFont` 和现有常见文本控件构造“原基础字体 + 原版本地化字体”的显式 fallback；后续 `Label`、`RichTextLabel`、常见输入/列表控件与 `Label3D` 只在 `SceneTree.NodeAdded` 单节点路径补齐，原字体已有该语言字形时不覆盖。组合字体按基础字体/本地化字体缓存并保留已有显式 fallback，不把英文/数字整体替换成 CJK 字体，也不向 compat overlay 重复打包 payload 已有字体；某个第三方控件 fallback 失败与字体大小缩放分别捕获，不能中断原来的字号订阅。`DisplaySettingsPatches` 是兼容层中根窗口 `ContentScaleMode` / `ContentScaleAspect` / `ContentScaleSize` 的唯一协调者，逻辑 owner 优先级为 `PortraitCompat > FixedAspect > UiScaleAuto`，根 Window 始终为 `CanvasItems`。显式 `android_screen_rotation_mode=portrait` 时使用 `Expand` 与 1080 宽、跟随 native 竖屏比例的逻辑画布；固定横屏比例和 UI scale 不覆盖该画布，但原保存值保留，离开竖屏后恢复原 owner。Auto 比例使用 `UiScalePatches` 提供的 UI scale target，固定比例使用对应 fixed target；owner 会在调用任何 Godot Window setter 前发布。所有 setter 均 compare-before-set，同时使用重入保护和 single-flight deferred 队列；`UiScalePatches` 不再直接写 `ContentScale*`，`NGlobalUi.OnWindowChange` / `NMainMenu.OnWindowChange` 只抑制原争写并请求一次延迟重算。`NGame._Notification` 只在 `NotificationApplicationResumed` 时失效 settings cache 并合并一次 deferred runtime apply，窗口焦点通知不再重建 viewport。每个 resume generation 在 canonical apply 后会 deferred 校验一次 Mode/Aspect/Size/Factor；若目标被覆盖，最多 compare-before-set 修复一次并再做只读终检，仍不一致只输出 warning，不进入循环重试。target revision 会让校验跳过期间发生的合法新设置，避免旧 resume 目标覆盖用户刚修改的显示配置。

   `fullscreen_render_size` 不参与上述 owner 或 scene Window 的逻辑 ContentScale；游戏内修改设置后，compat 会在同一次 runtime apply 中立即切换根 renderer render target。顺序固定为先完成高层 `ContentScale*` setter，再调用 `RenderingServer.ViewportSetRenderDirectToScreen(rootRid, false)`、`ViewportSetSize(rootRid, target)` 和 `ViewportSetGlobalCanvasTransform(rootRid, scaledTransform)`。这只改变 RenderingServer 侧 RT 尺寸与 canvas 输出比例，scene `Window` 的 Size/ContentScale/输入逆变换保持原样，Android `Surface` 也不改变；不得调用 `SurfaceHolder.setFixedSize()` 或 `ViewportAttachToScreen()`。请求 `0x0` 时恢复当前 native attachment 的 RT 尺寸和高层 ContentScale 计算出的原始 global canvas transform。非零预设按当前 native attachment 比例采用 Expand 覆盖语义：以请求矩形为最低覆盖范围并保持 native 宽高比，例如 `2400x1080` 的超宽 attachment 选择 `1280x720` 后实际 target 为 `1600x720`。自定义目标长边上限为 `max(4096, native 长边)`，避免高分辨率设备恢复原生时被反向截断。根 Window `SizeChanged`、application resume 和一致性 repair 都会在逻辑 setter 之后重投这三个 RenderingServer 状态，防止窗口变化或高层 ContentScale 写入把动态目标复位。`global_scale` 始终独立作为 `ContentScaleFactor` 生效，`ui_font_scale_percent` 也独立；`user://ui_scale.cfg` 的原版 UI scale 在 FixedAspect/PortraitCompat 期间保留选择但不控制 Size，回到 Auto 横屏后自动恢复。显示设置还会读取 `android_screen_rotation_mode`：`auto` 映射 Godot `SensorLandscape`，`user_landscape` 由 Java `GodotApp` 的 `SCREEN_ORIENTATION_USER_LANDSCAPE` 托管，兼容层不再调用 Godot `ScreenSetOrientation()` 覆盖，`landscape` 映射普通横屏，`reverse_landscape` 映射 180° 横屏，`portrait` 映射 Godot `Portrait` 与 Java `SCREEN_ORIENTATION_PORTRAIT`；旧 `android_flip_screen_180` 只作为兼容 fallback 和同步字段保留。Java `GodotApp` manifest 默认 `sensorLandscape`，并在 `onCreate`、`onResume` 与 Godot 主循环开始后按同一字段调用 Android `setRequestedOrientation()`，避免 Activity 层固定横屏导致自动 180° 旋转或显式竖屏无效。

   自动分辨率有一个可选战斗缩放开关：`android_combat_render_scale_enabled`（默认关闭）与 `android_combat_render_scale_percent`（默认 `80`，范围 `50`–`100`），位于「设置 → 系统」。仅在开启且处于真实横屏战斗、同时 `fullscreen_render_size=0x0` 时，将内部渲染目标按所选比例等比缩放；退出战斗、离房或放弃本局后恢复原生分辨率。切换不改输入、动画、Surface 或分辨率偏好；关闭开关、竖屏或手选分辨率仍遵循上述规则。

   「设置 → 画面 → 功耗优化」由配套完整兼容包在启动时读取 `android_power_saving_mode`。新配置和缺少该字段的旧配置默认开启，已保存的开关状态不变。同一开关控制 CPU 和图形功耗优化，关闭并重启游戏后两者都停用。开启时减少环境粒子、重复雾层和部分光点，部分环境粒子以较低频率模拟并插值显示；简化部分冲击波、色差和径向模糊。配套自编引擎还可在上传前减小部分房间、事件和特效贴图，画面可能变软。此开关不会启用战斗降分辨率、修改帧率上限、刷新率或改变动画速度。实际功耗须在同一设备、相同帧率和亮度下对照。

   「功耗优化」按着色器实际内容识别不同游戏版本中共用的效果，不要求同时开启「着色器兼容」。冲击波、色差和径向模糊使用局部光效代替背景扭曲，灾厄保留渐暗与脉冲色，主菜单只在背景模糊生效时读屏。水面、流沙、油膜、篝火、形态、攻击粒子、异常卡牌、消耗和移除动画也有轻量版本。画面会有差异，尤其是折射、重影和噪声细节。未识别的内容不选用省电着色器；先古卡遮罩、卡面模糊和水晶球揭示规则不变。关闭「功耗优化」并重启后，按原有着色器兼容设置绘制。

   在支持的版本中，静止的彩色文字、手牌高亮、地图路径和角色部件可减少重复计算；动态文字、出牌和攻击仍按原节奏更新。加载资源、解码音效和空闲音频输出也会减少重复工作。如果允许后台播放，不会因这个开关暂停音乐。依赖原版内容的优化在启用 MOD 时会自动跳过。

   「功耗优化」还会根据效果用途降低粒子密度，减少瀑布水滴、流沙、烟雾、角色喷射、打击和卡牌火星等同时出现的数量。部分事件和场景里的漂浮光点改用简化轨迹；连续背景可降低模拟频率并插值，游戏帧率、角色动画速度和原有提示信号不变。等待完成信号、奖励数量和治疗量等不按装饰粒子处理。

   对原版和 MOD 的 Spine 角色，「功耗优化」还会降低部分大图集的清晰度、减少附属装饰效果。配套 OpenGL ES 引擎按绘制顺序合并相邻且兼容的部件，跳过确认完全透明的附件；自定义着色器等不符合条件时仍按普通网格绘制。不会将角色的动画采样改成低帧率，也不改原始游戏文件。若某个角色出现贴图边缘串色或发光异常，可关闭该开关并重新启动游戏对照。

   死灵契约师与奥斯提的火焰在开启功耗优化时也保留轮廓变化，无需切换运行时。此显示修复来自完整兼容包；动画切换时原生崩溃的修复来自双运行时 APK，单独更新兼容包不会更新 Spine 扩展。

   配套引擎会复用未变化的角色网格属性、索引和界面绘制数据，跳过部分透明边缘与普通卡面不必要的离屏合成。部分 2D 粒子在绘制时插值，不重复整理未变化的实例。双运行时版还可把合适的加权网格交给 GPU，保留最多三个主要骨骼影响，细节可能略有变化；动态变形、裁剪和特殊材质保留原路径。原版密林战斗会在画面稳定后合成前三层底图，条件允许时还会合入第四层的静态画面（共用同一缓冲，最多额外占用约 20 MiB），雾气仍会移动。暗港的部分水光和遮罩会简化，也适用于灵魂异鱼和乐加维林族母的部分背景。怪物、出牌、前景特效不烘焙进底图。

   配套 OpenGL ES 引擎可以跳过大幅背景的透明外沿和中间空白，包括 Android 优化本体中的部分压缩图。它还会简化普通图片的绘制，跳过选角后已经完全透明的原版角色转场。房间的淡入淡出照常播放。原生分辨率下可直接复制画面到窗口；标准血条和变暗的普通卡面减少离屏绘制，仍保留血量变化、圆角与淡出效果。部分没有实际改色的界面图片直接按普通图片绘制。双运行时版跳过空角色插槽的重复绘制，并复用普通角色部件的绘制命令；换肤、变色、变形和可见范围仍随动画更新。脚本或 MOD 绘制监听继续使用常规重绘。停手思考时不会降低限帧或暂停动画。

   开启「功耗优化」后，配套 OpenGL ES 引擎会跳过已消失的手牌高亮和完全透明的普通粒子，缩小可见光圈的绘制范围，普通选角头像减少一次离屏合成；高亮闪动、角色解锁效果仍按原节奏播放。Vulkan 可减少透明画布组的重复清屏。在识别出的无 MOD 场景中，地图笔迹不变时复用上次画面，隐藏的联机卡牌预览暂停绘制；显示后恢复实时更新。

   「功耗优化」在部分无 MOD 场景中分开处理不同画层。OpenGL ES 下，暗港普通战斗的水面、雾和远景可按实际宽高的 75% 绘制，画面稳定时以约 24 Hz 更新；灯光、角色、手牌和文字仍按游戏帧率绘制。部分大面积沙云可按一半宽高绘制，边缘会变软。卡牌列表中静止的普通卡图和卡框可以复用，费用、说明、光圈和交互仍实时更新。单人战斗已经暂停时，地图或菜单下面的战场可能保持静止，关闭后恢复。以上都不会自动启用「降低战斗渲染分辨率」。

   配套引擎根据网格复杂度和相邻绘制选择 Spine 蒙皮方式，缩小附件与部分粒子的透明角，跳过被不透明前景完全遮住的区域。部分小尺寸卡图改用缩略采样。符合条件的原生分辨率 OpenGL ES 画面直接绘入窗口；请求根视口纹理或截图后恢复普通离屏绘制。若首次截图时上一帧已交给系统，截图取当前二维画面，不保证对应上一帧交接瞬间。

   自编引擎只将可能需要字体处理的进树节点送给字体订阅，普通 `NodeAdded` 不变。富文本自动调整字号及自定义颜色、动画效果沿用原版更新逻辑。

5. 移动端 layout/input、事件/商店/奖励/战斗背景等 UI 修正。
   - 横屏将“游戏缩放”调到 100% 以下时，主菜单、角色选择（含换角）和先古事件的背景按实际可见区域等比铺满，边缘可能少量裁切。按钮、文字和事件选项仍按所选缩放显示；固定画面比例在游戏画布外保留的黑边不变。牌组、选牌、卡牌图鉴的返回按钮与“查看升级”使用同一底边基准，单卡详情在缩放后翻页仍以当前画布中心为准。需要包含此修正的完整兼容包，通用离线启动层不处理界面布局。
   - 更新后的完整兼容包在先古事件背景载入后再次检查覆盖范围。平板以 80% 游戏缩放首次进入涅奥事件时，无需先调回 100% 再切换。若仍有缺口，请提供缩放比例、当前兼容包版本、是否启用界面 MOD 和完整截图。
   - `MerchantLayoutPatches` 保持商店商品面板相对居中锚点的位置：以原版 1080 高度下的打开位置为基准，动画只插值锚点偏移，并用商店当前 Control 高度换算局部 Y。游戏缩放 `global_scale`、UI Scale、两者组合以及动画进行中的缩放变化因此使用同一位置规则，先缩放再打开、打开后缩放和关闭重开不再产生额外的底排越界。不要读取 `ContentScaleSize.Y` 当作实际可用高度，它不包含 `ContentScaleFactor`；也不要把打开动画改回固定绝对 `position:y`。商品尺寸、原版动画曲线和购买逻辑保持不变；极端放大本身仍受屏幕可用空间限制。
   - v0.113+ 商店打开动画使用原版可取消的 tween 等待，关闭/重开保留原版收尾。触屏二次确认仅在商店打开、可操作且仍在树中时提交。原版购买任务（含多人投票）完成前禁止同一商店重复购买，切换输入方式或关闭再打开不会解除该限制。未在购买中的实体键鼠继续走原版路径。回归：`MobileHotPath.Tests` 的 `MerchantV113=true` 与旧版形状。
6. Android UI safety、游戏内设置入口、shader overlay、transition material 防黑屏、Android back/touch/controller、奖励/商人二次确认、移动端 tooltip 显示策略、tap preview、hand layout，以及超过四人的房间 UI 扩容。`ExtendedMultiplayerRoomPatches` 不改宝箱生成、投票、奖励归属、休息点选项或联机序列化：只有真实玩家数超过四人时，才在原版 `NTreasureRoomRelicCollection.InitializeRelics()` 前按同步器的遗物数量实例化缺少的 `treasure_relic_holder`，随后用稳定网格重排；默认焦点对候选遗物少于玩家数的情况取安全可见槽位，第五只及后续奖励/剪刀石头布手势按玩家数分散到屏幕边缘。休息点则在原版 `_Ready()` 按玩家索引前创建有序角色容器，避免第五名玩家访问四元素列表越界。四人及以下保持原版布局。`mobile_tooltip_mode` 默认 `immediate`，保持 PC 端悬停即显示；在附加设置“设置 → 操作 → Tooltip 显示”切到 `long_press` 后，`MobileTooltipPatches` 会在 `NHoverTipSet.CreateAndShow*` 前建立当前 owner 的长按计时，允许原版创建并完成对齐后立即隐藏 tooltip，并通过 tooltip owner 的 `GuiInput` / `MouseExited` 与 `NGame._Input` 共同跟踪触摸，只在同一触点按住约 1 秒且未明显拖动时临时显示，松手或移动过大后再次隐藏（不因单纯 `MouseExited` 取消，以免 hover 动画导致控件在静止手指下移动）。若原版在长按过程中频繁 `Clear()`/重建 hover tips，兼容层会保留当前 owner/计时状态，避免计时被每帧重置；游戏内设置页切换该选项时会刷新 `AndroidSettingsBridge` 缓存并立即移除或显示已有普通 hover tooltip，`hidden` / `long_press` 模式会阻止后续普通 hover tooltip 创建，但不拦截 inspect card/relic/potion 等显式详情页面自己的说明区域。
- `MobileTapPreviewPatches` 的非指向牌点击出牌（点击出牌区，或把重点击动作设为“出牌”）若被 `CardModel.TryManualPlay()` 拒绝，会放下卡片、清除选中/拖动状态，并抑制残留 hover 到手指移出，不能失败后重新 pin 导致卡手。失败原因通过当前 payload 的 `UnplayableReasonExtensions.GetPlayerDialogueLine()` 解析，沿用拖动路径的本地化优先级与角色 `NThoughtBubbleVfx` 一秒提示；原版不提供文案的原因不另造通用提示。正常点击出牌、拖动和指向牌路径不变。回归：`MobileHotPath.Tests` 的能量不足、不可打出、残留 hover/release/drag 与补足能量后显式重选出牌；同时运行默认、`LegacyIntent=true` 和 `MerchantV113=true` 形状。
- `MobileReactionButtonPatches`：原版 PC payload 已包含反应轮盘、表情资源和 `NReactionContainer` 网络同步，但游戏场景没有移动端入口。兼容层在 `NGame._Ready` 后注入一个与参考实现同尺寸的右下角触摸按钮；Android 判定采用 `OS.HasFeature("mobile") || OS.GetName()=="Android"`，并在 `NReactionContainer.InitializeNetworking()` / `DeinitializeNetworking()` 后立即刷新，不依赖 managed `_Process` 是否及时调度。`show_mobile_emoji_button=true` 且处于多人同步、可见多人大厅远程玩家容器，或角色选择/奖励/战斗等待面板时显示；低频轮询负责设置热变更和同一 scene 内等待面板切换。状态变化会输出 `os/mobile_feature/setting/network_ready/reaction_available/scene/position/size`。按住按钮打开原版轮盘，拖动按原版八方向分区和 8px deadzone 更新 wedge；松手发送前必须把按钮的 viewport 中心通过 `NReactionContainer.GetGlobalTransformWithCanvas()` 的逆变换还原成该容器的 control-space 位置，再显式调用原版 `NReactionContainer.DoLocalReaction`，让本地 `NReaction` 动画位置与 `ReactionSynchronizer` 的网络归一化输入保持一致，不重建 `ReactionMessage` 或 Android 固定消息表。按钮中心通过 `GetGlobalTransformWithCanvas()` 转为与触摸事件一致的 viewport 坐标；轮盘再通过父 CanvasItem 的逆变换计算位置修正，不得混用 viewport 触点和 canvas `GlobalPosition`。原版 wedge 在 `_Ready()` 缓存的 `_defaultPosition` 可能早于响应式 ContentScale/父 Control 尺寸稳定，后续 `OnSelected()` / `OnDeselected()` 若继续使用旧值，会让每个经过的 wedge 落到右下方旧基准，转一圈后看似整轮漂移；兼容按钮首次显示时必须捕获八个 anchored wedge 的当前中性位置、父轮盘尺寸与 anchor，按后续轮盘尺寸重算中性位置并同步 `_defaultPosition`，显示/隐藏时终止旧 tween 并立即复位。原版 25px 径向选中强调保留。wheel show 日志输出 `alignment_error`、`wedge_reset_max` 和 payload 默认位置最大差值；dispatch 日志输出 texture、viewport/control position 与 network ready。按钮关闭、失焦、离开多人大厅或离开等待状态时会取消未完成选择并隐藏轮盘。
  显示轮询每 250ms 只检查少量已索引候选，不再递归遍历整个场景。`MobileReactionSurfaceTracker` 初次启用时扫描一次已进树的已知大厅/等待控件，之后只跟踪候选的进树与退出。自编引擎只转发候选名称，模板使用 `SceneTree.NodeAdded`；候选按对象自身的 `TreeExited` 移除，避免转发所有战斗节点的退出事件。节点隐藏祖先、当前 scene 切换、动态 overlay、移除和重入均参与有效性判断。关闭表情开关或按钮退出树时退订并清空索引，重新启用/进树时重建；网络同步已经就绪时直接使用原版 multiplayer 状态。

  稳态热路径维护约束：`MobileTooltipPatches` 在默认 `immediate` 模式下先返回，不建立逐帧追踪；需要接管时复用同一 owner/tip 的弱引用，详情界面分类按 owner 生命周期缓存，`TreeExiting` 后失效，以覆盖重新挂树。长按达到阈值或 tooltip 被重建时才执行完整显示切换，稳定显示时不反复扫描其他 tooltip，也不重复写相同的 `Visible`；原版 tooltip 跟随位置的 `_Process` 仍保留。长按期间 `Clear()`/重建必须延续同一按压计时，松手/明显拖动和详情页豁免不变。

  触摸释放专用入口先过滤事件类型，再读平台/设置；`TouchInputPatches` 按实际运行时类型缓存反射成员，保留 MOD 子类型的查找边界。手柄扳机只在进树时校正输入死区，由游戏按当前绑定处理，不再遍历私有按键表补发热键。表情按钮只在有效按压期间把输入路由绑定到该按钮与当前 `NGame`，取消、松手、隐藏或退出树时解除；空闲输入不再按名称查找按钮，旧按钮退出不得清除新按钮的路由。

  `IntentAnimationPatches` 使用 Harmony 字段注入读取当前动画名、Sprite 和浮动参数，不逐帧查找字段。已有原版 `_animationFrames: List<Texture2D>` 的 payload 直接复用该列表；旧 API 则按当前意图实例惰性缓存已播放纹理帧，换动画/退出树后解除引用。保持兼容层现有 24 FPS 动画和浮动 tween，不扩大预加载范围；`UpdateIntent()` 以外的战斗状态更新也必须立即反映到播放动画。legacy staging 同时注入 `IntentAnimationPatches.cs`、`TouchInputPatches.cs` 和 `AndroidInputCompatPatches.cs`。

  合成回归使用实际打包的 Harmony、不包含商业游戏实现：在仓库根加载 `.env` 后运行 `"$DOTNET_BIN" run --project port-mod/tests/MobileHotPath.Tests -c Release -p:HarmonyReferenceDir="$PWD/android/assets/dotnet_bcl"`，再追加 `-p:LegacyIntent=true` 验证没有原版动画帧列表的旧 API。覆盖模式切换、长按重建、拖动/松手、详情父节点迁移、稳定帧分配预算、意图动态变化和释放事件语义；本机合成分配结果不能直接解释为 Android FPS 提升。
  自动切换状态机单独运行 `"$DOTNET_BIN" run --project port-mod/tests/MobileInputPolicy.Tests -c Release`，覆盖触摸与仿真鼠标共同收尾、多按钮、多指、竞争流残余释放、移动阈值和生命周期复位；上述 `MobileHotPath.Tests` 同时覆盖实际五组 consumer 的键鼠/桌面 bypass、触屏保留和切换后迟到确认不得提交。Java runnable/host 的顺序与 epoch 回归见[构建文档 §4.3](../build/building-and-packaging.md#43-godot-android-输入事件池与有序来源修复)。这些合成回归不是蓝牙/USB 键鼠真机认证。

  Shader 兼容不再 patch `Node.AddChild` / `AddChildSafely` 并重复扫描整棵新增子树。`NGame._Ready` 后仅在开关启用时订阅 `SceneTree.NodeAdded`，收集实际新增的 CanvasItem，同一批节点在父子 `_Ready` 全部完成后的 idle 回调统一检查，避免漏掉父节点 `_Ready` 对子材质的赋值。被移除/释放的节点跳过；初次安装与手动启用时才遍历已有树，使用索引而不是 `GetChildren()` 数组。关闭时退订，默认关闭路径不会增加逐节点设置查询；重新启用会补齐已有节点。替代 Shader 按有限路径表复用，每个节点仍获得独立材质副本，不修改原始共享材质，卡面 `canvas_group_mask_blur.gdshader` 仍不替换。关闭开关不会把已替换材质恢复原版，需要重启才能完全撤销。

7. intent animation、quick restart、lifecycle/performance。`QuickRestartPatches` 在 pause menu 提供 Android 内置“重打/Retry”按钮：快速重开会先等待当前 run save 任务，再读取 autosave；淡出后清理旧 run，并执行原版保存恢复入口（`RunManager.SetUpSavedSinglePlayer()`，`v0.107.0` 为 `SetUpSavedSingleplayer()`；返回 `Task` 的版本会等待完成）以完整初始化 `NetService` / `MapSelectionSynchronizer` 等同步器后才调用 `NGame.LoadRun()`，避免资源预加载关闭或 IO 较慢时新 `RunState` 提前进入地图初始化、触发 `MapSelectionSynchronizer.GetVote()` 越界；若淡出后任一步失败，会先尝试 `FadeIn()` 解除黑屏遮罩，再显示错误弹窗。`AndroidAssetCacheLifecyclePatches` 只修正 Android 资源释放生命周期：原版私有 `AssetCache.RemoveAndGetResource()` 仍照常从 cache 索引移除条目，原版 asset-set 选择、missed-set 清理和兼容层 protected-path 过滤均不变，但它的返回值会被置空，从而阻止 `UnloadAssets()` / `UnloadMissedCacheAssets()` 显式 `Dispose()` 仍可能被节点、对象池或异步任务持有的 Godot `Resource`。`LifecycleAndPerformancePatches` 在底层优化模式保留通用资源、主菜单和图鉴模板，但不额外固定选角背景、时间线等整套子菜单资源；关闭预加载只在内层 `LoadAssets` 阻止加载并返回已完成的空 session，外层 `LoadAssetSets` 仍执行原版 cache/missed-set 淘汰，不再因开关跳过整段维护：它在 `NMainMenu._Ready` 后启动安全 deferred preload，并在需要细分或额外 warmup 时接管原版 `LoadCommonAndMainMenuAssets()`：
   <a id="performance-preloading"></a>
   **设置 → 系统 → 使用底层优化**（`android_low_level_optimization_enabled`）。新装和旧配置中缺少该键时均默认开启，不继承旧预加载的开关值。模式及四个细项下次启动游戏生效，跟随当前存档设置目录。右侧箭头打开细项，默认全开；恢复默认只重置这四项。

   - `android_optimization_gles_enabled`：自编 OpenGL ES 引擎在进度画面只扫描本体场景（不含调试）、材质和着色器目录，不遍历 MOD 目录。匹配磁盘缓存时跳过启动扫描；单人选角、换幕、进房依实际加载的资源增量准备本体与 MOD 的 2D 程序。不用于 Vulkan。
   - `android_optimization_vfx_enabled`：仅额外固定常用战斗特效，其余按角色、房间和原版资源集合加载与淘汰。漏载学习不会重新固定整套特效或怪物场景。单人进入战斗的黑屏期间还会用隔离副本采样攻击、受击、死亡姿势，用原生绘制替身准备命中、球体和粒子材质。不播放真实技能或音效，不修改场上角色。低内存设备可单独关闭，仍可保留漏载学习。
     使用新版完整兼容包时，Vulkan 会在启动加载页分帧准备常用命中和格挡粒子，减少首次攻击时的停顿。首次启动可能变长；不依赖功耗优化或 OpenGL ES 着色器缓存。
   - `android_optimization_combat_code_enabled`：CoreCLR 和配套 Mono 在加载时筛选本体战斗代码，主菜单就绪后低优先级后台编译。单人进局后按角色、卡池、章节与房间，在独立配额内准备已加载 MOD 的相关模型，不全扫 MOD DLL，不执行游戏方法或静态初始化。首次快速进局时仍可能遇到未完成的编译。
   - `android_optimization_learning_enabled`：沿用下述实战漏载学习、上限和失效规则。

   **普通 MOD**：本地 full 兼容包也接受中文路径。当前角色、牌组、遗物、药水、能力和球的声明资源按局保留；敌人视觉、遭遇和已生成背景只参与本房准备。两种模式的漏载学习均只接受通用本体白名单，旧快照中的 MOD 目录条目不再恢复。标准 Spine 使用离体姿势，帧动画使用当前动画的静态首帧；不会为预览实例化 MOD 场景。没有安全声明或时间不足时，资源仍由游戏按需加载。

   文字布局、卡牌显示与原生 Spine 可见性优化按补丁冲突分别退避。开启普通 MOD 时不复用出牌条件查询结果，不放宽手牌批处理、充能球和战斗特效对象池的限制。

   更新后的自编 Android 引擎会复用短文本的字形排版结果和系统字体候选，不改变面板刷新间隔和交互。不同资源包复用了同一 UID 时，显式依赖指向另一个包且文件自身声明了该 UID 才优先使用该路径；按 UID 单独加载和正常的同路径替换不变。配套 full 包启动时只对明确来自外部包的输入免做 GLES 私扫，实际绘制仍按需加载。首次战斗可在原有预算内提前编译已安装的战斗回调，不提前运行 MOD 逻辑。

   已核对版本在抽牌、出牌和状态变化时减少手牌列表、参战成员和效果查询的临时分配。每次仍按当前顺序重新判断谁在场、哪些牌可见和能否出牌。MOD 包装监听器返回值时不会绕过包装，直接改写相关迭代器时则沿用原逻辑。

   **RitsuLib 战斗卡顿**：启动器 v0.1.16 随包提供的 v0.8.2 没有对 RitsuLib 0.6.27 启用此优化。在「版本 → 兼容包 → 在线更新」刷新并安装 [v0.8.3](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.3) 或更新版本，保持「使用底层优化」开启，重新启动游戏即可。无需重装 APK、降级前置库或修改存档。「功耗优化」不控制此修复。

   从 v0.8.3 起，兼容包识别实际的重复扫描，不再限制 RitsuLib 版本号。静态程序集加载不完整、RitsuLib 必须遍历全部效果时，抽牌和出牌不再为同一次判断反复扫描动态程序集。恢复正常后仍由 RitsuLib 决定能否筛选。

   **单人转场**：在已适配的本体上，黑屏期间补充当前角色、牌组、充能球、能力图标、提示与结算资源；后续房间增量补齐。已加载的局内共享项保留到下一局或回菜单；本房间的怪物、召唤物及专属效果随原版资源集合淘汰。当前牌组和遭遇的待编译代码优先于整个卡池和章节，不等待后台队列清空。联机不加这段等待，不为预热生成怪物、执行出牌或改变存档。

   额外时间预算为进局 350 ms、首战 320 ms、后续普通战斗 120 ms、精英或首领 240 ms、其他房间 60 ms。每 8 项或约 2 ms 让帧，不为用完预算而空等。超时的可选项留给原版按需加载；单次同步读取、驱动调用或等待下一帧可能超过预算。结算界面显示后用 Godot 分帧准备主菜单场景及依赖；立即退出仍走原版返回路径，不跳过卸载、图集初始化和存档等待。

   新模式保留 Common、菜单、Run、Act、Room 的资源加载和缓存保护。旧预加载入口和细项置灰，游戏内不提供旧预加载热切换，不会叠加预演、命中声音、动画等旧预热。关闭新模式后再按**原先保存的选择**运行以下旧选项：

   - `preload_enabled`：旧预加载总开关，默认 `true`。
   - `preload_render_warmup_enabled`：独立的实验性原生渲染替身预热，默认 `false`，只依赖上述总开关；不要求任何旧细分预热开启，改动在下次游戏启动生效。需要更新后的 full compat，offline bootstrap 不提供此功能。
   - `preload_startup_common_enabled`：主菜单后加载 `AssetSets.CommonAssets`，默认 `true`。
   - `preload_startup_main_menu_enabled`：主菜单后加载 `AssetSets.MainMenuSet`，默认 `true`。
   - `preload_runtime_enabled`：保留 run/act/room 资源预加载，默认 `true`。
   - `preload_menu_hotspots_enabled`：额外实例化单人/多人常用子菜单，默认 `false`。
   - `preload_vfx_mode`：`off` / `hot` / `full`，默认 `off`；`hot` 仅实例化高频战斗 VFX，`full` 递归 `res://scenes/vfx/**/*.tscn`。
   - `preload_vfx_tree_warmup_enabled`：实际播放 VFX 预热，默认 `false`；开启后把 VFX 临时加入场景树跑帧，让粒子、材质和首批动画帧真正执行。
   - `preload_vfx_tree_warmup_scope`：VFX 实际播放范围，默认 `safe`；`safe` 只跑安全名单，包含常见战斗 VFX 与猎人小刀/匕首 VFX；`all` 会逐个尝试让 `res://scenes/vfx/**/*.tscn` 全部进树跑帧，单项失败会记录并跳过，主要用于卸载重装后填充 Godot shader cache 的高内存诊断，不会自动执行卡牌/怪物战斗逻辑。
   - `preload_vfx_tree_warmup_frames`：普通安全名单 VFX 跑帧数，默认 `3`，启动器提供 `1/3/6/12`；小刀/匕首 VFX 会使用更高下限。
   - `preload_vfx_retain_cache_enabled`：保留已预热 VFX 场景缓存，默认 `false`；开启后与缓存保护配合减少战斗中重复首次实例化。
   - `preload_combat_animation_warmup_mode`：战斗动画预热，默认 `off`；当前房间实际出场的角色逐个通过 `ClassDB.Instantiate("SpineSprite")` 构造独立原生预览，复用只读 skeleton data/material，复制当前 skin 的 attachment map 与必要渲染属性，由 Spine 自己创建、持有并释放 skeleton、animation state 和网格子节点。不使用 `Duplicate()`，不复制角色脚本、信号连接、音频或粒子子树，也不逐个移除/释放 Spine 的网格子节点。`safe` 只采样按名称筛选的安全 clip；`all` 采样全部可用 clip，每个角色最多 128 项。预览在临时全屏遮罩后绘制，只在 Godot 主线程调用原生 API；临时 Variant/binding 当场释放，预览退出树时先释放其专属 binding 并阻止后续采样，最终只释放预览根节点。不 Dispose 活体角色或共享资源的借用 binding，不修改活体角色 animation state、不调用 `SetAnimationTrigger()`、不执行状态图条件或游戏事件回调；Spine API 不支持时跳过该角色，不回落到活体预热。代价是 trigger 附带的 VFX/音效不由动画预热覆盖；独立命中特效选项及两个选项的默认值保持不变。
   - `preload_combat_animation_warmup_frames`：每个独立 Spine clip 的采样帧数，默认 `1`，启动器提供 `1/2/3/6`；只处理当前战斗房间，不在启动页实例化全游戏所有怪物。
   - `preload_combat_hit_effect_warmup_enabled`：战斗命中特效预热，默认 `false`；开启后在当前战斗房间遮罩后走真实命中渲染路径，实例化伤害数字、命中火花、斩击/钝击 VFX，并以 0 音量触发当前怪物和常见敌人受击 FMOD 事件来预热 sample data，不会改血量、出牌或战斗历史。
   - `preload_combat_code_enabled`：性能分支默认开启，已保存的选择优先。旧模式下单独控制同一套安全的战斗代码预热，不会同时启用新模式的着色器准备或常用特效缓存。
   - `preload_shader_mode`：`off` / `load_resources`，默认 `off`；仅加载已知 shader 资源，不保证 GPU pipeline 已完成编译。
   - `preload_protect_warm_cache_enabled`：保护已预热缓存，默认 `true`；compat 层会过滤原版 `AssetCache.UnloadAssets()` / `UnloadMissedCacheAssets()` 对 Android warm cache 的卸载，降低房间/战斗资源集切换后重复首次加载的概率。卡牌 banner/frame 与卡面 blur/mask `ShaderMaterial` 额外作为 Android runtime pinned assets 固定保护，即使运行时预加载关闭、这些资源先通过 missed-cache 路径加载，也不能被房间切换 cleanup 释放，否则后续 `NCard.Reload()` 复用材质时会抛 `ObjectDisposedException: Godot.ShaderMaterial`。
   - `preload_gameplay_assets_enabled`：实战资源补全包，默认 `false`；额外收集并加载能力/遗物/药水图标、意图、角色、Act、遭遇/怪物和保留的 VFX 资源，内存占用更高，主要供“尽量全热完”测试使用。
   - `preload_learned_assets_enabled`：学习漏载资源，默认 `true`；实战 miss 写入 `<files>/launcher/preload-learned-assets.json` 的 schema 2 单一快照，最多保留 512 条。快照绑定当前 profile、game/MOD 路径、游戏与兼容程序集 MVID、实际已加载 MOD 的顺序/版本及文件长度/mtime；只有相同上下文才在后续启动加入 warm cache。旧无上下文数组和不匹配快照不复用，而是重新学习；保存使用同目录临时文件原子替换，不累积多份历史清单。切换配置后首次可能重新遇到资源加载，避免把另一版本或 MOD 组合的资源路径提前加载到当前游戏。
   - 隐藏诊断字段 `preload_debug_enabled` 只供 ADB 自动化和本地排查使用；`tree_warmup` / `aggressive` 预加载 profile 会开启安全名单 VFX 进树跑帧、当前房间安全战斗动画预热、战斗命中特效/受击音效预热，用来判断卡顿来自资源未覆盖还是未触发实际渲染/动画/音频预热；`vfx_full_tree` 会启用全 VFX 场景进树探测；`animation_full` 进一步启用当前房间全部 Spine clip 采样并同时启用全 VFX 场景进树探测。摘要日志会分别统计 `resource_only`、`tree_warmed`、`tree_ineligible` 和 `tree_failed`，VFX warmup 完成日志还会输出 `<files>/shader_cache` 的前后文件数/字节数；显式开启 `preload_debug_enabled=true` 后，预加载完成后继续发生的 `AssetCache.LoadAsset` miss 会标记 `postStartupPreload=true` 并按资源类别汇总，也会输出逐资源/逐动画细节。Godot 渲染侧会把已编译 shader 变体持久写入 `<files>/shader_cache/**.cache`，因此首次真实绘制后的 shader 编译收益可跨进程和设备重启保留；兼容层自己的 protected warm cache 只是 `PreloadManager.Cache` 内存保护，不跨进程。
   Android 附加设置页在顶部“系统”分区的系统卡片中显示 `preload_enabled` 总开关、预加载下方的 `android_display_refresh_rate_mode` 三挡单选（默认高刷 / 请求 60Hz / 跟随系统），以及默认关闭、下次启动生效的四档性能面板单选；游戏内 Android 设置也提供同一刷新率选择，写回后通过 Java bridge 立即更新当前游戏 Activity 的请求。预加载右侧箭头打开预加载详细管理 BottomSheet，默认不会自动展开。总开关开/关只写入自身，不改写上述细分项目；BottomSheet 的“恢复默认”只重置细分项目，不修改 `preload_enabled`。预加载详细 BottomSheet 刚打开时内容区上滑会切到全屏展开，展开后滚动内容区不会下拉关闭，只有顶部手柄接受下拉关闭手势。性能分支默认启用代码预热，其他额外 VFX、菜单实例化、shader、全量实战预热仍默认关闭。缓存保护排除仅属于 `MainMenuSet` 的资源，让原版进局时按需淘汰，回菜单再加载；共享、实战、学习与固定运行时保护独立保留。
   缩放事件订阅随场景节点 `TreeExiting` 立即解除、重新进树恢复，重复 Ready 不叠加，避免旧房间、事件布局和主菜单被静态事件长期持有。资源释放仍保留 disposal guard，不新增强制 GC 或提前 Dispose；事件初始化也不新增吞异常或“假成功”兜底。
   `AndroidParticlePreprocessPatches` 只在背景初始化后处理已知瀑布巨人/欧罗巴斯背景中的标准持续环境粒子：preprocess 超过两个寿命周期时缩为一个完整周期加原相位余数，不改 amount/material/lifetime/speed。爆发型、一次性、拖尾、sub-emitter、未知材质和本来不超过两周期的粒子不改；因此欧罗巴斯长寿命星点和爆发型特效并不因这个补丁被截短。这是减少首次背景预模拟负担的有限修正，不代表已确认具体闪退或卡死的根因。合成边界回归：`port-mod/tools/test-resource-safety.sh`。

   独立 Spine 预览的原生回归位于 `port-mod/tests/SpineWarmup.Tests`，使用官方 Godot 4.5.1 .NET、.NET 9 SDK 和另行获取的官方 [Spine 4.2 GDExtension](https://esotericsoftware.com/spine-godot)；原生库受 [Spine Runtimes License](https://esotericsoftware.com/spine-runtimes-license) 约束，仅放在 ignored 路径，不随测试源码提交，不新增 APK 依赖。fixture 的 skeleton/atlas 为手写合成数据，纹理由测试生成，不需要商业游戏资源。Linux 无桌面时安装 Xvfb/Mesa 后在仓库根运行：

   ```bash
   GODOT=/path/to/Godot_v4.5.1-stable_mono_linux.x86_64 \
   DOTNET=/path/to/dotnet9/dotnet \
   SPINE_EXTENSION_DIR=/path/to/official-spine-extension/bin \
   bash port-mod/tests/SpineWarmup.Tests/run-native.sh
   ```

   runner 先构建并导入，再通过真实 OpenGL 窗口/Xvfb 验证网格像素、动画位移、组合 skin 隔离、原角色状态/音频/粒子不变、重复创建销毁、临时 wrapper 连接回收、离房中断和迟到 GC；实际回归不能用 `--headless` 代替。桌面原生回归不等同于 Android/Adreno 真机战斗验证；仍需在目标设备上分别检查动画预热与命中特效预热的组合。

   性能分支首次进入主菜单时，默认保留原版图集准备与缓存淘汰，但不再启动后台 `Common` 队列。加载页在 Godot 主线程按每 8 项让一帧的方式加载通用和菜单资源，避免后台脚本加载与渲染线程互相等待。按设置拆分预加载时也只执行一次。学习缓存、实战补全和 VFX 仍在主线程分批处理。单人结算期间按帧准备背景和其他菜单资源；返回主菜单仅补缺少的公共和菜单基础项，重型子页面可在使用时补载。保留主菜单场景也会保留它直接引用的背景和子场景。单项编译或加载仍可能阻塞。

   主菜单和可通行且未选路的地图在无输入 5 秒后可暂时降到 24 FPS。触摸、鼠标、键盘、手柄、转场、战斗或离开页面时释放临时上限，保留更低上限和运行中其他来源的变更。此策略不修改 `settings.save`、画面、系统刷新率请求或 Surface。

   性能包在可用处理器不少于 4 个且没有外部指定收集策略时，向 Mono SGen 请求并行回收；这不代表普通显式全堆回收也并行。各已核对版本的对局、章节和房间资源成功加载后，配套自编 Mono 可以在启动标记与收尾停顿之间继续绘制，最多轮询八个处理帧，完成回收后再继续。模板运行时、非并发模式或收集器已忙时仍走原同步回收。若同线程在对局回收后 500 毫秒内完成首次章节加载且期间没有再次回收，则合并紧邻的章节回收；独立换章及进房仍保留完整回收。加载失败和取消不启动回收。战斗代码预热还覆盖卡牌、持牌控件与高亮的消息分派，关闭该选项后保持按需编译。

   在已核对版本的单人模式，从主菜单开局或继续存档时，创建整棵对局场景后先给引擎一次绘制机会，再交给原版切换场景。普通战斗房间也把创建和进树分开，不拆开同一节点树的进树和就绪回调。局内设置推迟到首次打开时创建，再次打开复用同一页面。

   换手抽牌前、手动打出的牌移入出牌区后，以及胜利等待立即结束时，如果原版操作已同步完成，游戏可以先绘制再继续。效果可能晚一帧开始；不重复等待已有的动画，不改变自动打牌、伤害、奖励或存档规则。战斗期间不因暂时无输入而降帧。单个场景、效果或回收阶段仍可能超出一帧。

   首次菜单预加载结束前、首次房间回收结束时及随后每四次成功的房间回收后（单人转场遮罩期间），尝试将 Android 分配器的空闲页归还系统。仅在菜单预加载结束前另向 Linux 分批请求换出已缓存的简中字库原始数据和预烘焙距离场图集的 CPU 副本。只处理完整内存页，不碰动态光栅图集，不改字形、GPU 纹理或文字显示；后续增补字形可能调回部分页面。旧内核、不支持换出或未加载相应字体时不保证生效。此策略以加载工作和可能的交换空间换取较低常驻内存，不能将 RSS 减少量当作完整释放量。

   在已核对版本上，手牌动画仍逐帧更新位置、缩放和角度，减少等待下一帧的中间任务；正弦文字仍逐字读取当前颜色和可见性，不为每次读取创建需要终结的字典包装。单人奖励仅在本次未解锁纪元的筛选内复用候选列表，不跨抽取复用，不改变随机数或存档时序。遇到已知冲突时使用原逻辑。战斗中不按思考时间降帧，也不减慢待机动画。

   性能分支在已核对的程序集上用路径片段索引减少生成地图时的临时数组与字符串，只对最终的重复组调用原排序键；原版继续遍历路径、修复节点和消耗随机数。有其他 MOD 补丁接管剪枝方法时用原流程。代码预热可复用已只读的存档序列化元数据，不写存档或提前锁定序列化设置。

   **卡组选牌与战后奖励**：开启底层优化后，已适配的单人版本会在事件与商店转场、奖励列表空隙分批准备卡面。普通卡的升级副本在首次查看升级时才生成。卡组选择先显示已准备的卡牌，显示后可点选，完整窗口建立后恢复方向导航。手柄导航已启用时沿用原版同步加载，MOD 同步查询显示列表时会补齐当前窗口。保留原版卡序、选择与确认、跳过、重抽、动画和奖励防误触时间。遇到未匹配版本、已被 MOD 接管的相关方法或自定义模型时，相关优化让回原版。

   性能记录里，`cards.grid_init`、`cards.reward_refresh`、`cards.attach_tree`、`cards.update_visuals` 和 `cards.description` 表示同步工作，文字排版继续看 `engine.text_shape` 和 `engine.label_layout`。`frames.card_selection` 按 `frame_id` / `sample_index` 存首次可见卡面 `first_visible_us` 与可选择 `first_interactive_us`，从选牌界面开始 Ready 到符合条件的绘制前采样计时，后者包含原版防误触时间；不是点击到物理屏幕呈现延迟。未采集不填零。

   主菜单和模型就绪后，用一至两个低优先级线程准备首回合、出牌、伤害、常用界面和上次漏掉的代码，包括真实调用的异步辅助方法。CoreCLR 启动/进程累计最多尝试 3072/5500 个不同方法，配套 Mono 为 5000/7000 个。选角和换幕每批最多补 500 个，优先当前牌组与遗物，进房先准备资源再补最多 200 个方法。已核对的 v0.111 及以上单人战斗中，新入手的牌还能优先补最多 32 个方法。不展开所有卡牌、怪物或 MOD，也不模拟出牌。

   CoreCLR 还会在原有配额内准备已加载的 RandomForeseer 预测和 KikiMAIster 统计热点。只提前编译能匹配的方法，不提前执行预测、调用统计回调或修改第三方文件。更换使用不同文件名大小写的入口或额外资源包后，启动器会重新核对学习上下文。

   学习只记录启动结束后游戏线程实际发生的编译。CoreCLR 单独保留最多 1024 条，按生成的机器码大小排序（不是编译耗时）；同配置重启时，在上述基础配额之外最多增加 1024 个有效热点和 384 个相关异步辅助方法，避免挤掉首回合和房间预热。Mono 保留最多 2560 条，按编译耗时排序。切换运行时不混用学习结果。关闭学习仍会按内置优先级预热。

   开启底层优化与战斗代码预热后，有未完成的任务才给后台编译额外时间：启动进度画面预算 900 ms，确认全黑且输入被遮挡的单人首战 600 ms、后续战斗 120 ms。按绘制帧检查，可能跨过最后一帧；画面揭开或场景切换即停止等候。可操作期间不等后台任务，未覆盖的代码仍可能触发即时编译。
   当系统无法提供第二个工作线程时，保留第一个线程完成预热；一个也无法启动时，本次游戏不再提交预热任务或等待预热，下次启动按原设置重新尝试。运行中内存耗尽仍有可能导致游戏退出。

   简体、繁体中文按当前翻译表预热一部分卡名、描述、能力、事件和图鉴字形，按字号、粗体、描边分批填充图集。未覆盖的字号和字形仍按需生成。未加载普通 MOD 时，在单次费用或高亮绘制中复用可出牌查询，真实出牌仍即时判断；同帧状态变化仍重算动态描述。入树保留信号和就绪顺序，复用节点路径与委托，手牌布局只在本次调用中复用列表。

   已适配的图鉴页面分帧挂载列表，怪物预览延迟到资源就绪后显示；遗物和药水在方向导航启用时补齐焦点。v0.111 起已适配的单人原版战斗在转场准备手牌节点和常用充能球，合并重复布局，球槽与视觉仅在当前战斗复用。地图、百科或设置暂停战斗时暂缓部分背景和空闲骨骼更新，不暂停攻击、死亡等非循环动作。有其他 MOD 改写相关行为或版本不匹配时保留原版路径。

   本地自动存档由游戏先完成序列化，再按提交顺序在后台完成备份、临时文件写入和替换。局内存档仍等写入完成再通知保存成功。进度保存包括选牌教程，不为普通选牌增加存档。读取、删除、退出时可能需要等待未完成的写入。云存储、显式同步存档和不匹配的存储接口保留原流程。

   启动日志 `PreloadPolicy` 可核对实际模式；`GLES prepare` 和 `Optimized VFX cache complete` 记录资源与场景。`Combat JIT plan` 和 `Background combat JIT complete` 区分发现数、预算、尝试数和完成数，`Combat JIT cover` 显示额外等待和是否仍有工作。开启学习后，`Combat JIT profile saved` 表示已写入本机快照；同配置下次启动查 `loaded` 和 `learned`。同一本体换兼容包、配置或 MOD 时，`core_ranking` 只参考旧耗时给已有的公共候选排序，不沿用旧局的冷门内容；本体不匹配时 `context_changed` 重新学习。

   自编引擎还为已核对版本的普通卡牌回池提供原生节点遍历，依次处理当前节点的出向、入向和非内部子节点。仍由托管侧判定连接能否断开，保留离树目标、目标优先和引用计数。没有原生入口、已有池补丁或不符合原版池布局时仍走原方法。首次写战斗回放时，空录制缓冲区按实战大小一次预留约 32 KiB，超出仍按原版扩容；不复用网络包缓冲区，不更改存档、回放格式或校验和。

   性能分支在已核对版本的战斗里只复用已遍历完、已清空的监听器列表，不缓存监听对象、出牌条件或执行结果。每次仍按本次战斗状态收集并校验监听对象，支持嵌套遍历。提前退出、异常和超大列表不回收。已有 MOD 修改相关枚举或玩家列表时不启用；后续 Harmony 重建枚举器时也回到原版。减少临时分配不等于常驻内存或慢帧一定减少。

   v0.114.0、v0.115.0 的地面碰撞粒子可能超过 Android GLES 顶点采样器上限。宝箱金币、三档金币爆炸、血墙、碎石、沙石与史莱姆冲击在原场景和参数匹配时，共用只保留颜色、透明度与缩放采样器的程序。保留粒子数量、曲线和碰撞，不要求打开画质兼容开关。配套自编 GLES 在预热时准备发射实际使用的程序，不提前播放特效。Vulkan、其他场景和变更过的 shader 不套用。

   同时开启底层优化中的 GLES 准备和学习时，启动完成后记录可重建的现场编译遗漏。下次同设备、驱动、本体、配置、兼容包和 MOD 组合启动时，即使命中静态扫描记录，也会优先准备这些程序。只保存最多 32 条材质描述或本体着色器路径与程序标识，不保存脚本、贴图或着色器源码。关闭学习后不读写这份记录；原有驱动缓存仍可使用。日志中 `GLES learned programs` 表示尝试和成功准备数，不等于省下的帧时间。

   **原生渲染副本预热（实验）**保留所有旧预热项，不自动改写它们。要单独比较新路径，保持总开关与新开关开启，手动关闭其余旧细分项，包括 Common/MainMenu、常用菜单、VFX 场景/进树/保留、战斗动画/命中/代码、shader 资源、运行时预加载、实战补全/学习及 warm cache 保护。不要使用“恢复默认”来关闭旧项：默认值仍会开启部分旧资源预加载。

   新路径在启动阶段离树实例化静态 VFX 场景并提取绘制形状，在战斗阶段只读提取当前房间的活体视觉。源节点不进树，不调用其 `_Ready`、`_Process`、动画或 gameplay factory；但离树场景实例化仍可能执行构造器，不能称为零用户代码执行。只把纯原生替身按每批最多 8 个放到可渲染区域，在不透明遮罩后等待真实 post-draw 帧。支持 GPU/CPU 粒子、rect/sprite、mesh/multimesh、line/polygon、CanvasGroup、代表性 canvas blend 与一盏原生灯；缩减几何和粒子数量，骨骼绑定与运行时才生成的几何不伪造，输出跳过原因。材质/采样器继承按原生 Canvas 边界解析；需要 shader 替换时只处理副本，GPU 粒子 setter 的默认 3D 材质归一化也与原共享材质隔离。源节点的可见性、变换、粒子、动画、材质及 ownership 不变。

   替身绘制所需的 shader/material/texture/mesh 等资源保持进程级引用，避免删掉临时节点后立刻丢失已建立的渲染资源；这会增加常驻资源内存，不是零开销。临时源树、粒子节点及其 buffers、遮罩随批次/会话清理，不保留原版场景树。摘要日志区分抽取、提交、复用、跳过、失败和 post-draw；**提交或 post-draw 计数不等于 GPU 完成、shader 编译成功或磁盘缓存落盘**。离房/关闭/失效上下文取消后续批次，不能继续扫描旧房间。

   该路径不预热音频/FMOD、托管代码 JIT、所有 Spine clip 或所有动态 shader 组合，也不会遍历全部模型/效果工厂。桌面真实 GLES 像素验证仅证明被测替身提交了有效绘制，不能承诺 Android 新设备冷缓存零卡顿。真机比较时保持相同游戏、MOD、renderer 和旧开关组合；旧路径独立保留，不应把叠加运行的结果当作新路径单独效果。

   三项运行时优化默认随 full compat 生效，不新增设置或改变画质：

   - `CombatVfxPoolPatches` 在当前战斗房间内复用原版 `NDamageNumVfx`、`NHitSparkVfx`、`NShivThrowVfx`，并保守加入粒子型 `NBigSlashVfx` 与 `NFireBurstVfx`。只限制空闲保留数量（16/8/8/2/2），并发超出时继续正常创建，不丢弃特效。新增两族只接受已知 Node2D/GPUParticles2D 树与 Task 播放/CTS 复位合约；不扩充通用节点快照类型、不自动枚举其他 VFX、不复用卡牌/角色/Spine/动画播放器状态。原版工厂、Ready、动画、随机数、ScreenShake 与等待流程仍执行；正常结束后延后归还，停止粒子并关闭旧 CTS，重租恢复节点变换/颜色/可见性后重新 Ready、Restart 粒子并创建新 CTS。小刀仍复用实例独立的染色材质，斩击/火焰保持原版节点 SelfModulate 染色。每次播放携带独立租约，迟到的旧异步释放不能影响新播放；外部取消/移除不进入池，离房释放空闲实例。未知节点/子脚本、修改工厂/生命周期/ApplyTint/ModulateParticles 的其他 Harmony owner 保留原版分配和销毁。不改变特效数量、伤害/网络、预加载范围或 GC，也不承诺消除首次加载/首次 shader 编译卡顿。
   - 运行期所有 `AssetLoadingSession` 共享每帧最多 24 项、各阶段最多 8 项的预算。提交、状态查询、完成收尾和 VFX 每个活跃阶段保证首项机会，其余项受约 2 ms 协作预算限制；自编 GLES 根据本帧已用时间和上次交换延迟进一步收紧。VFX 在途轮询和缓存命中的出队都计入限额。同帧多次处理不能重置预算；保留真实队列、错误和同步回退、128 在途上限与 VFX 串行顺序。已核对版本成功加载对局、章节或房间后，即使同步命中缓存也先给引擎一次绘制机会再继续，最多等两个处理帧；失败与取消不等待。单次工作可能超时，更多让帧可能延长总加载时间。
   - `AndroidFontSizeScaler` 统一处理字体缩放，固定元数据 StringName，整树刷新只读取一次倍率；默认 100% 不为未缩放的控件创建无用字号覆盖，相同字号/自动字号边界不重复写入和触发调整。保留显式字号、原始基准、100% 恢复、重入树与自动字号处理；语言字体 fallback 不移除、不替换为系统字体。

   下述原生回归覆盖租约迟到、超额完整创建、空闲上限、材质隔离/复用、房间退出、外部移除、MOD 生命周期 opt-out、同帧重复调度、错误后完成，以及字号继承/幂等/恢复；新增斩击/火焰用例覆盖真实粒子重播、根/子节点状态与新 tint/scale、CTS、2 槽满溢、未知子脚本及 foreign tint opt-out，已观察新增前失败、新增后通过。可选环境变量 `STS2_FRAME_REFERENCE_DLLS` 接受分号分隔的本机原版 `sts2.dll` 路径，以 Cecil 只读验证各目标的出队 IL、五族 VFX 工厂及播放/复位字段；不加载或执行游戏类型，不携带商业 DLL。

   原生回归 `port-mod/tests/FramePreparation.Tests` 使用 Godot 4.5.1 .NET 与实际打包 Harmony，只构造合成场景/损坏资源。覆盖 Shader 父 `_Ready`、重入树、释放、材质隔离和开关切换、独立 shader 的真实替身像素、源回调隔离、材质/采样器继承边界、共享粒子材质、批次/取消/资源 pin，以及前述 VFX 池、运行时资源队列错误恢复和字体缩放。准备好官方 .NET 版 Godot 路径 `GODOT_BIN`，在仓库根加载 `.env` 后运行：

   水晶球占卜回归直接嵌入 overlay 的 `scry_reveal_compat.gdshader`，以真实像素检查入场前开启兼容、揭示后再开启、继续揭示和重复切换设置；已揭示格必须显示底层内容，未揭示格必须继续遮挡。原生运行时需使用打包 Harmony 支持的 .NET 9；若构建 SDK 为 .NET 10，运行下列命令时将 `DOTNET_ROOT` 指向单独的 .NET 9 安装目录。

   ```bash
   "$DOTNET_BIN" build port-mod/tests/FramePreparation.Tests -p:HarmonyReferenceDir="$PWD/android/assets/dotnet_bcl"
   # Linux without a display: real GLES via Xvfb/Mesa, not the dummy headless renderer.
   LD_PRELOAD=libgcc_s.so.1 DOTNET_ROOT="$(dirname "$(realpath "$DOTNET_BIN")")" LIBGL_ALWAYS_SOFTWARE=1 \
     xvfb-run -a "$GODOT_BIN" --path port-mod/tests/FramePreparation.Tests \
     --rendering-method gl_compatibility --rendering-driver opengl3_es --audio-driver Dummy
   ```

   损坏资源用例会输出预期的 Godot Parse Error，最终必须看到 `PASS` 且进程成功退出。v113 新宝箱形状另以 `-p:Sts2Target1130=true -p:TreasureHolderLayoutShape=true` 构建后运行同一场景。不能用 `--headless` 替代像素检查；桌面原生 GLES 回归也不等于 Android GPU/帧率实测。高刷请求、原版 FPS 上限、VSync、画质和正式游戏特效数量均未因此改变。

8. LAN bootstrap。`LanMultiplayerBootstrapPatches` 在主菜单就绪后才尝试应用本地 LAN 兼容补丁；若 `settings.save` 中 `lan_multiplayer_enabled=false`，或已加载 `sts2_lan_connect` / STS2 Game Lobby 大厅 MOD，`LanMultiplayerPatches` 会整组跳过，避免 Android LAN host/join、玩家 ID 等适配与大厅 MOD 自己的联机协议 profile 冲突。内置 LAN 补丁只处理 Android transport/UI/settings/player/save 兼容，不 patch `MessageTypes.ToId`、`MessageTypes.TryGetMessageType` 或 `NetMessageBus.TryDeserializeMessage`，也不维护固定消息表；消息类型发现、排序、ID 与序列化/反序列化始终由当前 payload 对应版本的原版实现负责，因此 Android 与未修改 PC 使用同一 wire protocol，普通 MOD 自定义 `INetMessage` 也继续按原版规则参与排序。v0.111.0 构造 host/client service 时额外传入 `PeerVersionInfo.LocalDefault()`，随后完全交给原版 transport-level `HandshakeManager` 在消息总线启用前校验游戏版本、ModelDb hash 和 gameplay/non-gameplay MOD；Android 不复制握手数据结构，也不回退旧 lobby-message 校验。启用本地 LAN patch 时，兼容层还会拦截多人读档 canonicalize 的本地玩家 ID：如果当前自定义平台/玩家 ID 不在 `current_run_mp.save` 的玩家列表中，会优先使用隐藏稳定字段 `lan_multiplayer_save_player_id`、旧自动 LAN ID 或单玩家存档中的唯一 `NetId`，避免用户修改自定义平台 ID 后旧多人存档被误判为不属于本机。`max_multiplayer_players` 只扩展 host/lobby 容量；超过四人的运行仍属实验模式，本次已覆盖宝箱和休息点的确定性四槽故障，但不能据此认定原版所有房间和任意配置人数都已兼容。
   v0.113.x 加入复用 `NJoinFriendScreen.JoinGameAsync`，由原版处理带 `SceneTree` 的 `JoinFlow.Begin`、取消与错误；新建 host 独立保留 `isCustom`，非自定义房间按 Standard/Daily/Blitz/Dread 进入原版 lobby，读档以 `SerializableRun.IsCustomGame` 判断自定义。不得退回兼容层手工复制 JoinFlow/模式路由。商店确认在一次性 allowance 内调用原版 `OnSelected()` 并等待实际购买任务，新旧 target 都不再依赖已删除的 slot `OnTryPurchase`。v0.113.0/v0.113.1 虽共享 Android variant，握手和普通 MOD 仍以实际 payload 版本为准，不承诺跨版本互联。
   v0.111.1 复用 v0.111.0 的 service 构造与握手适配；版本、ModelDb hash 和 MOD 校验仍由当前 payload 的原版 `HandshakeManager` 负责，不增加协议绕过，也不把 .0/.1 实现等价当作跨版本 LAN 保证。
   v0.114.0 沿用 v0.113.x 的 Android LAN 路由与宝箱布局适配；新版原版宝箱轮次投票、奖励与消息格式不经兼容层改写。
   v0.115.0 继续沿用该 LAN 路由与宝箱布局。`WongoPoints` 解锁状态与 `ExitingMerchantRoomMessage` 由原版序列化/分发；不改握手，不跨版本联机。
9. `ModLoaderPatches`。
10. save diagnostic。
11. `RenderDiagnosticPatches` 后置调度；它只用于设备/渲染信息采集，调度异常会记录但不阻断 Steam 跳过和存档路径重定向等核心 patch。

失败时 `ModEntry` 会按 patch group 记录异常；部分 patch 失败可能导致后续游戏启动不完整，因此 `sts2.log`（应用内 logcat 采集）、ADB logcat 和 `godot.log` 是首要诊断来源。

### Android 音频路由与后台静音

- **正常有声播放**：使用新版播放桥、Android 9 及以上、关闭「声音兼容模式」、匹配原版游戏且开启「功耗优化」时，保留原音乐和音效，只略过没有增益的固定低架均衡段。流式读取减少临时分配和复制，不替换 Vorbis 解码器，不降低采样率或音量。旧桥、未知音频库和 MOD 保留原路径。

- **系统媒体音量为零**：Android 9 及以上，使用内置扬声器、开启「功耗优化」且关闭「声音兼容模式」时，支持的无 MOD 游戏可减少无声混音。仅当系统确认零档无声且未检测到录音、通话或外接输出时生效。不会暂停乐曲、改变游戏音量或系统音量；调高音量、改变路由或离开前台时恢复正常混音。需要在外放静音时录制内录音频的设备，如系统不报告采集状态，可关闭「功耗优化」后重启。

- **前台功耗优化**：匹配的原版游戏未加载 MOD 时，普通无参数音效不再查询整套参数，固定的声音监听位置无需每帧重发。位置变化后恢复实时跟踪。音乐、环境声、带参数音效和音量仍按原游戏处理，不改变音频缓冲、采样率、输出设备或命令提交频率。关闭「功耗优化」并重启可对照。

- **Bank 版本**：APK 中的 Android FMOD 核心/Studio/Godot 原生桥一起与 PC 版 2.03.06 对齐；打包从本机 FMOD Android 插件来源校验三件套 SHA 后替换旧 2.02 参考库。原版与 MOD bank 能否加载仍取决于实际文件/平台内容；不能仅凭格式头或成功打包断言 MOD 音频已在真机恢复。构建配置见 [构建说明](../build/building-and-packaging.md#4-同步大型-runtime)。
- **耳机路由**：Java FMOD shim 同时支持当前 native 的 `getDevices(int)` / 设备名/类型和旧接口 `getAudioDevices(int)`，统一过滤 remote-submix。接收有线耳机广播和 Android 音频设备增删回调；输出变化同时发送设备枚举更新与 AAudio 重连通知，包含 USB、经典蓝牙和 BLE。输出仍由 Android 默认媒体路由选择，不强制扬声器或通话 SCO。
- **后台静音**：full compat 的 `AndroidAudioLifecyclePatches` 在游戏场景 Ready 后接管原版后台静音节点，遵守游戏内 `PrefsSave.MuteInBackground`。失焦/暂停时立即将 FMOD 与 Godot 音量设为零，并提交一次 `FmodServer.update()`，不再等 1 秒 Tween。FMOD Studio 音量修改会先进入命令队列，[必须调用 update 才会提交执行](https://www.fmod.com/docs/2.03/api/studio-guide.html#studio-system-processing)。恢复前台且应用/窗口均有焦点后，恢复当前 `SettingsSave.VolumeMaster`；用户原本设为零仍保持零。这里保证后台无声，不改变曲目播放进度，也不重建渲染窗口。offline bootstrap 与旧 full 包没有此修复。
- **部分设备无声**：设置 → 系统中的“声音兼容模式”在下次启动前禁用 FMOD AAudio 与低延迟输出，使用旧式输出路径；修改后需重启游戏，代价是可能增加延迟。旧版本的开关没有接到当前启动链路，不能据此判断设备已经测试过兼容路径。此模式不是所有无声问题的通用修复，缺失 bank、原生初始化失败等仍需日志区分。
- **验证**：停帧与命令提交回归使用不含商业代码的 `port-mod/tests/AndroidAudioLifecycle.Tests`，以 `HarmonyReferenceDir` 指向 `android/assets/dotnet_bcl` 运行。真机仍需检查播放中插拔 3.5mm/USB 耳机、蓝牙连接/断开、Home/锁屏/回前台，以及无声设备开启兼容模式后的冷启动。记录设备/Android 版本、耳机类型、full compat target，以及 `FMOD`、`AAudio`、`AudioTrack` 和 `Android background audio` 日志。没有真机验证不能宣称具体 ROM 已修复。

加载本机 `.env` 后可运行后台静音回归：

```bash
"$DOTNET_BIN" run --project port-mod/tests/AndroidAudioLifecycle.Tests \
  -c Release "-p:HarmonyReferenceDir=$PWD/android/assets/dotnet_bcl"
```

## 9. Overlay PCK 加载

`ShaderCompatibilityPatches` 延迟等待 Godot main loop 就绪后加载：

```text
OS.GetDataDir()/port_compat.pck
```

成功后通过 `ProjectSettings.LoadResourcePack()` 挂载资源。是否执行替换由 Android 附加设置 `shader_compatibility_mode` 控制；开关关闭时不订阅 `SceneTree.NodeAdded`，也不处理已有节点。shader 兼容使用 `port_compat.pck` 中 `res://shaders/mobile_compat/*.gdshader` 下的独立移动 shader variants，不改写 payload 中的原版 shader 或共享 `ShaderMaterial`。
当前 path/identity 表已覆盖原有 screen effects 以及新增的普通卡牌 portrait blur、非古卡 canvas-group blur、water reflection、flipbook / row-flipbook、screen chromatic aberration、HSV、scry reveal、rest-site light 与 Vantom oil variants；内嵌 VisualShader 的 hash allowlist 覆盖 stepped-fire flat/add/dark、blood wall、molten fist、Aeonglass ray 与 slash 等已生成变体。每个 variant 都必须保留原 material 实际使用的 uniform 与纹理，并保留其 `TIME`、`SCREEN_UV`、`INSTANCE_CUSTOM`（若原 shader 使用）及 alpha/blend 语义；screen-sensitive variant 必须继续取屏幕内容，不能退化成纯白或纯黑占位。该行为约束不宣称 Android GPU 与桌面逐像素一致。

替换只覆盖已实现且可观察的有限边界：

- 具有稳定内置 `ResourcePath` 的 shader/material 只按兼容层的精确路径表处理；未命中路径表的资源保持原样。
- inline `VisualShader` 不按资源对象身份猜测，而按生成代码的 SHA-256 命中已审计 variant，并且 source path 还必须通过内置前缀 allowlist（`res://scenes/`、`res://images/`、`res://shaders/`）。`res://mods/` 与 `res://user/` 明确不替换；hash 命中但不在这些内置前缀内也不替换。
- VisualShader 生成代码中的隐藏 sampler alias 属于 baked/generated texture 输入，不会因为 hash 命中而新增可写的 shader parameter key；variant 只复制原 material 可见的参数协议。
- 通用 `SceneTree.NodeAdded` 路径只检查 CanvasItem 自身的 `Material`；每个命中节点获得独立的 `ShaderMaterial` 副本。Spine 的 material slots 不由这条 CanvasItem 自动路径覆盖，本补丁不改写 slots。
- 旧 target 的缓存材质不依赖 NodeAdded 猜测：`NCard.Reload` 专门修复卡面 portrait/canvas-group blur，`NMainMenu._Ready` 修复主菜单 blur，`NEpochSlot._Ready` 修复时间线 blur，`NRadialBlurVfx._Ready` 修复径向 blur；`AssetCache.GetMaterial()` 对已知卡面 blur material 路径也返回替换材质的副本。v0.113.x 的卡面/时间线例外见下文。
- 水晶球占卜的 `NCrystalSphereMask` 在延迟 NodeAdded 批次内走缓存材质修复：同时把 `_Ready` 缓存的 `_material` 和节点自身 `Material` 绑定到同一兼容材质副本，保留现有 `gridFadeParams` / `time`。这同时覆盖入场前开启与占卜中途开启；后续揭示不再写入已离开画面的旧材质。不关闭兼容开关、不跳过 scry variant，也不改变揭示规则或奖励。
- 这些已知动态路径写回的是替代 `ShaderMaterial` 副本，而不是把原始共享材质换成新 shader；当前没有覆盖任意晚到 `CanvasItem.Material` 赋值的通用 helper。若后续集成 owner 暴露专用更新入口，调用方必须沿用这条替代材质路径；本兼容层当前不对不存在的 helper 或自动重写能力作承诺。

**Maleoon OpenGL 回能粒子兼容**

`shader_compatibility_mode` 同时控制一项定向粒子降级：只有 **Android + 实际 `gl_compatibility` 渲染后端 + GPU 名称包含 Maleoon** 时生效。判断使用 `RenderingServer.GetCurrentRenderingMethod()`，不按手机品牌或项目里请求的 Vulkan 设置猜测；非 Maleoon、Vulkan、iOS 和 offline bootstrap 不应用此降级。

- 在 `NEnergyCounter.Create()` 返回、场景首次进树前，核对原版铁甲能量计、`EnergyVfxFront` 和 `vfx_fire_embers_straight` 的完整场景路径，并要求其使用该 front 场景内嵌的 `ParticleProcessMaterial`、原版 one-shot 形状且没有自定义粒子脚本。MOD 场景和外部 MOD 材质不接管。
- 为这一条发射器浅复制材质，只设置 `TurbulenceEnabled=false`；共享原材质及其曲线/纹理不修改，也不深复制。噪声强度设为零不等同于关闭该 shader 特性。
- 保留粒子数量、颜色、寿命、发射形状、原版 `Restart()` 与回能时序，其他回能火焰/光环和战斗逻辑不变。视觉代价仅为这层火星不再做 turbulence 扰动，不是停用整个 VFX 或全局关闭 GPU 粒子。
- 开关运行时开启时也会检查现有的已知能量计；已经降级的副本不会重复复制。关闭后不再处理新实例，已写入的副本沿用本节 shader variants 的重启恢复规则。
- 命中时每进程记录一次 `Shader compatibility Maleoon energy embers: turbulence disabled on per-instance material`，同时记录实际 adapter 和 renderer。该窄范围规避仍需要 Maleoon 真机的首战、后续回能和重新启动验证，不代表所有首战/首击卡死已解决。

原生回归 `port-mod/tests/FramePreparation.Tests` 覆盖首次进树前处理、平台/GPU/渲染器/开关边界、材质隔离、MOD 排除、原版 `Restart()` 和重复设置应用。桌面 OpenGL 回归不替代华为驱动验证。

古卡（先古卡）遮罩使用的 `res://shaders/blur/canvas_group_mask_blur.gdshader` 明确排除在替换表之外；overlay 不提供、不预加载 `canvas_group_mask_blur` 的移动 variant，因此该遮罩继续使用原版 shader。这个排除不妨碍上面的 `NCard.Reload` 专用路径修复其它卡面 blur 缓存材质。

v0.113.x 的 `Blur.gdshader` 使用 atlas-clamped `uv_region/radius_scale` instance uniforms，不能继续使用旧 `step` shader。共享 target 在 shader resolver、NodeAdded、`AssetCache.GetMaterial` 与卡面缓存边界保留原版 blur，不注册旧 `NCard.Reload` / 已删除的 `NEpochSlot._blurShader` 修复；不降低采样质量、不增加资源。v0.113.1 的 scene/material/shader 条目与 v0.113.0 相同，复用该规则。`Sts2Target1130=true` 的 `FramePreparation.Tests` 覆盖实际节点材质和两条 material-cache 路径；搭配 `TreasureHolderLayoutShape=true` 还覆盖新版 1–6 预置布局、较大容量布局复用与原版奖励流程。真实卡面像素、厂商 GPU 及新模式联机仍需真机验证。

v0.114.0 的 atlas-aware blur 未变，继续使用原版；新增的 `particles_floor_collision.gdshader` 用于 `vfx_slime_impact.tscn` 的粒子过程材质，不进入 compat shader 替换表。

v0.115.0 的 PCK 无独立 shader 变化或 overlay 路径冲突，继续保留原版 atlas-aware blur 与新 VFX。

`TransitionMaterialPatches` 会在 `NTransition._Ready` 后复制场景默认 `ShaderMaterial`，并在原版 `AssetCache.GetMaterial()` 返回 `fade_transition_mat.tres` / `fight_transition_mat.tres` 时返回缓存材质的副本。全局 disposal guard 已阻止 cache cleanup 显式释放资源；该补丁仍作为纵深保护，隔离 transition tween 对共享材质状态的修改并兼容旧兼容包行为。

`v0.107.0-beta`、`v0.107.1`、`v0.108.0`、共享 `v0.109.x` / `v0.110.x` 与独立 `v0.111.0` / `v0.111.1` target 的 `MapDrawingSceneCachePatches` 同样作为资源 owner 纵深保护：它拦截 `NMapDrawings.CreateLineForPlayer()`，让地图画笔绘制/橡皮线条从 Android 兼容层自持有的 `PackedScene` 实例化，避免长期字段依赖已经离开 cache 索引的场景；橡皮线条会同步刷新 `_eraserMaterial`，保留原版保存时通过材质判断 eraser line 的行为。

关闭 `shader_compatibility_mode` 时会退订节点监听并停止后续替换，但已经写入节点或缓存字段的替换材质（包括上述粒子材质副本）不会反向恢复为原版；要还原本进程中已替换的材质，必须退出并重启游戏。重启后开关关闭的进程才不会重新应用这些 shader variants 或粒子降级。

## 10. 普通用户 MOD 加载

普通 MOD 不由 Android shell 直接注入游戏进程，而是由被 patch 后的原版 `ModManager` 加载。

`ModLoaderPatches` 行为：

- Prefix 替换 `ModManager.Initialize()`，避免 Android 上高风险 IL transpiler；`v0.107.0` 起返回可等待的初始化 `Task`，带 `State` 的版本保留 Godot debug build 的原版让帧。`v0.107.1` 起使用 `ModManager.State`，旧 `_initialized` 写入保留。`v0.108.0` 保持该路径，并额外处理 `JoinFlow` 构造函数注入 `INetClientGameService`、Spine `SetAnimation()` 返回值移除、`AbstractModel` 构造器改用 `ModelDb.GetByIdOrNull()` 后对两阶段 placeholder 的同 ID 同 type 重复检测，以及原版 `ExecuteEssential()` 新增的 `AssemblyInfo.Init()` / `SavedPropertiesTypeCache.Init()` 启动顺序。`v0.109.0` 延续 Spine/JoinFlow API，并把 `ModelDb.Init` 改为带可选 `Type[]? injectedModelTypes`；v0.109.1 的托管 API 与方法 IL 和 v0.109.0 完全相同，因此复用同一 variant。v0.110.0 继续使用该 ModelDb/Spine/JoinFlow 形状，但把联机版本/MOD 信息移到原版 `PeerVersionInfo`，并把 `ProgressState.TotalUnlocks` 改为 Epoch 派生值，因此使用独立于 v0.109.x 的 target；v0.110.1 只改变未被 compat 引用的 AutoSlay/lobby 实现并复用同一 v0.110.x target：LAN compat 不再 patch 已删除的 `InitialGameInfoMessage.Basic()`，而是让现有 `GetGameplayRelevantModNameList` postfix 自然进入 `PeerVersionInfo.LocalDefault()`；“全部解锁”只在旧版本 property 有 setter 时写 legacy counter，v0.110.0 起由完整 Epoch reveal 状态计算。v0.111.0 保留 ModelDb/ModManager 基本形状，但把联机校验前移到 transport-level `HandshakeManager`，并要求构造 host/client service 时提供 `PeerVersionInfo`；Android 不重建握手消息或消息类型表。兼容层通过 Harmony `__args` 兼容旧无参和新签名，正常 null 路径继续 Android two-phase 初始化，显式测试注入集合保留原版行为。版本新增网络消息继续由原版 `MessageTypes` / `ContentSorter` 初始化自动纳入排序，兼容层不维护版本消息清单。
- 设置原版私有字段 `_settings`、`_fileIo`、`_gameVersion`。
- `nomods` 和未授权初始化的测试模式在扫描目录前退出。v0.115.0 先用原版 `ModHelper.RecordLogPath()` 保存启动时的日志路径，即使跳过 MOD，`GetLogText()` 仍可读取已启用的 Godot 日志。复用原版 `_initializeCalled` 防止重复调用覆盖设置或再次载入；测试仍可经 `ResetForTests()` 显式重置。回归：`ModManifestAlias.Tests`。
- 添加 assembly resolve fallback。
- 为对齐 PC 时序，在用户 MOD 的 Harmony patch 全部应用前不对任何 MOD 模型类型调用 `ModelDb.GetId`/`GetEntry`，也不提前调用完整 `LocManager.Initialize()`。原版模型占位提前到**加载任何 MOD 之前**（`ModLoaderPatches` 触发，原版不带前缀，安全，修复 MOD patch getter / MOD 静态构造引用原版模型的早访问）；每个 MOD initializer 期间只隐藏非原版类型命中早期原版占位的 `ModelDb.Contains(Type)` 结果，避免同名模型误判；如果 MOD 因早期占位误判 ModelDb 已初始化而提前调用 `AbstractModel.InitId()`，兼容层会在 `ModelIdSerializationCache.Init()` 完成前跳过这次调用，等后续 `ModelDb.InitIds()` 统一设置排序 ID，避免提前分配或污染 net ID；MOD 自定义模型占位延迟到 `ModelDb.Init()` 之前的 phase 1，按最终 ID 进行。早期 UI 类型静态构造里的本地化格式化失败由 `EarlyLocalizationFallbackPatches` 临时兜底；direct `PatchProcessor.Patch()` 或 `Harmony.PatchAll()` patch STS2 Godot/UI 类型且可能触发 `.cctor` 时，由 `DeferredModPatchQueue` 只排队危险 target 到 `ExecuteEssential` 初始化完成后重放。合成回归入口为 `port-mod/tools/test-deferred-mod-patch-queue.sh`。
- 扫描 `AppPaths.ModsDir`。该路径由当前 launch profile 决定：

```text
# mods_mode=global
<files>/mods

# mods_mode=isolated
<files>/instances/<profile_id>/mods
```

- 跳过 `ReadSteamMods()`，不枚举 Steam Workshop。Steam 登录、游戏 depot 下载、Steam Cloud 与 WebDAV 存档同步均在 Android launcher 侧完成，不恢复桌面 Steamworks 到游戏进程内。
- 递归读取本地 MOD manifest，调用游戏原本的私有 scanner、dependency sort、TryLoadMod。
- 对 `mod_manifest.json` 自动生成 `<ModId>.json` alias，以兼容当前 PC scanner 期望。
- 将 companion settings 中的启用/禁用状态投影回运行时 `ModSettings`。

## 11. 关闭兼容包开关时

如果用户在附加设置中关闭 Android compat pack：

- 启动前不会强制要求 selected compat pack。
- publish 目录中的 `STS2Mobile.dll` 会被删除。
- `<files>/port_compat.pck` 会被删除。
- 游戏可能以更接近原版 PC 行为启动，但 Android 必需 patch 缺失，崩溃/黑屏/输入异常风险很高。

此模式主要用于诊断，不应作为普通推荐路径。

## 12. 诊断入口

常用日志/检查：

```bash
adb logcat | grep -E 'Sts2|STS2Mobile|GODOT'
adb shell run-as com.megacrit.sts2re ls files/compat-packs
adb shell run-as com.megacrit.sts2re cat files/launcher/selected_compat_pack.json
adb shell run-as com.megacrit.sts2re cat files/launcher/offline-bootstrap-probe.json
adb shell run-as com.megacrit.sts2re ls files/.godot/mono/publish/arm64
adb shell run-as com.megacrit.sts2re cat files/logs/android-launch.log
adb shell run-as com.megacrit.sts2re cat files/logs/sts2.log
```

关键日志关键词：

- `Selected compatibility pack for launch`
- `Prepared compat entry dll`
- `Prepared compat overlay`
- `STS2Mobile Android port compatibility`
- `Critical platform patches applied`
- `Critical save path patches applied`
- `CompatBuildInfo`
- `Loading imported game PCK`
- `Shader compatibility overlay pack load`
- `[Mods] Android mod initialization loaded`
