# 任务检索诊断与人工意见契约

日期：2026-12-03。本文描述 alpha.52 的增量：把原项目关键词选材、现有根 API 阶段的 SOURCE 工具调用及实际请求绑定放在同一任务诊断中，并保存独立人工意见。发布身份、最终 JAR、浏览器与 CI 结果以当轮 QA 和[实施记录](implementation-status.md)为准。本文不签署完整 M1/T31 或首发 M0–M3 验收。

## 来源与能力

诊断保留两种真实来源。`KEYWORD_SELECTION` 按任务中原 `retrievalSelection` 的 queryId 分组，保留任务全局选材顺序、`USER_SELECTED` 原因、来源版本以及 alpha.51 的 `retrievalContext` 请求回执。它没有创建新的成功查询。`SOURCE_QUERY` 来自原 `source_symbols` 调用，绑定原成功模型响应及工具身份，不借用项目用户或任务用户 actor。

公共项目查询继续使用 `KEYWORD_V1`；`SYMBOL=ACTOR_UNSUPPORTED`、`SEMANTIC=NOT_CONFIGURED` 的原能力声明不因 SOURCE 成功而改变。现有 SOURCE 只在已经授权的根 API 阶段使用固定 TypeScript 引擎，支持 `symbols`、`definition`、`references`；子 Agent、workflow、CLI、公共 HTTP/MCP 不因此获得符号查询能力。原 actor、捕获与固定资产边界见 [SOURCE 分析契约](source-analysis-contract.md)。

SOURCE 诊断由宿主保存 `capabilities.items`。已经准备 snapshot 时，`SYMBOL`、`DEFINITION`、`REFERENCE` 为 `AVAILABLE/CONFIGURED`；未准备 snapshot 时为 `UNAVAILABLE/NOT_CONFIGURED`。`SEMANTIC` 固定为 `UNAVAILABLE/NOT_CONFIGURED`。这说明该入口的配置能力，不保证每次查询、覆盖或进程清理成功。`semanticLevel=CONFIRMED_BINDING` 表示语言符号绑定，不能表示自然语言语义检索服务已配置。

## SOURCE 记录与恢复

`SourceRetrievalDiagnostics` 在原成功 `MODEL_RESPONSE` 的真实 `source_symbols` 工具调用上建立 `entities.kind=retrievalDiagnostic`，业务 `kind=SOURCE_QUERY`、`schemaVersion=1`。唯一键为 `(agentRunId,modelRequestId,toolCallId)`；其中 modelRequestId 是产生工具调用的请求。原运行在 `RUNNING` 或 `WAITING_TOOL` 才能建立记录，同一响应中的后续工具不因前一工具释放容量而失去原归属。[创建与元数据投影](../core/src/main/java/dev/agentworkbench/SourceRetrievalDiagnostics.java)

| 字段组 | 保存事实 |
| --- | --- |
| 原身份 | project/task/run、producer modelRequest/toolCall、operation、workerLease、authorityDigest。 |
| 查询与版本 | 宿主封闭 query、原 queryDigest、queryRedacted；实际存在时记录 snapshotId、manifestDigest、analysisViewId、analysisRequestId、generationId。非法参数只记录固定拒绝及空封闭 query，不保存未验证的额外字段。 |
| 读取授权投影 | `readAuthorization` 仅含 repositoryBindingId/bindingVersion、executionNodeId/nodeVersion、原 capabilities/readScopeLayers 与 scopeDigest，不保存 claim、进程授权或物理目录。 |
| 原分析事实 | toolState、queryStatus、三份 coverage、reasons、semanticLevel、emptyMeaning、resultCount、固定 engine 元数据、supervisor outcome/cleanup/receipt，以及创建/结束时间和 elapsedMs。 |
| 候选定位 | 不透明 candidateId、ordinal、groupId/symbolId、sourceId/namespace、相对 path、version/sha256、range/start/length、kind/role。候选不保存名称、容器名称、snippet、源码或编译诊断 message。定义定位与引用定位分别保留，候选定位数不替代原分析 resultCount。 |
| 交付形式 | presentation、resultDigest，以及存在可交付消息时的 messageDigest/messageBytes/messageChars。完整 SOURCE 结果和工具消息仅通过原调用内存交付，不写入诊断实体。 |

记录生命周期为 `PREPARED → COMPLETED|FAILED|UNKNOWN`。`UNAVAILABLE` 可以有完成的诊断记录，`queryStatus=NOT_EVALUATED` 不冒充空结果。原 worker 的 `PARTIAL`、captureCoverage、analyzerCoverage、合并 coverage 与 supervisor 清理状态分别保留；未证明的依赖闭包不会被诊断层改成完整。UNKNOWN/CANCELLED 不交付分析正文，presentation 保持 `NO_MESSAGE`。

已知凭据在查询与公开元数据中递归脱敏，原摘要仍描述原观察。若完整待发 SOURCE 内容含已登记凭据，宿主改为安全的完整省略回执，不能一边改正文一边声称仍是原结果摘要。下一次请求承诺时再次检测凭据，包括 JSON 转义的引号、反斜杠和 Unicode 文本。

