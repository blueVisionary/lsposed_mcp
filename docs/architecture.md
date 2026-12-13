# LSPosed MCP 方案

状态：已确认的研发基线（2026-10-29）。本方案已确认四个逻辑产物；具体 Android/ABI 发布矩阵在测试计划中列为发布前冻结项。

## 目标与边界

对**已安装的普通 Android App**进行 Java/Kotlin、native so 和 JNI 的动态观察与受控 Mock。一个设备可同时分析多个 App 及其多个进程；一台设备同一时刻只由一个 MCP 会话独占。首版不覆盖 `system_server`、仅凭 APK 文件进行动态分析、任意脚本执行或无法声明函数签名的 native 函数替换。任务以包名标识目标 App；规则另按 Android 用户和进程选择执行位置，不绑定 APK 签名、版本或内容摘要。

| 产物 | 职责 | 交付形式 |
| --- | --- | --- |
| PC MCP Server | MCP 工具、设备发现与连接、预约、任务编排、结果查询 | 一个 PC 程序；内部可分层，但不要求分进程 |
| 手机 Agent | root 常驻、规则持久化与分发、事件缓存与补传、Vector CLI 调用 | Magisk/APatch 模块，包含 daemon、启动监督组件和探针 App |
| Vector | 模块启停、作用域、注入及现有 Hook 基础能力 | 基于现有版本；仅在必要时增加原子作用域操作和生效状态查询 |
| LSPosed 分析模块 | 目标进程内 Java/Kotlin、Dobby native Hook、JNI 监控及 Mock | 模块 APK，包含各受支持 ABI 的 `.so` |

Vector 不承担规则分发、事件收集或 PC 通信。本机 IPC 所需 SELinux 策略优先由 Agent 的 Magisk/APatch 模块提供。Vector 的最小接口是否需要落地，以启动期注入和作用域并发的设备验证结果决定。

### 已确定的设计取舍

- App 以包名作为任务身份；`userId` 和进程名决定规则发往哪里。升级或重装后任务仍指向同一包名，方法和 so 定位重新解析。
- Native replace 由 Dobby 跳转到签名匹配的替换函数，替换函数不调用原函数；不提供通用 ABI 转换器。
- PC 主动连接 Agent，模块主动连接 Agent；断线时以持久化规则和事件日志维持手机本地工作。
- 启动期覆盖必须逐级确认：Agent 已就绪、Vector 生效作用域已就绪、模块取得规则、Hook 安装成功。缺任一步均不能宣称已覆盖。
- 多 App 由任务隔离，多 MCP 会话由设备独占租约隔离；停止任务只撤销该任务及其不再被使用的 Hook。

## 连接与身份

```text
AI 所在应用（MCP Client）
    → PC MCP Server（同时是手机协议客户端）
    → ADB forward / 网络 TLS → 手机 Agent（监听）
    ← 事件、状态与确认

Vector daemon ← 现有 CLI ← 手机 Agent
Vector 注入 → 分析模块（目标 App 进程）→ 本机 Unix socket → 手机 Agent
```

PC 主动发现和连接手机：USB 使用 `adb track-devices` 与 `adb forward`，网络使用已配对设备的地址或发现机制。两种通道使用同一设备协议、设备身份和命令序号。PC 负责连接断开后的有界退避探测，并在设备出现或用户发起操作时立即重试。Agent 不持续向 PC 拨号。跨 NAT 且没有 ADB 时，需要后续可选的中继；没有任何可达通道时，PC 只能报告“设备不可达，Agent 实时状态未知”。

多 MCP 会话必须共享**同一个持久运行的 PC 调度实例**，设备租约在同一数据库事务中授予。首版采用一个支持多客户端的 MCP 服务进程；若宿主只支持每会话独立的 stdio MCP 进程，stdio 层只能作为接入适配器，连接同一调度实例，不能各自维护设备租约或手机连接。

Agent 监听独立的本机 Unix domain socket。每个注入进程中的模块主动连接并在断线后重连。Agent 用内核提供的 peer UID/PID、进程启动时间、进程名和系统安装信息核对目标；模块提供的包名只作为待验证声明。进程身份键为 `(userId, packageName, processName, pid, processStartTime)`，防止 PID 复用。共享 UID 或单进程加载多个包时，按已验证的包加载上下文分发带来源标签的规则；归属不明确的规则拒绝安装并报告。目标 App 与模块处于同一进程，无法保证 App 不能伪造该进程的分析事件，因此结果不作为防篡改证据。

