# 兼容包版本矩阵、匹配策略、OTA 与离线启动层护栏

本文件面向修改兼容包 target、`CompatPackManager`、版本匹配、OTA 验签或 `offline-bootstrap/` 的代理与维护者。完整公开流程见 [`doc/runtime/compat-pack-loading-flow.md`](../runtime/compat-pack-loading-flow.md) 与 [`doc/build/building-and-packaging.md`](../build/building-and-packaging.md)。

## 1. 当前支持版本矩阵

`port-mod` 默认跟踪 `main`。开发与签名发版用 flat matrix：从当前 checkout 的 `port-mod/targets/active/*/target.json` 循环编译多个 target，输出一个 schema 2 family 包；不会按目标切开发分支。正式 APK 用 `release` 模式内置已发布的签名包，而非从当前源码重打；`compat/*` 分支只作 legacy 发布包对照、回退诊断或历史维护入口。

| 通道 | 游戏版本 | Steam 分支 | `.env` 原版/解包引用配置 | legacy submodule 分支 | compile gate `ReferenceFlavor` | flat target id | legacy 兼容包 id |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 正式/稳定 | `v0.103.2` / `v0.103.3` | `public` | `STS2_ORIGINAL_V103_REFERENCE_DIR` 或 `*_ROOT` | `compat/v0.103.2` | `original` | `v0.103.x` | `sts2-android-compat-v0.103.x` |
| Beta 旧测试 | `v0.106.1` | `public-beta` | `STS2_ORIGINAL_V1061_REFERENCE_DIR` 或 `*_ROOT` | `compat/v0.106.1-beta` | `original-v0.106.1` | `v0.106.1-beta` | `sts2-android-compat-v0.106.1-beta` |
| Beta 旧测试 | `v0.107.0` | `public-beta` | `STS2_ORIGINAL_V1070_REFERENCE_DIR` 或 `*_ROOT` | `compat/v0.107.0-beta` | `original-v0.107.0` | `v0.107.0-beta` | `sts2-android-compat-v0.107.0-beta` |
| 正式/稳定 | `v0.107.1` | `public` | `STS2_ORIGINAL_V1071_REFERENCE_DIR` 或 `*_ROOT` | — | `original-v0.107.1` | `v0.107.1` | — |
| 正式/稳定 | `v0.108.0` | `public-beta` | `STS2_ORIGINAL_V1080_REFERENCE_DIR` 或 `*_ROOT` | — | `original-v0.108.0` | `v0.108.0` | — |
| Beta 旧测试 | `v0.109.0` / `v0.109.1` | `public-beta` | `STS2_ORIGINAL_V1090_REFERENCE_DIR` 或 `*_ROOT`（历史名，指向最新 v0.109.1） | — | `original-v0.109.0` | `v0.109.0`（显示 v0.109.x） | — |
| Beta 旧测试 | `v0.110.0` / `v0.110.1` | `public-beta` | `STS2_ORIGINAL_V1100_REFERENCE_DIR` 或 `*_ROOT`（历史名，指向 v0.110.1） | — | `original-v0.110.0` | `v0.110.0`（显示 v0.110.x） | — |
| Beta 旧测试 | `v0.111.0` | `public-beta` | `STS2_ORIGINAL_V1110_REFERENCE_DIR` 或 `*_ROOT` | — | `original-v0.111.0` | `v0.111.0` | — |
| 正式/稳定（当前） | `v0.111.1` | `public` | `STS2_ORIGINAL_V1110_REFERENCE_DIR` 或 `*_ROOT`（复用 v0.111.0 引用） | — | `original-v0.111.0` | `v0.111.1` | — |
| Beta 旧测试 | `v0.113.0` / `v0.113.1` | `public-beta` | `STS2_ORIGINAL_V1130_REFERENCE_DIR` 或 `*_ROOT`（历史名，指向 v0.113.1） | — | `original-v0.113.0` | `v0.113.0`（显示 v0.113.x） | — |
| Beta 旧测试 | `v0.114.0` | `public-beta` | `STS2_ORIGINAL_V1140_REFERENCE_DIR` 或 `*_ROOT` | — | `original-v0.114.0` | `v0.114.0` | — |
| Beta 当前测试 | `v0.115.0` | `public-beta` | `STS2_ORIGINAL_V1150_REFERENCE_DIR` 或 `*_ROOT`（默认 fallback） | — | `original-v0.115.0` | `v0.115.0` | — |

