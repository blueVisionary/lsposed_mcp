# Vector 第三方模块兼容性验证

## 改动

- 普通进程和 `system_server` 的模块查询取消包名白名单，恢复 Vector 按启用状态、安装用户和作用域加载模块的行为。
- Manager 和 daemon 同时支持标准 `META-INF/xposed/` 与兼容 `META-INF/runtime/` 现代模块元数据；传统 `assets/xposed_init` 不再识别或加载。
- 同一 APK 同时携带两套现代元数据时，Java/native 入口、属性及固定作用域统一取标准路径，避免混用。
- 改动已记录在 `patches/vector/0001-dynascope-integration.patch`，新建上游工作副本无需额外手工修改。

## 本地验证

- `:zygisk:zipDebug`、`:zygisk:zipRelease` 构建成功，产物覆盖 arm64-v8a、armeabi-v7a、x86、x86_64。
- 历史版本曾对编译后的 Kotlin 加载器及 Manager 执行标准路径、兼容路径、双路径优先级、传统模块和 API 100 检查。当前测试改为验证现代路径及传统模块拒绝；JVM 检查替换 Android 平台对象，只验证解析行为，不代表 ART/native Hook 真机兼容性。
- `pc/tests`：7 项通过。
- 补丁在固定上游提交的干净源码树上应用成功，修改后的已跟踪文件与本地 Vector 工作副本逐一一致。
- Debug/Release ZIP 校验通过，包含四种 ABI；内嵌 daemon Dex 同时包含两种现代入口路径，已无原白名单中的两个模块包名。

## 真机验证

设备：`99b2b08`，Android 13，arm64，APatch。先保存旧 Vector 安装备份，再通过 APatch 安装 Debug ZIP 并重启设备。

- `scope effective com.example.afooddemo com.sankuai.sailor.afooddelivery 10133` 返回 `CACHE_READY=true`、`EFFECTIVE=true`。
- 冷启动 Keeta，主进程 PID `12334`，模块日志确认加载 `com.example.afooddemo.AfoodHook`。
- 设备时间 `2026-11-23T20:24:33.106` 出现 `keeta: trap into AfoodDemo`。
- 随后出现 `com.dianping.nvnetwork.e.optString(...)` 和 `com.dianping.nvnetwork.n.D()` 的参数/返回值日志。
- 同进程也加载了原白名单之外的 `just.trust.me`；该模块另有 `DefaultHttpClient` 类缺失错误。AfoodDemo 在其他类加载回调中另有目标类不存在错误；上述错误不影响已确认的 Keeta 主入口及 Hook 命中。

安装记录、旧安装备份和模块日志保存在本地忽略目录 `reports/vector-module-compatibility/`。

上述真机记录属于传统兼容仍存在时的历史版本。当前版本已移除传统模块与资源兼容层，现代模块、`system_server` 及完整 Android/ROM 发布矩阵仍需重新回归。现代 libxposed API 100 的上游不兼容仍需模块升级，参见验收计划 ENV-10 至 ENV-12。