Vector 作用域按包名保存；同名包升级或重新安装后，任务仍指向该包名。Agent 在包变化后重新解析规则目标，方法或符号不存在时只将对应规则标记为安装失败；native 偏移规则仍须核对其指定的 so Build ID，防止写入错误地址。跨 Android 用户使用时，还须确认分析模块在该用户可用。分析模块不得声明锁死目标名单的 Vector `staticScope`，否则 Agent 无法动态添加任意 App。

本机 socket 仅提供取规则、订阅版本、报告安装状态和提交事件；不开放 shell、Vector 管理或任意文件操作。PC 连接须完成设备配对、双向认证和加密；Agent 只接受持有有效设备租约版本的修改命令。

## 设备预约与任务模型

PC 持久化 `deviceId`、最后在线时间、Agent 健康状态、组件版本、预约租约和任务状态。未指定设备时选择在线且未预约的设备；指定 `deviceId` 时，先取得独占预约。`reserved` 设备即使没有运行任务也不能分给其他会话。租约有到期时间、续期、显式释放和递增 fencing token；Agent 拒绝旧 token。离线不立即释放有效租约。一个会话可在同一设备运行多个 App 分析任务。

租约过期与分析任务结束分开处理：过期先阻止新的修改命令，并让 Agent 将原租约的 Mock 规则置为失效；观察规则按其任务有效期处理。设备重新上线后，PC 必须先对账并清理旧租约任务，才允许新会话启动分析。PC 不能在一台离线设备上直接完成所有权切换。Agent 持久化最后接受的 fencing token，重启后仍拒绝旧命令。

每个任务有稳定 `taskId` 和独立的规则代数 `generation`：

```text
taskId → deviceId → userId → packageName → processSelector → generation → rules
```

Agent 根据已核对的进程身份，生成该进程所有有效任务规则的合并快照。每条规则、Hook 状态和事件始终带 `taskId`、`ruleId`、`generation`。观察规则可共存；对同一 Hook 点存在不兼容的 Mock 时，提交前拒绝冲突。多个任务共用的物理 Hook 由模块统一分发，并按任务引用计数。

`apply_rules(taskId, baseGeneration, completeRuleSet)` 原子替换**该任务**的整套规则；代数不匹配则拒绝，绝不覆盖其他任务。`stop_analysis(taskId)` 只使该任务失效、发布新快照并撤销其订阅。模块在可安全撤销时卸载 Hook；不能安全撤销时返回 `restart_required`，Agent 重启受影响目标进程后才确认完全撤销。仅在没有其他任务需要某目标时移除其 Vector 作用域；不会因单个任务结束而全局禁用模块。

任务状态依次为 `created → committed → preparing → running → stopping → stopped`，任一步可转 `failed` 并保留错误证据。`running` 表示目标进程已连接且所需 Hook 已安装；某条规则等待类或 so 加载时，该规则单独标记 `pending_load`，不伪报命中。规则更新提交新 `generation`，Agent 为每个进程发布完整快照；模块原子切换规则分发视图，旧代数事件仍保留其原始标签。

停止任务须逐个核对当前仍存活的目标进程：收到模块的撤销确认，或确认该进程已退出。未响应进程不能被默认为已撤销；应返回 `stopping`，在约定的重启策略下停止目标后再转为 `stopped`。所有 Mock 回调在执行前检查任务有效期和代数，即使底层 Hook 暂时无法卸载，也必须停止旧 Mock 的影响。

## 规则与执行范围

规则统一包含目标、阶段、定位器、条件、动作、采集策略、有效期和版本：

| 字段 | 约束 |
| --- | --- |
| 目标 | `userId + packageName + processSelector`；不隐式扩大到其他用户或进程 |
| 阶段 | `early`、`class_loaded`、`so_loaded`、`runtime` |
| Java 定位 | 类、方法、参数及返回类型签名；报告实际命中的运行时方法 |
| Native 定位 | so 身份、ELF Build ID、导出符号或 ELF 相对偏移；替换需声明完整 ABI |
| JNI 定位 | `RegisterNatives` 事件过滤条件，可联动生成待确认的 native 定位建议 |
| 动作 | `observe`、受类型约束的 `modify_args`、`replace_result`、`throw` |
| 采集 | 字段白名单、截断、脱敏、采样、速率与总量上限 |