### 版本基线与差异备忘

- **当前内置基线**：默认官方内置 full family 为 `v0.8.5`（revision 805，12 个 target，支持 Mono / CoreCLR，pin 在 `tools/android/bundled-compat-release.json`）；本地 `matrix` 的 `0.8.2-dev.1` 无 revision，不能自动覆盖已安装的正式 `0.8.2` 或更高版本。
- **原版引用目录要求**：每个 `STS2_ORIGINAL_*_REFERENCE_DIR` 需包含 `sts2.dll`、`GodotSharp.dll`、`0Harmony.dll`。`NetErrorInfo` 的异步建房结果还需要原版 `Steamworks.NET.dll` 枚举布局，统一由 `Directory.Build.targets` 引用而不复制；Steam 离线回归所有 target 使用完整的同版 Windows PC 引用，不能用仅三件套的精简 GDRE 目录。
- **`v0.109.x`**：`v0.109.0` target id 为兼容既有 profile 保持不变，同一 variant 支持 v0.109.0/v0.109.1 并显示为 v0.109.x。
- **`v0.110.x`**：v0.110.0 因输入、联机协议、存档与玩法 API 变化使用独立 `v0.110.0` target；v0.110.1 与其托管 API/compat IL 等价，共享该 target。v0.110.0 / v0.110.1 DLL SHA 分别为 `7a259236...` / `7c446efa...`。
- **`v0.111.0` 与 `v0.111.1`**：
  - `v0.111.0` 因 transport-level handshake、service 构造参数和动画状态图变化使用独立 target（SHA `0861bfa1...`）。
  - `v0.111.1` stable / `public`（SHA `3fb1fa1b...`）与 `v0.111.0` beta / `public-beta` 是**独立 target 记录**，复用 `original-v0.111.0`、现有 V1110 引用与 `STS2_TARGET_1110`，不新增 V1111 环境变量。两版托管 API、运行时 IL 与依赖等价；归档未记录 Steam 来源时，Workshop `auto` 仍回落到各自 target 的 `steam_branch`（已有 Steam 来源分支优先）。共享实现不保证跨版本联机或普通 MOD 兼容。
- **`v0.113.x`**：
  - 共享 target 保留 `v0.113.0` id（显示 v0.113.x）、`original-v0.113.0` flavor 与 `STS2_TARGET_1130`；v0.113.0 / v0.113.1 原版 DLL SHA-256 分别为 `a6cc282c52b96ad2e01d5692b1144b33aa8e3ba4e969582f648ecb13b2f751d7` / `62ecbe91093e1fa862de4329aac865209dcb297804caf0f0520d92d8c0b4a9c3`，V1130 引用指向最新 v0.113.1。
  - 两版并非 API/IL 全等（v0.113.1 删除 `HoverTipAlignment.Center`、新增 `NHoverTipSet.SetAlignmentBelow` 并修改药水、玩法及存档逻辑），但 compat 所用合约和所有 scene/material/shader 条目不变，因此共用 variant，不改运行时补丁；不承诺普通 MOD API 等价或跨版本 LAN。
  - 不可合并到 `v0.111.0` variant：v113 新模式与独立 `isCustom`、商店 `OnSelected()` 任务、宝箱 holder 布局及 atlas-aware blur 均需独立适配。
  - LAN 直接复用原版 `NJoinFriendScreen.JoinGameAsync`，host/读档保留模式语义及 `IsCustomGame`，不重建 JoinFlow、握手或消息表。
  - v113 所有 resolver/节点/缓存边界保留原版 `uv_region/radius_scale` blur，不注册旧 `NCard.Reload` / `NEpochSlot._blurShader` 修复；其他 target 维持原替换。
  - 商店通过单次 allowance 回放原版 `OnSelected()` 并等待实际购买 Task，不得恢复反射调用已删除的 slot `OnTryPurchase`。
  - 宝箱保留 1–6 预置布局和 Large reveal，只为更大容量补布局。
