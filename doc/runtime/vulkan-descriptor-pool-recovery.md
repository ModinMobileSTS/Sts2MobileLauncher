# Vulkan 描述符池分配恢复（原生源码补丁）

**状态：维护者审阅补丁；已接入显式源码构建，未接入默认模板运行库或发行内置运行库。**

## 作用与边界

本次目标仅为排查和修复 Vulkan 下的卡牌渲染异常；该候选针对同次异常会话中记录到的 Godot 描述符集分配失败，实际视觉修复效果仍需真机验证。保留 Vulkan，不切换 OpenGL ES，不修改卡牌 shader、光效、输入或游戏存档。

日志特征：

```text
Cannot allocate descriptor sets, error -12.
Condition "!driver_uniform_set" is true. Returning: RID()
Parameter "us" is null.
```

`-12` 是 `VK_ERROR_FRAGMENTED_POOL`，不是普通内存不足错误。补丁也处理 `VK_ERROR_OUT_OF_POOL_MEMORY`；host/device OOM、device lost 等其他失败保持立即返回，不重试。该错误证明原生资源绑定失败，不能单凭它确认某张卡牌、某个 CanvasGroup 或具体材质的故障来源。无需小窗或失焦事件即可触发，不在输入生命周期层修补。

**交付的是原生引擎源码差异，不是当前设备上已生效的运行库修复。** 本仓库不包含完整定制 Godot 源码；[补丁](<../../tools/android/godot-patches/0001-vulkan-descriptor-pool-retry.patch>) 已加入 `tools/android/native/build-godot.sh` 的显式源码构建序列，只有 `STS2_NATIVE_MODE=godot|full|coreclr|dual` 重编匹配引擎时才会改变输出运行库。默认 `template` 同步、启动器构建、C# 兼容包构建仍不会应用此补丁；当前同步脚本仍复制外部已编译的 AAR/native 库，不会改写参考运行库。仅重新构建默认模板 APK 不能使源码补丁生效。

## PR 范围与行为兼容性

- 本仓库增加维护者显式使用的源码差异、离线工具、测试与说明，不修改游戏程序集、兼容层、shader、输入、存档、联机或默认渲染设置；补丁只接入显式的自编引擎序列，不改变默认模板流程。补丁工具默认只读检查，只有 `--apply` 才写源码。
- 应用到引擎后，正常路径仍复用可用池并执行一次描述符集分配；增加隔离状态过滤和创建失败的空句柄防护，不增加成功分配的 Vulkan 调用次数。这不等于逐指令零改动或零开销。
- 只有两类明确的池级错误触发换池，且最多重试一次；保留原有资源退休时机和最终失败返回，不新增清缓存、强制 GPU 等待、延时重试或场景重载。卡牌渲染的实际改善仍须通过原场景真机对照确认。

## 修复逻辑

1. 正常分配仍优先复用容量可用的池；成功只分配一次。保留原有初始化、首次 `vkAllocateDescriptorSets`、`DEV_ASSERT` 和最终 `if (res)` 错误处理，仅在失败路径插入一次重试，不将原流程重写成循环，也不为测试添加专用源码标记。
2. 若返回上述两个池级错误，隔离失败池，撤销**当前尝试**的占位计数，然后强制创建新池，只再尝试一次。总分配次数最多两次，不在同一坏池上反复重试。
3. 普通池内已有成功集合继续有效，不能为恢复而立即 reset/destroy；线性池保留本轮累计成功分配的计数。最后一个计数释放、池销毁时，清除该句柄的隔离记录，防止 Vulkan 复用句柄后误判。
4. 失败回滚可能删除整个池索引桶；下一次尝试重新获取迭代器，不访问已失效的桶或引用。创建池失败在解引用迭代器之前返回。
5. 在线性池原有、安全的 reset 时机检查 `vkResetDescriptorPool` 返回值：成功才把该池计数清零并解除隔离；失败保持计数、主动隔离该池并报告错误。不清空其他池或其他 frame/index 的隔离状态，也不提前 GPU 同步边界。
6. 新池仍失败时保留最终错误；不吞错误、不伪造有效句柄，也不承诺恢复于内存不足或设备丢失。首次可恢复错误会输出包含原始 VkResult 的一次换池重试警告。

**定制引擎集成前必须核验同步约束：** 池创建、失败回滚、普通释放与线性 reset 对池映射及实例级隔离集合的访问必须处于同一外部串行化域。不同线程仅使用不同 linear index 不足以保护共享集合；如 fork 允许并发，必须一致保护相关操作，而不是仅锁某次 `insert/erase`。reset/destroy 还必须遵守原有 GPU 提交退休/fence 边界，CPU 锁不能替代 GPU 同步。宿主故障注入测试不证明这些上层约束。

