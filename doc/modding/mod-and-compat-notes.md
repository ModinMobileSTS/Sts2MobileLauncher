# 普通 MOD 与 Android 兼容包维护说明

## 1. 两类“MOD”不要混淆

本项目里有两类扩展：

1. **Android compat pack**
   - 由 launcher/Godot runtime 早期加载。
   - 包含 `STS2Mobile.dll` 与 `port_compat.pck`。
   - 负责 patch 平台、路径、设置、输入、shader、LAN、普通 MOD loader。
   - 不放在 `<files>/mods`，不由原版 `ModManager` 作为普通 MOD 加载。
2. **普通用户 MOD**
   - 用户安装到当前 launch profile 解析出的 MOD 目录：全局模式为 `<files>/mods/`，隔离模式为 `<files>/instances/<profile_id>/mods/`。
   - 由被 compat pack patch 后的原版 `ModManager` 扫描、排序和加载。
   - 是否启用由当前 profile 的 `settings.save` 中的 MOD 设置/附加设置页控制。

## 2. 普通 MOD 目录和 manifest

当前普通 MOD 根目录由“版本”页选中的 launch profile 决定：

```text
# mods_mode=global
<files>/mods

# mods_mode=isolated
<files>/instances/<profile_id>/mods
```

`ModLoaderPatches` 会通过 `AppPaths.ModsDir` 递归扫描该目录。为兼容当前 PC `ModManager` 的 manifest 规则，会把：

```text
mod_manifest.json
```

运行时规范化为：

```text
<ModId>.json
```

并添加 `android_generated_manifest_alias=true`，必要时删除重复的 `mod_manifest.json`。

需要直接打开游戏主 PCK 的 MOD，可以从 `OS.GetCmdlineArgs()` 查找以 `--main-pack=` 开头的参数，取前缀后的完整路径。该路径指向当前启动配置的游戏本体；不要从 `OS.GetExecutablePath()` 推算，也不要把 PCK 所在目录当作 MOD 根目录。

### 2.1 原生用户目录与 MOD 自有配置

启动器在 `Sts2Application.onCreate()`、Godot/Mono 启动之前，通过 `AndroidRuntimeEnvironment` 将原生进程环境变量 `HOME` 设为应用私有 `<files>`，先创建并写探测 `<files>/.config/`；现有 `TMPDIR` / `TMP` / `TEMP` 继续指向 `<files>/tmp/`。HOME 与 temp 分别初始化，HOME 失败不会阻止 temp 配置，后续启动准备或 Godot Activity 入口可重试未完成的部分。成功配置在同一进程内复用，不跟随启动配置切换。

当前打包的 Mono 用 `HOME/.config` 解析 `Environment.SpecialFolder.ApplicationData`，不读取 `XDG_CONFIG_HOME`。因此直接使用这一标准 .NET API 的普通 MOD 不再向 Android 系统用户目录 `/data/.config` 写入；例如 Colorless Run 0.9.0 的配置与日志分别位于：

```text
<files>/.config/SlayTheSpire2/ColorlessRun.json
<files>/.config/SlayTheSpire2/logs/mod_log.txt
```

这是启动器的通用运行环境兼容，不修改 MOD DLL，也不需要扩大存储权限。该目录为应用级共享 MOD 数据，不自动继承 `save_mode=isolated`，不改变原版游戏存档的 profile 路径，也不自动纳入存档快照/云同步。Mono 会缓存环境与特殊目录；MOD 静态构造失败的旧进程必须退出并重新启动，不能仅返回设置页后在同一进程重试。这一措施只解决标准用户目录问题，不保证某个 MOD 的其他 API、资源或玩法已经兼容 Android。

## 3. MOD 管理界面与导入冲突处理

`ModsPage` 采用紧凑 Material 3 顶栏：顶部为 MOD 总开关和药丸搜索框，导入、分组、创意工坊、排序、筛选、MOD 方案入口统一放在可横向滚动的 Chip 操作组中。NexusMods 商店 Activity 仍保留在工程内，但主 MOD 页入口暂时隐藏。

打开 MOD 页即可输入搜索词。首次扫描时列表区留空，扫描完成后分组和卡片一起淡入；关闭系统动画时直接显示。重新扫描时，原列表留在当前位置，扫描完成后再开放编辑。滚动、搜索和筛选不会重播入场动画。

本地 MOD、工坊浏览、下载管理分别记住卡片布局。自动模式按可用宽度分栏，也可手动选列表或网格；空间不足时仍使用单列。本地 MOD 页用搜索栏图标切换，网格中分组标题和展开详情占整行。展开卡片可查看本地安装、更新日期：更新保留首次安装时间，重复导入相同内容不算更新；卸载再安装重新计时。旧安装缺少的日期、尚未更新的日期显示为 `—`。能关联到当前 MOD 目录下工坊记录的条目，可点 Steam 图标打开对应的工坊详情。

MOD 卡片默认折叠，只显示左侧拖拽手柄、名称、版本/作者和启用开关；展开后显示完整描述、分类、可点击跳转文件浏览器的清单路径（主题色+下划线）、作者、依赖、最低游戏版本，以及右下角图标按钮：选中、备注、信息、导出、删除；超长描述默认截断到 10 行并提供“显示更多”。可为每个 MOD 设置本地显示备注名（保存在 `sts2_mod_profiles` 的 `mod_notes`，只用于启动器 UI），有备注时卡片主标题显示备注名，原名显示在版本号前的元信息行中。启动器会自动探查清单 `dependencies`、`min_game_version`、`has_pck`/`has_dll` 与对应文件、以及 `settings.save` 中原版 `ModSettings.ModList` 平面手工顺序是否把被依赖 MOD 排在依赖它的 MOD 之后：有问题时该 MOD 卡片以黄色描边高亮，AppBar 标题旁显示黄色警告图标与问题 MOD 数量，点击打开 BottomSheet；问题列表按紧凑 MOD 卡片展示名称、版本/作者和逐条警告，警告正文为白色且缺失依赖等关键对象用红色高亮。若存在顺序问题，BottomSheet 提供“自动修复加载顺序”按钮（按原版 `ModManager.SortModList` 的依赖拓扑规则重写平面 `mod_list`，不改分组顺序）。MOD 列表按“前置库 / 内容模组 / 用户新建分组 / 未分组”分区，分组右侧可收起/展开。长按卡片左侧手柄可跨分组或组内拖拽排序，长按分组 header 可移动整个分组；拖拽开始会触发一次轻微震动反馈，列表中会插入半透明虚线 ghost 占位并用 LayoutTransition 平滑让位。用户新建、重命名、删除分组以及把 MOD 分到某组只会更新本地 `sts2_mod_profiles` SharedPreferences 中的 `mod_groups`、`hidden_mod_groups`、`mod_group_assignments`、`mod_group_order` 与 `mod_order`，不会创建、重命名、删除或移动 MOD 文件/目录。旧版本遗留的 `.sts2_mod_group` 标记目录仍会作为初始 UI 分组兼容读取；删除或重命名这类旧分组时只写隐藏/映射元数据，不改真实路径。游戏进程内读取的是 `settings.save` 的平面 `mod_list`，并仍会按原版 `ModManager` 再做依赖拓扑排序。

为避免大量 MOD 时列表滚动被隐藏内容拖慢，启动器只在用户首次展开卡片时创建描述、依赖、路径和操作按钮等详情 View；默认折叠卡片的 RecyclerView 绑定只更新摘要行。MOD manifest 目录遍历、JSON 解析、备注与启动配置版本读取在低优先级单线程后台执行，搜索、筛选和排序直接复用内存快照并通过差量列表更新提交，不在每次输入或切换时重新扫描磁盘。

快照同时预计算含备注/描述/依赖的归一化搜索文本、manifest 修改时间、展示分组与保存顺序的 rank 索引。搜索不再重建依赖告警、不在比较器中反复查询文件时间或线性查找排序位置；清单刷新、备注修改、启停和加载顺序修复仍会更新对应状态。拖拽立即同步内存分组/顺序快照；UI 分组调整不重新计算无关的原版加载顺序告警。

- 搜索或筛选后的拖拽按完整分组顺序做单项移动，不用可见子集覆盖保存顺序；未显示项保持相对顺序，跨组同时保留来源与目标组的隐藏项，原位或无效落点不改顺序。
- 分组拖拽的落点始终使用全局分组序号；列表前方 header 被 RecyclerView 回收后，屏内 ghost 与最终落地位置仍对应同一组。
- “区间选择”按当前实际显示的 MOD 行及手工排序计算，跳过 header、ghost 和折叠组内容；既有显式隐藏选择保留，但不作为视觉区间端点。全选/反选仍保留原先包含折叠组内已过滤条目的范围。

