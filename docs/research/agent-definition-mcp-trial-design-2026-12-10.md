# 职责候选 v4 固定 MCP 试运行设计

本设计最初于 2026-12-10 形成，正文保留设计时的实现基线与拟定验证矩阵。alpha.71 已按此设计实现 v4 固定 MCP 试运行，实际验证仍在进行。当前接口见[职责协议](../team-contract.md)，逐版结果见[实施记录](../implementation-status.md)。本设计及其矩阵本身不构成验证通过证据。

本设计承接 [v1–v3 职责候选试运行设计](agent-definition-trial-design-2026-12-04.md)，在已有根任务固定动作授权、独立 Worker 和原操作账本上补充 v4。首个验收使用本机无业务副作用的 echo MCP 服务。协议贯通证明与外部模型的业务适用性、外部服务质量分别记录。

研究基线为 `main` 的 `581126490905c7326bc0d7cf563285c831a13913` 及当时 alpha.70 工作树。本文编写期间只新增本设计与[来源清单](agent-definition-mcp-trial-sources-2026-12-10.json)，并保存开源原始文件到 `.runtime/alpha71-mcp-trials-research/`；没有修改 Java、Web、版本或构建输入，没有运行测试或构建，没有提交。实现后仍需独立审查及准确提交的三平台验收。

## 1. 固定开源依据与采用边界

四份源码均完整阅读。字节数和 SHA-256 针对实际读取的原始文件，文件路径与取得方式见来源清单；没有复制上游实现。

