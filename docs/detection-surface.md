# 注入与动态分析检测面审查

状态：源码与公开资料核对记录（2026-10-29）。这是检测面清单，不代表任何版本能保证目标 App 无法检测。真机上须按 Android 版本、ABI、目标 App 和 root 方案逐项验证。

## 当前清理进度

- 分析模块「动察 · DynaScope」使用 `io.github.dynascope.module.RuntimeEntry`、`libruntime_channel.so`，Agent 入口使用 `dev.runtime.service.AgentMain`，并同步了模块身份和本机 socket。探针由 Agent 临时安装时，预检结束或 Agent 重启后会恢复原安装状态。
- 分析模块通过 `RegisterNatives` 绑定 JNI 方法；当前 arm64/armeabi-v7a Debug so 的动态导出仅剩 Vector 要求的 `native_init` 与 JVM 加载用的 `JNI_OnLoad`。
- 分析模块的入口与策略文件使用 `META-INF/runtime/`；定制 Vector 的 daemon 与 Manager 同时支持该兼容路径及第三方现代模块的标准 `META-INF/xposed/`。原版 Vector 不识别分析模块的兼容路径。
- 定制 Vector 的 arm64、armeabi-v7a、x86、x86_64 Debug `libzygisk.so` 动态导出仅剩 `zygisk_module_entry`；Vector 已自行使用 `RegisterNatives` 注册 Java JNI 方法。真机运行时仍须验证。
- 导出表收窄不等于清空二进制字符串。当前 Vector Debug so 的字符串扫描仍能找到 `DobbyHook`、`Xposed`、`Vector` 和构建路径；这些属于 Debug 产物的剩余特征，不能把符号检查通过当作完整静态检查通过。
- 旧版资源兼容层动态生成的 `xposed.dummy.XResourcesSuperClass` 和 `xposed.dummy.XTypedArraySuperClass` 已协调改名为 `dev.runtime.compat.ResourceBase` 和 `dev.runtime.compat.TypedArrayBase`；已同步编译桩、资源类引用及 native Dex 生成器。Debug ZIP 与 Release native 构建通过，尚未经过真机资源兼容回归。
- 现代模块类加载器中的旧 API 拒绝规则和对应 native JNI 方法已移除；当前 Debug 与 Release native 库均不再包含 `de.robv.android.xposed.`。当前定制版允许第三方模块，不强制 API 102 模块的旧 API 访问限制。旧版桥接类仍存在于框架 Dex；若要完整移除，必须先把现代模块启动从 `XposedInit` 迁出，并评估依赖旧版 API 的 Manager 引导。
- 定制 Vector 的普通进程模块缓存与系统进程模块查询均已取消包名白名单，按启用状态、用户安装状态和作用域加载模块。Manager 与 daemon 同时识别标准 `META-INF/xposed/` 和兼容路径 `META-INF/runtime/`，同一 APK 优先使用标准路径的整套元数据；传统 `assets/xposed_init` 继续支持。发布前须验证第三方传统、现代及系统作用域模块的实际加载结果。
- 定制 Vector 的 Debug 和 Release 默认启用运行时 Dex 混淆；安装包里的原始 Dex 仍保留可识别描述符，运行时是否正确改写须在真机确认。Agent 的 root 模块 ID 与持久化目录已统一改名，并在首次启动时迁移旧状态。Vector 安装模块 ID、注入后的映射、ART/native Hook 状态和本机 IPC 仍是可观察面；不能用静态改名声称不可检测。
- 根模块 id 已由 `zygisk_vector` 改为 `rtvector`（`module.prop`、`cli` 目录探测、`Dex2OatServer` 的 hook 库路径同步改名），dex2oat bind mount 的挂载源不再携带 `zygisk` 字样；LSPlant 生成类/源名的头文件默认值改为 `Vector_`/`Dobby`，产物中不再有 `LSPHooker_` 字面量。子模块内部改动由 `patches/vector/0002-lsplant-neutral-defaults.patch` 经 `upstream.json` 的 `submodule_patches` 应用。

## 目标进程内可观察的特征

