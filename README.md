# LSPosed MCP

项目已进入研发阶段。当前实现包含 PC MCP Server、手机 Agent root 模块、Vector 最小接口适配、分析模块 APK 和探针 APK。已在 `99b2b08`（Android 13、arm64、APatch）执行目标 App Hook 测试，并在 `f32d99ee`（Android 15、arm64、APatch）验证仅标准 `META-INF/xposed/` 的现代 LSPosed 模块加载、Java/native Hook 和传统模块拒绝；单设备测试不能替代下述完整发布矩阵验收。

- [架构方案](docs/architecture.md)：产物边界、连接方式、任务与规则、Hook、事件和自动预检。
- [验收标准与测试计划](docs/acceptance-test-plan.md)：发布矩阵建议、验收门槛和逐项测试案例。
- [注入与动态分析检测面](docs/detection-surface.md)：对照源码与公开资料的特征清单、可见性和验证方法。

## 本地构建

需要 Python 3.11+、Git、JDK 21 和 Android SDK（设置 `ANDROID_HOME`）。仓库已包含 Vector 源码及其依赖，克隆本仓库即可获得当前修改，无需额外初始化子模块。准备脚本用于检查源码目录是否齐全。

```sh
python3 tools/prepare_vector.py
python3 -m venv .venv
.venv/bin/pip install -e './pc[test]'
.venv/bin/pytest -q pc/tests
./Vector/gradlew -p android :agent:assembleDebug :module:assembleDebug :probe:assembleDebug
./Vector/gradlew -p Vector :zygisk:zipDebug
python3 tools/package_agent.py
```

`Vector/` 及其依赖以普通源码文件纳入本仓库，后续修改直接在本仓库提交。上游来源和导入时的基线提交记录在 `patches/vector/source-repositories.json`；各目录保留原有许可证，Vector 遵循 GPL-3.0。`patches/vector/upstream.json` 和补丁文件保留用于历史参考，当前代码以 `Vector/` 为准。可用 `python3 tools/prepare_vector.py --check` 检查源码目录；显式指定其他 `--directory` 时仍支持从原始基线和补丁恢复独立工作副本。

定制 Vector 仅支持现代 LSPosed 模块及标准模块入口，保留作用域、Hook、热重载和远程配置能力。传统 Xposed 模块兼容层已移除；框架自身需要的反射与 before/after Hook 已迁移到 Vector 自有实现。JNI 注册采集按规则开启，已发布 native Hook 无法安全撤销时要求重启目标进程。修改范围、验证结果及部署后待测项见 [模块兼容性与按需采集记录](docs/module-compatibility-and-lifecycle.md)。

APatch 设备可使用 `kpm/vector-maps.kpm` 隐藏注入模块的 APK `maps` 记录。Vector ZIP 已包含该 KPM 和 `bin/arm64-v8a/vector-kpmctl`。安装 Vector 后，在已授权 root 的 APatch 设备上运行 `python3 tools/install_apatch_kpm.py SERIAL` 即可自动校验 APatch、`arm64-v8a` 与内核版本，将 KPM 原子写入 `/data/adb/ap/kpm/vector-module-maps/vector-module-maps.kpm` 并重启验证，之后由 KernelPatch 在每次开机时自动加载；也可在 APatch Manager 中临时加载或嵌入 boot 镜像。脚本输出 JSON，支持 `--check`（只读检查，未启用时退出码为 1）和 `--no-reboot`（仅写入，下次重启生效），便于 AI 自动部署。随后在 Vector Manager 的系统状态页开启「从进程 maps 中隐藏模块 APK」（默认开启）。守护进程会在模块启停和作用域变化后同步进程名、UID 与 APK 完整路径，KPM 只过滤对应进程的 `/proc/<pid>/maps` 输出，不修改实际内存映射。临时加载在重启后失效；卸载 Vector 时控制工具会先关闭过滤。当前实现面向 arm64，已适配 Linux 5.15.167 与 5.10.236（android12-9，偏移取自 kernel/common @ fb24cf99ad97 与该设备 IKCONFIG 的 offsetof 实测）的内核结构偏移，安装脚本会拒绝在其他内核版本上写入或加载。未加载 KPM 时界面显示不可用，模块注入不受影响。

产物位于 `dist/lsposed-mcp-agent.zip`、`android/module/build/outputs/apk/debug/module-debug.apk` 和 `Vector/zygisk/release/` 中的定制 Vector ZIP。将 Agent ZIP 交给 Magisk/APatch 安装，将分析模块 APK 安装到手机，再使用定制 Vector；重启后检查三者状态。Agent 首次启动会在 `/data/adb/runtime_analysis_service/identity.json` 生成设备身份。

分析模块名称为「动察 · DynaScope」，包名为 `io.github.dynascope.module`，Agent 本机接入 socket 为 `runtime_agent_ipc`。模块元数据使用 `META-INF/runtime/`，必须与此定制 Vector 配套使用，旧 APK 和原版 Vector 不兼容。从旧版升级时先卸载旧的 `dev.runtime.channel`（更早版本为 `io.github.lsposedmcp.module`），再安装新 APK，并同步更新 Agent ZIP 与定制 Vector；旧版 Agent 与新版 PC 接入协议不兼容。定制 Vector 的 Debug 和 Release 均启用运行时 Dex 混淆；本地构建不能代替真机隐蔽性验收。

Agent root 模块 ID 已改为 `runtime_analysis_service`。从旧模块升级时，先禁用旧模块，再安装新 ZIP 并重启；新模块首次启动会把旧数据目录迁移到新目录，保留设备身份、任务和事件。确认新 Agent 正常后再卸载旧模块，避免两个 Agent 同时运行。