- **`v0.114.0`**：Steam `public-beta` build `26909018`（DLL SHA `ddceb879...`）。使用独立 target 与 V1140 compile gate，复用 `STS2_TARGET_1130`，不合并到 `v0.113.x` 的 `versions`/SHA 列表。原版处理新版热键、宝箱轮次投票、握手与消息，不由 Android 兼容层重做。
- **`v0.115.0`**：Steam `public-beta` build `27301894`（Windows manifest `2411481751389687372`，DLL SHA `395dc11003ea6abed934d9ce13cec62c151715b30399a0d7805978a4e3bdbbf0`）。使用独立 target 与 V1150 compile gate，复用 `STS2_TARGET_1130`。原版处理 `WongoPoints` 的解锁状态序列化及商店离开消息；不改协议，不合并旧 target，也不更新未签名的发行 pin。

双运行时构建要求 full/offline 清单顶层 `supported_runtimes` 同时列出 `mono` 与 `coreclr`。已安装的旧包保留，CoreCLR 按绑定的精确 target 选择配套内置变体。签名发布须先完成双运行时 family 的正式验签与 pin 更新，不能跳过校验或直接修改签名 ZIP。

## 2. 兼容包与离线启动层关键文件

- `.gitmodules`：`port-mod` submodule GitHub URL 与默认 branch（`main`）。
- `tools/android/bundled-compat-release.json`：默认发行 APK 的固定官方 tag。
- `tools/android/bundled-compat-packs.json`：legacy 内置兼容包列表（`compat/v0.103.2`、`compat/v0.106.1-beta`、`compat/v0.107.0-beta`）。
- `port-mod/targets/active/*/target.json`：flat matrix target 描述（target id、支持版本、`steam_branch`、`ReferenceFlavor`、compile constants、原版引用来源、单字符串或数组形式的 `sts2_dll_sha256`）。停止维护旧版本时移到 `targets/archived/`。
- `port-mod/compat_manifest.*.json`：legacy schema 1 manifest（旧发布包或诊断包用）。
- `port-mod/refs/original*/`：仅保留 README 占位；构建脚本优先使用 `.env` 引用目录，不依赖提交到仓库的个人 symlink。
- `port-mod/tools/build-compat-matrix.sh`：单 checkout 构建 schema 2 family full compat 包（`matrix` 模式调用）。
- `port-mod/tools/publish-compat-release.sh` & `port-mod/tools/compat-release-signing.py`：本机编译全量 active matrix、Ed25519 签名、合并历史索引（最近最多 15 条）并复核后才 `gh release create` 发到 `ModinMobileSTS/sts2-android-compat`；`--dry-run` 不上传。仅发布 schema 2 full family（不含离线兜底 / 商业原版）。
- `tools/android/stage-bundled-compat-artifacts.sh`：APK 打包默认入口，一次清理 `android/assets/compat_packs/*.zip` 后 stage full compat family 包和 offline bootstrap 包。
- `tools/android/stage-signed-compat-release.py`：默认 `release` 模式的下载/验签/staging。只用 `CompatPackReleaseTrust.java` 字面量公钥表和 `port-mod/tools/compat-release-signing.py` 的共同验证逻辑；官方 HTTPS 与重定向白名单、tag、schema、launcher code、签名、ZIP 长度/哈希和包内完整性全部通过才原样复制。`.agent/cache/compat-releases/<tag>/` 每次复用须完整验证，拒绝失败输入、不回退 matrix；不可隐式使用干跑产物。回归：`python3 tools/android/test-stage-signed-compat-release.py -v`。
- `offline-bootstrap/tools/test-offline-contract.sh`：运行合成 API 形状测试，并对本机所有已配置的 original `sts2.dll` 做只读反射契约检查；不静态引用游戏程序集。
- `offline-bootstrap/tools/build-offline-pack.sh`：先运行上述契约检查，再构建 schema 2 `sts2-android-offline-bootstrap.zip`。

