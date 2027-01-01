# AGENTS.md

面向编码代理与维护者的**全局总纲与文档路由**（本文件常驻注入，必须保持精简）。
最后同步：2026-12-24。

> **反膨胀硬规则（必守）**：本文件只保留全局红线、架构概览、高频命令与路由表，**严禁**把单个功能的实现细节、UI 像素参数、长段防回退说明或逐项回归清单直接追加到本文件（目标体积保持在 **15 KB 以内**，避免被代理上下文截断）。新增或变更模块级工程不变量、版本备忘与回归入口时，请写入下方路由表对应的 `doc/agent/*.md`；用户可见说明同步到 `README.md` / `doc/`；每次修改流水写入不提交的 `.agent/agent-docs/changelog/`。

## 0. 全局红线

- **工程边界**：本仓库是 **Slay the Spire 2 Android 重构移植/启动器工程**，不是完整游戏源码仓库。**严禁提交**用户游戏 zip、解压后的完整 payload、original/reference DLL、大型 Godot/Mono runtime、keystore、兼容包 Ed25519 私钥、账号 token、商业游戏资源或 `.env` / `local.properties` / `.agent/`。
- **Gradle 根在 `android/`**：不是传统 Android Studio `app/` 结构；容器系统 Java 可能只是 JRE，执行 Gradle 请用 `tools/android/gradle-with-s2-env.sh`，打包请用 `tools/package/*.sh`，不要裸跑 Gradle。
- **寻找原版代码与本地参考输入**：统一从根目录 `.env` 与 `local.properties` 读取（模板见 `.env.example` / `local.properties.example`，由 `tools/env/load-local-config.sh` 加载）。
- **`port-mod/` 是 git submodule**（<https://github.com/ModinMobileSTS/sts2-android-compat>，默认跟踪 `main`）：不要把它当父仓库普通目录混合提交；先在 `port-mod` 内提交，再更新父仓库指针。正式发行 APK 使用 `release` 模式验签后原样内置 `tools/android/bundled-compat-release.json` 固定的官方 schema 2 full family ZIP，不得用本地 `matrix` 包替代签名发行包；`legacy` 多分支模式仅用于回退诊断。
- **`offline-bootstrap/` 是严格独立边界**：不读取 `port-mod/targets`、不接受 `ReferenceFlavor`、不静态引用 `sts2.dll`、不含 `STS2_TARGET_*` 分支；输出 `sts2-android-offline-bootstrap.zip`，仅在没有任何 full compat 包按 SHA/version 命中时作为最低优先级 fallback，未知 API 语义 fail closed。
- **文档同步与本地 Changelog**：
  - 用户可见/长期说明更新 `README.md` 与 `doc/`；
  - 工程防回退护栏、版本矩阵备忘与回归清单更新对应 `doc/agent/*.md`；
  - 每次可见行为或维护规则变更在 ignored 的 `.agent/agent-docs/changelog/YYYY-MM-DD-简短主题.md` 新增记录（不提交，不要建 `doc/changelog/`）；
  - 新增直接引用资源、改编第三方仓库实现或新增依赖时同步 `THIRD_PARTY_LICENSES.md` 与 `README.md`。