Java/Kotlin 首版观察入参、返回值、异常、线程、调用栈和耗时，并支持签名明确的方法 Mock。Kotlin `suspend`、内联和编译器生成方法须以实际运行时形态定位。Native 使用 Vector 已提供的 Dobby hook/unhook 接口，支持函数入口观察与符合 ABI 声明的替换；不承诺能 Hook 已内联、已优化消失或被加固改写的函数。

Dobby 提供入口跳转和原函数跳板。Native `replace` 直接把指定函数跳转到**签名匹配的替换实现**，替换实现不调用原始函数；不设计任意签名的通用 ABI 转换层。由于替换函数仍须按目标调用约定接收参数和返回结果，首版只提供已实现、已测试的签名类型及替换动作；不支持的函数签名拒绝规则。多模块同时 Hook 同一地址时应检测冲突，无法保证顺序或安全卸载就报告失败，不覆盖其他模块的 Hook。

JNI 动态注册监控以 `RegisterNatives` 为目标，逐条记录类名、Java 方法名、JNI 签名、函数指针、所属 so、ELF Build ID、加载基址和 ELF 相对偏移。偏移按 ELF 装载信息计算；匿名映射或跳板地址明确标记来源未知。各 Android 版本的可 Hook 入口须逐项验证，并公开覆盖状态。

Vector 当前的 native so 加载回调在 `dlopen` 返回**之后**触发；so 的 `.init_array` 构造器已运行，因此该回调不能保证捕获构造器中的函数调用。要观察在构造器或 `JNI_OnLoad` 中发生的 JNI 注册，`RegisterNatives` 监控应在目标 so 加载之前全局安装。构造器内的目标函数 Hook 属于单独的早期加载能力验证，首版未验证通过时必须明确标注不支持，不能归入普通 `so_loaded` 保证。

Vector 当前在保护 native 模块列表的互斥锁内调用 `native_init` 和 so 加载回调。分析模块的这些回调必须保持短小，不能在回调中递归调用 `dlopen` 或等待 Agent 网络/磁盘操作；需要延后处理的工作交给模块自己的队列。同步取规则应在 Java `onModuleLoaded` 等可控阶段完成，并受启动超时限制。

## 启动时序与状态确认

1. PC 完成设备预约和首次环境预检，校验规则及 Mock 冲突。
2. Agent 原子持久化任务规则并确认 `committed`，再确认自身本机 socket 可服务、启用分析模块并加入目标作用域。分析模块的作用域由 Agent 独占管理，不把 Vector Manager 对该模块的并发编辑作为受支持操作；发现外部改动时暂停准备流程并报告配置漂移。现有 CLI `scope add` 是读取后整体重写，存在并发丢写窗口；若需保证并发安全，Vector 最小适配仅增加单行原子增删作用域操作。探针同样须恢复原有启用状态和作用域。
3. 对要求启动期**确定覆盖**的规则，启动目标前查询 Vector 当前**生效缓存**是否已包含指定模块、目标用户和进程，而非只读作用域数据库。现有 CLI 未提供此查询；若验证无法从现有接口可靠取得，Vector 最小适配只增加只读 `effective-scope` 查询。等待超时则拒绝“确定覆盖”的启动请求，不靠固定延时猜测缓存已更新。
4. 对早期规则，Agent 停止旧目标进程并启动目标。模块在 `onModuleLoaded` 同步连接 Agent 取得匹配进程的规则快照；依赖目标类加载器或 so 的 Hook 在对应加载点安装。当前模块只在其已被 Vector 注入的前提下才能发起该连接。Vector 生效缓存就绪是启动前条件，模块握手和实际 Hook 安装仍须在启动后分别确认。
5. 模块报告每条规则的 `installed`、`pending_load` 或失败原因；首次命中单独报告 `hit`。工具不得把 `committed`、`injected`、`installed` 和 `hit` 混为一谈。
6. 如果 Agent 在目标启动时不可用，模块快速超时并报告 `early_phase_missed`；稍后重连不能补称启动阶段已覆盖。设备开机时 Agent 与 Vector 的启动顺序也必须按此规则判定，不能默认所有自启动 App 已覆盖。