| 检测面 | 本项目源码证据 | 判断 |
| --- | --- | --- |
| 框架与模块类名、字符串 | `Vector/daemon/src/main/jni/obfuscation.cpp` 仅处理列出的 Dex 签名；`android/module/src/main/resources/META-INF/runtime/java_init.list` 保留固定入口类名 | 已有部分框架混淆，模块入口现为通用名称；固定名称与 Debug 构建仍可被识别 |
| 加载的 Dex、类加载器与堆内字符串 | `Vector/zygisk/src/main/cpp/module.cpp` 使用 `InMemoryDexClassLoader`；`FileSystem.kt` 将框架 Dex 放入共享内存；分析模块加载自己的类 | 即使文件名变化，内存中的加载器、类和字符串仍可能被检查 |
| native 映射与可执行内存 | Vector 注入成功后 `SetAllowUnload(false)`，因为 ART/JNI 跳板仍指向其库；分析模块加载 `libruntime_channel.so` | 可从目标进程自身的映射、可执行内存和代码页观察；改名不消除映射 |
| native 动态符号 | 目前用 ELF version script 限制导出；arm64 Debug `libzygisk.so` 仅导出 `zygisk_module_entry`，分析模块仅导出 `JNI_OnLoad` 和 `native_init` | `strip` 不会自动删除 `.dynsym`；须分别审查每个 ABI 的最终产物及运行时加载 |
| Hook 后的代码与运行时元数据 | `android/module/src/main/cpp/analysis.cpp` 用 Dobby 修改 native 函数入口并 Hook `RegisterNatives`；Vector 的 `InitArtHooker`/`InitHooks` 安装 ART/JNI Hook | 目标可核对函数前导代码、跳板和 ART 方法入口；属于机制性痕迹 |
| 栈与异常行为 | `Vector/xposed/src/main/kotlin/org/matrix/vector/impl/hooks/` 的 Hook 链和分析模块的 Java 拦截器参与调用 | 栈内容、异常、反射行为和调用时序可能变化；具体可见性取决于 Hook 点 |
| 线程名与本机 IPC | 分析模块创建 `runtime-send`、`runtime-receive`、`runtime-connect` 线程，连接抽象 socket `runtime_channel_ipc` | 固定名称已去掉项目特征，但同进程线程和 FD 仍可被检查；全局 socket 可被探测 |

## 设备级与间接特征

| 检测面 | 本项目源码证据 | 可见性边界 |
| --- | --- | --- |
| 已安装 APK 与模块元数据 | 分析模块和 Agent 的 Manifest、Vector 的 `module.prop`、root 模块目录有固定身份 | Android 包查询受版本与权限限制；`/data/adb` 通常不能由普通 App 直接读取 |
| 进程、服务、文件和 socket | Agent 常驻进程名 `RuntimeService`，Vector 使用 `/data/adb/lspd`，Agent 使用两个本机 socket | 目标是否能查询取决于 Android 沙箱、SELinux、root 和可见性权限 |
| 系统属性与优化状态 | `Vector/zygisk/module/system.prop` 设置 `dalvik.vm.dex2oat-flags=--inline-max-code-units=0`；daemon 也可能通过 `resetprop` 调整 | 属性值与编译行为可能成为旁证，不能仅凭一项归因于 Vector |
| Root、Zygisk、ROM 状态 | Vector 通过 Zygisk 注入；Agent 作为 Magisk/APatch 模块运行 | 与目标进程中的固定名称无关；设备侧检测或远端完整性校验可能独立发现 |
| 行为与时序 | 分析模块同步取启动规则、安装 Hook、上报事件；Agent 可能强制停止并重启目标 | 启动时间、调用结果或业务状态可能变化；容易与正常设备差异混淆 |

## 证据与判定方法

- JNI 注册采集仅由有效的 `jni_register` 规则开启，模块加载和普通 Java/native 规则不启动该采集 Hook；规则快照在目标 ClassLoader 就绪前即可启用早期采集。采集器按进程共享，最后一个订阅结束时停止采集。
- 当前 Vector native API v2 不提供并发撤销屏障及 Hook 归属证明。已发布的 native 跳板保留至进程结束，停止或更新相关规则返回 `restart_required`，Agent 沿用原有目标进程停止/重启流程完成清理；不能把逻辑停用写成代码已经恢复。
- native 安装线程仅在存在未安装且未过期的 native 规则时运行，移除/过期后退出，后续任务可以重新启动。Agent 控制连接继续保留以接收新任务。

