# 模型请求追踪协议

适用版本：0.2.0-alpha.7 起，alpha.8 增加动态团队来源，alpha.33 增加 API 上下文压缩来源与应用状态。`ModelRequest` 表示一次已承诺根预算的 API 请求或 CLI 会话，归属一个实际 AgentRun。请求收到结果、摘要应用、Agent 阶段完成、独立审查意见和根任务人工验收分别记录。

alpha.63 使用 SQLite schema 19，公开 HTTP API 与请求实体 schemaVersion 仍为 1，私有 WorkerWire 为 2。所有生产 API 的普通、selected 和压缩请求统一取得 remote（model/route）与 local（process）双授予；原请求、根预算、run.calls、modelRequestLease 及反向引用同事务保存后才可派发。CLI 保持 CLI_SESSION 口径；完整约定见[未决 API 模型请求预约协议](./model-request-leases-contract.md)。

## 查询与交付

`GET /api/tasks/{taskId}/model-requests?runId=&before=0&limit=30&state=&q=` 返回 `{requests: ModelRequest[], cursor: number, hasMore: boolean}`。

默认每页 30 项，最多 100 项，按持久行号倒序；读取更早记录时传上一页 `cursor`。`runId` 可缩小到此任务内的一次运行。`state` 使用下面的精确状态；`q` 在已保存的脱敏 JSON 中做 Unicode 大小写折叠后的连续字面匹配，最多 200 个 UTF-16 字符，`%`、`_` 不作为通配符。负游标、无效状态或过长查询返回 400；任务不存在或运行不属于此任务返回 404。

接口受核心启动令牌鉴权，项目 MCP 只读令牌不能访问。任务详情提供独立“模型请求”页，每次 AgentRun 也可展开所属请求。三秒轮询保留当前历史游标，返回最新由用户主动触发。交付 ZIP 包含任务范围的 `model-requests.json`。

## 字段

| 字段 | 含义 |
| --- | --- |
| `id`, `schemaVersion` | 核心生成的不可复用身份、实体版本 1 |
| `modelRequestLeaseId` | alpha.63 API 请求反向关联原 remote leaseId 对应的持久预约；CLI 和历史缺失记录不补造 |
| `taskId`, `rootTaskId`, `projectId`, `sessionId`, `agentRunId`, `stage` | 从实际运行派生的归属；客户端不能指定或改写 |
| `taskExecutionId`, `dispatchActionId` | alpha.12 原 AgentRun 所属根尝试与动作；请求终态和来源不因根核对或新尝试改变，历史缺失来源不补造 |
| `teamId`, `subtaskId`, `parentRunId`, `definitionId`, `definitionVersion`, `depth` | alpha.8 动态运行存在时从实际 AgentRun 派生的团队、父子与固定定义来源；没有该关系的旧请求不补造 |
| `sequence`, `round`, `attempt` | 运行内已承诺调用的序号、运行器协议轮次、请求尝试号；当前不自动重试，attempt 固定为 1 |
| `requestKind` | alpha.33 起由运行器记录 `MODEL_RESPONSE`、`CONTEXT_COMPACTION` 或 `CLI_SESSION`；旧记录缺少该字段时不推测补写 |
| `contextCompaction` | 仅压缩请求具有的来源、触发原因和摘要应用状态，字段与状态见下文；不替代请求自身的传输终态 |
| `retrievalContext` | alpha.51 起，仅实际附加所选检索资料的请求具有。含 `schemaVersion=1`、`messageIndex`、`messageDigest` 和有序 `items`；不含摘录 |
| `routeId`, `routeVersion`, `engine`, `model`, `unit` | 运行的固定路由和调用单位；unit 为 API_REQUEST 或 CLI_SESSION，不复制密钥和整个路由配置 |
| `state`, `createdAt`, `endedAt`, `elapsedMs` | 派发状态、UTC 开始/结束时间及本地耗时；请求结束前没有结束字段 |
| `inputBytes`, `inputDigest`, `messageCount`, `toolCount` | API 序列化请求体或 CLI 提示词的 UTF-8 字节数和 SHA-256，API 消息及工具定义数量；不包含 Authorization 头 |
| `inputPreview`, `inputTruncated` | 在核心脱敏后最多保存 6000 个 UTF-16 字符的输入片段，截断标记按脱敏后的实际长度决定 |
| `httpStatus`, `providerRequestId`, `responseId`, `responseModel`, `finishReason` | 已收到时保存的 HTTP 状态、x-request-id、响应身份/模型及首个 choice 的结束原因；未提供时不推测 |
| `outputPreview`, `outputTruncated` | 首个响应 message 或 CLI 最终输出的脱敏片段，使用与输入相同的长度规则；不是完整响应体 |
| `usage` | 已观测输入、输出、缓存读取、推理 Token 和费用；具体未知口径见下文 |
| `errorType`, `reason`, `remoteOutcome` | 脱敏失败类型与原因；API 完整回执为 RESPONSE_RECEIVED，缺少远端确认时为 UNKNOWN |
| `errorChain` | alpha.22 起可选的 API 异常类型链，从外层到 cause，最多八层、每层类名最多 200 字符；循环与深度上限有显式标记。不读取异常消息、堆栈、响应正文或 URL。核心继续执行已知凭据脱敏与 6000 字符限制；旧记录不补造 |