- **发布流程红线**：启动器“按 release 流程”默认只执行[网盘内测阶段](doc/build/building-and-packaging.md#0-启动器发布先内测再公开)：构建导入版与直装版并上传到两个网盘各自的版本文件夹，每盘只私发一个无提取码文件夹链接（夸克永久、钛盘 `model=2`），此阶段不打 tag、不发 GitHub Release；等用户明确确认内测通过后再用同一导入版发 GitHub Release。默认始终是 ARM64；仅 GitHub 正式阶段可按[独立流程](doc/build/building-and-packaging.md#x86-64)追加 x86_64 导入版，不进网盘、不做直装。网盘目录与 CLI 命令见本地 `.agent/agent-docs/release-process.md`。

### 编码代理开发节奏

1. **开工先协调**：默认同一工作区可能有多个代理。先查看父仓库和 `port-mod/` 的 HEAD、暂存区及工作区改动，再与并行代理约定各自负责的文件或代码段。遇到重叠先协商由一人整合；发现文件有新改动时，基于最新内容继续，禁止覆盖、回滚或收起他人的改动。
2. **按改动验证**：运行相关检查；代码或资源改动默认再打包 APK（纯文档改动或用户明确要求跳过构建时除外）。**除非用户另有要求，每次打包只交付导入版 `./dist/sts2-re-importer.apk`**。按下方命令从 `port-mod/` 当前工作区最新源码编译完整兼容包（`matrix`），同时内置 CoreCLR 和 Mono 双运行时（`dual`）。缺少构建输入时不得退回旧兼容包或单运行时。共用同一工作区时，先协调好顺序，串行执行 runtime 同步、Gradle 测试和 APK 打包。**仅在用户明确要求时才用模拟器验证**，不自动启动或连接已有模拟器。
3. **完成即本地提交**：每次修改（含纯文档）验证通过后，除非用户明确要求不提交，直接 commit，不等再次确认。提交前核对差异，按文件或变更块只选本次任务的内容，不夹带他人已暂存或未暂存的工作；涉及 `port-mod/` 时先提交子模块，再核对并提交父仓库指针。回复列出提交短哈希和验证结果，未经用户要求不 push。

## 1. 四层架构速览

1. **Android shell / launcher（`android/`）**：默认入口为 `GameSettingsActivity`（非直接进游戏），负责首次向导、本地归档/Steam 下载导入、启动配置与兼容包管理、本地快照/Steam Cloud/WebDAV、MOD 管理、日志/文件/编辑器工具、启动 `GodotApp`。Java package 保持 `com.godot.game`，`applicationId` 为 `com.megacrit.sts2re`。
2. **原版游戏 payload**：用户本地导入或 SteamPipe 下载到 `<files>/payloads/<payload_id>/game/`；多配置位于 `<files>/instances/<profile_id>/instance.json`，切换只改指针、不复制 PCK，支持全局或隔离存档/MOD 与按配置独立绑定兼容包（无全局选中包 fallback）。
3. **Android 兼容包（`port-mod/`）**：`STS2AndroidPortCompat` 输出 `STS2Mobile.dll`，`overlay` 输出 `port_compat.pck`。schema 2 family 包形态为 `compat_manifest.json` + `variants/<target_id>/{STS2Mobile.dll,port_compat.pck}` + `SHA256SUMS`；由 runtime 在游戏早期加载，不是普通用户 MOD。
4. **通用离线启动层（`offline-bootstrap/`）**：输出同名 `STS2Mobile.dll` + 最小有效 `port_compat.pck`（`pack_kind=offline-bootstrap`、`match_mode=offline-wildcard`、`versions=["*"]`、`probe_contract=offline-bootstrap-v2`），仅作无 full 命中时的最低优先级兜底。

## 2. 模块护栏与文档路由表（改动前必读）

修改任何具体模块前，**先读取对应的 `doc/agent/*.md`**，以免破坏已有防回退不变量或漏跑回归测试：

| 你要修改 / 排查的领域 | 必读 Agent 护栏文档 | 配套公开文档 |
| --- | --- | --- |
| 游戏版本矩阵、新增 target、compile gate、兼容包匹配、自动 offline 重匹配、OTA 验签、防降级、`offline-bootstrap` | [`doc/agent/compat-versions-and-ota.md`](doc/agent/compat-versions-and-ota.md) | [`doc/architecture/project-structure.md`](doc/architecture/project-structure.md), [`doc/build/building-and-packaging.md`](doc/build/building-and-packaging.md) |
| Android 启动器页面、BottomSheet/Dialog 滚动、全键盘/悬浮键盘/悬浮鼠标、文件/日志/Sora 编辑器/日志助手、快捷面板与 DevTools、高刷/竖屏/GLES 缓存、`GodotApp` 桥、`settings.save` 协议 | [`doc/agent/android-shell-ui-input.md`](doc/agent/android-shell-ui-input.md) | [`doc/architecture/project-structure.md`](doc/architecture/project-structure.md) |
| 本地归档/加密 ZIP、Payload 导入与 Sentry PCK patch、私有目录与原生 `HOME`/`tmp`、Steam 登录事务/下载/Manifest、Steam Cloud/WebDAV/快照、Workshop/尖塔补给站/Nexus、`ModInstallStore` 与 manifest 安全 | [`doc/agent/steam-payload-and-mods.md`](doc/agent/steam-payload-and-mods.md) | [`doc/modding/mod-and-compat-notes.md`](doc/modding/mod-and-compat-notes.md), [`doc/plan/steam/steam-login-download-cloud-plan.md`](doc/plan/steam/steam-login-download-cloud-plan.md) |
| `port-mod` 启动 staging、Harmony/Cecil custom modifier、`DeferredModPatchQueue`、`ModelDbInitPatch`、`ModLoaderPatches`、`BaseLibCompatPatches`、LAN & `BionicSteam`、统一 `legacy 注入` 清单、MOD 兼容性排查 | [`doc/agent/port-mod-runtime-core.md`](doc/agent/port-mod-runtime-core.md) | [`doc/runtime/compat-pack-loading-flow.md`](doc/runtime/compat-pack-loading-flow.md), [`doc/modding/offline-mod-validation.md`](doc/modding/offline-mod-validation.md) |
| `port-mod` 键鼠触屏自动切换 (`MobileInputPolicy`)、表情/Tooltip/商店/低缩放布局、预加载/VFX 池/Spine 副本/`RenderReplicaWarmup`、资源保护、Shader/Maleoon、FMOD 音频与后台静音、窗口显示与生命周期 | [`doc/agent/port-mod-rendering-input-audio.md`](doc/agent/port-mod-rendering-input-audio.md) | [`doc/runtime/compat-pack-loading-flow.md`](doc/runtime/compat-pack-loading-flow.md) |
| Gradle/SDK/签名方案、runtime 二进制同步与修补（FMOD/Godot 输入池/MonoMod corlib/Mono 内存）、APK/优化本体打包、Git 产物注意、常用检查命令、ADB 调试与 Smoke Test | [`doc/agent/build-runtime-and-verification.md`](doc/agent/build-runtime-and-verification.md) | [`doc/build/building-and-packaging.md`](doc/build/building-and-packaging.md), [`doc/build/local-configuration.md`](doc/build/local-configuration.md), [`doc/build/adb-automation-debugging.md`](doc/build/adb-automation-debugging.md) |

## 3. 顶层目录速览

```text
s2_re/
  AGENTS.md                  # 本文件：全局总纲与文档路由
  README.md / LICENSE / THIRD_PARTY_LICENSES.md
  android/                   # Android shell + Godot Gradle 工程根（含 steam-protocol / steam-content 子模块）
  port-mod/                  # git submodule: ModinMobileSTS/sts2-android-compat（full 兼容补丁 + targets/active/*）
  offline-bootstrap/         # 独立通用离线启动层（不静态引用 sts2.dll）
  tools/
    android/                 # 环境 loader、Gradle 封装、runtime 同步与二进制修补、compat staging、矢量图标生成
    package/                 # importer/direct APK 打包、payload 校验、优化本体重导出、APK 签名校验
    debug/                   # sts2-adb-debug.sh 自动化调试与 logcat/Perfetto 采集
    deps/ / diff/ / env/ / git/
    port_mod_ast_audit.py    # 新旧游戏版本 C# AST 差异审计与 port-mod 触达映射
  doc/                       # 公开文档（architecture/ build/ modding/ runtime/ plan/）与 agent/ 专题护栏
  dist/                      # 本地构建输出（gitignore）
  .agent/                    # 本地草稿/报告/worktree/参考 clone/agent-docs/changelog/历史备份（gitignore）
```

完整目录与 `<files>/` 私有运行时目录结构分别见 [`doc/architecture/project-structure.md`](doc/architecture/project-structure.md) 与 [`doc/agent/steam-payload-and-mods.md`](doc/agent/steam-payload-and-mods.md#2-应用私有目录约定与原生-home--tmp)。

## 4. 高频命令速查

```bash
# 首次初始化本地配置
cp .env.example .env && cp local.properties.example local.properties

# 默认构建：最新本地兼容包 + 双运行时。在仓库根目录执行；其他工作区按实际位置替换
# STS2_NATIVE_ROOT（需含 out/dual-godot 和 out/mono，首次准备见 doc/build/building-and-packaging.md#coreclr）。
STS2_NATIVE_ROOT="$PWD/.agent/dual" COMPAT_PACK_BUILD_MODE=matrix STS2_NATIVE_MODE=dual \
  IMPORTER_DIST_APK=./dist/sts2-re-importer.apk tools/package/build_importer_apk.sh

# 仅在用户指定直装版时使用（正式发行另按发布流程）
STS2_NATIVE_ROOT="$PWD/.agent/dual" COMPAT_PACK_BUILD_MODE=matrix STS2_NATIVE_MODE=dual \
  tools/package/build_direct_apk.sh "/path/to/SlayTheSpire2.zip"

# 单独构建并暂存最新本地兼容包
COMPAT_PACK_BUILD_MODE=matrix tools/android/stage-bundled-compat-packs.sh

# Java 编译检查 & Android 单元测试
tools/android/gradle-with-s2-env.sh :compileMonoDebugJavaWithJavac
tools/android/gradle-with-s2-env.sh testMonoReleaseUnitTest

# 同步大型 runtime & 修补 staged AAR/MonoMod
tools/android/sync-runtime-from-references.sh

# 巡检父仓库与 port-mod submodule HEAD/分支/脏状态
tools/git/report-heads.sh

# 按需使用 ADB 构建安装、查询状态与启动采集；模拟器仅限用户明确要求时使用
tools/debug/sts2-adb-debug.sh build-install
tools/debug/sts2-adb-debug.sh status --pull
tools/debug/sts2-adb-debug.sh launch --mode perf --preload aggressive --logcat-duration 45 --perfetto 45 --pull
```

完整 compile gate、合成回归、AST 审计与 Smoke Test 清单见 [`doc/agent/compat-versions-and-ota.md`](doc/agent/compat-versions-and-ota.md#5-构建入口compile-gate-与新增-target-checklist) 与 [`doc/agent/build-runtime-and-verification.md`](doc/agent/build-runtime-and-verification.md#5-常用检查与回归命令汇总)。