<a id="mod-export"></a>

**导出已安装的 MOD**：展开卡片，点右下角的下载图标；或长按卡片进入多选，在底部已选数量旁点“导出”。在系统文件选择器中选择保存位置。

- 只选一个时生成 `<MOD ID>.zip`，可直接用“导入 MOD”安装。选多个时生成一个外层 ZIP，里面每个 MOD 各有一个 ZIP，重名时自动编号。重新安装时先解压外层，再一次选中需要的内层 ZIP 导入。
- 导出当前配置下的实际文件，保留相对目录、已记录的辅助资源和本地修改。共享文件随各自所属的 MOD 导出，不自动加入依赖 MOD、存档、分组或备注。手动复制等没有安装记录的 MOD 只能导出清单和能确认归属的 DLL/PCK，请另行检查辅助资源。

导入 MOD 时，Android shell 会先把选择的归档/文件解包到 cache staging 目录并解析 manifest。如果新 manifest 的 `id` 与已安装 MOD 相同，会弹出冲突 Dialog，分别展示原 MOD 和新 MOD，用户可保留原 MOD（丢弃本次 staging）或使用新 MOD。完整归档/目录默认按下述安装记录安全更新；本地/Nexus 的同 ID Dialog 可取消“完整更新”勾选，改为补丁式覆盖。更新保留单个 MOD 的启用状态、分组、备注和顺序，不再通过卸载再安装来替换文件。

普通本地/Nexus 导入还会按 staging 到当前 MOD 根的实际相对路径预检覆盖。只有未被修改、且完全属于本次替换 MOD 的已记录文件，或无记录旧 MOD 的已知主文件，才可随同 ID 确认一起替换；修改过的文件、其他 MOD 或共享文件仍要求单独的“文件覆盖”确认。默认取消/保留已安装文件，提交时再次校验。ID/路径检查与文件哈希在后台执行，批量导入逐项重查，不复用前一项提交前的冲突快照。Workshop 仍以对应分支的 `published_file_id` item 目录为整目录替换边界。

### 3.1 安装记录、完整更新与卸载

`ModInstallStore` 将安装记录保存在 `<files>/launcher/mod-installs/<scope_sha256>/`，不放进会被游戏扫描的 MOD 目录。scope 是相对于 `<files>` 的实际 MOD 根目录；全局 MOD 共用一份记录，各隔离 profile 分开。记录包含 manifest 身份/版本、实际文件相对路径、长度、SHA-256 和归属集合，包含导入时生成的 manifest/DLL/PCK 别名。

- **完整更新**：删除仅属于本次替换 MOD、内容仍与记录一致、且新包不再提供的旧文件，包括辅助 DLL、资源与旧目录中的文件；仅裁剪空目录，不推断整个现有父目录都属于该 MOD。
- **补丁导入**：单独 DLL/文件或关闭“完整更新”的包仅覆盖，不因新包缺少某文件就删除它；已记录文件被补丁覆盖后保留归属并刷新哈希，后续完整更新/卸载仍能处理它。
- **多 MOD 包**：主文件精确归属对应 MOD，辅助文件优先归属最近的 manifest 所在目录，无法唯一判断的路径记录为共享。更新/卸载一个 MOD 不删除其他 MOD 仍持有的共享文件；明确确认跨 MOD 覆盖时转交该路径归属，旧 MOD 不能随后将其误删。
- **本地修改与未知文件**：更新时保留新包未提供的已修改旧文件并提示；未知/运行时生成文件不自动纳管或删除。卸载已记录但被修改的文件时，先在该 scope 的 `preserved/<uuid>/` 下持久备份，再从 MOD 目录移除，提示会给出备份位置。
- **升级前已有的 MOD**：没有记录时只处理 manifest、`id` / `pck_name` 对应 DLL/PCK 等已知主文件，并提示无法推断旧辅助文件。首次更新不会凭目录位置清空历史文件；有历史残留时仍需手工确认清理。新导入内容从本次开始建立记录。
- **Workshop**：整 item 替换继续移除 item 内旧内容（包括没有记录的内容）；同 ID 安装位于 item 外时，按普通完整更新规则清理已记录旧文件。item 目录与目录外清理共用文件/安装记录回滚事务，不退化为逐文件叠加。
- **中断与安全边界**：文件和安装记录由独占锁及写前回滚日志保护；未提交的事务在后续恢复时还原，已提交事务只清理日志，启动游戏前必须恢复成功。路径穿越、符号链接、文件/目录类型冲突和损坏记录拒绝继续，不按“没有记录”处理。这里验证的是进程中断恢复，不承诺突然断电时的文件系统持久性。
- **安装进行中**：启动器和 Nexus 页在后台检查当前 MOD 根目录的事务，遇忙提示等待。创意工坊的公开列表、导航和返回不等此检查；本地安装状态、下载及删除操作要等事务检查和当前目录的快照就绪。等待游戏启动时可以取消，不会中断安装。损坏的记录不当作空记录放行。
- **大 MOD 目录**：首页先显示入口，再分别读取游戏状态、Steam 状态、MOD 数量和存档大小；数据就绪后只更新对应卡片，离屏、失焦或切到后台时停止首页卡片动画。首页和 MOD 页按实际 MOD 根共享后台清单快照，不限制 MOD 嵌套深度，也不跟随符号链接。启动器内的安装、删除和文件编辑使相应快照失效；通过 ADB 等外部工具改动后，可在 MOD 页点“重新扫描已安装的 MOD”。显示快照不能用于决定覆写、卸载或放行游戏启动。

回归：`ModInstallReplacementTest`、`ModInstallStoreTest`、`ModImportSafetyTest`、`ModInstallReadinessTest`。宿主真实 ZIP/文件系统回归和跨 JVM 进程中断恢复 smoke 不代替 Android 真机更新、取消及导入 Dialog 验证。

别名安全边界：manifest 的 `id` / `mod_id` / `modId` / `ID` 与 `pck_name` 的受支持拼写只能提供文件基名，不能含目录分隔符、控制字符、Windows 路径特殊字符或单独的 `.` / `..`；不改变合法 Unicode、点号、连字符名称。导入在别名生成和冲突确认前拒绝不安全名称；启动器清单扫描及 full compat 别名扫描不跟随符号链接，Java 与 full compat 的文件别名创建/删除再次校验同目录约束。该规则只限制导入与别名文件操作，不把普通 C# MOD 变成沙箱代码。运行时回归入口为 `port-mod/tests/ModManifestAlias.Tests`。

### 2.2 导入归档格式与安全边界

从启动器选择本地游戏本体、MOD、兼容包、存档或完整备份时，普通 ZIP 直接导入；遇到 ZipCrypto 或 AES 加密的 ZIP 才弹出密码框，包括首项未加密、后续文件加密的情况。按原样输入密码（包括首尾空格），输错可直接重试，取消则停止本次导入。多选 MOD 按包询问，不跨包复用或保存密码。存档先完整解压到临时目录，再替换当前配置的存档目录；输错或取消不会清空原存档。内置包、后台下载和签名更新不弹密码框。

本体 ZIP 解压途中出错会直接停止，保留原有游戏，不再从头解压。遇到 `invalid stored block lengths` 等错误时，可先在电脑上测试压缩包完整性，再重新传输或从游戏目录重新打包。

本地 MOD、Nexus 下载和 Workshop 下载目录中如果只包含一个归档文件，启动器会把它当作一次归档导入；单个 SAF 文件也会先按内容签名/名称识别。ZIP 使用 Java 解包，其他常见格式交给 `libarchive-android`：RAR/RAR5、7z、tar 及 gzip/bzip2/xz/zstd/lz4 压缩的 tar、单流压缩文件、cab、cpio、ar、lha 和 libarchive 构建支持的其它归档格式。导入 payload 使用同一套非 ZIP 解包器，SteamPipe 已下载目录不改变。

归档只会展开到 app-private staging，并继续经过 MOD manifest、路径和文件覆盖检查。为避免归档炸弹或特殊文件逃逸，非 ZIP 归档拒绝加密条目、符号链接、硬链接、设备/套接字等特殊文件、路径穿越和超出条目/展开总量限制的输入；限制为 200,000 个条目、单文件 8 GiB、总展开 16 GiB。非 ZIP 多卷归档必须由 libarchive 能从用户选择的主文件解析；加密的非 ZIP 归档需要先在可信设备解密后再导入。归档支持是离线导入能力，不改变运行时 MOD 加载协议。


### 3.1 三星 ROM 下拉菜单字体 fallback