## 生命周期与事务

构造可发送请求后，核心在同一事务写入根预算、AgentRun 调用数、请求身份及事件，然后才允许派发。预算拒绝不创建请求；存储失败全部回滚，并封闭新增派发。已经承诺但未成功发送的额度不退款，调用数字不能当作供应商计费凭证。

alpha.12 根恢复见[根派发协议](./task-dispatch-contract.md)。原已领取尝试缺少回执时，原请求和累计预算不重放；核对后新尝试使用新的根身份。alpha.12 当时的数据库 schema 为 6；alpha.51 使用 schema 17，请求实体版本与 API 仍为 1。

| 状态 | 可证明的事实 |
| --- | --- |
| `DISPATCHING` | 预算与身份已保存，等待派发或回执；不能据此证明供应商已经执行 |
| `SUCCEEDED` | API 收到并通过基本结构校验的模型 message，或 CLI 会话成功退出；后续工具失败不覆盖这一请求事实 |
| `FAILED` | 收到 HTTP 错误/无效协议响应，或 CLI 返回失败；不自动重试 |
| `CANCELLED` | 本地 CLI 执行报告取消；内部远端执行与费用仍未知 |
| `UNKNOWN` | 传输中断、本地停止等待、重启或运行结束后回执缺失；不推测成功，也不自动重放 |

结束记录不可覆盖。AgentRun 结束时，同一事务把仍处于 DISPATCHING 的请求记为 UNKNOWN/MISSING_OBSERVATION；核心重启沿用此规则。已有成功或失败记录保持原状。人工核对在根任务及操作账本中记录，继续执行创建新的 AgentRun 和请求身份。

API 追踪围住每轮传输和协议回执，工具执行另走原权限、预算与证据路径。取消在途 HTTP 等待会取消本地 future，但请求仍记 UNKNOWN/LOCAL_CANCEL_WAIT，不能证明供应商停止执行或取消费用。当前没有请求重试或单独的请求恢复接口。

alpha.63 的 API UNKNOWN 保留原 remote 的模型与路由容量；完整 HTTP 回执（包括 500 或坏 JSON）先同事务保存原结果与预约 RELEASED，再关闭原 remote。同 DATA_DIR 重启只恢复原 remote，不恢复 local。原任务 reconcile 的 modelRequestReconciliations 必须精确提交全部未决预约的 request、lease、version 与逐项依据，先持久化人工核对再释放本任务原句柄；原 UNKNOWN、累计预算与费用 UNKNOWN 保留，不重放或退款。

## 选中资料的请求回执