创建与结束均验证原归属，已终结记录不能覆盖；不可变 JSON 字段按规范序列化结果比较，SQLite 读回的整数表示不造成合法身份误拒。每个 AgentRun 最多核对 1,000 条 SOURCE 诊断，超限明确拒绝。运行结束和 core 重开会把残留 PREPARED 记为 UNKNOWN/NO_MESSAGE，保留固定原因，不重新启动分析。诊断提交失败时不交付私有消息封套，不能用未保存的诊断宣称消费。[持久存储](../core/src/main/java/dev/agentworkbench/ExecutionStore.java)

## 实际请求绑定

核心在成功 API 响应结束时，从完整 assistant message 派生 `assistantMessageDigest` 及最多 16 项 `toolCallSources`（toolCallId/toolName/argumentsDigest），然后再生成脱敏截断预览。Worker 自报的同名 proof 被移除。缺少完整原响应的旧记录不会被补造工具来源。[核心观测边界](../core/src/main/java/dev/agentworkbench/RequestObservation.java)

SOURCE 复用私有 `TOOL` 回调返回 `_workbenchSourceDelivery`，含原诊断引用和核心已构造的确切 content String。Runtime 仅对准确的 `source_symbols` 别名剥出正文，不重新序列化或截断该字符串。超过 512,000 个 UTF-16 单元时返回完整 `SOURCE_RESULT_LIMIT_REACHED` JSON 与可用监管引用，`analysisOmitted=true`，presentation 为 `RESULT_OMITTED`。[消息构造](../core/src/main/java/dev/agentworkbench/runtime/SourceToolMessage.java)

Runtime 按消息对象身份生成定位 sidecar `sourceToolBindings`。它不直接进入 HTTP 或持久库。核心在预算承诺前核对原 task/run、成功 producer、相邻 assistant 调用组的规范摘要、准确 toolCallId/别名、当前 SOURCE authorityDigest 及确切工具正文 UTF-8 SHA-256，然后派生：

```json
{"toolRetrievalContext":[{"diagnosticId":"…","producerModelRequestId":"…","toolCallId":"…","messageIndex":3,"messageDigest":"…","omitted":false}]}
```

该字段与原请求、运行计数和根预算同事务保存。messageIndex 为最终请求中的零基索引；选材路径先在 messages[1] 插入资料，再校验 SOURCE 索引加一后的最终正文。整个 inputDigest/inputBytes 仍对应实际 HTTP String 的 UTF-8 字节。相同 provider toolCallId 必须用原 producer 配对，不能只按 ID 认定同一工具调用。

| 已观察事实 | 可以得出的结论 |
| --- | --- |
| 本地 SOURCE 已返回，尚无后续绑定 | 只证明本地结果被记录；没有已记录的请求消费。 |
| modelRequest 为 DISPATCHING 且有绑定 | 已把对应内容写入本次承诺正文，仍在等传输回执。 |
| 取得 HTTP/供应商回执 | 接收端已对该请求作出响应；成功、协议错误或供应商错误仍按原 modelRequest 状态显示。 |
| UNKNOWN 或未取得回执 | 远端接收及费用保持未知，不重放请求推断成功。 |
| omitted=true | 该请求只绑定省略回执，不证明原分析正文进入模型。 |

这些级别都不能证明模型理解、引用或采用了资料。诊断和人工意见本身不增加模型调用或预算。预算拒绝、取消或没有下一次请求时，不补造消费记录。

普通与 `CONTEXT_COMPACTION` 请求分别保存实际包含的工具消息。压缩保留完整近期轮时消息身份可以继续绑定；裁剪的消息同时从身份 sidecar 释放，后续摘要引用不被解释为原 SOURCE 正文再次消费。99 轮压缩阈值仍是每个 API AgentRun 的已完成响应轮，不能据此声明 Codex 聊天每 99 条自动压缩。[Runtime 请求与压缩](../core/src/main/java/dev/agentworkbench/runtime/WorkspaceRuntime.java)

## 当前读取与导出

以下诊断与反馈路由只接受本地桌面 `LOCAL_OWNER`，先在锁外核验当前项目物理绑定，再在 catalog→store 顺序下复核数据库授权：

| 路由 | 行为 |
| --- | --- |
| `GET /api/tasks/{taskId}/retrieval-diagnostics` | 固定列出原用户选材，SOURCE 按 before 游标倒序分页；limit 为 1..100，默认30。 |
| `GET /api/tasks/{taskId}/retrieval-diagnostics/{diagnosticId}` | 精确读取本任务 SOURCE；`query:{queryId}` 定位本任务选材诊断，不重发查询。 |
| `GET/POST /api/projects/{projectId}/retrieval-feedback` | 当前项目原桌面查询的人工意见与历史。 |
| `GET/POST /api/tasks/{taskId}/retrieval-feedback` | 本任务选材或 SOURCE 的人工意见与历史。 |

