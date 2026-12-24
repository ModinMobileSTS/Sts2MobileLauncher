# doc/ 文档索引

`doc/` 是本仓库的长期、公开项目文档入口。新增功能、修改构建流程、调整兼容包/版本模型时，应优先更新这里和根目录 `README.md` 中的用户可见说明。

changelog 主要用于记录 agent 修改过程、验证流水和本地接力信息，不再放在公开仓库中；已迁移到 ignored 的 `.agent/agent-docs/changelog/`。旧 `docs/` 历史 diff/validation 资料也已迁移到 ignored 的 `.agent/historical-backup/docs/`。

## 文档地图

- [`agent/`](agent/)：编码代理与维护者专题护栏（从根目录 `AGENTS.md` 拆出的子系统防回退约束、版本矩阵备忘与回归清单）：
  - [`agent/compat-versions-and-ota.md`](agent/compat-versions-and-ota.md)：版本矩阵、compile gate、兼容包匹配、OTA 验签与 `offline-bootstrap`。
  - [`agent/android-shell-ui-input.md`](agent/android-shell-ui-input.md)：启动器页面、弹窗滚动、全键盘/悬浮鼠标、工具页/编辑器/日志助手、快捷面板与 `GodotApp`。
  - [`agent/steam-payload-and-mods.md`](agent/steam-payload-and-mods.md)：Payload 导入、私有目录与 `HOME`、Steam 登录/下载/云存档、WebDAV、快照、创意工坊与 `ModInstallStore`。
  - [`agent/port-mod-runtime-core.md`](agent/port-mod-runtime-core.md)：`port-mod` staging、Harmony/Cecil、`DeferredModPatchQueue`、`ModelDbInitPatch`、MOD、LAN & `BionicSteam`、统一 `legacy 注入` 清单。
  - [`agent/port-mod-rendering-input-audio.md`](agent/port-mod-rendering-input-audio.md)：`MobileInputPolicy`、移动端 UI/布局、预加载/VFX 池/Spine 副本/`RenderReplicaWarmup`、Shader/Maleoon、音频与窗口显示约束。
  - [`agent/build-runtime-and-verification.md`](agent/build-runtime-and-verification.md)：Gradle/签名、runtime 二进制修补、打包红线、常用检查命令与 Smoke Test。
- [`architecture/project-structure.md`](architecture/project-structure.md)：仓库结构、目录职责、运行时私有目录、版本/兼容包模型。
- [`build/building-and-packaging.md`](build/building-and-packaging.md)：本地环境、构建脚本、导入版/直装版 APK、兼容包打包。
- [`build/adb-automation-debugging.md`](build/adb-automation-debugging.md)：连接 ADB 设备后的自动化调试、安装、导入、启动、日志和性能采集脚本。
- [`build/local-configuration.md`](build/local-configuration.md)：`.env` / `local.properties` 本地配置、路径迁移和 CI 配置建议。
- [`runtime/compat-pack-loading-flow.md`](runtime/compat-pack-loading-flow.md)：Android 兼容包、`STS2Mobile.dll`、`port_compat.pck` 与普通 MOD 的详细加载流程。
- [`runtime/vulkan-descriptor-pool-recovery.md`](runtime/vulkan-descriptor-pool-recovery.md)：Vulkan 描述符池碎片化的原生源码恢复补丁、应用/撤销、行为回归与实际运行库集成边界。
- [`modding/mod-and-compat-notes.md`](modding/mod-and-compat-notes.md)：普通用户 MOD 管理、兼容补丁开发、分支/compile gate 注意事项。
- [`modding/offline-mod-validation.md`](modding/offline-mod-validation.md)：开发机离线 MOD 验证流程、合成回归、Cecil 静态检查、真实 Loadout 工厂 smoke 与 Godot/Android 验证边界。
- [`plan/`](plan/)：长期设计计划或已落地方案的维护 checklist；一次性 agent 调查上下文、review/scout 记录不要放入这里，应放入 ignored 的 `.agent/`。

## 维护规则

1. **用户可见说明进公开文档**：新增/调整功能时，同步更新 `README.md` 和对应 `doc/` 页面。
2. **agent changelog 不入库**：每次修改的 changelog 写到 `.agent/agent-docs/changelog/YYYY-MM-DD-主题.md`；不要新建 `doc/changelog/`，也不要 `git add -f` `.agent/`。
3. **保持根 `AGENTS.md` 精简**：根 `AGENTS.md` 只维护全局红线、高层目录、高频命令与路由表（控制在 15 KB 内）；各子系统的防回退不变量、版本备忘与回归清单同步到对应的 `doc/agent/*.md`，不要直接把长段落塞进根 `AGENTS.md`。
4. **构建与打包流程变化**：更新 `doc/agent/build-runtime-and-verification.md` 与 `doc/build/building-and-packaging.md`。
5. **目录/版本/兼容包模型变化**：更新 `doc/agent/compat-versions-and-ota.md`（或对应 `doc/agent/` 文档）与 `doc/architecture/project-structure.md`。
6. **MOD/兼容层加载流程变化**：更新 `doc/agent/port-mod-*.md`、`doc/runtime/compat-pack-loading-flow.md` 与 `doc/modding/mod-and-compat-notes.md`。
7. **第三方来源同步**：直接引用资源、改编/参考开源仓库实现或新增依赖时，同步更新根目录 `THIRD_PARTY_LICENSES.md`；用户可见说明同步到 `README.md`。
8. **不要写入商业游戏内容**：文档可以记录本地路径类别、版本号、hash 摘要与构建命令，但不能复制游戏资源、完整 payload、账号 token 或私钥。
9. **生成产物不入库**：`android/assets/compat_packs/*.zip`、`.agent/`、runtime、payload、APK 等均为本地生成/私有内容，不应提交。
10. **构建验证**：完成用户要求的代码/资源改动后，按 `AGENTS.md` 要求执行 `tools/package/build_importer_apk.sh`，除非纯文档改动、用户明确要求不构建或环境缺失。
