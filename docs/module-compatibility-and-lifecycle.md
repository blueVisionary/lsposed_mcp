# 模块兼容性与按需采集修改记录

日期：2026-12-04；2026-12-11 更新为仅支持现代 LSPosed 模块；2026-12-12 增加 APatch KPM 模块 maps 过滤验证。

## 修改结果

Vector 的普通进程和 system_server 模块查询已解除仅接纳 `io.github.dynascope.module` 的限制。已启用的第三方模块按现有作用域、用户安装状态、API 兼容性和 staticScope 加载，不自动启用其他模块，不扩大已有作用域。内部 `lspd` 包的既有排除保留。

现代模块同时支持标准 `META-INF/xposed/` 和配套模块的 `META-INF/runtime/`。同一 APK 同时包含两套入口时，统一选择标准路径，入口、属性、native 列表、scope 均从同一套目录读取。传统 `assets/xposed_init` 与 `de.robv.android.xposed` API 已移除，Manager 和 daemon 均不再识别传统模块。API 100 仍明确报告不支持，API 101/102 继续按现有实现处理。

配套分析模块不再在 JNI_OnLoad 中安装 RegisterNatives 采集 Hook。仅有效的 jni_register 规则启用采集，多个任务共享一次安装；最后一个订阅结束后停止采集。启动快照在目标 ClassLoader 尚未出现时即可启用采集。运行中开启只能采集后续注册，需要启动早期结果时使用现有冷启动流程。

JNI 规则状态区分 installed、pending_init 和失败原因。安装失败不会显示已安装；初始化等待最多 5 秒。采集保留目标 RegisterNatives 的原始返回值和异常，任务切换以快照编号过滤旧回调。

普通 native 规则按规则版本关联事件，观察规则使用任务有效期，替换规则继续受较短 Mock 有效期限制。等待 native 库的安装线程按需启动，规则取消或到期后退出，可再次启动。已安装规则的跳板和字段不在仍有调用时复用。

## 停止与重启

当前 Vector native API v2 只有 Hook/unhook 函数，没有调用静止屏障、Hook 所有权验证和可确认的并发安全撤销约定。因此本实现不对已发布的 native 跳板执行有风险的销毁：先停止采集/替换，保留原函数转发能力，报告 restart_required。

Agent 的 stopAnalysis 沿用原有流程：等待模块确认；不能确认则停止目标进程，核实退出后才报告 stopped，并按原有逻辑恢复其他受影响任务。对正在运行的任务更新已安装 native 规则时，状态明确要求重新启动分析。仅 Java Hook 可正常撤销时不要求额外重启。共享 JNI 采集还有其他订阅时，停止一个任务不撤掉其他任务的采集器。

任务停止不是“Vector 从进程内完全卸载”。框架的 ART Hook 初始化、现代模块加载和 Agent 控制连接仍保留；不尝试强制卸载框架库。

## 已完成验证

| 检查 | 结果及范围 |
| --- | --- |
| Android 构建 | 分析模块 Debug/Release、Agent Debug 构建通过；模块覆盖 arm64-v8a/armeabi-v7a |
| Vector 构建 | Debug/Release ZIP 均通过，覆盖 arm64-v8a、armeabi-v7a、x86、x86_64 |
| PC 自动测试 | 12 项通过，包括重连时保留 partial/restart_required/pending_load 诊断 |
| native 生命周期测试 | 真机独立进程执行，以模拟 Hook 接口验证默认不安装、接口未就绪、安装失败、共享安装、快照/期限、工作线程重建、在途调用停止和原函数转发 |
| 模块元数据测试 | 测试已更新为验证标准 API 101/102、runtime、双目录优先级、staticScope、传统入口拒绝、API 100 拒绝 |
| LSPosed 真机加载 | `f32d99ee`（Android 15、APatch）通过仅标准 `META-INF/xposed/` 模块加载和端到端预检；三次夹具调用均为 Java 替换值 101、native 替换值 202，观察方法保持原结果；传统 `dev.keeta.capture` 启用后仍不加载，已恢复禁用 |
| APatch KPM maps 过滤 | `f32d99ee`（MOMO 11284、KernelPatch 0.13.9、Linux 5.15.167）通过控制查询、原函数转发、零规则、单规则、禁用恢复、Manager 开关和模块启停同步；目标 APK 路径从进程 maps 消失，禁用后恢复；三组 Java/native 夹具结果保持 `javaOne=101`、`nativeOne=202`、`javaTwo=12`、`nativeTwo=12`，原异常不变。`a44b7e24` 使用同版本内核通过 MOMO 安装 KPM，定制 `io.github.vector.mapsverify` 在 `com.bvgvsuam.jcleab` 中记录 `module_loaded`、`activity_hook_installed` 和 `activity_create`，进程 maps 中无验证模块 APK 路径。`f32d99ee` 采用临时加载，`a44b7e24` 采用 MOMO 安装，未嵌入 boot 镜像 |
| 产物审计 | 所有 DEX 均纳入扫描；各 ABI 的模块导出仅 JNI_OnLoad/native_init，Vector 导出仅 zygisk_module_entry |
| 补丁重建校验 | tools/prepare_vector.py --check 通过，更新已写入受版本控制的 Vector 集成补丁 |