历史 SOURCE 可读性使用原 `readAuthorization` 的节点/仓库绑定版本和当前任务原阶段重算的 ROOT read/search 能力及 readScopeLayers。当前 ROOT readScope 为 `**`；contract.scope 是 ROOT 写入范围，不用于倒推原 SOURCE 读取越权。独立的 `TASK_USER` 查询策略继续按自身约定范围执行，不借给 ROOT 历史。停止的 AgentRun 不需要恢复旧 operation/private claim 才能看已存元数据。

绑定、节点或当前 ROOT 能力失效时返回 `visibility=SOURCE_UNAVAILABLE`，只保留原编号、归属、记录状态与时间，隐藏 query、候选定位、覆盖、resultCount、摘要和消费详情；不能将其视为空结果。已存人工意见仍可更正或撤回，但其 targetVersion 在读取中隐藏，也不能沿旧记录新增候选判断。当前可读的 SOURCE 仍标 `CAPTURED_OBSERVATION`，不保证实时文件相同。

alpha.54 的公共符号选材沿原 queryId 显示 `TYPESCRIPT_SYMBOL_V1` 与原符号名称；锁外核验原 query/proof 和目录 fileKey/nativeKey，再在原事实锁内重验同一引用。物理目录替换、proof 或授权变化后，不通过取消响应、诊断、导出或新反馈恢复旧查询。失效 selection 只留 query/candidate 不透明编号和选材序号，不附原定位、query coverage 或消费资料。历史反馈更正、撤回仍沿原 targetVersion 追加，向用户读取时隐藏不可读来源的版本；这些动作不触发新分析。

任务导出的 `retrieval-diagnostics.json` 包含受当前授权投影的选材、SOURCE 和人工意见元数据。全部分页在一次 current 授权及同一数据库锁下完成，不混用撤权前后的投影；超过 1,000 条完整核对边界明确拒绝。旧版本没有记录时返回空集合和未重建历史的范围说明。既有任务导出和模型预览遵循各自原契约，本增量没有从 snapshotId 恢复旧正文的端点。[读取、反馈与导出实现](../core/src/main/java/dev/agentworkbench/RetrievalDiagnosticsService.java)

## 人工意见与修订

POST 仅接收 requestId、target、kind、comment、supersedesId。target 是原 queryId 或 diagnosticId，IRRELEVANT 必须准确绑定 candidateId，MISSING_REFERENCE 针对整次查询并要求非空说明，WITHDRAWAL 必须指向同范围同目标的当前意见。服务端派生归属与目标捕获版本，客户端不能提交摘录、版本、coverage、作者或证据等级。评论后端最多 2,000 个 UTF-16 单元，界面限制1,000，拒绝非法 Unicode/控制字符并脱敏。[界面](../web/src/RetrievalFeedback.tsx)

作者来源固定为 `LOCAL_OWNER_ANNOTATION`。同范围 requestId 和相同提交内容返回原记录，冲突返回409。更正与撤回追加新记录，通过 supersedesId/chainId 留存原判断；只能接续当前、尚未撤回的前驱，唯一索引阻止并发分叉。query 或 SOURCE 绑定改变后，原意见重放、更正、撤回沿原 targetVersion，不重新读取失效查询；新增来源意见仍须当前可读。

意见不修改候选、排序、摘录、记忆状态、任务选材、权限、模型回执、预算或证据等级，不自动训练、外发或启动检索。检索准确性意见是待核验判断，不自动归因为模型推理失败。界面切换任务、项目、连接或卸载时终止旧请求，迟到结果不得写到新目标。

## 验证范围与后续

[SOURCE 消费回归](../core/src/test/java/dev/agentworkbench/SourceRetrievalConsumptionTest.java)核对实际 localhost HTTP、选材索引偏移、压缩裁剪、重复 tool ID、多工具 WAITING_TOOL、非法参数、缺原 producer、凭据、预算与存储失败。[实际 Engine 往返](../core/src/test/java/dev/agentworkbench/SourceEngineRoundtrip.java)使用独立 Process Worker 和固定 TypeScript 资产，覆盖普通根/团队根、符号/定义/引用及缺配置；该场景只验证 workspace 未改动的首个调查阶段，后续预算停止和独审预留照常保留。

这些是确定性协议、授权和持久化证据。alpha.52 另以最终同 hash JAR 与生产 Web 验证“退订”业务词→架构备注选材→真实 TypeScript 符号、定义和引用，三条观察与六次实际工具消息绑定一致，人工意见与重启留存通过；这不证明任意业务自然语言都能直接检索符号。alpha.53 的固定关键词质量基线保留了缺口，alpha.54 的公共项目/任务符号名称入口及选材证据见[公共符号约定](public-symbol-query-contract.md)。完整 T31 的来源过时组合、完整质量指标、144次配对评测、长期索引更新、公共定义/引用续查、多语言及完整 M1 验收继续实施。开源依据和采用边界见[研究记录](research/retrieval-diagnostics-2026-12-03.md)，alpha.52 的原始口径见 [alpha.52 QA](qa/alpha52-retrieval-diagnostics-win32.json)。