已提交的观察规则在 PC 完全断联时继续执行并本地缓存事件。Mock 规则带手机本地可执行的截止时间；到期后 Hook 分发器停止执行 Mock，即使物理 Hook 尚待进程重启才能卸载。同一次开机内用单调时钟计时，重启后用持久化绝对截止时间重新核对；若时钟回拨导致有效期无法确认，则停止 Mock，不能无限延长。

## 事件与故障恢复

事件统一带 `deviceId/taskId/ruleId/generation/userId/packageName/processName/pid/processStartTime/sequence/timestamp`。模块在每进程内编号，Agent 持久化后再分配设备全局序号并确认，PC 按全局序号确认。重连交换最后确认序号，允许重传并在 PC 去重；进程在事件到达 Agent 前崩溃时无法保证零丢失，模块进程序号缺口应在可观察到时标记。Agent 使用有界内存队列和持久化日志；磁盘配额触顶时记录明确的丢失区间与计数，不静默丢弃。

事件可能包含凭据、个人信息或业务秘密。默认仅采集显式选定的字段，采集前做截断和脱敏；Agent 与 PC 存储设置保留期限、访问控制和删除操作，日志不得输出原始敏感参数。设备协议和持久化格式带版本；组件升级后必须先完成兼容性协商和数据迁移，失败时保留旧数据并停止写入新格式。

Agent 由 Magisk/APatch 模块的启动组件拉起，独立监督进程在异常退出后重启它；连接、解析和写盘任务隔离，均有超时和资源上限。连续崩溃进入安全模式，停止接受新规则并保留诊断信息。目标 App 崩溃时保留关联的规则版本，提供回滚；无法承诺 Agent 或目标 App 永不崩溃。

## 首次分析自动预检

首次分析、设备重启或组件版本变化后，PC 自动执行两层检查：

1. **静态与连接检查**：连接 Agent，核对身份、协议、root 服务、Magisk/APatch 状态、Vector daemon/CLI、分析模块安装与启用、Android/ABI、本机 socket、SELinux 权限，以及 APatch 内核 maps 过滤模块（KPM）的安装与启用状态（`kpmInstalled`、`kernelMapsFilter`、`kernelMapsRules`）。KPM 未加载只标记 `unavailable`，不阻断不依赖 maps 隐藏的基础 Hook 分析；APatch 设备可通过 `tools/install_apatch_kpm.py` 自动安装并在开机时加载。
2. **端到端探针**：使用 Agent 交付包内的轻量测试 App，保存模块原有启用状态与作用域，临时加入探针作用域、启动进程、读取探针规则并返回指定 Hook 事件，最后恢复原状态。探针失败也必须执行恢复。该探针只证明探针进程域上的通路可用；目标可能使用不同的 SELinux 域或隔离进程，必须在目标进程中另行确认 socket、注入和 Hook 安装。

若 Agent 与 ADB 均不可达，结果为 `UNREACHABLE_AGENT_STATE_UNKNOWN`，不能推断未安装。预检输出阶段、错误码、证据与建议处理方式；探针失败不得继续宣称设备可直接使用。

## MCP 工具与交付阶段

首版工具：`list_devices`、`probe_device`、`reserve_device`、`release_device`、`inspect_target`、`apply_rules`、`start_analysis`、`get_hook_status`、`query_events`、`stream_events`、`list_jni_registrations`、`stop_analysis`。工具按状态返回具体确认级别；离线时新规则不报告为已生效。`start_analysis` 返回任务状态而非仅一个布尔值；它只有收到目标进程及必需 Hook 的安装确认后才返回 `running`。

`stream_events` 使用有限批次或游标续读，不能让一次 MCP 工具调用无限阻塞；PC 对不同 MCP 会话校验设备租约和数据读取权限。大批量事件通过分页查询，避免把完整事件流塞进单次工具响应。

研发顺序：手机 root 模块和本机 IPC → 分析模块与规则引擎 → PC 设备协议及租约 → MCP 工具 → 探针与自动预检 → 多设备、故障和兼容性验收。Vector 仅在验证证明确有必要时作最小适配。