| 来源 | 实际文件证据 | 本设计采用的原则 | 采用边界 |
| --- | --- | --- | --- |
| OpenMausBot `325c5c843e397740aef9382aef50dfe9791e245e` 的 [server/bot-folder.ts](https://raw.githubusercontent.com/milind-soni/OpenMausBot/325c5c843e397740aef9382aef50dfe9791e245e/server/bot-folder.ts) | 3,855 字节；`b231560c84bb1694caffade4fa89c01e28e153f0f60b4824d5b367177c20c348` | `SOUL.md` 是数据库职责的镜像，漂移需要展示；`soulSystemPrompt` 明确职责文字不是工具授权。候选职责与根 MCP 授权分别固定。 | 不从职责 Markdown、提示词、外部结果或文件镜像增加工具能力；不声称上游实现了本项目的固定动作试运行。 |
| 同提交的 [server/board/state.ts](https://raw.githubusercontent.com/milind-soni/OpenMausBot/325c5c843e397740aef9382aef50dfe9791e245e/server/board/state.ts) | 10,988 字节；`c7825a6fac511f8c1c48c8fa0e72777c02251ce706a5a0c1c09303d2afd82160` | `allowed` 同时检查 actor 与 state；`applyMove` 只在合法迁移后返回新状态。试运行父运行、普通根阶段和直接副任务分别判断权限。 | 它是无存储状态规则，不能充当本项目 SQLite 事务或外部副作用已停止的证明。 |
| orca `117597b0609da963a122b303155b9cca5aa16b74` 的 [worker-dispatch-authority.ts](https://raw.githubusercontent.com/stablyai/orca/117597b0609da963a122b303155b9cca5aa16b74/src/main/runtime/orchestration/db/worker-dispatch/worker-dispatch-authority.ts) | 9,300 字节；`d342a0f981af738be1bc810f9e824a2999a776c131dda9cedbfb0b74767b2c20` | 写事务中重读 pending dispatch 与 starting worker，校验精确 process incarnation、launch-token commitment 和活动执行者唯一性。试运行 MCP 派发前重查原运行、Worker、根执行和固定授权。 | 不移植上游终端 custody 或新增通用重复执行框架；本项目继续使用已有任务执行、Worker 租约和固定动作账本。 |
| 同提交的 [worker-terminal-process-liveness.ts](https://raw.githubusercontent.com/stablyai/orca/117597b0609da963a122b303155b9cca5aa16b74/src/main/runtime/orchestration/terminal-authority/release/worker-terminal-process-liveness.ts) | 3,201 字节；`ee1498377ea6e7cc89944fc5e874c6a773d1be28908bdcacfe6e3c4235b50a2d` | 精确 `ptyId:incarnationId` 才能证明活着；缺席只有在回答者拥有可证明的 minted fence 时才证明退出，否则为 unverifiable。MCP STDIO 保留原 PID 与出生时间，未知收尾继续阻塞。 | 不把端口消失、超时、进程名、旧 PID 或任意资源清单缺席解释为确认停止；PTY 身份规则不直接替代本项目 ManagedProcessLedger。 |

## 2. 当前实现的可复用契约与缺口

以下是实际代码读取结果，均为现有能力；v4 字段与流程见后文，不能混为已实现。

| 当前位置 | 已存在的行为 | v4 需要补充的内容 |
| --- | --- | --- |
| `AgentDefinitionTrials.create / protocol / supported` | 新候选为 v3；历史缺省协议按 v1；支持集合依次为 read/search/write、加 verify、加 delegate；mcp 仍未支持。候选摘要固定协议。 | 新候选使用 v4；只对 v4 增加 mcp，保留原协议的摘要和权限语义。 |
| `AgentDefinitionTrials.requireSample` | 样例可处于 PAUSED、WAITING_INPUT、FAILED、AWAITING_ACCEPTANCE、COMPLETED；必须有已确认完成约定、已准备现场、当前节点及现场归属；拒绝 UNKNOWN、未收尾运行/操作/Worker 和未结束的根派发。 | 不要求样例的所有已授权 MCP 动作先执行；v4 另检查本次选择的动作从未登记，且不存在未确认外部效果。 |
| `WorkbenchEngine.reauthorizeMcp` 与 `POST /tasks/{id}/mcp-authorization` | 允许 DRAFT、PAUSED、WAITING_INPUT、FAILED、AWAITING_ACCEPTANCE；校验 expectedVersion，拒绝未决 MCP；保存授权历史和新版本，根工具预算保留已用次数与超时承诺。非 DRAFT 置 PAUSED，验证/审查置 NOT_RUN，后续节点回 PENDING；此操作不调用模型或 MCP。COMPLETED 不允许重新授权。 | 复用现有端点补齐 Web 入口；不为试运行增加重复外部动作的特殊授权口。 |
| `McpTaskPolicy.snapshot / assertCurrent` | 固定 server/name/arguments，校验项目、工具、服务身份、配置版本、定义版本与 JSON Schema；最多 16 项，参数最多 16 KiB、超时 1,000–60,000 ms。`actionKey` 为 serverId/name/arguments 的规范摘要；alias 从其派生。 | 选择本次 trial 使用的已授权子集；校验完整固定快照、去重和未登记事实。参数仍由宿主固定。 |
| `AgentPermissions.narrow`、`CollaborationPolicy.rootPermissions` | 权限取交集；无 write 或读写范围不完整时移除 verify/mcp。团队根权限已有“有 write 且实际 MCP bindings 非空才增加 mcp”的语义。v3 trial 根权限只从 contract 加合法 delegate，尚未从绑定派生 mcp。 | v4 根 mcp 必须从实际 `mcpAuthorization` 派生，并经过与候选、用户本次申请及范围的交集；不能要求用户伪改 contract.permissions。 |
| `McpManager.invokeFixedTool`、`ExecutionStore.beginMcpOperation` | 普通固定动作仅 IMPLEMENT/REPAIR；持有根任务与服务串行锁，派发前复验身份。操作身份取 `hash({taskId, actionKey})`，意图与根 MCP 预算承诺原子保存；已有动作不自动重放。工作流对已确认 NOT_SENT/SERVICE_UNAVAILABLE 的受控后续代次已有单独规则。 | 提供明确的 trial 父运行入口，复用传输、串行锁、预算和收尾；不得伪装 IMPLEMENT，不让 trial 进入工作流后续代次的特殊重试路径。 |
| `ExecutionStore.agentToolSource` 与 `trialToolArgumentsDigest` | 前者由成功 modelRequest 与 AgentRun 派生执行来源，但没有核对确切 alias 与原参数摘要；后者已对 v3 团队动作匹配原 `toolCallSources` 的 toolCallId/toolName/argumentsDigest。 | MCP trial 在任何派发前必须匹配真实 alias 与空对象参数的原摘要；把 trial/candidate 身份加入派生来源。复用校验原则，避免另建来源体系。 |
| `WorkbenchEngine` 的职责试运行、`ProcessWorkspaceRuntime.runWithMcp` 与 `WorkspaceRuntime.FixedToolInvoker` | 父 trial 已在独立 Git 副本、独立 Worker 内运行；runtime 支持把固定 alias 暴露为空参数工具，并回调 requestId/toolCallId；当前 trial 传空 bindings 并拒绝所有 MCP。 | 只给 v4 父运行传入本次选中的绑定及校验回调；直接子任务继续移除 mcp/delegate。 |
| `McpManager.acknowledgedToolResult` 与 ManagedTransport | 确认结果要求 state/dispatchState ACKNOWLEDGED、stopState CONFIRMED、content 为 List，isError 缺省或为 Boolean；业务失败由 isError=true 表达。传输关闭后才确认本地停止并释放资源。 | 覆盖须再要求 isError 非 true，并匹配本 trial 的完整来源；不能在刚收到服务结果时提前计覆盖。 |
| `ExternalWaitDiagnostics.source`、`McpManager.openTransport` | 原等待源已有根执行、运行、请求、工具及 Worker 字段；STDIO 进程源目前只显式复制根执行等部分字段。 | 两处都保留 trial/candidate 身份及必要原调用来源；不能让等待、进程和结果账本失联。 |
| `web/src/external-waits.ts` | 外部等待 source 使用字段白名单；目前没有 trial/candidate 字段，invocationKind 只接受 PROBE/INTERACTIVE/FIXED_TASK。 | 同步补可选 trial/candidate 来源字段和校验，保留旧回执兼容；trial 固定调用继续使用 FIXED_TASK，不另造未兼容的 invocationKind。 |
| `web/src/dialogs.tsx` 与 `TaskDetail.tsx` | 创建任务可以确认 MCP 动作；详情只展示已有 bindings、预算和原操作，当前没有重新授权入口，且空 bindings 时整个 MCP 区块不显示。 | 增加任务详情重新确认固定动作的入口，包括当前从未绑定 MCP 的任务。API 可达不等于用户链路已完成。 |
| `web/src/agent-definition-candidates.ts` | 类型和严格解析只接受 v1–v3，多处 `=== 3` 表示单层委派来源规则。 | 接受 v4 并继承 v3 校验；仅共享 v3 规则的位置改为显式包含 v4，新增独立 v4 MCP 校验，拒绝未知版本。 |

## 3. 首个真实可达的验收流程

1. 使用 API 路由建立普通样例根任务，确认真实完成约定与完整文件范围，按已有 approve 流程执行。等待其到 AWAITING_ACCEPTANCE，且原 dispatch、AgentRun、operation、Worker、写入保护均已完整收尾。不要把只建立计划但没有 workspace 的 DRAFT 当作样例。
2. 在任务详情新增的固定动作入口中，选择本机 echo 服务、固定工具名称及固定参数，核对服务/配置/定义版本、超时和根 MCP 预算，明确提交现有 `mcp-authorization` 端点。该固定动作在此 taskId 下必须从未登记过。完整重新授权列表由用户确认，不擅自丢弃原 bindings。
3. 读取后端保存的新 `mcpAuthorization.version`、bindings 与累计预算，确认任务为 PAUSED、verification/review 为 NOT_RUN。此步骤不 resume 普通根计划，也不调用 echo。新授权不会刷新已用模型预算或已用工具预算。
4. 创建 v4 职责候选，例如声明 read/write/mcp；在候选试运行中选择该 PAUSED 样例，申请 read/write/mcp 和完整范围，明确勾选新增动作的 actionKey；核对 preview 后确认启动。
5. 父 trial 在独立副本由真实 Worker 读取文件、完成受控写入以形成 write 覆盖，再通过选定 alias 以 `{}` 调用 echo；宿主用固定参数调用本机服务。模型最终回复本身不算覆盖。echo 不写业务数据，不把外部读写声明当作隔离证明。
6. 原 MCP 操作收到合法非业务失败结果且实际传输/进程停止确认，父运行及所有子运行、原 Worker/根派发均收尾。根任务恢复原 PAUSED，最新 trial 对应的 taskExecution 为 SUCCEEDED、dispatch 为 SETTLED；这与旧 PAUSED 样例可完成新试运行的既有约束一致。
7. 读取原 trial 明细，核对所有选定动作、原结果、来源、工具与模型累计消耗，再独立批准发布。发布沿用原候选/试运行/sourceDigest 与正式版本 CAS。其后若要继续根任务，仍需显式恢复并重新执行被置为 NOT_RUN 的验证和审查。

该流程利用“已收尾的根样例可显式增加尚未执行的固定动作”，不要求先把将用于 trial 的动作在普通根阶段执行一遍。不能用 COMPLETED 的重新授权作为入口，也不能通过更换 trialId、candidateId、requestId、授权版本、超时或配置版本，重新执行同一 taskId/actionKey。

## 4. v4 请求与固定数据

以下字段为待实现契约。优先扩展现有具体类和端点，不新增通用试验引擎。

### 4.1 协议兼容

| 协议 | 支持能力 | 摘要与历史读取要求 |
| --- | --- | --- |
| 缺省 / v1 | read、search、write | 原候选、预览、输入、授权和来源摘要字节语义保持；不补 protocolVersion 或 MCP 字段。 |
| v2 | v1 + verify | 保留命令白名单、完整范围和命令回执语义；仍不支持 delegate/mcp。 |
| v3 | v2 + 单层 delegate | 保留根 delegate 派生、原参数摘要、直接子任务等待与采纳证据、spawned 规则；mcp 仍为未支持能力。 |
| v4 | v3 + 已确认的固定 MCP | 新建候选写 v4；v4 新字段进入相应摘要，新增 trial 父运行的固定 MCP 来源与覆盖。 |

不能把已有 v3 候选原地改为 v4，不能重算并覆盖其旧 digest。需要 MCP 支持时建立新 v4 候选。历史 v1–v3 试运行不会因为 v4 部署被动增加能力或失去原合法发布资格。未知协议版本仍失败关闭。

### 4.2 预览与启动

现有预览端点 `POST /tasks/{id}/agent-definition-trials/preview` 对 v1–v3 保持原字段集合；v4 严格增加 `mcpActionKeys`。现有启动端点 `POST /tasks/{id}/agent-definition-trials` 对 v4 增加同名字段，其他 requestId、expectedPreviewDigest、permissions、scope、maxCalls、confirmed 保持。

- `mcpActionKeys` 必须是数组，元素为规范的 64 位小写十六进制 actionKey，不能重复、混用 alias 或传入原始工具参数。宿主按 actionKey 排序，形成稳定的集合表示。用户申请 mcp 时必须选 1–16 项；未申请 mcp 时必须为空数组。
- 每项必须存在于该根任务**当前实际** `mcpAuthorization.bindings`，项目和 API 路由匹配，服务启用且项目/allowedTools 仍允许，identity/configVersion/definitionVersion 与已发现定义匹配，固定参数仍满足原 Schema 及大小限制。
- 预览不登记 mcpOperation、不增加预算、不打开业务调用。选择项在根 taskId 下只要已存在任何固定操作记录，就不能作为新试运行动作，即使旧记录为 ACKNOWLEDGED、RECONCILED 或 NOT_SENT。历史只展示原结果。
- v4 根授权以既有 contract 权限和合法 v3 delegate 为基础，仅在根有 write 且实际 bindings 非空时派生 mcp；随后对候选声明、本次申请与范围取交集。请求 mcp 但缺少 read/write、完整 read/write 范围、当前固定绑定或根预算时明确拒绝。
- 请求正文使用字段白名单，拒绝客户端自填 trialId、runId、Worker/source、alias/fixedArguments 等宿主字段。模型上限 `maxCalls` 与根 MCP `maxCalls` 属于不同预算，不混用。

v4 preview 返回并固定：

| 字段 | 含义与摘要归属 |
| --- | --- |
| `mcpActionKeys` | 规范排序的本次选择；进入 previewDigest、试运行请求指纹和 sourceDigest。 |
| `mcpBindings` | 宿主从根授权提取的完整选中快照，含 actionKey/alias/server/name/fixedArguments/Schema/identity/configVersion/definitionVersion/timeoutMs；进入 previewDigest 与 sourceDigest。根完整 mcpAuthorization 仍进入 authorizationDigest。 |
| `mcpAuthorizationVersion` | 根固定动作授权版本；进入 previewDigest、authorizationDigest 与 sourceDigest，实际派发须相等。 |
| `mcpBudgetLimits` | 根 `maxCalls`、`maxDurationMs`；只对 v4 补入稳定 authorizationDigest，同时进入 previewDigest 和 sourceDigest。修改上限须重新预览。 |
| `mcpBudgetBefore` | 预览时的根已用次数和超时承诺；作为冻结值进入 previewDigest、trial 与 sourceDigest。启动时重新预览并比较，避免使用过期预算确认。 |
| `mcpBudgetAfter` | 原 trial 最终收尾时保存的累计值；不参与候选摘要或预览，只进入最终 sourceDigest。失败与 UNKNOWN 也保留已登记消耗。 |

不要将动态 `usedCalls`、`committedDurationMs` 放入每次与当前状态完全比较的 authorizationDigest。`requireCurrent` 在运行中/发布时用已存 preview 冻结值重建 previewDigest，另核对当前累计值不回退、最终增加量与本 trial 的原登记操作一致；不能因本 trial 自己的合法消耗把授权判为过期。MCP 参数内容只沿既有脱敏与凭据限制保存，来源摘要不得用脱敏后的文本代替原请求摘要。

### 4.3 动作选择读取

任务详情已有任务对象和 `GET /tasks/{id}/mcp-operations`，可以供重新授权 UI 显示根历史。为候选样例选动作增加一个具体的只读端点：`GET /tasks/{id}/agent-definition-trials/mcp-actions?candidateId=...`。它复用 requireSample/current candidate/授权检查，返回当前授权版本、最多 16 项固定绑定、每项的 `selectable` 与明确原因、已有原操作身份和根预算摘要。

该读取不创建执行，也不探测或调用业务工具；选项仅为当前根已确认的 bindings。已登记动作保留可读状态但不可勾选。服务配置过期应要求用户在 MCP 设置中重新探测，再返回任务明确重新授权，不能以读取候选自动更新授权。预览和实际派发仍独立复查，不能信任选项响应中的 `selectable`。

## 5. 运行、去重与来源核验

### 5.1 只开放原 v4 父运行

在 `McpManager` 增加职责清楚的 trial 固定动作入口，复用现有内部派发过程。入口必须核对原 trial 的 protocolVersion=4、RUNNING、pendingAgentDefinitionTrialId 与 active taskExecution/dispatch/write lease、candidateId/digest、根父 AgentRun、depth=0、实际 read/write/mcp 权限与完整范围。普通 IMPLEMENT/REPAIR 的入口条件保持；直接子任务、独立提案/审查、工作流生成和 v1–v3 trial 仍不允许借此调用。

`WorkbenchEngine` 只把选中 mcpBindings 传给父 trial 的现有 `runWithMcp`；更新本次 v4 提示和确认文案。父 session 的直接子任务继续移除 mcp/delegate；同时申请 delegate 和 mcp 不会让子任务继承外部调用。不能只根据提示词阻止越权，宿主回调还要拒绝任何未选 alias。

### 5.2 在传输前核对原 alias 与空参数

现有 runtime 把 MCP alias 定义成空参数工具，并拒绝模型提供非空对象；v4 还必须在核心回调、资源等待后以及真正发送前核对：

1. requestId 对应的 modelRequest 为该父 AgentRun 的 SUCCEEDED 原响应，toolCallId 在其 `toolCallSources` 中唯一存在。
2. 原 toolName **精确等于本次选中绑定的 alias**；`argumentsDigest` 精确等于原规范空对象 `{}` 的摘要。空 map 作为调用参数不等于已经核实原模型提供的参数。
3. 原 request/run/trial/candidate 与 active Worker 租约、根执行和写入保护一致；来源由数据库及原回调派生，客户端或模型不能填写或覆盖这些身份。
4. 实际远端参数取绑定中的 fixedArguments，另核 `argumentHash` 与 actionKey 的规范计算。不将空 alias 参数摘要误当成远端固定参数摘要。

优先复用 `requireToolArgumentsSource` 的精确匹配能力，提供具体 MCP trial 来源派生方法。不要仅扩展 `agentToolSource` 的字段复制就声称完成原参数验证；也不要从已脱敏的 `request.toolCalls` 正文反算摘要。

### 5.3 保留根动作身份与原子预算

操作去重身份继续为 `hash({ taskId, actionKey })`；actionKey 继续为原 serverId/name/fixedArguments 的规范摘要。trialId、candidateId、授权版本、配置版本、超时和 Worker 不能进入这个去重主键。

拿到根任务锁与服务锁后重新验证 active source、选中绑定、服务/授权版本及取消，再查原操作并原子登记意图和根 MCP 预算承诺。跨 trial 并发选择同一动作只能有一个成功登记；另一个明确报告已登记，不能返回旧 ACK 冒称新执行成功。

“从未登记”用于建立新 trial 及首次实际派发的准入；运行中和发布复查必须允许已经精确绑定本 trial 的自身操作，不能用预览的空历史条件拒绝本 trial 刚产生的合法结果。启动回执丢失后仍按现有 start 的先查 original 逻辑返回同 requestId 的原 trial，不再创建预览、试运行或外部操作。

同一 trial 在收到自身已登记原操作的重读时，可以返回其原结果并标注 deduplicated；必须保存并展示**原操作自身**的 modelRequestId/toolCallId，不把后来的读取改写成第一次调用来源。其他 trial 或旧根阶段的 ACK 可作为历史展示，但不能获得本 trial 的 MCP 覆盖。既有工作流 NOT_SENT/SERVICE_UNAVAILABLE 的新代次规则不适用于此入口。

禁止用随机 nonce、时间戳或人为变更 echo 参数绕开重复动作限制。后续新的固定动作必须具有用户实际确认的不同内容；若无新合法动作，保留不能重复测得 MCP 的限制并要求选用合适的新样例，不自动新建根任务以刷新预算。

### 5.4 等待与进程来源

把 `agentDefinitionTrialId`、candidateId、candidateDigest 和原运行/请求/工具身份加入 `ExternalWaitDiagnostics` 可复制来源，STDIO 的 ManagedProcessLedger 来源同步保留。操作、调用等待、实际进程与 Worker 租约应能沿原身份互相定位。Web 的 `external-waits.ts` 严格 source 白名单同步增加这些可选字段，验证其类型与 trial/candidate 组的一致性；旧 source 可以没有整组，不能用任意扩展字段放行。调用类型保留 FIXED_TASK，由来源区分 trial 父运行。

取消、超时、核对和进程恢复继续复用原 MCP 管理器。已派发但没有可靠结果或停止事实时保持 UNKNOWN，原资源与写入保护继续阻塞新执行。STDIO 进程关闭需核验原 PID 和出生时间；HTTP 客户端取消不证明服务端业务回滚。`readOnlyHint`、idempotentHint、echo 名称或独立 Git 副本都不提供外部沙箱保证。

## 6. 能力覆盖、来源摘要与发布

v4 增加一个具体 MCP 审核步骤供 coverage、detail/sourceDigest 和 requirePublishable 复用，不靠模型文字或 UI 计算授权。每项合格覆盖必须同时满足：

- 属于**本 trial** 的已选 actionKey，且精确匹配 taskId/projectId、taskExecutionId、dispatchActionId、workspaceWriteLeaseId、agentDefinitionTrialId、candidateId/digest、父 agentRunId、Worker 租约/epoch、原 modelRequestId/toolCallId/alias/空参数摘要。
- serverId、identity、configVersion、definitionVersion、authorizationVersion、固定参数 argumentHash、actionKey 和超时承诺匹配 frozen bindings；原成功模型请求工具源匹配。
- mcpOperation 的 state 和 dispatchState 均为 ACKNOWLEDGED，result.content 为合法 List，isError 缺省或合法 Boolean 且**非 true**，有原完成时间，stopState 为 CONFIRMED；根资源、MCP 调用和有关本地进程已收尾。
- 不能借历史 ACK、另一 trial 的同 task 动作、RECONCILED 人工核对、UNKNOWN 后人工标记、NOT_SENT、无效结果或业务失败满足成功覆盖。人工核对只解除未知门禁，不改写为“本 trial 新执行成功”。

只有**本 trial 选择的全部动作**都符合条件，才增加 `coveredCapabilities: mcp`。选择两项只成功一项时，已成功原证据仍可读，mcp 保持未覆盖、禁止发布；不将选择子集再次缩小来改写已冻结的 trial。未选动作不暴露给模型，其原授权不是自动执行义务。

其他能力仍独立按原证据计算。例如 echo 成功不会自动计 write；声明 read/write/mcp 的候选必须同时具有本 trial 的实际读取、受控副本写入和 MCP 覆盖。MCP 结果只是外部数据，不是扩大职责权限或代替独立审查的指令。

detail 返回 v4 固定选择、根授权版本、工具预算 before/after，以及最多 16 项原 `mcpOperations` 审核证据；完整校验身份、参数摘要与服务停止来源。sourceDigest 纳入这些固定数据、经复查的原操作结果和停止事实，并与原 requests、AgentRun、evidence、snapshot/model operation/lease、v3 子证据共同固定。

发布仍要求原 trial SUCCEEDED、所有声明能力覆盖、输入现场与授权保持有效、完整 Worker/根执行成功收尾、无 UNKNOWN、当前正式版本 CAS、选中服务授权和定义仍有效。发布时重读账本并重算 sourceDigest；不能只信 trial 中缓存的 coveredCapabilities 或 detail 的 publishable 标志。

## 7. Web 需要纵向完成的交互

### 7.1 根任务重新授权

在 TaskDetail 的连接有效且后端允许状态下始终提供“确认 MCP 固定动作”入口，包括没有现有 bindings 的样例。弹窗沿用创建任务时的服务工具发现、固定 JSON 参数、版本与超时校验；列出当前动作及旧操作，明确显示根已用/承诺预算，以及提交后任务将暂停、验证和审查需要重做的行为。

用户核对完整新清单与预算后明确提交 `{expectedVersion, mcpBindings, mcpBudget}` 到既有端点。提交在途锁住重复点击；409 保留输入但清除确认，重新读取当前版本后才允许再次确认。断连或响应丢失时读取原任务授权及历史来核对结果，不能自动提交第二次，更不能借保存授权直接调用工具或恢复根计划。

DRAFT 能重新授权但仍无已准备样例资格；COMPLETED 显示不可修改原因，不新增后门。未知 MCP、未收尾 Worker/根执行的后端阻塞原因保留并展示。

### 7.2 v4 候选试运行

样例选择后显式读取选项；申请 mcp 时列出可用与已登记不可选动作。展示确切服务/工具、完整固定参数、版本、超时、当前预算与选择数量；不预选全部动作。更换样例、能力、范围、动作或任何授权/服务版本变化都撤销 preview 与确认。

最终确认文案明确“本次会通过根已确认动作实际调用外部服务，工具消耗计入原根累计预算；独立副本只约束本地文件”。本地 write 能力的“仅独立副本内”标签不能覆盖外部 MCP 行为的说明。

试运行历史展示全部选择、每个原操作状态与业务失败/UNKNOWN/停止事实、预算增量以及完整来源。区分原历史回执与本 trial 成功覆盖。分页、刷新、关闭重开、核心切换或页面恢复只重读原记录，不重放动作；缺少 v4 必须字段或来源不符时清除旧确认与可发布状态。

### 7.3 类型与兼容解析

在现有 `agent-definition-candidates.ts` 扩展具体 v4 字段类型及校验，不用任意 Map 掩盖缺失来源。candidate/preview/trial 协议必须精确匹配；继承 v3 的子任务与根权限规则，同时独立检查 mcpActionKeys 与绑定集合完全相等、actionKey/alias 唯一、参数摘要/版本/预算为合法数值、覆盖全选集合。所有旧夹具保持原协议和原字段集合；不能通过接受缺省 v4 来源使旧数据看似支持 MCP。

## 8. 待执行验证矩阵

以下全部为实施后应执行的验收设计，**本研究没有运行这些测试**。优先增加职责清楚的 `AgentDefinitionMcpTrialsTest`，避免继续扩大已有职责试运行测试类的启动成本；复用其真实 Git/SQLite/HTTP 模型/独立 Worker 夹具，不并发运行 Maven clean/package。

| 编号 | 场景 | 必须证明的结果 |
| --- | --- | --- |
| V4-01 | 普通 API 根样例运行至 AWAITING_ACCEPTANCE，初始无 MCP，再明确添加新 echo 动作 | 授权 version+1、有历史、根为 PAUSED、verify/review NOT_RUN；没有模型/echo 调用；累计消耗保留。 |
| V4-02 | 上述 PAUSED 样例 v4 父 trial 实际 read/write/echo，全选成功 | 本地根现场不变、副本有真实读写；echo tools/call 恰一次；所有原身份一致；trial/execution 成功且根仍 PAUSED，允许明确发布。 |
| V4-03 | 配置/工具/Schema/服务身份/授权版本/预算上限在预览后变化 | 启动或派发前拒绝、确认作废；不得使用旧固定参数和旧版本消耗一次业务调用。 |
| V4-04 | mcpActionKeys 缺失、非数组、重复、错误摘要、未知动作、传 alias 或额外宿主字段 | 400/403 明确拒绝；无 mcpOperation、预算和外部调用。 |
| V4-05 | 无 read/write、窄 scope、候选不声明 mcp、根没有实际绑定、仅 contract 字符串声称 mcp | 无有效 MCP 权限或明确拒绝；readOnlyHint=true 也不能绕过。 |
| V4-06 | v1 缺省/v1、v2、v3 历史候选/预览/成功试运行/发布 | 原摘要与合法资格保持，旧协议 mcp 仍不支持；未知协议与跨协议回执拒绝。 |
| V4-07 | 原模型 alias 与选项不符、伪造 toolCallId、非空参数、空对象摘要不符、脱敏前后文本不同 | 在调用服务前拒绝；使用原 toolCallSources 的精确摘要，不依赖脱敏正文。 |
| V4-08 | 修改 taskExecution/dispatch/writeLease/trial/candidate/run/request/Worker/epoch 或服务/参数来源 | 任一关键字段不符不得派发或覆盖；已成功记录被篡改时发布重算摘要失败。 |
| V4-09 | 同 trial 同 alias 连续调用；两个 trial/普通根阶段争用同一动作 | 根操作至多一次业务派发和预算登记；自身原回执可读；其他 trial 不获新覆盖且不改写原请求源。 |
| V4-10 | 历史 ACK、业务失败 ACK、RECONCILED、NOT_SENT、UNKNOWN 后人工核对 | 保留历史；全部不能成为新 trial 的 MCP 成功覆盖；换 trial/authVersion/timeout/config 不得重发。 |
| V4-11 | 两个选定动作只调用一个、一个业务失败、一个坏结果 | 全部选择仍冻结，mcp 未覆盖、publishable=false；每项原结果与累计消耗正确。 |
| V4-12 | 多项全成功；重复回执及未选额外操作混入 | 每个选中动作恰一项合格原证据；重复或越界来源不提升覆盖；额外执行不得被隐藏。 |
| V4-13 | 服务结果 content 缺失/不是 List；isError 为字符串/true/false/缺省 | 格式错误已派发应保留未知处理；true 是业务失败；false/缺省且其他条件齐全才可能成功。 |
| V4-14 | 收到 ACK 后实际 close/STDIO 停止尚未确认或失败 | stopState 非 CONFIRMED 时不计覆盖、不释放门禁；之后只能沿原操作更新真实停止事实。 |
| V4-15 | 等待根/服务/资源期间取消；已发后取消/超时/核心崩溃 | 未发无业务效果；已发未知不重放。恢复读取原操作、原 PID/出生时间，不把传输取消当远端回滚。 |
| V4-16 | root MCP/开发模型额度不足；并发登记；失败/UNKNOWN 后重新读取 | 不借验证预留、不重置预算；次数与 timeout 承诺按原子意图累计，重复读取不重复扣减。 |
| V4-17 | v4 同时申请 delegate+mcp，直接子任务尝试调用 mcp 或继续 delegate | 只父运行开放选中固定动作；子权限和宿主回调均拒绝，v3 等待/采纳证据仍有效。 |
| V4-18 | root/候选基准/本地现场或节点在成功后变化；后续失败执行；服务停用 | 原 sourceDigest/当前性复核阻止发布，旧成功不能覆盖新失败或新现场。 |
| V4-19 | Web 1440px/430px 从无 binding 根任务完成重新授权和选项预览 | 完整参数与副作用说明可读，无横向溢出；键盘/焦点可用；提交需明确确认，既有已用额度可见。 |
| V4-20 | Web 409、读取失败、断连、核心切换、迟到选项、页面恢复、关闭重开、回执丢失 | 原输入有界保留、确认失效、只读恢复；无自动保存授权/启动 trial/重放 alias。 |
| V4-21 | Web 损坏 v4 数组、身份、预算、停止状态、操作集合或协议 | 显示读取错误，清除旧可发布与确认；不把空列表解释为完整覆盖。 |
| V4-22 | 准确同 JAR 的本机真实 echo 集成与生产 Web 浏览器贯通 | 真实 Git、SQLite、独立 Worker、HTTP 模型、echo HTTP/STDIO；记录服务调用计数、执行/进程身份和原账本；生产冻结产物与源码哈希可核。 |
| V4-23 | 准确提交 Ubuntu/macOS/Windows CI 与真实 STDIO 恢复收尾 | 逐平台记录通过/失败/限制，不用 Windows 或 HTTP fixture 替代另两平台及原生进程验收。 |
| V4-24 | 外部等待/保留传输/STDIO 进程门禁带 v4 来源；旧无 trial 来源与坏的部分来源 | 新字段不会导致真实诊断整页被严格解析器拒绝；新旧合法来源可读，类型错误、半组或相互矛盾身份仍拒绝；invocationKind 保持 FIXED_TASK。 |

参数损坏类断言应覆盖授权前、等待锁之后、真正派发前和发布重读各阶段的关键竞态，重点检查业务调用计数为零或至多一次。无需为每个 JSON 字段机械复制相同测试，但 trial/candidate、Worker、原请求空参数与远端固定参数两类摘要必须分别有反例。

## 9. 实施顺序与退出条件

1. 固定 v4 数据和兼容分支，补 root mcp 派生、动作选择/preview/start/当前性规则与预算摘要。
2. 实现具体 trial MCP 来源派生和派发入口，保留根动作身份、原子登记及原资源/未知处理；补等待和 STDIO 来源。
3. 补 MCP audit、coverage/detail/sourceDigest/发布复查，完成正向与越权/去重/不确定结果的核心回归。
4. 纵向补 TaskDetail 重新授权、v4 动作选择、明确确认、结果与严格解析，再执行生产 UI 和实际浏览器贯通。
5. 保存原始失败、最终结果、准确源码/产物/依赖/平台证据，独立审查后提交并推送，再核对准确提交三平台 CI。

本子项退出需要 v4 正向链路和边界验证、v1–v3 兼容、Web 可操作入口与完整收尾都通过。即使这些通过，也只代表 T32 固定 MCP 试运行子项完成；外部业务质量、其他 T32 未覆盖项、T25/T26 和完整里程碑退出继续按计划分别验收。