## 3. 兼容包匹配、启动绑定与离线启动层 (`offline-bootstrap`) 规则

### 3.1 `offline-bootstrap/` 独立边界

- 不读取 `port-mod/targets`、不接受 `ReferenceFlavor`、不静态引用 `sts2.dll`、不含 `STS2_TARGET_*` 分支。
- `offline-bootstrap/src/STS2OfflineBootstrap` 编译输出同名 `STS2Mobile.dll` 仅复用 patched runtime 入口 ABI；`ModelDbRuntimeContract` 按 API 形状解析无参 `ModelDb.Init()` 与默认 null `Init(Type[]?)`，显式注入集合保留原版路径，未知参数/返回语义 fail closed 拒绝接管。
- `offline-bootstrap/overlay` 打包输出最小有效 `port_compat.pck`，默认不替换游戏资源。
- schema 2 zip 形态：`compat_manifest.json` + `variants/offline-any/STS2Mobile.dll` + `variants/offline-any/port_compat.pck` + `SHA256SUMS`。manifest 必须声明 `pack_kind=offline-bootstrap`、`match_mode=offline-wildcard`、`versions=["*"]`；当前 `compat_version=0.2.0-dev`、`probe_contract=offline-bootstrap-v2`。
- Java 安装校验**只允许**这种受限 offline 包使用 `*`；普通 schema 1/full compat 包出现版本或 SHA 通配符应拒绝安装。
- wildcard 不是未来版本兼容认证：运行时原子写 `<files>/launcher/offline-bootstrap-probe.json`，状态依次为 `starting / patches_installed / modeldb_initializing / ready`（仅真实 ModelDb two-phase 完成后才标记 `ready`）或终态 `unsupported_api / apply_failed / runtime_failed`。ADB 自动化 `status` 同时输出原始 `offline_bootstrap_probe`。

### 3.2 匹配评分与启动前校验

- 按 payload manifest 的 `sts2_dll_sha256` 与 `release_info.version` 匹配；schema 1 优先 `target_game.version`，也支持 `supported_versions`/`compatible_versions`/`versions`；schema 2 展开 `targets[]`。`sts2_dll_sha256` 支持单字符串或 SHA 数组，精确匹配检查全部元素；版本页与 ADB 状态保留 legacy 主 SHA 和完整 SHA 数组。
- **评分顺序**：任一精确 dll sha → target 主版本 → manifest 显式支持版本 → offline bootstrap wildcard。同等精确命中优先推荐 schema 2 family 包；offline bootstrap 只在没有任何 full compat 包命中当前 payload 时自动推荐，且 probe v2 已记录相同 `pack_id + target_id + compat_version + source zip SHA + payload version + sts2.dll SHA` 终态失败时不再自动推荐。
- **以启动配置为准，无全局 fallback**：兼容包选择以 `<files>/instances/<profile_id>/instance.json` 中的 `compat_pack_id`（schema 2 含 `compat_target_id`）为准。解析 schema 2 时要求 `compat_target_id` 存在且真实命中，不得静默回落 family 第一个 target。
- **legacy 自动迁移**：从旧 schema 1 内置包升级到 flat family 包时，安装 bundled compat pack 后会把旧 `sts2-android-compat-v0.*` 启动配置自动迁移到 `sts2-android-compat` + 对应 `compat_target_id`，不覆盖用户手动选择的非 bundled 包。
- **缺包 / 缺工件拦截**：当前配置未绑定兼容包、绑定的包已删除、schema 2 target 缺失，或 manifest/target 存在但 DLL/overlay 缺失时，先等待内置包安装完成，再弹出推荐 Bottom Sheet（先按 SHA/version 推荐最佳 full target，无 full 命中再推荐未终态失败的 offline 包）；用户显式点“使用推荐并继续”才写回 profile，也可进入“版本 → 兼容包”管理，启动器不得静默改写 profile。复制前和 Godot 入口都须重新校验，不能用版本风险确认或 `launch_prepared=true` 绕过；兼容开关关闭的显式无兼容层路径保留。回归：`CompatLaunchReadinessTest`。
- **版本不一致与离线首次风险**：已绑定包存在但版本不匹配时显示风险对话框供编辑或承担风险继续（当前不因仅 `sts2.dll` SHA 不一致硬阻止 full compat 启动）。offline bootstrap 首次启动某个 pack/version/SHA 组合时提示风险；手动选择已失败组合时显示详情并允许诊断重试。