`AndroidFontCoveragePatches` 在原版本地化初始化后，用 `FontManager` 当前语言字体为现有控件及后续新增节点设置显式 fallback。Godot 的 `PopupMenu` 是独立 `Window`，不属于其 `OptionButton` 的普通 `Control` 子树；因此补丁也单独包装 PopupMenu 的 `font` / `font_separator` 主题字体，并在处理 `OptionButton` 时覆盖其 `GetPopup()` 下拉菜单。保留各自基底字体和已有 fallback，不复制游戏字体到 overlay；新增节点仍只走 `SceneTree.NodeAdded` 单节点处理，不在热 `Node.AddChild` 路径递归扫描。

## 4. Steam 创意工坊导入与更新记录

**浏览与详情**

- 侧栏记住普通浏览的默认排序和时间范围。这里也能切换卡片布局、设置屏蔽标签和 Steam 内容语言。屏蔽标签按完整标签名匹配，忽略大小写，多个标签用逗号或换行分隔；不屏蔽下载记录、前置检查或通过 ID 打开的条目。语言可跟随应用或选英语、简体中文、繁体中文；列表和详情向 Steam 请求相同语言，作者未提供对应语言时仍可能显示原文，不做机器翻译。
- 点击有 Steam 身份的作者名查看该作者在本游戏的作品，返回或在侧栏点“全部 MOD”退出。列表与详情显示 Steam 发布时间和更新时间；详情将作者提供的版本和已安装 MOD 的本地清单版本分开显示，缺失的版本不从更新日期或 manifest ID 推测。列表、详情和下载记录里的历史图标可读 Steam 更新说明的第一页，也可打开 Steam 完整记录。从下载管理打开详情时，本地版本、更新和删除操作对应点开的分支，不会改选同一条目的其他分支。

**下载管理**

在列表或网格中点下载，原按钮位置会显示进度环和停止按钮，旁边卡片的位置和焦点保持不变。下载时可以继续滚动或查看详情，回到该条目时会显示当前进度。要查看排队顺序或取消等待中的任务，请打开“已下载”。

- 顶栏搜索可输入标题、MOD ID、工坊 ID 或分支。点右上角调节图标弹出带图标的菜单。状态筛选、默认排序、安装时间和卡片布局旁会显示当前值，点开子菜单即可切换；也可直接进入多选或查看待清理的缺失记录数。默认按最近安装显示全部，时间按本机安装记录计算，与工坊浏览设置独立；检查更新仍检查全部记录。点状态查看分支、来源、安装与更新信息，点卡片进入工坊详情。
- 长按记录进入多选，可全选当前筛选结果中属于当前 MOD 目录的条目，批量下载或删除。下载沿用各记录分支和现有下载源规则，等待项和进行中任务可以单独取消。选好分支后，切到后台或离开工坊，下载及无冲突的导入仍由 Android 前台服务处理。允许通知后可从通知查看进度、停止传输或点回下载管理；拒绝通知不影响下载。需要选择分支或确认覆盖时，请回到工坊处理。强制停止或系统终止进程后不保证恢复。
- 浏览列表、详情和下载管理中的删除**默认只移除下载记录**，不退订 Steam；勾选同时删除本地文件才移除对应的整个已安装条目目录。批量清理缺失记录覆盖当前 MOD 目录的所有记录（包括筛选隐藏项），仅移除目录确已不存在或已空的记录，不删文件；其他配置、非空但清单异常、路径不明或已重新安装的条目不会被清理。

从 MOD 页进入创意工坊即可匿名浏览，不必等待登录或网络测速。5 分钟内再次进入时，如果语言、排序、时间范围与分页大小一致，可直接显示上次成功取得的公开首页。超过 5 分钟至 24 小时内会先显示上次的列表并在后台刷新。刷新失败仍可查看旧列表、点提示重试；已经开始操作列表时会提示查看新结果，不会突然重排。手动刷新、搜索、作者和订阅页不使用这份缓存。已登录时，默认周热门下的关键词搜索优先使用 Steam 中心账号查询，超时回落公开搜索；工坊不另存账号。侧栏显示账号或匿名状态，支持热门、最新发布、最近更新、最多订阅，以及本周、30 天、3 个月、6 个月、一年、全部时间筛选。列表自动翻页，搜索框支持粘贴 Workshop ID 或 URL 直达详情。详情、预览图、截图和前置 MOD 来自 Steam 公开页面或 API。可从已下载页手动检查更新。

创意工坊设置页提供导入分组、访问线路、并发数和下载分支。分支默认 `auto`，优先使用 Steam 下载本体时记录的分支，其次使用当前启动配置兼容包的分支，两者都没有才询问；也可固定为 `public`、`public-beta`、自定义分支或“每次询问”。固定或能自动推断时在后台选取 manifest，不阻塞一键队列。Steam 来源优先查作者快照，再查已保存的历史快照；如果只有默认 manifest，会将按目标分支请求默认 manifest 的候选明确标为回退，不当成已确认的分支快照。必要时使用 WebAPI 的 `hcontent_file` 或 `file_url`。

公开列表解析兼容传统 `workshopItem` HTML、旧 `window.SSR.renderContext=JSON.parse(...)` 和新版 `<script id="valve-ssr-data" type="application/json">` 数据块。新版数据块优先读取，其 JSON 正文直接解析 `renderContext.queryData`，不先做 HTML 实体或 JavaScript 字符串反转义；作者、条目元数据和分页总数仍来自同一份 Steam 查询数据。新版数据块中的合法空结果不会回落到旧内联数据。直连与“创意工坊兼容访问”共用此解析逻辑，切换访问路径不能解决旧解析器与新版页面格式不匹配导致的空列表。回归：`SteamWorkshopBrowseParsingTest`。

侧栏新增 **已订阅MOD**，仅在 Steam 中心已有登录记录时显示；“全部MOD”可切回普通浏览，“已下载”仍只表示本机下载/安装记录。订阅列表通过当前账号的 Steam CM 会话调用 `PublishedFile.GetUserFiles#1`（`type=mysubscriptions`、`appid=2868840`），按订阅时间读取塔2条目，并在接近底部时自动分页。它不使用普通浏览的热门排序或时间筛选；查询失败明确显示错误，不回落成公开浏览结果。未订阅任何条目时显示专用空状态。

订阅条目复用现有卡片、详情页和下载按钮，沿用前置检查、下载分支选择及当前 launch profile MOD 目录的导入流程；查看列表不会自动下载，也不会修改 Steam 订阅关系。注销或切换账号会清空旧订阅列表，并拒绝旧账号/旧分页请求的迟到结果；再次进入时重新查询当前账号。分页结束按服务端总数和已请求页位置判断，不因过滤掉不可用条目而提前结束。

搜索列表使用 RecyclerView 回收离屏卡片，分页只追加数据和新增行。图片采用 4–16 MiB（按应用堆上限调整）的字节计量 LRU、最多 3 个同时进行的加载任务、同 URL/目标尺寸请求合并，以及按目标尺寸采样解码。安装索引和 item 目录检查由低优先级单线程生成界面快照，恢复页面、安装、删除和更新检查后刷新；迟到快照不覆盖新状态。打开详情后 60 秒内下载相同语言、更新时间未变的条目，可复用已成功取得的前置列表；下载时仍在后台核对本地真实文件。前置检查失败不等于没有依赖。安装内容 SHA-1 计算不持有索引锁，提交时重新读取最新索引后合并。

退出创意工坊或图片查看器时，会取消正在读取的图片请求，包括重定向后的请求和响应正文读取。兼容访问开启时，图片连接或解码失败可换另一条线路，每条线路最多尝试一次；关闭后只访问原站。已取消的图片不再重试。回归：`SteamWorkshopDirectAccessTest`、`WorkshopImageCancellationTest`。

详情页的预览图和截图点击后在应用内打开图片查看器，不再直接跳转浏览器。查看器支持双指缩放、单指拖动查看大图；长按图片可选择保存到系统相册或通过 Android 分享面板分享。图片仍沿用创意工坊兼容访问和原始地址重试策略，查看器使用临时缓存文件解码，不把压缩响应长期保留在内存中。