此定制 Vector 不设置模块包名白名单。第三方现代 LSPosed 模块启用并配置作用域后，按 Vector 的正常加载流程注入，包括目标 App 和 `system_server`。支持现代模块的标准 `META-INF/xposed/` 元数据以及现有分析模块的 `META-INF/runtime/` 元数据；同一 APK 同时包含两套现代元数据时，统一优先读取标准路径，不混用入口、属性或作用域。仅支持现代 libxposed API 101/102，API 100 模块需升级；传统 `assets/xposed_init` 和 `de.robv.android.xposed` API 不再提供。

## VPN 与 SIM 调用监控

`/Users/vectra/workspace/apkpatch/bKash/lsposed-signal-monitor` 是独立的只读 LSPosed 模块，当前仅在 `com.bKash.customerapp` 进程安装 Hook。它观察 `ConnectivityManager`、`NetworkCapabilities`、`NetworkInfo`、`NetworkInterface`、`TelephonyManager` 和 `SubscriptionManager` 的常见检测方法，在 `VpnSimMonitor` logcat 标签下输出每次调用的参数、原始返回值或异常、线程和最多 32 层调用堆栈。模块不修改目标方法的结果。返回对象和数组会以字符串或有限长度 JSON 展示；敏感的运营商、订阅和网络信息只应在受控设备上采集。

```sh
cd /Users/vectra/workspace/apkpatch/bKash/lsposed-signal-monitor
ANDROID_HOME="$HOME/Library/Android/sdk" ./gradlew :signal-monitor:assembleDebug
adb install -r /Users/vectra/workspace/apkpatch/bKash/lsposed-signal-monitor/module/build/outputs/apk/debug/signal-monitor-debug.apk
adb shell su -c '/data/adb/lspd/cli modules enable io.github.dynascope.signalmonitor'
adb shell su -c '/data/adb/lspd/cli scope add-atomic io.github.dynascope.signalmonitor com.bKash.customerapp/0'
adb shell am force-stop com.bKash.customerapp
adb shell monkey -p com.bKash.customerapp 1
adb logcat -d -s VpnSimMonitor:I '*:S'
```

首次升级到取消模块白名单的版本，须用更新后的 `patches/vector/0001-dynascope-integration.patch` 重建 Vector、安装 ZIP 并重启设备。此后安装第三方模块只需启用模块、配置作用域并重启目标进程，无须修改框架白名单或重新构建 Vector。日志只记录实际发生的 API 调用，未出现某方法不代表 App 从未调用它；Java 之外的 native 检测也不在此模块覆盖范围内。

## PC 接入

通过 USB 配对并建立 ADB 转发后，运行长期驻留的 MCP Server：

```sh
LSPOSED_STATE_DB="$HOME/.local/share/lsposed-mcp/state.db" .venv/bin/lsposed-mcp
```

MCP Streamable HTTP 地址为 `http://127.0.0.1:8000/mcp`。AI 的 MCP Client 连接该地址，调用 `connect_adb(serial)` 建立手机通道。网络连接前，在 ADB 可用时运行 `python3 tools/provision_tls.py SERIAL`，重启 Agent，并设置脚本输出的 `LSPOSED_CA_CERT`；之后可调用 `connect_network(device_id, host, 28767)`。手机没有 ADB 和网络通道时只能继续执行已提交规则并缓存事件，PC 无法确认手机实时状态。

`probe_device(device_id)` 除 `ready`、`endToEndVerified` 外，还返回 `rootImplementation`、`kpmInstalled`、`kernelMapsFilter`（`enabled`、`disabled`、`unavailable`、`unsupported`）和 `kernelMapsRules`。APatch 设备未加载 KPM 时 `kernelMapsFilter` 为 `unavailable`：`kpmInstalled=false` 表示尚未安装，可运行 `tools/install_apatch_kpm.py` 自动安装；`kpmInstalled=true` 表示已写入 APatch 目录，重启后生效。`ready` 仍只表示 Agent、Vector、模块与 Hook 通路可用，需要 maps 隐藏时应确认 `kernelMapsFilter == "enabled"`。

Claude Code 和 Codex 均应连接同一个长期驻留的 HTTP Server，不要将 `python -m lsposed_mcp.server` 配置为 stdio MCP Server。先按上面的命令启动服务，再分别配置客户端：

```sh
claude mcp add --scope user --transport http lsposed_mcp http://127.0.0.1:8000/mcp
codex mcp add lsposed_mcp --url http://127.0.0.1:8000/mcp
```

用 `claude mcp get lsposed_mcp` 检查连接状态；在 Claude 中调用 `list_devices` 可验证工具链路。若已存在同名错误配置，先用 `claude mcp remove lsposed_mcp -s user` 或 `codex mcp remove lsposed_mcp` 删除对应条目后重新添加。

## 当前限制

- Native replace 当前只实现 `i32(i32)`、`i32(i32,i32)` 两种签名；其他签名由规则校验拒绝。
- 自动预检含探针 App，目标 App 的 SELinux 域仍需单独验证。
- Vector 的 `scope add-atomic` 和 `scope effective` 需要先构建并部署此仓库中的定制版本。
- Debug 分析模块含显式规则触发的验收夹具 `io.github.dynascope.module.AcceptanceEntry$Fixture` 与 `libruntime_fixture.so`，用于在目标进程内核对 Java 修改、native 两种签名及撤销结果；Release 不包含这些夹具。`tools/device_acceptance.py` 通过 MCP 执行连接、预检、规则替换和清理并保存调用证据。
- [验收计划](docs/acceptance-test-plan.md)中的完整发布矩阵尚未完成；支持机型、ROM、Android/ABI 矩阵需在真机验证后冻结。