## 上游基线与应用

差异以 [Godot 4.5.1-stable Vulkan 后端](<https://github.com/godotengine/godot/tree/4.5.1-stable/drivers/vulkan>) 为基线。该版本与日志中的错误函数/位置相符，但不代表官方引擎能直接替换游戏使用的定制 Mono/Spine 引擎。定制 fork 必须逐项核对改动；上下文不匹配时工具拒绝，不按新偏移猜测，也不自动下载或覆盖引擎。

上游原文件 SHA-256（LF，用于溯源，不是对任意定制 fork 的认证）：

| 文件 | SHA-256 |
| --- | --- |
| `drivers/vulkan/rendering_device_driver_vulkan.h` | `dc05eda29a2fd001bdfac7264a7bba73be576b77da1ee6c27f8d42a9d24f5c19` |
| `drivers/vulkan/rendering_device_driver_vulkan.cpp` | `82b4d15deb8b058596ecd697c503b75a15e14968ddef8555de594e98f5a980bf` |

使用 [源码补丁工具](<../../tools/android/patch-godot-vulkan-pools.py>)（Python 3 与 Git）：

```bash
# 默认只检查，不写文件；输出 pristine 或 applied。
python3 tools/android/patch-godot-vulkan-pools.py /path/to/matching-godot --check

# 显式修改外部引擎的两个 Vulkan 源文件。
python3 tools/android/patch-godot-vulkan-pools.py /path/to/matching-godot --apply

# 撤回本补丁，不撤销源码的其他改动。
python3 tools/android/patch-godot-vulkan-pools.py /path/to/matching-godot --reverse
```

工具整份补丁检查后才修改，已应用/已撤回的重复操作幂等；只应用一半、未知上下文、目标文件缺失、符号链接/junction/hardlink 均拒绝。不要用强制应用、零上下文补丁或二进制偏移写入绕过检查。工具不会重建 native 库或改变渲染器设置。

## 回归验证

```bash
# 离线：真实 Git 应用/撤销、幂等、未知/半应用拒绝、路径和写入安全。
python3 tools/android/test-godot-vulkan-pools.py -v

# 从临时副本中提取应用后的原始 C++ 分配片段与完整池 helper/reset 方法。
python3 tools/android/test-godot-vulkan-native.py --source-root /path/to/matching-godot --require-compiler

# PATH 没有编译器时可显式指定 clang++、g++ 或 Zig（工具不会自动下载）。
python3 tools/android/test-godot-vulkan-native.py --source-root /path/to/matching-godot --compiler /path/to/zig --require-compiler
```

前一组不需要完整引擎、Android SDK 或商业游戏数据。后一组需要匹配的两个源码文件与支持 C++17 的 clang++、g++ 或 Zig；`--require-compiler` 在缺少源码/编译器时失败，不带该参数才明确报告 SKIP，不能算成行为测试通过。

原生回归不在 Python 中复制恢复算法：第一套提取实际 allocation block，在 fake Vulkan/池 helper 下验证正常分配、两类换池恢复、重试上限、非池级错误、创建失败与空池回滚；第二套提取完整 `_descriptor_set_pool_find_or_create`、`_descriptor_set_pool_unreference` 与 `linear_uniform_set_pools_reset`，用容器 API 形状适配器验证隔离池跳过、强制新池、计数/隔离回收、桶删除重建及 reset 成功/失败/其他 index 边界。适配器不等于真实 Godot 容器，也不验证多线程或 GPU；即使这些测试通过，也不能代替完整 Godot 编译、Vulkan Validation Layers、跨帧线性池压力测试和真实 Mali GPU 视觉回归。

未来重建定制引擎时，`build-godot.sh` 会在既有 Godot patch series 之后应用本补丁；仍应保留原有 Mono/Spine/FMOD ABI 与来源校验，并确认实际打包的 debug/release 原生库均来自补丁后的源码。真机重点验证正常长局、Boss 场景切换、能力药水三选一、频繁卡牌提示及反复分配/释放；成功重试后不应再为该次分配产生无效 uniform-set 连锁错误，持续失败仍必须可见。

## 来源与许可

基于 [Godot Engine 4.5.1-stable](<https://github.com/godotengine/godot/tree/4.5.1-stable>) 的 MIT 源码上下文制作。随补丁保留 [Godot MIT 许可证](<../../tools/android/godot-patches/LICENSE.godot.txt>)，不提交完整引擎、原生运行库或商业游戏资源。