下载前先核对 Steam 在普通 MOD 条目上声明的[前置数量和子项 ID](https://partner.steamgames.com/doc/api/ISteamUGC#GetQueryUGCChildren)。只有同版本的近期列表明确标为零，或返回了数量一致、没有重复的完整 ID，才能直接使用。仅有空数组不代表零依赖。缺少信息时继续核对详情页，社区请求失败时还会尝试匿名 Steam 查询。批量重新下载会合并相同条目的检查。过期的首页预览不作为前置判断依据。

启动器用 `<files>/workshop/library/index.json` 中记录的 `published_file_id` 与当前 launch profile MOD 根下对应 item 目录内真实存在的 MOD manifest 对照；若前置 item 未安装或本地文件已缺失，会弹出前置列表，用户可取消、只下载当前条目，或把缺失前置和当前条目放入队列一键下载。

每个队列项仍先落到 `<files>/workshop/downloads/<published_file_id>-<stable_fingerprint>/`，下载线程在后台运行，列表/详情按钮会立即显示圆形进度环和居中的方形停止按钮，下载页实时显示“下载中”；下载完成后调用 `ExtraSettingsRepository.prepareDownloadedModDirectory()` 把下载目录复制到 MOD 导入 staging，并检查 incoming MOD ID 是否与 item 目录外的已安装 MOD 冲突。提交成功后，启动器会把该 Workshop item 安装到设置中的导入分组（默认 `workshop`）下的 `<branch>/<published_file_id>/` 目录，更新同一 item 时固定沿用已安装记录的分支并直接覆盖同 ID 旧项，不再弹出覆盖确认；同一分支仍整体替换该目录，并在 `<files>/workshop/library/index.json` 按 `published_file_id@workshop_branch` 记录 `published_file_id`、`workshop_branch`、resolved manifest、解析来源、匹配 branch min/max、远端更新时间、导入的 MOD ID、item 安装根目录、大小和内容 SHA-1 摘要；导入成功的原始 `<files>/workshop/downloads/<published_file_id>-<stable_fingerprint>/` 下载目录会立即静默删除，启动器/创意工坊页还会每天最多一次静默清理残留下载 staging；若记录已是当前版本且 item 目录仍能找到本地 MOD，列表/详情下载按钮会变为“详细信息”，点击后打开该 item 目录内 MOD 的本地详情；已下载页条目卡片和条目图标按钮会进入应用内 Workshop 详情，而不是跳转到 Steam App；若只有下载记录但 item 目录已找不到 MOD manifest，则显示本地文件已删除并把按钮改为重新下载。已下载页可删除单条下载记录，删除时可勾选同时删除对应 `published_file_id` item 目录。更新检查通过 Steam published file details 获取远端 `time_updated`，与记录的安装远端更新时间比较，标记 `available` / `current` / `failed`；重新下载更新固定沿用已安装记录分支，直接替换旧项；索引会隐藏并淘汰加分支前的 legacy 记录，避免更新后继续显示旧记录。
已下载页同样使用 RecyclerView adapter，只为可见行创建活动下载卡片和已安装卡片，不再把全部记录一次性挂到 LinearLayout；索引刷新在后台解析当前 launch profile 的 MOD 作用域，并区分已安装、记录缺失、目录属于其他作用域和目录存在但 manifest 不完整。旧索引没有作用域字段时按安装根路径迁移到 `global` 或 `profile:<id>`，已有现代作用域记录会淘汰对应未作用域旧记录。更新提交先把旧 item 目录原子移到同级备份，再发布 staging 目录；提交失败恢复备份，进程重启时会清理/恢复遗留事务目录，避免更新后索引与本地文件脱节。

- 页面忙于前置检查等操作时，新下载点击明确提示稍后重试，不先生成没有 worker 的转圈任务；已经开始的下载仍可通过原停止按钮取消。
- 一键下载前置只合并队列，不清空已有等待项；保留已有请求的相对顺序、分支/manifest 与更新身份，新前置放在对应待下载条目前。相同 item 的另一显式分支等待当前安装结束，不因 item ID 相同而丢弃。
- author snapshot、saved history 与 WebAPI 的 manifest ID 全程按无符号 64 位保存，包括最高位为 1 的值；零值、null 或缺字段不产生 manifest 候选，候选优先级不变。
- 更新只比较新远端更新时间与安装时记录的远端水位，不与手机本地安装时间取最大值；手机快钟或下载期间发布的更新不会因此被遮盖。未知远端水位不宣称有更新，本地安装时间仍用于展示排序。

创意工坊下载参考 `Apricityx/WorkshopAndroidDownloader`。公开 `file_url` 走直链，UGC 内容按所选分支和 manifest 从 SteamPipe CDN 分块下载。未登录可尝试匿名会话及公开 CDN，受限内容仍需权限。UGC 默认在非计费网络用 6 路并发、计费网络用 2 路，手动设置的 1–8 路优先。后台传输仍使用低优先级，成功下载的文件按普通 MOD 导入。

默认开启的“创意工坊兼容访问”允许公开社区、常见 Steam 媒体和 API 请求使用 `steamcommunity.rmbgame.net` / `steamstore.rmbgame.net` 第三方转发。关闭后上述请求只走原站，网络不通时前置检查可能失败。这个开关不切换尖塔补给站，也不代理 MOD 文件。Steam 内容目录仍可返回 HTTP-only 区域 CDN，按指定 proxy → origin 顺序尝试并允许区域重定向。Steam 会话失败后尝试公开 CDN 时不会为每一步重复登录。

工坊与 SteamPipe 本体下载共用自适应 CDN 健康调度：打开创意工坊时会在后台并行探测 Steam 内容目录返回的最多 12 个、最多 4 路并发的区域内容节点，使用不带 token 的 `HEAD /`，按首字节延迟选出首选节点；预热不会阻塞首屏。后续内容请求默认复用该节点及 Steam 指定 proxy → origin 路由，只有连接/超时/502–504/408 等线路故障才把节点短暂降权并切到下一个候选；403 仍只走授权 token 刷新，不把权限问题误判成网络故障。成功吞吐/延迟会继续平滑计分，失败节点短暂指数退避并保留为后备。内容 transport 将 CDN 建连超时收紧到 10 秒，持续传输仍沿用调用方读取/整次请求超时，避免国内网络下一个失效节点长时间阻塞整条队列。UGC 分块与本体分块都受进程级 8 个分块、约 64 MiB 在途内存预算约束，多个 MOD 同时更新不会把每个 MOD 的 1-8 并发简单相乘。

开启兼容访问后，工坊会在后台同时尝试 Steam 原站和兼容线路，社区与 API 分开选择，不用系统语言推断地区。API 以先返回可用 Steam 服务器目录的线路为初选，不等慢线路结束；尚无结果时仍先走兼容线路。检查更新和下载共用条目详情的选路结果，目录可用不代表条目详情也可用。公开请求超时、返回错误页面或兼容线路返回 403/429 时，可在预留时间内换另一条线路尝试一次。Steam 原站拒绝访问、条目已删除或私有等结果不会触发换线。重新进入工坊时若网络已变化，会重新选择。

如能浏览却无法查更新或下载，可在「工坊 → 设置」只关闭「创意工坊兼容访问」，保持下载源不变再试。排查时可查看 `STS2WorkshopDirect` 中的阶段、线路、结果、耗时和是否尝试备用线路。预热不登录账号；Steam Cloud、登录、文件下载与授权不走工坊兼容线路。

工坊任务目录按 app/item/分支/来源/manifest 的稳定指纹命名，不再每次使用随机 UUID。`.chunks`、直链 `.part` 和已组装文件会在同一内容身份下复用；manifest、直链 URL 或 depot 身份变化时会清理旧内容后重新开始。失败或进程中断的任务最多保留 7 天供重试，成功导入仍立即删除 staging。

### 4.1 可选的尖塔补给站下载

“创意工坊 → 设置”新增 **使用尖塔补给站下载**，说明为“使用apricityx的尖塔补给站实现不登录匿名下载”，默认关闭。开关左侧的“关于”图标可查看服务说明、鸣谢、版权声明，并跳转 [尖塔补给站](https://workshop.apricityx.top)、[关于页面](https://workshop.apricityx.top/about)、[版权声明](https://workshop.apricityx.top/legal/copyright) 和 [用户协议](https://workshop.apricityx.top/legal/terms)。

- 开启后，`SpireSupplyStationClient` 直接从站点获取下载描述和短期 CDN 授权，不读取 Steam 登录令牌，也不通过 Steam CM 解析下载分支。UGC 文件仍经现有 Kotlin manifest/chunk 解密、解压、校验和 staging 导入流程；不安装或执行站点的浏览器脚本。关闭时使用原 Steam 下载路径，下载失败不会自动切源。
- **下载分支**设置两种下载源共用。自动模式仍优先使用本体记录的 Steam 分支，其次使用当前兼容包的分支；无法推断或设为“每次询问”时，补给站对 `/api/workshop/versions` 返回 `enabled=true` 的条目只列出 `MATCH` 候选，对未启用多分支快照（`enabled=false`）的单版本条目则回退提供 `public` 与 `public-beta` 两个默认分支选项并标注回退原因。固定分支（含自定义）和用户选中的分支用 `gameBranch` 请求下载描述；站点无法匹配时会报错或提示没有候选，不会退回未验证默认内容。选择候选后也会核对返回的 manifest。分支匹配不代表 MOD 可在 Android 上正常运行。
- 补给站新下载按实际请求的分支安装，仍记录 `resolution_source=spire_supply_station` 和实际 manifest，点下载卡片的状态可查看分支与来源。旧 `supply-station-default` 记录保留原路径和来源，不冒充任何 Steam 分支。更新沿用已安装记录的分支；Steam 源记录改由站点下载时仍需同 ID 冲突确认。关闭站点开关不会自动用 Steam 更新站点记录。
- 浏览、截图、前置 MOD 检查和常规更新检查仍使用 Steam，此开关不是浏览目录换源。前置检查不完整时可重试，不会自动下载。只有补给站模式允许在看到明确提示后选择只下载当前条目，这不代表没有依赖。
- Steam 下载的 401/403、`NoLicense`、`AccessDenied` 等授权错误会提示可在设置中开启该功能；普通网络或本地文件权限错误不添加该引导。站点自身授权失败不误报为用户需要登录 Steam。
- CDN token、depot key、request code 与签名 URL 不写入安装 metadata 或下载日志；授权刷新时校验内容身份，不能在同一任务混用不同 manifest。站点及 CDN 的 TLS 校验保持开启。服务不保证所有条目可匿名下载；使用和分发仍需遵守 Steam、站点及 MOD 作者许可。
- 站点下载描述或 CDN token 回应可能把 CDN origin 标为 `http://`；启动器仅把它当作同主机端点标识，校验主机/端口/路径后仍经 HTTPS 443 请求 manifest/chunk，站点专用 CDN transport 不跟随 HTTPS→HTTP 降级重定向。HTTPS 证书无效或主机不支持 TLS 时会尝试其他合法端点，不改用明文；普通 Steam 源的重定向策略不变。
- 补给站的版本和授权请求使用独立超时。下载中授权更新时，继续使用站点为同一版本新提供的节点；若内容已变，重新选择分支并开始下载，不混用两个版本的文件。

**如何判断失败发生在哪一步：**

- 已下载页显示“Steam 检查失败”：点状态查看详情。即使启用了补给站，更新检查也由 Steam 提供；这个状态不代表补给站已经尝试下载。
- “尖塔补给站下载失败”：反馈工坊编号、所选分支和提示中的阶段（版本列表、下载描述、授权、清单、分块或直链）以及 HTTP 状态或错误类型。无需提供账号、密钥或授权链接。
- “下载已完成，本地 MOD 导入失败”：按下方提示检查本地文件和当前 MOD 目录。不需要重新登录 Steam。

回归入口：`tools/android/gradle-with-s2-env.sh :steam-content:test :testMonoReleaseUnitTest --tests 'com.godot.game.SteamWorkshop*'`，覆盖站点分支候选、描述与所选分支/manifest 不一致时拒绝下载、旧站点记录、CDN 授权刷新和下载队列中的分支/来源隔离。

## 5. NexusMods 商店导入

`NexusModsStoreActivity` 仍作为实验性页面保留，但 `ModsPage` 暂时不展示入口。后续重新开放时需继续遵循：

- 用户必须手动输入并保存自己的 NexusMods Personal API Key；获取教程入口指向 <https://www.nexusmods.com/settings/api-keys>，提示用户滑到页面底部并点击 “Request Personal API Key”。
- API Key 存在 Android 私有 `SharedPreferences`（`sts2_nexus_mod_store`）中，不写入仓库、不导出到构建产物。
- 默认游戏域名为 `slaythespire2`。官方 API 没有完整全站文本搜索接口，因此关键词搜索会聚合并筛选 trending/latest/updated feed；输入 Nexus MOD URL 或数字 MOD ID 会走精确查询。
- 下载流程会获取 NexusMods 文件列表，选择文件后尝试生成下载链接并把下载到的 ZIP 先交给 `ExtraSettingsRepository.prepareDownloadedModImport()` 解包到 staging；若触发同 ID 或路径覆盖冲突，会复用本地导入弹窗，确认后再提交到当前 launch profile 的 MOD 目录并启用 MOD 总开关。
- NexusMods 对非 Premium 用户可能要求先访问网页；此时界面会引导打开网页并支持粘贴 `nxm://...key=...&expires=...` 链接重试下载。

## 6. MOD 启用/禁用协议

Java 附加设置页通过 `ExtraSettingsRepository` 写入当前 launch profile 的 settings：

```text
# save_mode=global
<files>/default/1/settings.save

# save_mode=isolated
<files>/instances/<profile_id>/default/1/settings.save
```

兼容层中的 `AppPaths` / `SavePathPatches` 会把原版 `UserDataPathProvider` 指向当前 profile 的 account root；`AndroidSettingsBridge` / `AndroidSettingsPatches` 通过 `AppPaths.SettingsPath` 读取 companion JSON，将 Android-only 字段投影到当前游戏版本的 `ModSettings`：

- `mod_settings.mods_enabled`
- `mod_list[]`
- legacy `disabled_mods[]`

`AndroidSettingsBridge` 缓存不可变 JSON 快照及键索引，按单调时钟每 250ms 至多检查一次文件时间与长度；热路径不再为每个 getter 创建 `FileInfo` 或拼接路径。写入、恢复前台和现有热设置入口仍通过 `InvalidateCache()` 强制下一次读取刷新，包括时间和长度相同的更新。调用者持有的 `JsonElement` 在后续刷新后仍有效；外部写入尚未完成/JSON 暂时无效时暂用最后完整快照并等待下次检查，文件删除则清空缓存。此缓存不更改任何设置 key 或 profile 路径选择。

同一个 settings JSON 也承载兼容层显示/输入协议。`android_screen_rotation_mode` 是当前旋转模式字段，取值为 `user_landscape`（默认，跟随系统，只在横屏间旋转，受系统自动旋转开关约束）、`auto`（强制双向横屏旋转，通过重力监听器绕过系统旋转锁定限制）、`landscape`（不旋转）、`reverse_landscape`（固定 180°）或 `portrait`（锁定竖屏，需自行安装并启用兼容的竖屏 UI MOD，默认不启用）；旧 `android_flip_screen_180` 仍会同步，供旧兼容包 fallback，portrait 下为 false。启动器不内置或自动启用竖屏 MOD，offline bootstrap 不包含 full compat 的竖屏画布协调。

根窗口的 `ContentScaleMode` / `ContentScaleAspect` / `ContentScaleSize` 只能由兼容层的 `DisplaySettingsPatches` 协调，逻辑 owner 优先级是 `PortraitCompat > FixedAspect > UiScaleAuto`，Mode 始终为 `CanvasItems`。显式 `portrait` 模式使用 `Expand` 和 1080 宽、跟随 native 竖屏比例的逻辑画布，固定横屏比例和 UI scale 暂时不控制 Size，但其保存值不变，离开竖屏后恢复原 owner。Auto 比例使用 `UiScalePatches` 提供的 UI scale target，固定比例使用对应 fixed target；owner 必须在任何 Window setter 前发布，setter 必须 compare-before-set。`UiScalePatches` 中的窗口变化补丁只能请求 single-flight deferred 重算，不得直接写 `ContentScale*`。`fullscreen_render_size` 不得接管逻辑 ContentScale，也不再由 Java 转换成 `--resolution`；游戏内写入后由 compat 立即应用到根 renderer RT。实现顺序必须是先完成高层 `ContentScale*` setter，再只调用 `RenderingServer.ViewportSetRenderDirectToScreen(false)`、`ViewportSetSize()` 与 `ViewportSetGlobalCanvasTransform()`。不得修改 scene Window/输入变换/Android Surface，也不得调用 `SurfaceHolder.setFixedSize()` 或 `ViewportAttachToScreen()`。`0x0` 恢复 native RT 尺寸与高层 ContentScale 生成的原始 canvas transform；非零预设按当前 native attachment 宽高比以 Expand 语义覆盖请求矩形，例如 `2400x1080` + `1280x720` 得到 `1600x720`。自定义目标长边上限为 `max(4096, native 长边)`。根 Window `SizeChanged`、application resume 和一致性 repair 后必须重投 renderer override，防止高层 setter 复位动态目标。`global_scale` 始终独立作为 `ContentScaleFactor` 应用，`ui_font_scale_percent` 也独立；原版游戏内 UI scale 选择保存在 `user://ui_scale.cfg`，FixedAspect/PortraitCompat 期间不控制 Size，回到 Auto 横屏后恢复。runtime 显示设置只在 `NotificationApplicationResumed` 时合并为一次 deferred apply，不得在 window/application focus 通知中同步重建 viewport。

修改设置 key 时必须同步：

- Java repository / UI；
- `port-mod/STS2AndroidPortCompat/Android/AndroidSettingsBridge.cs`；
- 相关 `Patches/*Settings*.cs`；
- `.agent/agent-docs/changelog/`（agent-only，不提交）。

## 7. compat pack target 维护

`port-mod` 默认在 `main` 上维护 flat matrix。普通共用修复不要再按游戏版本开开发分支；版本差异放到 `targets/active/<target_id>/target.json`、target adapter/capability 或少量条件编译。历史 `compat/*` 分支只用于 legacy schema 1 包对照、回退诊断或已经冻结的旧维护线。

当前 active targets：

| 游戏版本 | target id | 原版引用配置 | ReferenceFlavor |
| --- | --- | --- | --- |
| `v0.103.2` / `v0.103.3` | `v0.103.x` | `.env`: `STS2_ORIGINAL_V103_REFERENCE_DIR` 或 `STS2_ORIGINAL_V103_ROOT` | `original` |
| `v0.106.1` beta（旧测试） | `v0.106.1-beta` | `.env`: `STS2_ORIGINAL_V1061_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1061_ROOT` | `original-v0.106.1` |
| `v0.107.0` beta（旧测试） | `v0.107.0-beta` | `.env`: `STS2_ORIGINAL_V1070_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1070_ROOT` | `original-v0.107.0` |
| `v0.107.1` stable | `v0.107.1` | `.env`: `STS2_ORIGINAL_V1071_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1071_ROOT` | `original-v0.107.1` |
| `v0.108.0` stable | `v0.108.0` | `.env`: `STS2_ORIGINAL_V1080_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1080_ROOT` | `original-v0.108.0` |
| `v0.109.0` / `v0.109.1` beta（旧测试） | `v0.109.0`（稳定 id，显示 v0.109.x） | `.env`: `STS2_ORIGINAL_V1090_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1090_ROOT`（历史名，指向最新 v0.109.1） | `original-v0.109.0` |
| `v0.110.0` / `v0.110.1` public beta（旧测试） | `v0.110.0`（显示 v0.110.x） | `.env`: `STS2_ORIGINAL_V1100_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1100_ROOT`（指向 v0.110.1） | `original-v0.110.0` |
| `v0.111.0` public beta（旧测试） | `v0.111.0` | `.env`: `STS2_ORIGINAL_V1110_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1110_ROOT` | `original-v0.111.0` |
| `v0.111.1` stable / `public`（当前） | `v0.111.1` | `.env`: `STS2_ORIGINAL_V1110_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1110_ROOT`（复用现有 v0.111.0 引用） | `original-v0.111.0` |
| `v0.113.0` / `v0.113.1` public beta（保留） | `v0.113.0`（稳定 id，显示 v0.113.x） | `.env`: `STS2_ORIGINAL_V1130_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1130_ROOT`（历史名，指向 v0.113.1） | `original-v0.113.0` |
| `v0.114.0` public beta（保留） | `v0.114.0` | `.env`: `STS2_ORIGINAL_V1140_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1140_ROOT` | `original-v0.114.0` |
| `v0.115.0` public beta（当前） | `v0.115.0` | `.env`: `STS2_ORIGINAL_V1150_REFERENCE_DIR` 或 `STS2_ORIGINAL_V1150_ROOT` | `original-v0.115.0` |

本地 matrix 和默认内置的官方 `v0.8.5` 签名包都包含 12 个 target。v0.111.1 stable / `public` 与 v0.111.0 beta / `public-beta` 仍分开记录，复用 `original-v0.111.0`、现有 V1110 引用及 `STS2_TARGET_1110`，不新增 flavor 或 V1111 变量。Workshop `auto` 优先使用 payload 的 Steam 来源分支，归档没有该字段时才回落到 target 的 `steam_branch`；不能只给旧 beta variant 追加 .1 的版本/SHA。

开发步骤建议：

```bash
# 1. 确认 submodule 在 main 上
git -C port-mod status --short --branch

# 2. 编译 matrix original gates（引用目录从 .env 解析）
(cd port-mod && ./tools/build-compat-matrix.sh)

# 3. 可选：构建当前 fallback 或 legacy schema 1 诊断包
REFERENCE_FLAVOR=original-v0.115.0 tools/android/build-port-mod.sh
# 或
tools/android/build-port-mod.sh
# 或
(cd port-mod && ./tools/build-compat-pack.sh)

# 4. 验证未发布的本地改动：stage 内置包 / 构建导入版 APK
COMPAT_PACK_BUILD_MODE=matrix tools/android/stage-bundled-compat-packs.sh
COMPAT_PACK_BUILD_MODE=matrix tools/package/build_importer_apk.sh
```

只调试当前 beta target 时运行 `(cd port-mod && ./tools/build-compat-matrix.sh --target v0.115.0)`；保留的 v0.114.0 和 v0.113.x 分别使用 `--target v0.114.0` 和 `--target v0.113.0`。当前 stable/public v0.111.1 用 `--target v0.111.1`，复用 V1110 引用及 `STS2_TARGET_1110`；旧 beta 仍用 `--target v0.111.0`。共享 v0.109.x / v0.110.x 使用历史 target id 和 flavor，引用 v0.109.1 / v0.110.1。legacy schema 1 单独选择对应原版 gate。

v0.110.0 是游戏 MOD API 更新，不只是 Android target 更新；v0.110.1 仅包含不触达 Android compat 的 AutoSlay/lobby 实现修复，继续共用 v0.110.x target。该 API 线移除了 `Scare`、`OutbreakPower`、旧 `LobbyPlayer`、`JoinFlow.MockInfo`、`MegaInput.accept/releaseCard` 与旧 controller/keyboard mapping API。v0.111.0 再次使用独立 target：原版新增 transport-level `HandshakeManager`，`NetClientGameService` / `NetHostGameService` 构造时必须传入 `PeerVersionInfo`，版本、ModelDb hash 与 MOD 校验在消息总线启用前完成；Android LAN 只传入 `PeerVersionInfo.LocalDefault()` 并继续使用原版握手与 wire protocol。`AnimState` 同时把 trigger branch 字段改名并增加条件 next-state graph，compat 动画预热会读取两种字段形状。直接静态引用这些变化成员的普通 MOD 必须发布匹配 v0.111.0 的版本；full compat 不会向 `sts2.dll` 伪造已删除成员。

v0.111.1 与 v0.111.0 的托管 API、运行时 IL 和依赖等价，差异为构建身份、release 元数据及新增的一项 patch-notes PCK 资源，所以共享上述实现而不新增 Java/C# 补丁。兼容层继续让实际 payload 的原版 `HandshakeManager` 检查版本、ModelDb hash 和 MOD，不增加协议绕过，不承诺 .0/.1 跨版本 LAN。桌面差异审计及原版 ModelDb native/headless 初始化不能替代 Android UI/玩法、普通 MOD 初始化与实际同版本联机验证；历史 .0 MOD 回归结果不能改写为 .1 或 Android 认证。

v0.113.0 是独立 target，使用 `STS2_TARGET_1130`，不与 v0.111.0 共用 variant。LAN 加入直接走原版 `NJoinFriendScreen.JoinGameAsync`，让 payload 管理 `JoinFlow.Begin(SceneTree)`、取消、错误和模式路由；host 保留 `isCustom` 与 Standard/Daily/Blitz/Dread 的原版入口，读档使用 `IsCustomGame`。商店确认在一次性 allowance 内重放原版 `OnSelected()` 并等待实际任务，不再反射调用已删除的 `OnTryPurchase`；旧 target 也回到各自原版购买流程。新版宝箱保留预置 1–6 个遗物布局及 Large icon reveal，仅为更大容量补充布局。atlas-aware blur 的 `uv_region/radius_scale` 实例参数与旧 shader 不兼容，因此只在 v113 保留原版卡面 blur，不再安装已删除的 `NEpochSlot._blurShader` 修复；其他已审计 shader variants 不变。普通 MOD 仍须自行匹配该版本 API，compat 不补造已删除成员；桌面回归不等于 Android GPU/触控/跨设备认证。

v0.113.1 与 v0.113.0 共用上述 variant，保留 target id `v0.113.0`、flavor `original-v0.113.0` 与 `STS2_TARGET_1130`，显示为 v0.113.x，并声明两版完整 DLL SHA。V1130 引用应指向最新 v0.113.1。两版并非所有 API/IL 相同：v0.113.1 删除 `HoverTipAlignment.Center`、新增 `NHoverTipSet.SetAlignmentBelow` 并调整药水、玩法和存档逻辑；compat 没有调用删除项，所用初始化、LAN、商店、宝箱、输入和显示合约不变，scene/material/shader 条目也不变，因此无需新增运行时分支。普通 MOD 仍须匹配实际 payload，不能因共享 Android target 就推断两版 MOD API 或跨版本 LAN 兼容。

v0.114.0 的托管 API 和方法 IL、宝箱投票消息及 PCK 均有变化，因此分开记录 target/版本/DLL SHA，并用实际 v0.114.0 原版引用编译。热键和宝箱轮次由原版负责；沿用 v0.113 的 Android 补丁与 atlas-aware blur，不新增运行时分支或 legacy 包。普通 MOD 必须匹配这一版本的游戏 API。

v0.115.0 独立编译并按自身 DLL SHA 匹配。原版 `UnlockState` 新增带默认值的 `wongoPoints` 参数、联机序列化新增 `WongoPoints` 字段；Android 仍沿用原版默认值修复共享解锁状态，不自行写消息。v0.114.0 的普通 MOD 若静态引用旧构造器，需由 MOD 作者更新。

v0.115.0 的 MOD 启动保留原版 `ModHelper.GetLogText()` 日志路径及一次性初始化保护；附加 DLL/PCK、依赖顺序及模型发现仍由原版处理。商店触屏确认等待原版购买完成，期间关闭重开、切换输入方式都不会重复提交购买。

## 8. 新增游戏版本 checklist

新增一个目标游戏版本时，至少需要：

1. 准备对应 PC 原版/解包目录或 DLL 引用目录；若 API/运行时 IL 与依赖经审计等价，可复用现有 compile gate，并在 `.env.example` / 文档说明，不必新建 reference 变量。实际本体、资源与运行时验证输入仍需匹配各自版本。
2. 明确 `ReferenceFlavor` 到 `CompatReferenceDir` 的解析方式；优先复用等价的既有映射，只有需要新引用合约时才新增 flavor/变量，不要提交指向个人 workspace 的 symlink。v0.111.1 保留 `original-v0.111.0` / V1110 即为复用示例。
3. 在 `port-mod/targets/active/<target_id>/target.json` 新增 target 描述，包含 `target_id`、`versions`、`channel`、`steam_branch`、`reference_flavor`、`source`、可选 `sts2_dll_sha256` 与 compile constants；同一 API-compatible variant 且分支等元数据相同的多个原版 DLL 可使用去重 SHA 字符串数组。若 Steam 分支不同，即使共享实现也应保留独立 metadata target。
4. 若源码需要版本差异，优先新增 target adapter/capability；只有无法避免时才使用少量条件编译。
5. 用对应 `ReferenceFlavor` 做 compile gate，并运行 `port-mod/tools/build-compat-matrix.sh` 覆盖所有 active target。
6. 运行 `COMPAT_PACK_BUILD_MODE=matrix tools/android/stage-bundled-compat-packs.sh`，确保新 target 被 stage；默认 release 模式不包含未发布的新 target。
7. 更新 `doc/agent/compat-versions-and-ota.md`、`doc/architecture/project-structure.md`、本文件及相关构建/加载文档。
8. 用 `COMPAT_PACK_BUILD_MODE=matrix tools/package/build_importer_apk.sh` 构建并做导入/启动 smoke test；完成后据实在 `.agent/agent-docs/changelog/` 记录实际证据与未验证项。正式发布按 [构建文档 §6](../build/building-and-packaging.md#6-构建内置兼容包) 签名、发布及验签内置。
9. 只有需要 legacy schema 1 对照包时，才额外新建 `compat/vX.Y.Z` 分支、新增/更新 `compat_manifest.*.json`，并更新 `tools/android/bundled-compat-packs.json`。

## 9. patch 开发注意事项

- 优先使用 prefix/postfix 和反射兜底，谨慎使用复杂 transpiler；Android 上 MonoMod/Cecil/Godot StringName 生命周期问题更容易暴露。
- 任何直接引用游戏内部类型的 patch 都可能随游戏版本变化失效，应通过 active target compile gate 验证；只在单版本复现的问题优先收敛到 target adapter/capability 或条件编译，不要默认拆回 compat 分支。
- `ModEntry.Apply()` patch 顺序很重要：BaseLib/RitsuLib 与平台/路径类 patch 必须早于 ModLoader。
- BaseLib 扩展存档必须沿用其自身的 `ExtendedSavePatches.Patch(Harmony)` 注册，不得因历史 workaround 全局屏蔽 JSON 扩展字段；这会让 `CardModifier` 等数据在保存时静默丢失。当前只保留独立的异步状态机 hook 降级，不能把扩展存档恢复宣称为 BaseLib 完整兼容。修复不补回旧存档中已丢失的修改；测试前保留备份，并在目标 Android 设备上验证保存退出、进程重启和继续游戏。开发机数据回归见[离线验证流程](offline-mod-validation.md#33-baselib-扩展存档原生回归)。
- Android temp 目录必须尽早配置，否则 Harmony/MonoMod 可能尝试使用不可写 `/tmp`。
- Shader/resource overlay 资源应放入 `port-mod/overlay/`，重新打包 `port_compat.pck` 后才能生效。
- 普通 MOD loader 的目标是尽量复用游戏原本的 scanner、dependency sort 和 TryLoadMod，减少与 PC 行为分叉。
- 移动联机表情按钮只补齐 Android 入口，不复制反应协议：`MobileReactionButtonPatches` 复用 payload 的 `NReactionWheel` 私有 marker/wedge 状态和 `NReactionContainer.DoLocalReaction`，触摸选择逻辑保持参考实现的中心 deadzone 与八方向分区。`show_mobile_emoji_button` 必须从 Android companion settings 读取，以便 launcher、游戏内设置和 DevTools 修改后生效；Android 运行时判断同时接受 `OS.HasFeature("mobile")` 和 `OS.GetName()=="Android"`，避免导入 PC PCK 时 feature tag 缺失导致节点已安装却一直隐藏。按钮在 `NReactionContainer.InitializeNetworking()` / `DeinitializeNetworking()` 后立即刷新，并以原生 `Timer.timeout` 信号低频覆盖已建立的多人同步、多人大厅（可见远程玩家容器）以及角色/奖励/战斗等待面板。兼容程序集使用普通 `Microsoft.NET.Sdk`，没有游戏程序集 `Godot.NET.Sdk` 生成的虚回调分发胶水；动态按钮的按下必须显式连接 `Control.gui_input`，拖动/释放必须由原版 `NGame._Input` Harmony postfix 转交，不能只覆盖兼容类 `_GuiInput` / `_Input` / `_Process`。触摸事件使用 viewport 坐标，因此按钮中心必须通过 `GetGlobalTransformWithCanvas()` 计算，轮盘位置必须把 viewport 目标中心逆变换到父 CanvasItem 后修正；禁止把触摸位置直接与 canvas `GlobalPosition` 混算。发送时也不得把 viewport 中心直接传给 `NReactionContainer.DoLocalReaction`：先用 reaction container 的完整 CanvasItem 变换逆变换为 control-space 位置，原版本地 `NReaction` 动画和 `ReactionSynchronizer` 的 normalized position 才会使用同一可见点。wedge 的 `_defaultPosition` 是 `_Ready()` 时缓存值，可能在响应式父尺寸稳定前失效；移动入口必须在首次显示时捕获八个 wedge 当前中性位置、父尺寸和 anchor，按当前轮盘尺寸重算并写回每项 `_defaultPosition`，显示/隐藏时终止旧 tween 并立即复位，避免依次选择八项后全部落到右下旧基准；不得删除原版 25px 径向选中强调。状态日志必须包含 platform feature、设置值、network ready、scene 和按钮坐标；交互日志必须区分 press、wheel show、实际/请求中心、alignment error、wedge reset、release/react、dispatch 的 texture/viewport/control position 和失败。不要新增 Android 自有 reaction message 类型或固定网络消息 ID。
- LAN 兼容层只适配 Android transport/UI/settings/player/save；`MessageTypes` 消息发现与排序、`NetMessageBus` 序列化/反序列化必须继续由匹配版本的原版程序集负责。不要维护 Android 固定消息表，也不要仅按内置类型重建排序，否则会同时破坏未修改 PC 联机和普通 MOD 自定义 `INetMessage`。
- `max_multiplayer_players` 只控制内置 LAN 新房间（2–7 人，含房主；每日挑战或关闭自定义时为 4 人）。原版加入响应和开局消息都只能传输最多 7 人的名单。旧设置超过 7 时按 7 读取，不自动覆盖原值；续局不裁剪存档名单。8 人以上需要各端使用相互兼容的协议扩展，不能只调高房主或客户端设置。
- 5–7 人仍属实验功能。`ExtendedMultiplayerRoomPatches` 按实际人数处理房间 UI，不能按内置新房上限截断：宝箱按同步器遗物数量动态创建 holder、保护默认焦点并分散手势，休息点在原版按玩家索引前创建角色容器；不得在该补丁中重写宝箱生成、投票/奖励归属、休息点选项或网络消息。修改后运行 `port-mod/tools/test-extended-multiplayer-rooms.sh` 和完整 active target matrix。
- 所有 active target 保持同一套 Android/Mono MOD 初始化不变式：加载 MOD 前仅准备原版 shadow，占位不写入 canonical `ModelDb._contentById`，不提前计算任何 MOD 模型 ID。`Get<T>()`、`Get(Type)`、`GetById<T>` / `GetByIdOrNull<T>` 及类别 getter 的按键读取均可访问 shadow；canonical 真实内容优先，原版 ID、泛型上下文、转换及错误语义不变。不得逐个 patch 共享 native 方法体的闭合泛型方法；字典 prefix 按 canonical 实例过滤，phase 1 发布同一对象后移除。
  每个 MOD initializer 的 `Contains(Type)` shield 只隐藏非原版类型命中早期原版 shadow 的情况；同一类型的真实重复不隐藏。`AbstractModel.InitId()` 仅在 `ModelIdSerializationCache.Init()` 前跳过早调用，之后由 `ModelDb.InitIds()` 正常初始化，不提前分配 net ID。全部 MOD patch 生效后，phase 1 发布 shadow 并按最终 ID 注册 MOD 占位，phase 2 原地构造。v0.109.x 起的 `ModelDb.Init(Type[]? injectedModelTypes = null)` 仍对 null 使用 two-phase，显式注入集合保留原版路径。回归入口为 `port-mod/tools/test-modeldb-shadow-placeholder.sh`。
- `DeferredModPatchQueue` 按目标延迟 UI/Godot、带静态初始化器的模型，以及 `AssetSets` 等静态初始化会间接读取模型或消费池的类型；辅助方法、迭代器、静态字段与构造器调用纳入判断。ID 计算、类型发现和安全注册 patch 仍立即应用，不能提前冻结池或放宽原版 `AddModelToPool` 的迟到注册检查。读取模型的 `HarmonyTargetMethods` / `HarmonyTargetMethod` 工厂在执行前整体排队，初始化后原样重放，保留逐目标 prepare/cleanup。合成回归覆盖资源 eager cctor、前后池注册、冻结边界、失败隔离与重复 flush；真实 Loadout 工厂的既有 smoke 覆盖 1205 个目标。

## 10. MOD 兼容性排查规范

排查普通 MOD 在 Android 上无法加载、依赖缺失、初始化顺序异常或行为与 PC 不一致时，建议按以下方式收集参照信息：

开发机不启动游戏时的分层验证、命令、真实 Loadout 工厂 smoke 和验证边界见[开发机离线 MOD 验证流程](offline-mod-validation.md)。该流程区分仓库维护的回归脚本与 ignored 的本地探针，不代表所有 MOD 都可用同一通用 runner 验证。

- 可以把常用前置/依赖 MOD 仓库 clone 到工作区外或 `.agent/reference-repos/` 等不提交的位置，并 checkout 到与目标游戏版本、目标 MOD 版本匹配的 tag/branch/commit 后对照排查；不要把这些第三方源码或构建产物提交到本仓库。
- 优先参考对应版本 PC 原版/解包代码，尤其是 `ModManager`、依赖排序、manifest 解析、assembly resolve、资源加载和初始化回调的时序；重点确认 Android 兼容层是否漏掉某一步、提前/延后某一步，或改变了原版加载顺序导致 MOD 兼容问题。
- 对没有公开源码的 MOD，可以通过反编译其程序集获取可参考信息，用于定位入口类、manifest、依赖声明、Harmony patch、资源路径和初始化假设；反编译结果只作为本地诊断依据，不要提交第三方反编译源码或违反其许可条款。
- 常见前置/依赖仓库：
  - RitsuLib: <https://github.com/BAKAOLC/STS2-RitsuLib>
  - BaseLib-StS2: <https://github.com/Alchyr/BaseLib-StS2>

## 11. 兼容包 manifest 约定

schema 1 legacy 单目标 manifest：

```json
{
  "schema": 1,
  "pack_id": "sts2-android-compat-v0.107.0-beta",
  "display_name": "STS2 Android Compatibility beta for v0.107.0",
  "compat_version": "0.3.2-beta.1070",
  "channel": "beta",
  "target_game": {
    "version": "v0.107.0",
    "supported_versions": ["v0.107.0"],
    "source": "original_pc_reference_v0.107.0",
    "sts2_dll_sha256": "...",
    "match": "exact-preferred"
  },
  "runtime": {
    "entry_assembly": "STS2Mobile.dll",
    "entry_type": "STS2Mobile.ModEntry",
    "entry_method": "Apply"
  },
  "resources": {
    "overlay_pck": "port_compat.pck"
  },
  "notes": []
}
```

schema 2 family manifest（节选；完整包包含上表 12 个 target）：

```json
{
  "schema": 2,
  "pack_id": "sts2-android-compat",
  "display_name": "STS2 Android Compatibility",
  "compat_version": "0.8.5",
  "compat_revision": 805,
  "supported_runtimes": ["mono", "coreclr"],
  "channel": "mixed",
  "targets": [
    {
      "target_id": "v0.111.1",
      "versions": ["v0.111.1"],
      "channel": "stable",
      "source": "original_pc_reference_v0.111.1",
      "steam_branch": "public",
      "sts2_dll_sha256": "3fb1fa1bf0249087b706a5d0f062a60579e2f5b08df4ee477ddd6f2607f654d5",
      "artifacts": {
        "dll": "variants/v0.111.1/STS2Mobile.dll",
        "overlay_pck": "variants/v0.111.1/port_compat.pck"
      }
    },
    {
      "target_id": "v0.113.0",
      "versions": ["v0.113.0", "v0.113.1"],
      "source": "original_pc_reference_v0.113.1",
      "steam_branch": "public-beta",
      "sts2_dll_sha256": [
        "a6cc282c52b96ad2e01d5692b1144b33aa8e3ba4e969582f648ecb13b2f751d7",
        "62ecbe91093e1fa862de4329aac865209dcb297804caf0f0520d92d8c0b4a9c3"
      ],
      "artifacts": {
        "dll": "variants/v0.113.0/STS2Mobile.dll",
        "overlay_pck": "variants/v0.113.0/port_compat.pck"
      }
    },
    {
      "target_id": "v0.114.0",
      "versions": ["v0.114.0"],
      "channel": "beta",
      "source": "original_pc_reference_v0.114.0",
      "steam_branch": "public-beta",
      "sts2_dll_sha256": "ddceb87905b6096deb7be975922e24a53992453675df26df545b1c46b1826c5d",
      "artifacts": {
        "dll": "variants/v0.114.0/STS2Mobile.dll",
        "overlay_pck": "variants/v0.114.0/port_compat.pck"
      }
    }
  ]
}
```

`CompatPackManager` 对 schema 1 优先用 `target_game.version` 与 payload manifest 的 `version` 精确匹配；对 schema 2 会把 `targets[]` 展开成可选 variant，并优先按 payload 的 `sts2_dll_sha256` 精确匹配，再回落到 `version` / `versions` 列表。`sts2_dll_sha256` 兼容旧的单字符串和多 SHA 数组，数组任一元素命中都按精确 SHA 评分；版本页显示全部短 SHA，ADB 状态同时输出 legacy 主 SHA 与 `target_sts2_dll_sha256s`。启动配置保存 `compat_pack_id`；schema 2 还保存 `compat_target_id`，因此一个 family 包可以覆盖多个 API-compatible 游戏版本，也可以在停止维护旧 target 后把它拆成独立 legacy 包。

## 12. 用户 MOD 测试建议

1. 先确认无普通 MOD 时游戏可启动。
2. 安装 BaseLib/RitsuLib 等基础库 MOD，查看 log 中 BaseLib/RitsuLib compatibility patch 是否正常。
3. 安装目标普通 MOD 到当前 launch profile 的 MOD 目录（全局 `<files>/mods/` 或隔离 `<files>/instances/<profile_id>/mods/`）。
4. 在附加设置中开启 MOD 总开关并确认单 MOD 未禁用。
5. 启动后查看日志：
   - `[Mods] Android mod initialization loaded ...`
   - dependency sort / TryLoadMod 相关日志；
   - 是否出现 assembly resolve 失败。
6. 若某 MOD 只支持特定游戏版本，优先在版本页切到匹配 payload 和 compat pack；需要同一本体多套 MOD/存档时，在版本页为同一个 game body 新建多个隔离 launch profile。
