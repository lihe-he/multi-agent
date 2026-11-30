# 私有语言分析与打包准备契约

日期：2026-11-30。当前文件描述内部基础，不是已经发布的 Catalog、HTTP、工具、MCP 或 UI 能力。计划书的完整语义检索、权限投影、持久代次和 M1 验收仍待实现。

alpha.36 新增[私有 SOURCE 元数据存储](source-snapshot-store-contract.md)，只持久化捕获意图、manifest/coverage、CAS 状态和审计，不捕获或读取 SOURCE 字节。authority 摘要仍不能代替宿主授权；实际捕获、对象库、可重解算的 actor 归属及 registered-snapshot 消费链尚待接入。

## TypeScript worker

入口为 `core/src/main/resources/symbols/typescript-worker.cjs`。每个进程接受一次 stdin JSON，返回一行 JSON 后结束。启动参数明确传入可信 TypeScript 分发的绝对路径、独立 compiler SHA-256 和独立标准库 manifest SHA-256。当前仅接受 TypeScript 5.7.2；分发替换不能通过修改请求中的自报摘要取得信任。

输入包含协议版本、requestId、snapshotId、generationId、scope、已捕获 files、有效 options 和一次 query。files 提供稳定 sourceId、相对路径、SOURCE/LIB 角色、版本、SHA-256 和原文本。SOURCE 支持 `.ts`、`.tsx` 和 `.d.ts`；LIB 必须属于固定标准库清单。路径不读取实际文件系统；重复身份、大小写冲突、非法路径、重复解码 JSON 字段和非法 Unicode 均拒绝。项目 tsconfig、package、自动类型获取、插件和 emit 不在允许选项内。

固定分发身份：

- compiler：`9e2becd9f76b5b1048ff907b824c61cc164efcfbe1e3b34681c20b9adc912d3a`。
- 95 项标准库的 canonical `{byteLength,path,sha256}` manifest：`b3db88f6ecaa17dd7766c30326204777f4e1bdc69255e289abd44b1a45d8d9ac`。

`symbols` 按引擎匹配及排序取得导航候选，再投影到明确捕获的 SOURCE，之后检查结果额度。位于 node_modules 的 SOURCE 不会因路径被静默排除。结果名称范围必须来自同一 Program 的精确 AST 声明及 checker symbol；不能用字符串同名搜索或整声明范围替代。无法唯一映射的名称返回明确失败。

`definition` 和 `references` 只接受已捕获 SOURCE 上的合法 UTF-16 查询位置，结果可以指向实际参与 Program 的 SOURCE 或可信 LIB。范围为从零开始、右端不包含的 UTF-16 行/字符位置，并携带来源身份、版本与摘要。结果组保留引擎分组；symbolId/groupId 带当前 generation 身份，不声明跨代稳定。

`includeDeclaration=false` 按组的实际符号身份排除全部声明，包括 merged interface 和 overload。缺失的引擎 `isDefinition` 不等于普通引用；shorthand 也可同时定义属性并引用词法值。输出 `role` 采用同一 Program 的 AST 名称/绑定校验，原始标记另存为 `engineIsDefinition`。缺少足够身份时失败，不伪造完整引用集合。

| 状态 | 含义 |
| --- | --- |
| OK | 在请求声明的捕获范围内，相关来源参与分析且没有已知阻断诊断；不证明调用者有权授权这些文件或完整性断言真实。 |
| PARTIAL | 返回可确认的结果，同时保留编译诊断、依赖闭包/源码集不完整或相关来源不可用等限制；空结果的意义为未知覆盖。 |
| INVALID_REQUEST | 协议、内容摘要、路径、位置或允许选项校验失败。 |
| UNAVAILABLE | 固定可信引擎/标准库分发不可用或身份不符。 |
| LIMIT_REACHED | 输入、结果、诊断、输出或分析时间额度触发，结果不被解释为完整空集。 |
| FAILED | 引擎/Program 身份、精确声明映射或执行失败；语义级别为 NONE，不返回伪造分组。 |

当前代码上限为 stdin 32 MiB、单文件 2 MiB、捕获文本合计 16 MiB、10,000 文件、最多 500 结果、256 诊断、1 MiB 输出、分析时间最多 30 秒。worker 内的时间检查属于协作式预算，父侧监管候选见下节。声明索引按访问文件缓存；同符号大量声明仍可能增加 checker 比较成本，尚未证明最坏负载性能。

VM 只移除固定可信 compiler 的 ambient Node 能力。项目源码仅解析/分析，不执行；此机制不是任意 JavaScript 沙箱，也不是操作系统的无外发或文件系统隔离证据。独立输入授权、生产可信 Node 分发、持久快照/overlay、并发代次 publication 和统一产品入口目前未接入。

## 核心私有 supervisor 候选

工作区 alpha.35 候选新增 `LanguageAnalysisSupervisor`，由 `WorkbenchEngine` 持有，复用同一 store、进程账本和共享 process 容量。它只接受可信内部调用提供的 `CapturedRequest`，没有 HTTP、Catalog、模型工具、MCP 或 UI 入口，也不把输入中的身份或摘要视为 SOURCE 访问授权。实际测试、版本及推送状态以 QA/实施记录为准。

