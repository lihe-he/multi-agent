# Workflow 协议（alpha.25 起）

本文说明版本化流程定义、候选发布、节点运行、阶段输入桥和导出边界。alpha.25 引入 API 流程的只读输入投影。alpha.76 起，API 根任务可以按实现节点选择 Codex 或 Claude Code，交接命名产物与授权文件。DSL 和 Worker 协议版本均为 `1`。[开源依据与验证边界](research/native-workflow-stage-handoffs-2026-12-13.md)

alpha.33 补充节点单次调用上限和 API 上下文压缩规则；不改变既有 DSL 版本、固定输入投影或历史节点尝试。

## alpha.61 节点逻辑资源预约

DSL v1 节点可选 `resources`，引用用户明确登记的稳定 UUID，每项占一份本核心逻辑容量。最多 16 个不同编号，非空声明与 `delegate` 或 `mcp` 能力组合拒绝。任务固定登记版本、允许项目与容量，readiness 只核对这些绑定，不占用资源。缺省和空清单不改变旧流程的规范字段和摘要。

原节点首次 Worker 动作前先持久登记等待，整组授予并保存原 RM 租约后才派发。预约持续到节点、Session、Worker 与节点终态完整收尾；未知结果保留容量，核心重启恢复原身份而不重放。未知预约仅沿原任务显式停止和效果核对路径释放。逻辑预约不取得外部锁或访问权限，范围、接口及恢复门禁见[节点资源约定](stage-resource-contract.md)。

## alpha.57 状态迁移与证据自检

`REFLECT` 加入 DSL v1 的只读节点类型，与其他只读节点一样不能申请 write、verify 或 mcp。它可作为显式流程节点使用；成功响应仍需原模型请求、Worker 回执、固定输入和范围核验，不代替根验证与独立审查。

协调器在本次运行内维护 `PENDING → READY → QUEUED → RUNNING → REFLECTING → 终态` 的合法迁移。只有全部依赖成功才能 READY，终态不回到队列；恢复保留已成功节点，持久在途或 UNKNOWN 不作为新节点派发。主循环使用条件唤醒与 50ms 有界观察，停止信号、超时和外部容量仍需要复核。它没有替代持久节点账本和原 Worker 身份。

完成或失败收尾后，流程记录的 `stateMachine` 保存本次状态摘要及有界迁移轨迹，`traceScope` 为 `CURRENT_COORDINATOR_EXECUTION`。尚未排空的节点保持 UNKNOWN；存储失效时不宣称保存成功。摘要不是每步迁移的事务日志，不能拿来绕过 `WorkflowLedger` 的恢复检查。

节点明确返回 `[NEEDS_EVIDENCE]`，或者 CRITIQUE/SYNTHESIS/REFLECT 的显式输入包含相同提案回显时，允许最多一次补充只读核查。核查只保留原权限中的 read/search，移除团队工具、委派、采纳、命令和外部 MCP；前后现场指纹必须一致。所有实际模型请求继续计入同一 AgentRun、节点 `maxCalls` 与原根开发预算，验证预留不可占用。

补充核查通过原 Worker 私有 `OUTPUT_CHECK` 回调在同一个 API 循环内接续。宿主核对当前成功普通响应、原领取与完整正文摘要后，最多返回一次 followup，同时撤销原阶段输入桥；旧令牌和原输入读取器均不再可用。原消息、成功响应来源、响应轮与请求序号保持连续，第 99 响应轮后的下一普通请求仍先建立上下文检查点。未启用核查的运行不发送该回调；伪造旧正文或非成功普通响应不能用于追加核查。

核查仍保留未决标记时节点为 `WAITING_INPUT`；所需核查因节点调用上限或根开发额度不足无法执行时为 `BUDGET_EXHAUSTED`。这两种情况不能发布通过证据。原始输出、最终输出、触发理由、核查次数与门禁状态分别保留在节点证据 `reflection` 和实际请求记录中，节点用量合计首次执行与核查请求，UNKNOWN、取消及失败沿用原操作边界。

`ancestorAudit` 记录通过原节点校验的提案回执编号及去重文本数量；`distinctProposalOutputCount` 仅说明输出是否相同，`independentSupportStatus` 固定为 `UNVERIFIED`。它不能检测全部语义复述或证明独立来源。原始证据链与 T04 的完整验收继续实施。