- 静态检查最终 APK/ZIP：类名、字符串、Manifest、模块元数据、ELF `.dynsym`、Build ID 和各 ABI；源码中的改名不能替代产物检查。
- 动态检查目标进程：`maps`、`task`、`fd`、类加载器、调用栈、函数入口与 ART 方法状态；记录被测试 App 的权限及 Android 版本。
- 把“目标进程直接可见”和“需要 root、额外权限或服务端判定”分开；包查询、其他进程列表和 `/data/adb` 的可见性并不相同。
- 与干净基线比较，避免把普通系统库、正常匿名映射或性能波动误判为本项目特征。

## 检测器实测（2026-11-28，设备 99b2b08，Android 13，arm64，APatch + zygisksu）

对象：一套四组 self-scan 检测（只能观察当前进程）：①执行 `am`/`pm` 命令并检查输出中的 `LSPHooker`；②`/proc/self/{maps,mountinfo,status,cmdline}` 与 fd 链接目标中搜七字符串（`org.lsposed.lspd`、`LSPosed`、`LSPlant`、`LSPHooker_`、`lspd`、`zygisk`、`riru`）；③对 11 个 `de/robv` 与 `org/lsposed/lspd` 类逐一 FindClass；④按 dex/oat/vdex/dalvik/jit-cache/匿名过滤扫描内存搜五字符串。全部用 root 侧等价手段实测（内存扫描为覆盖全部可读区域的超集实现）。

| 状态 | 组② proc/fd | 组③ FindClass | 组④ 内存五串 | 组① 命令输出 |
| --- | --- | --- | --- | --- |
| 未注入 | 0 命中（改名前 mountinfo 因 `zygisk_vector` dex2oat 挂载源命中 2 处，改名后归零） | 0 | 0 | 0 |
| 注入 | **maps 命中 6 行**（见下） | 11 个类名在全部可读内存零出现，FindClass 必然失败 | 五字符串零命中；`LSPlant`×3 位于 `libzygisk.so` 文件映射内，被该检测器自身的路径过滤排除 | 命令输出 0 命中（HideMyApplist 未安装，输出为常规 am/pm 错误） |

- 注入态 maps 的 `zygisk` 残留是 Zygisk 通道固有：宿主自身映射 `/data/adb/modules/zygisksu/lib64/libzygisk.so`，且协议要求模块 so 位于 `<id>/zygisk/<abi>.so`（现为 `/data/adb/modules/rtvector/zygisk/arm64-v8a.so`）。仅影响被注入的进程，未注入进程的 Zygisk 宿主映射会被卸载（systemui 实测 0 命中）。
- 组③ 佐证：运行时 Dex 混淆实测只改写列出的前缀（`de/robv`、`org/matrix/vector/core|nativebridge|service` 等），混淆后前缀在内存零出现；`org/matrix/vector` 其余子包（331 处）与 `io/github/dynascope` 模块描述符（12 处）在 `[anon:dalvik-DEX data]` 中原样可见。它们不在该检测器字符串表内，但属于更宽的检测面。
- 冷启动 `com.chunqiunativecheck` 会以 exit(12) 自行退出（`am_proc_died` 事件、crash 缓冲无记录）；冻结进程会被 AMS 以 "bg anr" 杀掉。均与注入无关。

## 公开资料

- OWASP MASTG [Hardening Against Runtime Hooking](https://mas.owasp.org/MASTG/best-practices/MASTG-BEST-0041/)：组合已知工具特征与代码、内存完整性检查；列出 GOT、inline 跳板及 ART 入口变化。
- OWASP MASTG [Reverse Engineering Tool Detection](https://mas.owasp.org/MASTG/knowledge/android/MASVS-RESILIENCE/MASTG-KNOW-0030/)：内存映射、内存字符串、线程、Unix socket、进程与端口等检测面，并说明各自局限。
- OWASP MASTG [Runtime Integrity Verification](https://mas.owasp.org/MASTG/knowledge/android/MASVS-RESILIENCE/MASTG-KNOW-0032/)：内联跳板、库映射和运行时元数据检查。
- OWASP MASTG [Root Detection](https://mas.owasp.org/MASTG/knowledge/android/MASVS-RESILIENCE/MASTG-KNOW-0027/)：root 文件、二进制、包、进程和文件系统状态的组合检测。