原归属从当前持久任务获取：根尝试必须属于本次核心、正在 RUNNING、动作已 CLAIMED 且只派发一次，项目、节点、仓库绑定、授权及版本必须一致。在等待容量后、启动前、发送输入前、在途及最终接受前复查；在途清空或替换根来源也会拒绝。最终 owner 检查与响应接受 CAS 在同一 store monitor 内完成，不在该接受边界等待进程或管道。

父计时覆盖启动准备、启动返回、stdin 写入、worker 分析、stdout/stderr 排空及根/已观察后代退出。默认运行、排队期限各 30 秒，停止宽限 2 秒；stdin 最多 32 MiB、stdout 最多 1 MiB，stderr 最多保留 64 KiB 并继续排空。响应须为严格 UTF-8 的单行 JSON 对象，禁止重复字段、尾随对象和身份混用；合法响应也须等到进程退出及已观察身份停止后才能接受。`OK/PARTIAL` 要求 exit 0，worker 的四种协议失败状态要求 exit 1，并保持 NONE/NOT_EVALUATED/零分组、零计数与明确原因。

启动意图先持久化，实际句柄返回后先登记 PID/出生时间，再允许写入捕获文本。超时和取消不依赖写线程自行返回；启动迟到时保留原容量和句柄，禁止发送输入并停止原进程。清理使用原 PID/出生身份及内存保留的后代观察，不能终止替代 PID。`STOP_UNKNOWN` 的后台清理继续持有原句柄；已观察身份停止后才释放实际容量，持久 `UNKNOWN` 仍进入现有人工覆盖核对。根暂停/取消、检查点、终端收尾、现场写入保护和 shutdown 均须考虑分析未决事实。

请求结果和清理事实分开：`RESPONSE_RECEIVED` 只表示接受一份合法私有回执；`TIMED_OUT/CANCELLED/UNAVAILABLE/FAILED/LIMIT_REACHED` 不伪造成功空集。清理返回 `NOT_STARTED`、`STOP_CONFIRMED_OBSERVED` 或 `STOP_UNKNOWN`，覆盖始终为 `OBSERVED_ONLY`，不是完整历史进程树证明。持久化抛错时不交付候选响应；最终 CAS 之后存储永久阻塞的 Future 截止保证尚未解决，不能宣称任意存储或系统故障下实时完成。

`TypeScriptAnalysisLauncher` 使用系统属性前缀 `workbench.analysis.typescript.`，配置 `node`、`nodeSha256`、`worker`、`workerSha256`、`compiler`、`compilerSha256`、`libraryDirectory`、`libraryManifestSha256`。对应环境变量为 `WORKBENCH_ANALYSIS_TYPESCRIPT_` 加 `NODE`、`NODE_SHA256`、`WORKER`、`WORKER_SHA256`、`COMPILER`、`COMPILER_SHA256`、`LIBRARY_DIRECTORY`、`LIBRARY_MANIFEST_SHA256`；系统属性优先，显式空值不回落环境变量。路径必须是明确可信的绝对规范路径，拒绝链接或解析变化，并核对实际字节及 95 项库清单。缺少配置时返回不可用，不搜索 PATH、项目 Node、Electron、项目配置或插件。

worker 固定 SHA-256 为 `7b12599325efc982b6da84f091e09dd33a98b1931d905c0a6fbfb7e4e9c00a4a`；compiler 与库 pin 见前节。每次请求使用独立 cwd/HOME/tmp，环境仅保留必要 Windows 系统路径并设置这些私有目录。显式路径与摘要不能消除敌意祖先目录、native loader 或校验到启动之间的替换竞态，也不构成 OS 文件、网络或内存隔离。固定 OpenJDK 来源与这些边界见[监管研究](research/language-analysis-supervision-2026-11-29.md)。

## Java compiler runtime 准备

`tools/manage.mjs` 的 desktop package 路径调用 `tools/packaged-java-runtime.mjs`。准备步骤要求选定 Java 21 JDK，记录 release、java/javac/jlink 和完整 jmods 集合/内容身份。原模块集合中显式增加 jdk.compiler、jdk.zipfs，不依赖外部机器的 javac 来满足已打包应用分析能力。

候选 image 在唯一 operation 目录构建。实际候选 Java 进程运行固定 probe：检查 compiler、解析并分析 record 与非预览 pattern switch、从固定 JAR 读取依赖，再以 Tree API 核验精确方法绑定。缓存依赖内容身份，每次复用仍运行真实 probe；JDK 或 image 变化触发新构建。独占锁不推测 stale，不自动删除其他操作的锁。

候选验证通过后归档旧 image，再发布候选。两次 rename 之间存在固定路径空窗，不能称整体原子更新。命令失败或恢复失败保留已有字节与尽力写入的回执；磁盘故障可能阻止证据写入，不能保证所有异常都自动恢复固定路径。此准备流程不证明敌对祖先路径、native loader 或整个 JDK 供应链安全。

当前真实 Windows 验证覆盖初建、无 jlink 的缓存重探测、普通文件引起的 inventory 漂移重建和旧 image 字节保全；其他平台、强制 rename 恢复失败及完整语义产品链路不由这些结果替代。开源来源见[研究记录](research/language-analysis-foundation-2026-11-29.md)。