标准根 API 任务的调查/设计阶段可接收[用户选中的检索候选](./retrieval-ledger-contract.md#从项目查询选择任务资料)。核心把已核验的资料作为一条 `role=user` 消息放入实际请求的 `messages[1]`，顺序与任务所存引用一致。`retrievalContext.messageDigest` 是该条消息 **content 字符串** 的 UTF-8 SHA-256（含前缀及全部有序资料）；`items` 只保留来源、版本、定位和摘要。`inputDigest` 与 `inputBytes` 对应实际发送的完整请求体。这类请求省略 `inputPreview` 正文，保留输入摘要供核对。主 Agent 的分析证据可由任务所有者查看；普通、修复及审查阶段的自动交接均不转发这份分析原文。

普通请求与压缩请求各自核验资料，选中的消息计入上下文字节阈值。压缩的 `sourceDigest` 和 `sourceMessageCount` 对应插入资料之后、移除末尾压缩指令的序列化消息数组。文件读取在本地锁外；最后的数据库/授权复核、已知凭据检查和预算承诺按目录锁、存储锁的顺序完成。来源已撤回、已知凭据出现在摘录中或上下文超限，都不会产生这次请求回执或扣减额度。已承诺并发出的原请求保留原回执和预算。子 Agent、Workflow、圆桌、CLI 及标准根的其他阶段均不接收这条资料消息。[核验实现](../core/src/main/java/dev/agentworkbench/SelectedRequestInput.java) · [真实传输与压缩回归](../core/src/test/java/dev/agentworkbench/SelectedRequestDispatchTest.java)

## API 上下文压缩

alpha.33 的计数单位是单个 API AgentRun 内通过协议校验的成功 assistant 响应轮。一轮包含该响应的全部工具调用及其完整回执；无工具的最终回答结束运行，不为最终回答另发压缩请求。计数不跨 AgentRun 延续，不代表用户与工作台的对话轮数；CLI 内部轮次不可观测，不纳入计数。

每次下一普通模型请求前，运行器先纳入可用的团队收件箱资料，再检查是否已累计 99 个响应轮，或当前序列化消息达到 1,000,000 个 UTF-8 字节；任一条件满足即触发压缩。99 轮为周期阈值，1,000,000 字节为提前触发阈值，1,500,000 字节为硬上限，不是模型 Token 窗口估算。压缩只在完整工具调用组的边界发生，摘要请求本身也不得超过硬上限；无法在边界内安全压缩时停止后续请求。

压缩继续使用当前运行的固定 API 路由和原模型请求观察路径。摘要请求承诺一次根预算、一次 AgentRun 调用并累计可观测用量，但不增加响应轮数；成功应用后才重新累计下一周期的响应轮。根任务默认总预算为 128、验证与独立审查预留为 6；现有任务保存的预算不因默认值变化而改写。摘要不能借用当前运行原本无权使用的验证预留，也不产生额外权限。

候选上下文保留原始系统规则和完整初始任务目标，以 assistant 资料消息加入结构化摘要，并保留最多 8 个最近完整轮；为满足字节阈值可以少留近期轮次，不能只保留半组工具调用或回执。摘要固定包含 `objective`、`requirements`、`decisions`、`completed`、`active`、`blocked`、`failures`、`unknowns`、`unresolved` 与 `nextSteps`；除 `objective` 外，各事实项使用 `text` 和非空 `sourceRequestIds`。引用必须属于当前 AgentRun 中先前成功的普通 `MODEL_RESPONSE` 请求，不能引用压缩请求、其他运行或失败/未知请求。来源集合在当前运行内累计，第二次压缩不会只保留最近 99 个来源身份；来源引用用于定位原请求，不证明模型摘要的自然语言判断必然正确。摘要不改写原授权、文件版本、工具账本或完整持久请求历史。

核心为当前观察器持有的同一成功 `CONTEXT_COMPACTION` 请求回执，在其应用状态仍为 `PREPARED` 时暂存首次核心脱敏后的规范 `summary`。再次准备必须提交与缓存逐字符相同的规范摘要，直接返回原值；提交不同摘要返回 409 并使该准备失效。准备缓存只属于该观察器及原回执，不持久化为可恢复的应用授权；开始或结束下一请求、完成一次应用或失败回调尝试时均清除。

`APPLIED` 回调须复核原任务、AgentRun、当前观察器的同一准备与成功回执、`requestKind=CONTEXT_COMPACTION`、`state=SUCCEEDED` 及 `contextCompaction.status=PREPARED`，并要求回调 `summary` 与缓存精确相同。核心随后重新校验完整十字段结构、字段长度及该回执允许的来源，复核 `summaryDigest` 后直接保存缓存值，不再次脱敏。`summaryDigest` 是验证后 Map 经 Jackson `writeValueAsBytes(validatedMap)` 序列化字节的 SHA-256，不能替换为规范摘要字符串直接编码成 UTF-8 后的摘要。

准备时同时固定参与脱敏的去重凭据值集合代次；准备后该集合发生过变化，旧准备即不能应用，不能用旧摘要继续派发。路由版本或数量变化若未改变该去重集合，已有准备继续有效，包括以同一凭据保存路由。摘要原始文本、JSON 解码后的字段名与字符串值、脱敏后的文本均拒绝未配对 UTF-16 代理项；合法代理对和 emoji 不因此被拒绝。

`contextCompaction` 保存以下来源与结果：

| 字段 | 含义 |
| --- | --- |
| `trigger` | `TURN_LIMIT` 或 `BYTE_LIMIT` |
| `turnStart`, `turnEnd`, `turnsSincePrevious` | 本次周期的响应轮范围与轮数；不以请求 `round` 或 `sequence` 代替 |
| `sourceDigest`, `sourceMessageCount` | 压缩前序列化消息的 SHA-256 与消息数 |
| `sourceRequestIds` | 当前 AgentRun 中此前成功普通请求的累计去重身份，持久层复核同运行、成功状态、普通类型及先后次序 |
| `status`, `reason`, `finishedAt` | 摘要准备/应用状态、存在时的失败或未知原因与完成时间 |
| `summary`, `summaryDigest`, `retainedTurns` | 应用成功时保存的脱敏结构化摘要、摘要 SHA-256 与实际保留的近期完整轮数 |

| 摘要状态 | 可证明的事实 |
| --- | --- |
| `PREPARED` | 来源与请求身份已经持久化，尚未收到摘要应用终态；即使请求 `state=SUCCEEDED` 也不能据此认定已应用 |
| `APPLIED` | 摘要通过结构校验，候选上下文已准备且应用结果已保存，可以继续下一普通请求 |
| `FAILED` | 摘要请求明确失败，或成功响应后的摘要校验/应用失败；请求自身仍保留已收到响应的真实终态 |
| `UNKNOWN` | 传输、停止等待、重启或运行收尾时缺少可证明的摘要应用结果；不自动重试或推测应用成功 |

摘要校验或应用失败、取消、预算不足、传输结果未知及硬上限拒绝时，运行器保留压缩前上下文并停止后续普通请求，不带着未确认摘要继续执行。预算不足或派发前拒绝可能根本没有创建压缩请求，不能为其补造 `FAILED` ModelRequest。已承诺的请求额度不退款，已成功的普通请求和工具事实不被压缩状态覆盖。来源与自定策略见[压缩研究](./research/context-compaction-2026-11-28.md)。

## 用量与内容边界

API 将 `prompt_tokens`、`completion_tokens`、`prompt_tokens_details.cached_tokens` 和 `completion_tokens_details.reasoning_tokens` 分别映射到 inputTokens、outputTokens、cachedInputTokens、reasoningTokens。缺失、负数或非整数值为字符串 `UNKNOWN`；明确返回的 0 保留为数字 0。费用始终 UNKNOWN，尚未接入供应商账单或价格换算。

AgentRun 的运行器汇总只有在每次已承诺请求都提供相应 Token 字段时才显示总值；否则总值为 UNKNOWN，`observedInputTokens` 等字段只保存已知部分的累计。已知部分为 0 不能证明总用量为 0。缓存读取和推理分别保留，不能再次加到供应商的总输入/总输出中。

CLI 只观测一次会话，内部模型请求数、Token 和费用均未知，不使用一条会话记录推测其内部调用。CLI 的本地耗时包含整个会话；API 请求耗时包含本地等待和解析，不包含后续工具执行。

已配置路由凭据在截断前经现有脱敏器移除，身份和异常文本也走同一规则；原始 HTTP 错误体不进入请求记录。alpha.33 的 API 输入输出预览逐层解码 JSON 后对文本值和字段名脱敏，最多处理 16 层；结构化片段解析失败、深度超限或脱敏后字段重名时省略对应内容。压缩请求不保存原始输出预览，只有通过结构校验的脱敏摘要才独立保存。CLI 原文本预览沿用既有脱敏路径。片段以纯文本呈现。当前本机工作台保存这些片段，用于任务内输入输出核对；脱敏只覆盖已知凭据，不代表删除了项目内容或全部个人信息。记录没有发送到遥测服务，内容采集开关、保留治理与完整敏感内容识别仍待实现。

复用 SQLite `entities` 的 modelRequest 类型及局部索引；首次引入时数据库 schema 为 3，alpha.51 使用 17，alpha.33 与 alpha.51 均不为模型请求新增迁移，API 仍为 1。旧版本不存在的内部请求不推测补造。alpha.8 的[动态团队协议](./team-contract.md)使用该次成功请求的持久身份关联委派、消息、采纳和 MCP 原来源，全部后代仍使用原根预算。本协议完成 F16 的逐轮定位基础；alpha.30 的用量趋势见[独立契约](./usage-trends-contract.md)，alpha.31–32 的本机每日调度见[调度契约](./schedule-contract.md)。供应商计费核对、跨核心/远程调度、完整备份恢复及其余 F21 范围继续实施。