早期元数据测试只使用 /data/local/tmp 的独立测试程序。2026-12-11 的 LSPosed 回归在 f32d99ee 部署了定制 Vector 并重启，临时启用传统模块后已恢复；最终保留修复版 `rtvector`、正常 runtime 分析模块和原探针作用域，测试任务均已停止并释放。

以上测试不等同于新版本框架下的完整模块注入回归。尚需部署后验证实际现代多模块 Hook、system_server 加载、传统模块拒绝、JNI 启动早期覆盖以及春秋检测变化；不据此承诺第三方现代模块全部兼容或春秋零异常。

## 产物与证据

- 分析模块：`android/module/build/outputs/apk/debug/module-debug.apk`。
- Release 模块：`android/module/build/outputs/apk/release/module-release-unsigned.apk`，未签名，不能直接安装。
- Vector：`Vector/zygisk/release/Vector-v2.2-3119-Debug.zip` 和 `Vector-v2.2-3119-Release.zip`。
- Agent 安装包：`dist/lsposed-mcp-agent.zip`。
- 构建和测试日志：`reports/module-build.log`、`reports/vector-build.log`、`reports/pc-tests.log`、`reports/native-lifecycle-test.log`、`reports/module-metadata-test.log`。
- 字符串、DEX、导出和 SHA-256：`reports/artifact-audit.json`。
- 2026-12-11 LSPosed 真机证据：`reports/device-lsposed-20261211/calls.jsonl`、`standard-only.log`、`core-rename.log` 和 `artifact-audit.json`。
- 2026-12-12 KPM 证据：`reports/device-maps-kpm-20261212/acceptance/calls.jsonl`、`acceptance-manager/calls.jsonl`、`artifact-audit.json` 和设备内核 BTF 布局记录；`a44b7e24` 证据位于 `reports/device-maps-kpm-20261212/a44b7e24/`。

审计确认 Release native 库仍存在 LSPlant、LSPHooker_ 等字节特征。这不证明它们一定处于春秋扫描区域，也不证明运行时生成类名未被覆盖。运行时混淆和具体命中分支需要部署后单独验证。

测试源码在 `tools/native_lifecycle_test.cpp` 和 `tools/ModuleMetadataTest.java`。后者测试 APK 内元数据和 DEX 读取，不以模拟 APK 通过读取宣称其已经完成 Android 安装或框架注入。

## 重复验证

```text
python3 tools/prepare_vector.py --check
python3 -m pytest pc/tests -q
./Vector/gradlew -p android :module:assembleDebug :module:assembleRelease :agent:assembleDebug
./Vector/gradlew -p Vector :zygisk:zipDebug :zygisk:zipRelease
python3 tools/audit_artifacts.py android/module/build/outputs/apk/debug/module-debug.apk android/module/build/outputs/apk/release/module-release-unsigned.apk Vector/zygisk/release/Vector-v2.2-3119-Debug.zip Vector/zygisk/release/Vector-v2.2-3119-Release.zip --output reports/artifact-audit.json
```

运行 native 测试时，用 Android NDK clang++ 按设备 ABI 编译工具中的测试文件，链接 dl/log 并使用静态 C++ 运行库，在独立 shell 进程执行。元数据测试使用已构建 daemon/manager 的 class 文件和 Android SDK 编译，通过 d8 转为 DEX 后在独立 app_process 中执行；manager 模式最后一个参数为 manager，需要可获取真实系统 PackageManager 的上下文。