### alpha.58 开发预算耗尽时的排空

根开发额度耗尽后停止新增节点派发，已承诺的节点继续按原调用上限、权限和节点时限完成收尾，不因另一个新节点的预算预检失败而取消。预算排空不套用异常停止的 30 秒收尾期限，原节点时限及资源、I/O 和 Worker 回执边界仍然有效。

排空期间用户停止、真实节点失败或 UNKNOWN 继续沿用停止规则；实际非预算失败优先于预算不足，UNKNOWN 不降级。节点成功收尾后，原验证预留仍可用于根验证和独立审查。原 alpha.57 Ubuntu 失败、同字节确定性反例及后续修复证据分别保留，不能将原 CI 记为成功。

## 原调用限定的阶段输入桥

节点的私有 Worker 调用可以在输入准备、原领取和工作区写入归属全部建立后取得短期 `stage_` Bearer。`POST /api/mcp/stage-input/{id}` 只接受固定 MCP 协议的 `initialize`、`ping`、`tools/list` 和 `tools/call`；工具清单只有只读 `stage_input`。每次握手、调用和 GET 方法检查都会重新核验原任务、流程代次、节点尝试、AgentRun、输入准备 ACK、Worker 领取、权限、工作区写入身份、授权版本和输入摘要。返回值仅包含白名单身份、节点描述、声明输入及脱敏仓库规则。

令牌在正常收尾、取消、超时、领取失效、输入或权限投影变化、Worker 失联以及核心重启后均失效。`arguments` 可省略或显式为空对象。非空或非对象参数、额外字段、其他工具名和不适用令牌都会被拒绝。原生会话的标准输入只含固定引导。`tools/call` 返回逐值脱敏的资料后，核心按本次输入摘要核对消费回执。仅握手或列出工具无法通过完成检查。

## 定义与版本

Workflow 使用版本 `1` 的 JSON DSL，仅接受 `dslVersion`、根输入、`maxParallel` 与 `nodes`。输入根来源限定为 `goal`、`contract`、`context` 和 `baseline`；节点数为 1 至 64，并声明类型、职责版本、依赖、输入输出、范围、权限、调用上限、时限、验收和终止条件。流程校验会拒绝未知字段、循环依赖、无祖先提供者的输入、重复逻辑产物和不支持的权限组合。

节点 `maxCalls` 默认为 8，alpha.33 起范围为 1–1000；实际请求仍受节点、固定职责和根任务预算共同限制。新根任务默认总预算为 128，验证与独立审查预留为 6；旧任务与已发布版本的明确额度保持原值。

每个版本固定其规范 DSL 摘要、Agent 职责快照与项目归属。编辑产生新的版本，乐观并发检查防止覆盖；复制产生新身份，回退也作为新版本保存。JSON 导入/导出保留实际定义和摘要。项目只能读取本项目及全局定义。

任务创建时通过流程选择固定版本和摘要。对非根模型路由需在任务操作前明确批准；创建任务时还要保留该项批准。运行前会复核路由、根锁定、流程摘要、定义版本、任务授权和工作目录绑定。

