# 根阶段 SOURCE 分析契约

更新于 2026-12-30。alpha.37 接入 API 根模型查询，alpha.77 为普通 Codex 和 Claude Code 根阶段提供固定快照摘要。执行结果和平台覆盖见[实施记录](implementation-status.md)，持久结构见 [SOURCE 元数据存储契约](source-snapshot-store-contract.md)。

## 原生根任务的阶段输入

普通 `CODEX` 和 `CLAUDE` 根任务使用当前批准策略时，具备 `read` 与 `search` 的 `MODEL` 阶段在派发后准备一次 SOURCE。调查、设计、圆桌提案、互评、综合、实现和修复各自绑定原操作。阶段权限缺少其中任一项时，直接使用原提示与身份。独立 `REVIEW` 在审查副本运行，混合 Workflow 节点沿用各自的输入协议。旧策略批准的原生任务按任务、根尝试和派发授权三方一致的策略继续读取原阶段输入。

`stage_input.source` 为版本 2。`PREPARED` 表示快照和视图已登记。字段含 `snapshotId`、`manifestDigest`、`authorityDigest`、`analysisViewId`、`engine`、`engineVersion`、`projectSourceCount` 与 `captureCoverage`。源码数只计 `CAPTURED` 的 `PROJECT/SOURCE` 文件。覆盖摘要给出状态、枚举、源码集和依赖闭包的完整性、遗漏数及原因。原因来自 `OMITTED` 与 `gaps`，去重后排序。源文件正文和路径留在核心。

显式运行时配置缺失时，交付 `UNAVAILABLE`、`SOURCE_RUNTIME_NOT_CONFIGURED` 和原授权摘要。配置齐全时先检查绝对路径、摘要格式和固定版本，再读取可信库。Node、worker 与编译器实际字节在启动分析进程时校验。原生根通过 `stage_input` 读取登记信息，使用 `CLI_SESSION` 计量。API 查询工具 `source_symbols` 仍要求原成功模型请求和工具调用身份。

同一阶段写入后复读返回阶段开始时的快照引用。每次读取复核原阶段身份、私有领取、权限、快照与视图，任何一项失效即拒绝。`stageInputDigest` 覆盖实际返回的完整对象。新阶段以新操作和当时的现场重新准备，修复能取得实现阶段落盘的改动。[开源依据与复验](research/native-root-source-input-2026-12-13.md)