### 3.3 自动 offline 重匹配与匹配包切换按钮

- `instance.json` 与 selected launch context / ADB 状态记录 `compat_selection_source=auto/manual/unknown`。默认推荐与“使用推荐并继续”为 `auto`；选择器显式点选（包括同一 offline 包或清空选择）为 `manual`；只改名称/存档/MOD 模式保留最新绑定和来源；缺少来源字段的旧配置及未知来源按 `unknown` 保守保留，不得猜测为 `auto` 或覆盖用户手动绑定。
- 仅当前 `auto` 绑定的 offline wildcard 可在出现完整且按 SHA/version 命中的 full target 后自动升级；内置安装完成、外部包导入、重选配置、复用默认配置与启动前均重查，同步 selected context / compat 诊断，不重选已有 full 包。回归：`AutomaticOfflineCompatSelectionTest`。
- 离线风险确认/失败详情对话框的正文下方，若存在按现有规则命中且 DLL/overlay 完整的 full target，显示带支持版本的“发现匹配兼容包 / 切换并继续启动”按钮；点击复用推荐应用流程更新当前 profile 的 pack/target、来源 `auto` 和 selected context 后重走 `launchGame()` 校验，不为离线包写入批准；无 full 匹配时隐藏。提示正文只说明当前配置绑定离线兜底，不得断言当前没有匹配 full 包。

## 4. 官方兼容包 OTA 与内置包防降级

- **传输与验签信任边界**：
  - `CompatPackReleaseTrust` 固定索引与 ZIP 的官方仓库 URL；OkHttp 仅允许 HTTPS 及精确 host `github.com` / `objects.githubusercontent.com` / `release-assets.githubusercontent.com`（最多 5 跳）；不走 GitHub REST，不加镜像代理、不改写 URL，遵循 Android 系统网络设置（HTTP 代理走 HTTPS `CONNECT` 隧道）。
  - `CompatPackReleaseVerifier` 使用已有 bcprov 的轻量级 Ed25519，不注册 JCA provider；空公钥表、未知 key id、坏签名 fail-closed。
  - 缓存索引每次读盘重验，静默冷却 6 小时，ETag 304 仅复用已验签索引；404 视为暂无发布。整包 SHA-256、包内清单、所有 variant 与 `min_launcher_version_code` / schema 全部通过后才替换目标目录。`github_release` 来源记录 tag/revision/URL/key id/ZIP hash。
  - 缺包 Sheet、离线确认/失败 Dialog、“版本 → 兼容包”复用现有滚动容器；无本地 full 命中时允许显式下载并继续，后台检查不安装、不弹窗。