从 alpha.81 起，固定圆桌切换 Workflow 时清除 `roundtableHandoffVersion`，后续派发按所选 `workflowSnapshotDigest` 核对。首次分配 `teamId` 时，核心在同一事务中保存任务、团队和选择事件。已有团队继续使用原编号和消息序列。[团队规则](team-contract.md#工作流团队恢复)

## 路由检查与发送确认

`POST /api/workflows/readiness` 在任务创建前接收 `projectId`、`routeId`、可选的 `locks` 和 `scope`，以及 `selection`。`POST /api/tasks/{id}/workflow-readiness` 使用任务已固定的项目、根路由快照、锁定和修改范围。两种预检的流程选择都要求 `definitionId`、正整数 `version` 和 `digest`，可加 `nodeRouteIds` 指定原生实现节点的路由。结果提供根路由、节点接收路由、声明输入及其中的根输入、额外路由和阻塞原因。路由身份含版本、引擎、供应商、模型和 API 地址。

根与默认节点使用 API。职责路由为空或显式引用根路由时使用根快照，其他固定职责路由按明确版本读取。职责须启用且属于当前项目或全局。只读预检核对本地记录，创建或替换任务流程时复核实际授权。凭据和端点兼容性由执行阶段核对。

`nodes[].nativeRouteSelectable` 表明该节点能否选择原生引擎，可选时 `nativeRouteNote` 说明权限要求。仅职责路由为空的 `IMPLEMENT` 节点可选。任务、职责和节点的权限交集须包含 `read`、`search`、`write`，每层读写范围须覆盖整个项目（`**` 或 `.`）。候选路由必须启用、符合根锁定且引擎为 `CODEX` 或 `CLAUDE`。严格系统沙箱需要 `osSandboxNetwork=ALLOW` 以连接阶段输入服务。原生绑定仅授予上述文件权限。根阶段执行必要验证命令，委派和固定 MCP 动作由获授权的 API 节点执行。

显式选择原生节点时，预检返回 `nodeRouteDigest`，绑定项目、修改范围、流程版本及摘要、根路由及版本、各节点接收者和额外路由版本。提交时携带相同的 `nodeRouteIds` 和预检返回的 `nodeRouteDigest`。交换两个节点的接收者也须重新预检并确认。纯 API 流程省略这两个字段。

下例将 `implement` 节点交给路由 `codex-local`。实际提交时替换流程和节点摘要，`allowedRouteVersions` 须与全部额外接收者一一对应。

```json
{
  "definitionId": "published-workflow",
  "version": 2,
  "digest": "the-selected-version-digest",
  "rootRouteVersion": 3,
  "nodeRouteIds": {
    "implement": "codex-local"
  },
  "nodeRouteDigest": "the-digest-returned-by-readiness",
  "allowedRouteVersions": {
    "codex-local": 5
  }
}
```

任务创建时将该对象作为 `workflow`；已有任务的 `/workflow-selection` 或 `/workflow-restart` 将其作为 `selection`，并继续提交接口原有的任务版本、原快照、运行代次及重新开始依据。根路由版本以实际使用的根快照为准：新任务检查当前路由；已有任务继续使用原来固定的根路由，不能因同一身份后来编辑为新端点便静默改发。额外路由在最终选择时按明确版本核对。编辑、停用或刷新路由后，客户端应重新检查并确认；旧检查结果不授权新版本。探针结束时若配置版本已变，拒绝把旧结果覆盖到新配置。

为兼容旧客户端，没有额外接收者的同根路由选择仍接受原有字段及省略的新字段。旧 `allowedRouteIds` 字段不授予任何额外发送权限；只有身份列表的跨路由选择被拒绝。已经保存的任务快照继续代表其原路由和原批准，不按新字段推测补写历史授权。

## 执行与恢复

流程运行建立新的持久代次和基线副本。仅当声明依赖成功的节点进入 DAG 调度；并行度同时受 DSL 和任务协作上限约束。节点在独立 Worker 现场准备祖先输入，通过实际模型请求和逐轮根预算，保存脱敏证据、版本和原 Worker 回执。

每个 API 节点 AgentRun 独立累计成功 assistant 响应轮；带工具响应包含完整调用组及回执。每次下一普通请求前检查 99 响应轮或消息 1,000,000 字节提前阈值，1,500,000 字节为硬上限；压缩调用计入节点运行调用数、原根预算和可观测用量，但不计响应轮。摘要保留本次节点实际接收的原系统规则、完整初始任务目标和最多 8 个近期完整轮，不借摘要补充节点未声明的根输入。来源身份累计于本 AgentRun 先前成功的普通请求，不跨节点或重试运行合并。摘要失败、取消、UNKNOWN、预算不足或硬上限拒绝后保留原上下文并停止继续请求；传输终态与摘要应用状态分别保存，见[模型请求协议](./model-request-contract.md#api-上下文压缩)。

节点的自动提示交接只投影其 `inputs` 声明：`goal` 提供根目标，`contract` 提供根完成约定，`context` 提供固定项目上下文中的普通记忆条目，`baseline` 提供基线版本；逻辑产物引用保留声明祖先的尝试、AgentRun、证据和成果版本。未声明的根目标、完成约定或项目记忆不会作为隐含字段再次追加到该节点提示。根完成约定仍控制实际工具权限、必要验证和独立审查，不因某节点未声明 `contract` 而取消。

每个节点仍接收固定的节点目标、职责说明、节点验收和终止条件、实际权限，以及适用的固定仓库规则。仓库规则是平台从 `AGENTS.md` 建立的专用 `project-rules` 条目，单独提供来源、版本和内容，不提供宿主绝对 `sourcePath`；即使未声明 `context` 也会提供，声明上下文时不重复该规则。普通 `RULE` 类型项目记忆不是这项强制规则，仍需声明 `context` 才会自动注入。路由确认应同时披露这项共同资料和相应节点声明的可选资料。

声明输入限定平台自动提供的文字资料。`WORKFLOW_INPUTS` 按实际授权合并祖先文件，原生实现节点可以读取整个隔离工作区。允许的团队消息、副 Agent 和声明祖先输出也可能携带此前获得的资料。节点输出保留原来源，转述沿用原证据边界。

独立提案 `PROPOSAL` 不能直接或间接使用另一提案的成果。发布与选用版本时按命名产物追溯来源，派发与复用时再核对文件交接回执中的 `writtenPaths`。文件经只读节点转述为命名产物后仍保留原来源。仅安排执行顺序的依赖，以及合并相同内容时没有实际写入的分支，不会额外贡献文件来源。发现跨提案输入时，运行中的任务转入 `WAITING_INPUT`。审计保留原尝试和证据编号，模型提示只提供统计和直接声明的输入。[LangGraph 节点输入与调度依赖](https://github.com/langchain-ai/langgraph/blob/84ced603d3a201ab0f9379936bb35868e243f3f3/libs/langgraph/langgraph/graph/state.py#L1520)

每次原生尝试按一次 `CLI_SESSION` 计入根开发预算，模型、进程和路由容量持有至会话收尾。CLI 内部调用次数、令牌量和费用记为未知。原生节点输出 `[NEEDS_EVIDENCE]` 时进入 `WAITING_INPUT`，补充资料后继续执行会建立新的尝试。API 节点的只读追加核查规则见上文。

完成和复用原生节点时，核心逐项核对任务、流程代次、节点尝试、AgentRun、请求、原 Worker、租约、操作类型、阶段输入消费、结果版本和证据。职责的启用状态和项目归属在入队、会话执行和读取阶段输入时复核。进程及已观察后代确认退出、管道完整且退出码为零时，缺少结构化终态或消费证明的会话单独保留 `UNKNOWN`，同一 Worker 上的其他会话可继续执行。

写入节点的变更经过版本核对后才整合到根现场。流程只是阶段编排，不能跳过根任务既有的必要验证、独立审查或人工验收。成功节点通过原输入、请求、证据、Worker 租约、现场版本和摘要复核后才能在同一流程恢复时复用；新的尝试沿用根预算并获得新的尝试编号。

暂停或取消会停止后续节点。若原 Worker 调用已返回，根停止已确认，且能持久核对未发出模型请求、零请求消耗和无未知效果，该等待可记录已确认取消后恢复。已经发出的模型请求、外部工具或丢失的执行回执不据异常类型推断结果；保留 `UNKNOWN` 并禁止自动重放或续跑。

在申请 API 容量前或刚取得容量时收到停止信号，Worker 按取消回执收尾并释放尚未绑定的本地进程和模型容量。节点在首次请求前满足上述条件时，原模型操作记录 `CANCELLED`。恢复后复用已完成节点的同版成果，根预算继续累计。普通资源准入被拒时仍提示用户核对，已发请求沿用原回执处理规则。

## 内置模板升级与历史

在职责及发布条件满足时，仍启用且未经编辑、内容与历史模板吻合的三种内置 v1 会发布新的 v2，显式为实现节点补充 `goal` 和 `contract` 输入。原 v1、其职责快照、摘要和已有任务选择保持；新建库同样先保存 v1 再发布 v2，重复初始化不继续产生版本。已停用、已编辑或不符合原模板的定义不自动覆盖。

新节点输入准备操作、尝试和结果证据带有 `promptInputProjectionVersion=1`；输入准备另保存 `projectRuleSources`。这些事实随原回执和证据参与既有完成证明。旧记录没有该字段时保留原状，不能据当前代码为其补造投影已经生效的证明；经既有完整性门禁复用的旧成功节点，仍代表当时真实请求产生的结果，输出可能包含旧实现曾主动提供的资料。选择旧 DSL 不会恢复旧的隐含提示拼接；需要根目标或完成约定的节点应编辑发布明确输入的新版本，已有任务升级仍需用户另行选择和授权。

## 候选生成与导出

用户可以基于现有任务输入请求只读候选。每次生成固定原请求编号、定义版本、输入摘要、调用限制和实际任务来源。模型只能调查并返回 JSON 流程草案，平台按同一 DSL、项目、权限及职责版本校验；解析或校验失败仍保留原模型证据。

候选不会自动成为任务流程或已发布版本。用户可以查看原证据和摘要、修改名称及 DSL、重新校验，再按原来源摘要发布。发布采用版本冲突检查；相同原请求和发布参数的重试不会生成第二个版本。使用候选需要另行对发布版本做任务选择与授权确认。

任务 ZIP 含 `workflow-runs.json`、`workflow-node-attempts.json`、`workflow-resource-leases.json`、`workflow-proposals.json` 与 `workflow-generations.json`。归档保留流程运行、节点尝试、资源预约、生成请求和候选之间的来源引用；任务导出不是数据库或完整配置备份。

## API

- `GET/POST /api/workflows`：列表与新版本发布。
- `POST /api/workflows/validate`、`/api/workflows/import`：校验、导入。
- `POST /api/workflows/readiness`：创建任务前检查固定流程版本的路由、声明输入和阻塞原因。
- `GET /api/workflows/{id}/versions[/{version}]`、`/{version}/export`、`/rollback`：历史、单版本和版本回退。
- `POST /api/tasks/{id}/workflow-readiness`：按原任务固定根路由和锁定进行同类只读检查。
- `POST /api/tasks/{id}/workflow-selection`、`/workflow-restart`：固定新选择或明确建立新代次。
- `GET /api/tasks/{id}/workflow-runs`、`/workflow-runs/{runId}/attempts`：有界分页读取运行与节点记录。
- `POST/GET /api/tasks/{id}/workflow-generations`、`GET /workflow-proposals`：提交只读生成和读取来源历史。
- `GET /api/tasks/{id}/workflow-proposals/{proposalId}`、`POST /workflow-proposals/{proposalId}/publish`：查看候选并按摘要明确发布。

上述路由均遵循 API 原有认证、任务项目归属、原请求来源及并发控制。该 API/Worker 协议在 alpha.25 不改变版本号 `1`。

## 未完成验收

alpha.76 已在 Windows 通过本地确定性服务使用官方 Codex 和 Claude Code 完成混合流程。真实供应商、最终有效 MCP 配置与用户环境、跨系统严格沙箱、远程 Worker、跨核心持久租约与资源等待环、长期负载、数据库备份恢复、全平台发行和 F01–F21 整体退出仍待验收。[alpha.76 验收记录](qa/alpha76-native-workflow-stage-input-win32.json)

2026-11-20 的路由检查、版本确认及提示输入调整已由本机 Windows 清洁核心 **633 项（623 通过、10 项条件跳过）**、`WorkflowExecutionTest` 8/8、生产 UI **272/272** 和最终 alpha.24 Jar 本机协议 **33/33** 覆盖；本机 JAR/class 逐字节核对通过。命令、逐套件报告、跳过项与源码、build、UI、Jar 摘要见[alpha.24 本机验收回执](./qa/alpha24-workflow-route-inputs-win32.json)。准确实现提交 `26b8ded` 的三端 CI 首次运行成功，每端核心 633 项零失败/错误、Workflow 执行 8/8、生产 UI 272/272、实际 Jar 协议 33/33，平台跳过、发行步骤及 artifact 元数据限定见[CI 终态回执](./qa/alpha24-ci-final-26b8ded.json)。真实 CLI/外部服务及完整 M2 尚未验收；固定开源来源和实施边界见[研究记录](./research/workflow-route-inputs-2026-11-20.md)。

alpha.25 的桥接增量经本机 Windows 清洁核心 **673 项（663 通过、10 项条件跳过）**、实际 alpha.25 Jar 协议 **34/34** 和 Edge 生产 UI **272/272** 验收；实际 Jar SHA-256 与清洁构建回执相同。新增 controller、注册表、输入投影和实际 Workflow Worker HTTP 生命周期测试合计 **39/39**。完整本机结果与保存的两轮首次协议夹具失败见[alpha.25 验收回执](./qa/alpha25-stage-input-win32.json)。这不是准确提交的 CI、真实原生 CLI 或跨平台发行证明。
