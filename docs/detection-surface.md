# 注入与动态分析检测面审查

状态：源码与公开资料核对记录（2026-10-29）。这是检测面清单，不代表任何版本能保证目标 App 无法检测。真机上须按 Android 版本、ABI、目标 App 和 root 方案逐项验证。

## 当前清理进度

- 分析模块「动察 · DynaScope」使用 `io.github.dynascope.module.RuntimeEntry`、`libruntime_channel.so`，Agent 入口使用 `dev.runtime.service.AgentMain`，并同步了模块身份和本机 socket。探针由 Agent 临时安装时，预检结束或 Agent 重启后会恢复原安装状态。
- 分析模块通过 `RegisterNatives` 绑定 JNI 方法；当前 arm64/armeabi-v7a Debug so 的动态导出仅剩 Vector 要求的 `native_init` 与 JVM 加载用的 `JNI_OnLoad`。
- 配套分析模块的入口与策略文件位于 `META-INF/runtime/`；定制 Vector 的 daemon 与 Manager 同时兼容第三方模块的标准 `META-INF/xposed/`。原版 Vector 不识别 runtime 路径。
- 定制 Vector 的 arm64、armeabi-v7a、x86、x86_64 Debug `libzygisk.so` 动态导出仅剩 `zygisk_module_entry`；Vector 已自行使用 `RegisterNatives` 注册 Java JNI 方法。真机运行时仍须验证。
- 导出表收窄不等于清空二进制字符串。当前 Vector Debug so 的字符串扫描仍能找到 `DobbyHook`、`Xposed`、`Vector` 和构建路径；这些属于 Debug 产物的剩余特征，不能把符号检查通过当作完整静态检查通过。
- 旧版资源兼容层动态生成的 `xposed.dummy.XResourcesSuperClass` 和 `xposed.dummy.XTypedArraySuperClass` 已协调改名为 `dev.runtime.compat.ResourceBase` 和 `dev.runtime.compat.TypedArrayBase`；已同步编译桩、资源类引用及 native Dex 生成器。Debug ZIP 与 Release native 构建通过，尚未经过真机资源兼容回归。
- 现代模块类加载器中的旧 API 拒绝规则和对应 native JNI 方法已移除；当前 Debug 与 Release native 库均不再包含 `de.robv.android.xposed.`。这按“仅安装配套分析模块”的前提放弃了对第三方 API 102 模块的旧 API 限制。旧版桥接类仍存在于框架 Dex；若要完整移除，必须先把现代模块启动从 `XposedInit` 迁出，并评估依赖旧版 API 的 Manager 引导。
- 定制 Vector 的模块缓存接受所有已启用且可加载的模块，按原有作用域、用户安装状态和 staticScope 决定目标；普通进程和系统进程均不再按 DynaScope 包名过滤。现代模块同时支持 `META-INF/xposed/` 和配套模块使用的 `META-INF/runtime/`，两套目录同时存在时优先使用 runtime；传统模块继续使用 `assets/xposed_init`。API 100 的既有不支持状态保持明确报告。
- 定制 Vector 的 Debug 和 Release 默认启用运行时 Dex 混淆；安装包里的原始 Dex 仍保留可识别描述符，运行时是否正确改写须在真机确认。Agent 的 root 模块 ID 与持久化目录已统一改名，并在首次启动时迁移旧状态。Vector 安装模块 ID、注入后的映射、ART/native Hook 状态和本机 IPC 仍是可观察面；不能用静态改名声称不可检测。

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

## 公开资料

- OWASP MASTG [Hardening Against Runtime Hooking](https://mas.owasp.org/MASTG/best-practices/MASTG-BEST-0041/)：组合已知工具特征与代码、内存完整性检查；列出 GOT、inline 跳板及 ART 入口变化。
- OWASP MASTG [Reverse Engineering Tool Detection](https://mas.owasp.org/MASTG/knowledge/android/MASVS-RESILIENCE/MASTG-KNOW-0030/)：内存映射、内存字符串、线程、Unix socket、进程与端口等检测面，并说明各自局限。
- OWASP MASTG [Runtime Integrity Verification](https://mas.owasp.org/MASTG/knowledge/android/MASVS-RESILIENCE/MASTG-KNOW-0032/)：内联跳板、库映射和运行时元数据检查。
- OWASP MASTG [Root Detection](https://mas.owasp.org/MASTG/knowledge/android/MASVS-RESILIENCE/MASTG-KNOW-0027/)：root 文件、二进制、包、进程和文件系统状态的组合检测。