- **弹窗主动强刷**：缺包或离线兜底弹窗的在线区可用时，若无进行中的检查、未报告信任公钥未配置且缓存无当前 payload 的可安装推荐，打开弹窗主动强刷索引；同一 Activity 用 `elapsedRealtime()` 做 45 秒防抖，不影响静默冷却或管理页手动刷新。
- **发布版本与密钥**：
  - [v0.8.0](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.0)（revision 800）用于 OTA 联调；[v0.8.1](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.1)（801）新增 v0.115.0；[v0.8.2](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.2)（802）随 v0.1.16 发行，支持双运行时；[v0.8.3](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.3)（803）仅热修 RitsuLib 战斗卡顿。
  - [v0.8.4](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.4)（804）随 v0.1.16-fix 发行，保留 v0.8.3 的修复和全部 12 个 target。LT / RT 松开判定由兼容包修复，按键和轴映射需配套新版 APK。
  - [v0.8.5](https://github.com/ModinMobileSTS/sts2-android-compat/releases/tag/v0.8.5)（805）单独通过 OTA 发布，修复 CoreCLR 复数文本、低缩放先古事件背景露边和战斗预热线程启动失败。最低安装 versionCode 为 115；未内置 `sts2-compat-release-v1` 公钥的旧 APK 不信任索引。仅更新兼容包不会给旧 APK 增加运行时。
  - `.env` 中 `COMPAT_RELEASE_SIGNING_KEY_FILE` 指向仓库外 Ed25519 PEM 私钥（`COMPAT_RELEASE_SIGNING_KEY_ID` 默认 `sts2-compat-release-v1`），与 APK keystore 无关；仅公钥进入 `CompatPackReleaseTrust`，轮换见 `doc/build/building-and-packaging.md` §6.1。
  - `COMPAT_PACK_BUILD_MODE` / `compat.pack_build_mode` 支持 `release`（默认，需 Python `cryptography`，不需私钥）、`matrix`（编未发布源码）或 `legacy`（诊断）；`COMPAT_BUNDLED_RELEASE_TAG` / `compat.bundled_release_tag` 可覆盖固定 tag（`latest` 须显式选用）；离线用 `COMPAT_BUNDLED_RELEASE_DIR` / `compat.bundled_release_dir` 指定签名三件套目录。显式环境变量优先于 `.env` / `local.properties`。
- **内置包防降级**：
  - 相同 ZIP SHA 跳过；双方有正 `compat_revision` 优先比整数，否则比 SemVer。
  - 准备/启动/默认“安装内置”只在内置严格更新时覆盖完好的在线、SAF 或未知来源包；已有内置包同版本可随不同 ZIP 更新，禁止降级；缺工件可修复，显式 force 独立于默认路径。
  - 安装即使跳过也必须继续 legacy 迁移与 `auto` offline 重匹配；在线安装后同步两份 selected JSON，不静默替换 `manual` / `unknown` 离线绑定。
- **回归**：`CompatPackOnlineUiTest`、`CompatPackReleaseSecurityTest`、`CompatPackBundledDowngradeProtectionTest`、`CompatPackRemoteUpdateFlowTest`、`AutomaticOfflineCompatSelectionTest`、`CompatLaunchReadinessTest`、`ModalScrollingTest`、`python3 port-mod/tools/test-compat-release-signing.py`、`python3 tools/android/test-stage-signed-compat-release.py -v`。

## 5. 构建入口、Compile Gate 与新增 Target Checklist

### 5.1 构建与 staging 入口

```bash
# 1. APK 打包默认入口：验签内置官方 full family + 构建 offline bootstrap
tools/android/stage-bundled-compat-artifacts.sh

# 2. 单独 stage full compat 包（默认 release；调试本地未发补丁加 COMPAT_PACK_BUILD_MODE=matrix）
tools/android/stage-bundled-compat-packs.sh
COMPAT_PACK_BUILD_MODE=matrix tools/android/stage-bundled-compat-packs.sh
COMPAT_PACK_BUILD_MODE=legacy tools/android/stage-bundled-compat-packs.sh   # 仅回退诊断

# 3. 当前 checkout legacy fallback 构建（默认 REFERENCE_FLAVOR=original-v0.115.0）
tools/android/build-port-mod.sh

# 4. submodule 内单独调试 matrix 或 legacy schema 1 包
(cd port-mod && ./tools/build-compat-matrix.sh --target v0.115.0)
(cd port-mod && ./tools/build-compat-matrix.sh)
(cd port-mod && ./tools/build-compat-pack.sh)

# 5. 单独验证 offline bootstrap 反射合约
offline-bootstrap/tools/test-offline-contract.sh

# 6. OTA Release 本地干跑
port-mod/tools/publish-compat-release.sh --dry-run
```

### 5.2 Compile Gate 命令

检查是否误依赖旧 Android port 改过的 `sts2.dll`，按目标使用对应 `REFERENCE_FLAVOR`：

```bash
REFERENCE_FLAVOR=original          tools/android/build-port-mod.sh  # v0.103.x
REFERENCE_FLAVOR=original-v0.106.1 tools/android/build-port-mod.sh  # v0.106.1 beta
REFERENCE_FLAVOR=original-v0.107.0 tools/android/build-port-mod.sh  # v0.107.0 beta
REFERENCE_FLAVOR=original-v0.107.1 tools/android/build-port-mod.sh  # v0.107.1 stable
REFERENCE_FLAVOR=original-v0.108.0 tools/android/build-port-mod.sh  # v0.108.0
REFERENCE_FLAVOR=original-v0.109.0 tools/android/build-port-mod.sh  # v0.109.x (指向 v0.109.1)
REFERENCE_FLAVOR=original-v0.110.0 tools/android/build-port-mod.sh  # v0.110.x (指向 v0.110.1)
REFERENCE_FLAVOR=original-v0.111.0 tools/android/build-port-mod.sh  # v0.111.0 & v0.111.1 stable
REFERENCE_FLAVOR=original-v0.113.0 tools/android/build-port-mod.sh  # v0.113.x (指向 v0.113.1)
REFERENCE_FLAVOR=original-v0.114.0 tools/android/build-port-mod.sh  # v0.114.0
REFERENCE_FLAVOR=original-v0.115.0 tools/android/build-port-mod.sh  # v0.115.0 (当前默认)

# 裸跑 dotnet 时显式传入 .env 中的引用目录
"$DOTNET_BIN" build port-mod/STS2AndroidPortCompat/STS2Mobile.csproj \
  -p:ReferenceFlavor=original-v0.115.0 \
  -p:DefineConstants=STS2_TARGET_1130 \
  -p:CompatReferenceDir="$STS2_ORIGINAL_V1150_REFERENCE_DIR" -v:q
```

`ReferenceFlavor=runtime`（默认 MSBuild 属性）引用旧 launcher runtime，仅适合快速编译；正式兼容分支必须通过对应 original gate。

### 5.3 新增游戏版本 / Target Checklist

1. 用 `tools/port_mod_ast_audit.py` 对比旧/新 GDRE C# 源码并映射 `port-mod` 触达点（报告放 `.agent/reports/`，不提交）。
2. 更新 `.env.example` 中的 original reference 配置说明或 `ReferenceFlavor` 映射。
3. 新增 `port-mod/targets/active/<target_id>/target.json` 及必要的 target adapter/capability 或极少量条件编译。
4. 跑完整 `port-mod/tools/build-compat-matrix.sh` 与相关回归（v0.113+ 宝箱/渲染合约需同时覆盖 `FramePreparation.Tests` 的 `-p:Sts2Target1130=true -p:TreasureHolderLayoutShape=true` 与旧形状）。
5. 同步本文件与 `doc/architecture/project-structure.md` 的版本矩阵，并至少完成一次 `COMPAT_PACK_BUILD_MODE=matrix` importer APK 构建验证。
6. 只有需保留 schema 1 旧发布包对照时，才额外维护 `compat/*` legacy 分支、`compat_manifest.*.json` 与 `tools/android/bundled-compat-packs.json`。
7. 正式发布官方兼容包时递增 `compat_revision`、明确 `min_launcher_version_code` 并经 `publish-compat-release.sh` 签名发布新 tag，再更新 `tools/android/bundled-compat-release.json` pin，不得就地重打已发布 ZIP。