alpha.78 的待发修复保留触发本轮的版本、问题与交接依据。首笔请求因预算不足或暂停未发出时，重启后由新 Worker 重新领取，检查原版本并登记本次修复的 SOURCE 视图。两款确定性 CLI 夹具均核对原三次调用、实现后两份源码和新修复回执。独立复审使用新的审查副本。[待发修复](task-dispatch-contract.md#待发修复与预算) [验收记录](qa/alpha78-pending-repair-win32.json)

## 入口与原宿主身份

新增工具别名为 `source_symbols`，只接入使用 API 路由、具备显式 read/search 权限的 Engine 根模型阶段。普通根与团队根使用同一 SOURCE 服务；团队工具、权限、资源租用及收尾能力仍由原 session 透传。子 Agent、workflow、review 操作、CLI 和任意外部调用者不能凭 taskId、snapshotId 或摘要建立 SOURCE 授权。本轮没有独立的公共 HTTP 查询端点、Catalog 搜索页或 MCP 工具。

宿主只用原 `operationId` 解算 `ROOT_STAGE` authority。解算核对 task、AgentRun、当前根尝试、已派发一次的原 MODEL operation、dispatch action、ACTIVE Worker lease/epoch、节点和仓库绑定版本、route、team、实际 workspace 与有效 read/search scope。Worker 连续性来自本核心实例的私有 claim；复读数据库 claimDigest 不足以授权，token 不进入 envelope 或模型上下文。read scope 与 write scope 分开验证。

authority 包含宿主 canonical envelope 及其摘要。消费时仍从原 operation 重新解算，并核对当前权限、原引用与物理身份。core 重启后若私有 claim 不存在，持久 envelope 不会恢复授权。路径检查和物理 I/O 不在 store monitor 内进行；锁内只核对宿主/登记事实及提交 CAS，不能在最终接受回调中重捕获、读对象或等待进程。

## 一次阶段捕获与持久登记

在原 MODEL dispatch 后、模型阶段运行前准备一个 `Prepared`。流程为解算 authority、预留独立 capture/snapshot UUID、枚举并捕获、复验对象、SQL 发布 PREPARED、登记固定 analysis view，再将不含源码和物理路径的引用加入 stageInput。失败保留原尝试并结束对应捕获，不自动重放文件读取。

schema 15 在原 capture/snapshot 表外新增 `source_authorities`、`source_capture_authorities` 与 `source_analysis_views`，持久保存 canonical envelope、原 operation 关联和分析 descriptor。UUID、task、authority 与快照通过引用约束关联；状态更新与审计保持原事务/CAS 规则。历史 schema14 快照可以保留，但缺少原授权绑定的记录不能被当作产品 SOURCE 输入。

实际枚举以已授权的任务 workspace 为根，对目录和文件复验身份，拒绝已识别的链接、reparse、硬链接、特殊文件、路径碰撞、变化中的内容或不合法 UTF-8。支持的项目文件是 `.ts`、`.tsx`（包含 `.d.ts`）与文件名严格为 `package.json` 的解析 metadata。`.git` 不遍历；敏感组件及 node_modules、target、dist、build、.runtime 等目录按策略排除或记录 gap。其他已遇到文件按明确原因记 OMITTED，不能默默纳入完整性声明。

默认上限为每文件 2 MiB、每快照 16 MiB、10,000 个逻辑文件，其中预留固定的 95 份可信 LIB；另有目录数与递归深度上限。重复内容复用同快照物理对象，但逻辑文件与字节仍计额。`candidateCount/capturedCount` 包含 LIB，不是项目源码数量。

对象位于可信 data root 下由 snapshot UUID 与 SHA-256 派生的私有目录。写入使用独占创建，完成写入、force、独立重读与长度/摘要核验后才交付引用；DB 后续公布引用前对象不可消费。登记和每次查询均重新验证 PREPARED、原 authority、manifest/view 及对象字节；不能从实时 workspace 补入旧快照遗漏的文件。

API 的实际符号查询要求 `runtime.fingerprint(workspace)` 等于原 `run.inputVersion`。IMPLEMENT 写入现场后，原 envelope 的输入身份失效，继续发起符号查询会被拒绝。原生阶段复读只返回派发时登记的引用与覆盖摘要。

## 目录身份核验

alpha.112 对从文件系统根到末级目录的连续祖先链，在核验前后分别解析末级真实路径，并逐级读取 `NOFOLLOW_LINKS` 属性及原目录身份。Windows 同时核对原生重解析标志、卷编号与文件编号。部分目录列表或顺序不连续时，沿用逐个目录解析与身份核验。

目录被同名替换、祖先变成链接或 Windows junction，以及当前身份与固定身份不一致时，捕获失败。每次读取仍按原调用时点复验祖先链。目录键与已登记快照的字段格式继续兼容。

本机七级目录链的三组交替 JVM 对照，每组各执行 20 次真实核验。发布版单组中位耗时为 23.78、25.95、24.67 毫秒，候选版为 13.84、12.56、14.94 毫秒。完整 SOURCE 捕获还包含文件版本、对象写入与重读等开销，单项目准备延迟继续验收。[验证记录](qa/alpha112-source-directory-verification.json)

## manifest v2 与 analysis view

manifest v2 保留捕获 UUID、task/authority、workspace、scopeDigest、view、files、lookups 和原 captureCoverage；文件新增显式 namespace。PROJECT 允许 SOURCE/RESOLUTION_METADATA，LIB 只允许 LIB。同 namespace 下路径去重并拒绝大小写碰撞；PROJECT 与 LIB 的同名文件保持不同身份。metadata 仅参与标准解析，不成为可分析源码或运行配置。

宿主 view 固定 TypeScript 5.7.2、协议2、optionsDigest 与可信 libraryManifestDigest。产品 options 固定为：

```json
{"target":"ES2022","module":"CommonJS","moduleResolution":"Node10","jsx":"Preserve","strict":true}
```

Registry 先比较 canonical options 的 SHA-256 与 authority.optionsDigest，再登记 `analysisViewId=sha256:<digest>`。descriptor 覆盖 snapshot UUID、固定库 manifest、按 namespace/path 排序的 CAPTURED 文件身份（sourceId、role、内容版本、摘要、字节数）、确切 options 和原 captureCoverage。查询、requestId、generationId、timeout 不进入 view；单次 symbol/group 身份仍绑定 generation。

wire2 只从 Registry 复验后的 CAPTURED 对象构造，显式把 `role` 投影为 `kind`，内容版本为 `sha256:` 加原对象摘要。固定95库必须已经登记，launcher 不能暗补。Java validator 与 worker 分别复算 view，校验封闭结构、namespace/role、内容摘要、覆盖、位置及结果预算。v2 不回退 v1；旧 v1 的内部协议兼容性不授予产品 SOURCE 权限。

## 模型查询与回执

模型只能提供唯一外层字段 `query`，未知字段拒绝。例如：

```json
{"query":{"operation":"symbols","name":"Thing","limit":100}}
```

| operation | 查询字段 |
| --- | --- |
| `symbols`（默认） | 必填非空 name，最多256个 UTF-16 code units；limit 默认100，允许1..500。 |
| `definition` | 必填 path 与 position；position 仅含零起始 line/character；limit 同上。 |
| `references` | 与 definition 相同，另允许 includeDeclaration，默认 true。 |

definition/references 的 path 和 UTF-16 位置必须落在确切捕获的 PROJECT/SOURCE 上，结果可指向参与同一 Program 的 SOURCE 或可信 LIB。模型不能提供文件字节、actor、scope、snapshot、options、runtime、hash 或 authority。package metadata、tsconfig、插件和 scripts 不被执行；标准解析器只访问捕获 map 与独立可信库根，不回退实际目录。

SOURCE invoke 必须带当前原 requestId 与合法 toolCallId，并核对同 task、AgentRun、原 workerLease 的 SUCCEEDED 普通 `MODEL_RESPONSE`；缺失身份的两参调用拒绝。普通根在分析等待前释放外层模型容量，下一模型请求重新申请；团队根继续使用原 session 的容量机制。等待均在 store 锁外。

返回值分开保存工具 state、原始 worker analysis 以及 supervisor 的 outcome、cleanup、receipt。`captureCoverage`、`analyzerCoverage` 与合并 coverage 分开，worker 的状态不被服务改写。当前实际捕获始终保留 `DEPENDENCY_CLOSURE_UNPROVEN`，`dependencyClosureComplete=false`；即使 SOURCE 全部可分析，也保持 PARTIAL，空结果只能表示未知覆盖，不能声称完整范围无匹配。

Runtime 保留原工具消息字符上限。SOURCE 序列化结果超出512,000字符时，交付完整的紧凑 JSON：`state=REJECTED`、`error=SOURCE_RESULT_LIMIT_REACHED`、`analysisOmitted=true` 及可用的原 supervisorReference。不得截断 SOURCE JSON 或假造被省略的 worker 状态/三份 coverage；引用供原监管记录核对，不承诺整个分析正文已进入模型上下文。

## 显式运行时配置

使用系统属性前缀 `workbench.analysis.typescript.`；系统属性优先于环境变量，显式空值不回退。以下四组路径与摘要均须由宿主明确配置：

| 系统属性后缀 | 环境变量后缀（前缀 `WORKBENCH_ANALYSIS_TYPESCRIPT_`） |
| --- | --- |
| `node` / `nodeSha256` | `NODE` / `NODE_SHA256` |
| `worker` / `workerSha256` | `WORKER` / `WORKER_SHA256` |
| `compiler` / `compilerSha256` | `COMPILER` / `COMPILER_SHA256` |
| `libraryDirectory` / `libraryManifestSha256` | `LIBRARY_DIRECTORY` / `LIBRARY_MANIFEST_SHA256` |

路径须为明确可信的绝对规范路径，资产按实际字节验证；不搜索 PATH、项目 Node、Electron 或项目 node_modules。协议2 worker pin 为 `43e5f4584bdfdbf1adfb293aaa0b4d32aec1fada7b6d4ed02b6e1a50e9b0b195`；compiler pin 为 `9e2becd9f76b5b1048ff907b824c61cc164efcfbe1e3b34681c20b9adc912d3a`；95库 manifest pin 为 `b3db88f6ecaa17dd7766c30326204777f4e1bdc69255e289abd44b1a45d8d9ac`。Node 摘要对应宿主自行选定的可信可执行文件。

服务初始化保存配置，可信库在首次已授权 prepare 时懒加载；每次实际 worker 启动仍验证资产。只有明确缺少配置可以提供 `SOURCE_RUNTIME_NOT_CONFIGURED` 的不可用工具回执，让模型阶段继续。错误 pin、资产损坏、权限或存储故障不伪装为缺配置。每次分析使用独立 cwd/HOME/tmp，固定 compiler VM 移除 ambient Node 能力；这些措施不构成 OS 文件、网络或 native loader 隔离。

## 重放、清理与未完成边界

一个 Prepared 维护最多1000条 toolCallId 内存记录。同一原成功 requestId、同一 toolCallId、同一 canonical query 才能返回原回执，重放前仍复验授权、登记 view 和对象。跨请求复用或修改参数拒绝；新 Prepared 若发现持久分析记录已有同 operation/toolCallId，也拒绝重复启动。这不是跨并发 Prepared 的数据库唯一预留或 exactly-once 保证，Engine 每个原阶段只建立一次 Prepared。

Supervisor 延续[私有分析监管契约](language-analysis-worker-contract.md)的容量、父侧期限、原进程身份与持久接受门禁；`STOP_UNKNOWN` 不能包装为正常可继续结果，工具 state 保持 UNKNOWN。清理覆盖为 `OBSERVED_ONLY`，并非完整历史进程树证明；存储永久阻塞和未知停止事实仍需原归属核对。

捕获与对象访问包含多次基于路径的系统调用，检查之间仍可能存在敌意改名、reparse/ABA 或替换窗口；不宣称 handle-relative I/O、完整敌意目录沙箱、断电持久性或文件系统与 SQLite 整体原子发布。可信 data root、宿主账号和可信运行时是部署前提。

本增量没有 Java 分析 worker、项目 tsconfig/插件执行、未捕获 node_modules 依赖补全、编辑器 overlay、跨并发代次发布、孤立对象回收、公共检索 API/MCP/UI 或完整 M1/T31 验收。开源依据及其实际核验范围见[研究记录](research/source-integration-2026-11-30.md)。
