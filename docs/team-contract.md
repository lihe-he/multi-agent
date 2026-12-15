# 动态副 Agent 与团队协议

适用版本：0.2.0-alpha.8 起，alpha.33 放宽单次调用上限并加入 API 运行内上下文压缩。AgentDefinition 是可编辑、可版本化的职责与能力需求；Subtask 是调度器根据实际模型回执创建的副任务；AgentRun 是执行身份；Team 保存同一根任务的成员与通信。副任务使用独立 Git 基线和工作副本，模型与 MCP 调用均计入原根任务，不创建独立预算。

本版本用于本机 API 运行器。原生 CLI 无法确认逐请求挂起和容量释放，创建动态委派计划会返回 400；原有固定阶段任务仍可使用其既有运行路径。API 版本仍为 1；首次引入时数据库 schema 为 3，当前为 13，alpha.33 不新增迁移。

alpha.60 将实际模型及工具租约、`wait_agent` 与 `dependsOn` 的真实等待区间绑定原 AgentRun，通过只读快照区分持有和等待。容量感知检测拒绝最新尚未派发的闭环动作，保留其他原租约；Worker 准入 4xx、5xx 与取消分别按未派发或 UNKNOWN 边界收尾。协议、界面入口与未覆盖的外部保护及远端 UNKNOWN 占用见[资源诊断约定](resource-diagnostics-contract.md)。

## 创建前固定定义与路由

`GET /api/agent-definitions?projectId=` 返回全局或该项目可选的正式定义。alpha.59 起，新建、编辑、重新启用和恢复历史都先建立不可变候选；正式版本只在真实试运行成功、来源完整且用户明确发布后产生。创建 EDIT 候选的请求如下：

```json
{
  "requestId": "22980322-f59e-4906-b8d0-2f0950aef61e",
  "definitionId": "agent-developer",
  "expectedBaseVersion": 1,
  "source": "EDIT",
  "definition": {
    "name": "实现副 Agent",
    "role": "developer",
    "instructions": "在独立现场完成实现，保留原始证据，由父 Agent 核对采纳。",
    "capabilities": ["read", "search", "write"],
    "scope": ["src/"],
    "projectId": "",
    "routeId": "",
    "maxCalls": 8,
    "enabled": true
  }
}
```

请求提交到 `POST /api/agent-definition-candidates`，需要稳定的小写 UUID requestId 和明确的目标 definitionId。新目标的 expectedBaseVersion 为 0，修改已有目标则为当前整数版本；同号同内容返回原候选，改变内容返回 409。候选不进入普通任务的可选职责，不提前占用正式下一版本。旧任务和已发布 Workflow 保留原固定快照。停用定义或运行路由会停止相关执行新增调用；在途 HTTP 被停止等待时保留 UNKNOWN，不推测远端停止。

`POST /api/agent-definitions` 只保留当前 enabled 从 true 变为 false、其他内容与绑定不变的即时撤权例外，须携带 id 和 expectedVersion。新建、编辑及重新启用返回 409；该例外不能夹带正文、权限或绑定修改，历史损坏仍不妨碍纯停用。

能力仅接受 read、search、write、verify、delegate、mcp。maxCalls 默认为 8，alpha.33 起接受 1–1000 的整数。范围是 1–100 项项目内相对路径或 glob，反斜线规范为正斜线，拒绝绝对路径、盘符、`..` 和无效 glob。空 routeId 继承根路由，空 projectId 表示全局可选。字段不是命令或系统权限授权。

### alpha.57 Markdown 职责交换

资源页的“动态副 Agent 定义”支持导出 `.md`，以及本地文件或粘贴内容的校验预览、确认导入。模板格式为 `---` 包围的 YAML frontmatter 和非空 Markdown 职责正文。frontmatter 只接受 `schemaVersion`（当前为 1）、可选 `id`、`name`、`role`、`capabilities`、可选 `scope`、`maxCalls`、`enabled`。能力和范围必须为字符串清单；数值、布尔及文字分别检查实际类型。模板总量最多 64 KiB UTF-8，职责正文仍受 24000 字符限制。

YAML 使用现有 SnakeYAML 安全构造器，拒绝重复键、集合别名、自定义对象和超限嵌套；标量别名解析后仍须通过字段实际类型校验。未知或宿主字段（例如 routeId、projectId、credentials）与支持模式内的疑似秘密会返回 400，不静默丢弃。

| 路由 | 行为 |
| --- | --- |
| `GET /api/agent-definitions/{id}/markdown` | 返回 fileName、markdown、原定义 version 与已省略的宿主绑定字段清单 |
| `POST /api/agent-definitions/markdown/preview` | 接受 markdown、可选 id/projectId；只解析校验，返回 parsed 和当前 existing 版本，不写定义 |
| `POST /api/agent-definitions/markdown/import` | alpha.59 起返回 409，指引调用方建立 MARKDOWN 候选并试运行 |

导出不携带宿主项目、路由或凭据。alpha.59 的 MARKDOWN 候选接受 requestId、definitionId、expectedBaseVersion、source=MARKDOWN、markdown、projectId、routeId。目标编号须与模板中已有 id 相同；无编号模板在同一待确认内容下使用稳定目标编号。宿主绑定由当前用户另行选择，模板不能携带。

进行中任务继续使用固定职责快照，候选与发布不会改写它们的任务授权、根预算或路由硬锁。疑似秘密模式与宿主已知凭据脱敏均有覆盖边界，不能视为识别所有秘密的证明。

`npm run test:agent-markdown` 在独立数据目录启动当前 JAR，使用真实 Worker、SQLite、Git 副本和确定性本地 HTTP 模型，检查预览、候选、实际 read/search/write、明确发布、并发幂等、历史与重启。结果保存在 `.runtime/agent-markdown-http-*/receipt.json`。该验证已接入三平台 CI；本机成功不代替外部供应商、业务质量或三端实际发行验收。

### alpha.58 职责版本浏览与回退

职责卡片的“版本与回退”读取实际保存的当前定义与修订。每页默认 15 项、最多 30 项，版本号倒序，`before` 为不包含自身的较早版本游标。末页 `hasMore=false`、`next=0`；缺失版本返回 404，不从任务快照补造。界面将历史保存时间标为“归档于”，不把它当作原版本发布时间。

| 路由 | 行为 |
| --- | --- |
| `GET /api/agent-definitions/{id}/versions?before=0&limit=15` | 返回当前 definition、有界 versions 摘要、hasMore 和 next |
| `GET /api/agent-definitions/{id}/versions/{version}` | 返回指定版本的完整真实职责记录 |
| `POST /api/agent-definitions/{id}/rollback` | alpha.59 起返回 409，指引调用方建立 ROLLBACK 候选并试运行 |

回退只恢复历史的 name、role、instructions、capabilities、scope、maxCalls；当前 id、projectId、routeId、enabled 以及已有 createdAt/builtin 保持。已停用定义不会因回退而启用，历史模型路由不会替换当前绑定。新版本单调增加，宿主记录 `source=ROLLBACK`、`sourceVersion`；普通编辑和 Markdown 导入由宿主标为 `EDIT`，客户端不能伪造来源。达到整数版本上限时停止保存。

当前记录与历史在同一存储观察边界核验包装层、内部编号、版本及类型。目标定义的重复、归属冲突或损坏历史返回 409，其他定义的损坏修订不扩散到健康定义。当前定义仅由启用改为停用且职责内容、绑定及宿主元数据不变时，仍可按原 CAS 保存撤权；该例外不修复历史，也不能夹带权限、范围或正文变更。

alpha.59 的 ROLLBACK 候选只接受共同身份字段及 sourceVersion，宿主从真实历史恢复六项职责内容并保留当前绑定和启停状态。界面先展示恢复内容与当前绑定，再进入统一试运行流程；切换历史、发现当前新版本、409 或回执未确认都会废止原确认。失败后先重读当前事实，不自动重发回退。

### alpha.59 候选试运行与明确发布

普通编辑、Markdown 与历史恢复共用候选对话框。样例必须已经确认完成约定、存在归属有效的准备现场，并且原根执行、操作和 Worker 全部收尾；DRAFT、活动执行、未知效果和含任务检索选材的样例不进入首版范围。样例可以处于已收尾的暂停、等待输入、失败、等待验收或完成状态。用户先核对候选内容、样例输入、接收路由、权限、范围及调用上限，确认后才执行。

| 路由 | 行为 |
| --- | --- |
| `POST /api/agent-definition-candidates` | 建立 EDIT、MARKDOWN 或 ROLLBACK 不可变候选 |
| `GET /api/agent-definition-candidates?before=0&limit=15&definitionId=` | 正式定义编号可选筛选，默认 15、最多 30 项，倒序游标分页 |
| `GET /api/agent-definition-candidates/{id}` | 读取并核对原候选摘要 |
| `GET /api/agent-definition-candidates/{id}/samples` | 最多返回 30 个当前可用的已确认、已收尾样例 |
| `GET /api/agent-definition-candidates/{id}/trials` | 最多返回 30 个该候选的试运行记录 |
| `GET /api/tasks/{id}/agent-definition-trials/mcp-actions?candidateId=` | v4 候选读取样例根任务已确认的固定动作、可选状态、已有原操作与累计预算 |
| `POST /api/tasks/{id}/agent-definition-trials/preview` | v1–v3 接受 candidateId、permissions、scope、maxCalls。v4 另须提供 mcpActionKeys。返回固定 inputs（原目标、完成约定、规则上下文、版本及现场）、授权、路由和摘要 |
| `POST /api/tasks/{id}/agent-definition-trials` | 在预览参数上增加 requestId、expectedPreviewDigest、confirmed=true，建立原根新尝试 |
| `GET /api/tasks/{id}/agent-definition-trials?requestId=` | 根据稳定请求编号重读原启动事实，避免响应丢失后重放 |
| `GET /api/agent-definition-trials/{id}` | 返回原请求、证据、覆盖、cancelable、publishable 和拒绝发布原因，v4 另含固定 MCP 选择、原操作及预算 |
| `POST /api/agent-definition-trials/{id}/cancel` | 空对象请求；只停止该试运行所属的原根尝试 |
| `POST /api/agent-definition-candidates/{id}/publish` | 只接受 requestId、trialId、expectedCandidateDigest、expectedBaseVersion、expectedSourceDigest |

试运行使用独立 Git 副本和明确的候选身份，不冒用未发布的正式职责版本。共享团队消息与收件箱始终关闭，v1–v3 的外部 MCP 保持关闭。实际能力、读取与写入范围按原根授权、候选和本次请求逐层求交。协议按候选创建时的版本固定，不在读取历史时升级。

| 候选协议 | 支持的试运行能力 | 额外约束 |
| --- | --- | --- |
| v1（alpha.59） | read、search、write | 缺少协议字段的历史候选继续使用原摘要、预览及覆盖语义 |
| v2（alpha.65） | v1 加 verify | 命令来自原完成约定白名单，同时申请 write 并具备完整读写范围；原成功工具参数摘要、退出码 0 和完整输出回执一致 |
| v3（alpha.67） | v2 加 delegate | 样例已有协作授权与可用固定 API 副定义，仅开放单层直接委派、等待及按权限采纳；mcp 仍未覆盖 |
| v4（alpha.71） | v3 加固定 mcp | 仅父试运行使用本次明确选择的根固定动作，须有 read、write、mcp 与完整读写范围，全部选定动作成功并确认停止才覆盖 mcp |

alpha.71 新建候选固定为 v4。历史 v1–v3 继续使用原字段、摘要和覆盖语义，需要 MCP 能力时另建 v4 候选。

工具出现在模型清单或模型自报成功不能证明覆盖。读取、检索、直接写入和命令核对原 Worker 工具账本；委派和子任务写入另须满足下述父子来源、等待与采纳约束。候选声明中仍有未覆盖能力时不能发布。

v3 预览的 `rootAuthorizedCapabilities` 保留原完成约定中的非 delegate 能力，仅根据已有 `collaboration.enabled` 与团队归属决定能否增加 delegate，不改写 `inputs.contract.permissions`。预览及创建副任务前检查固定定义和路由仍启用、版本一致、符合根硬锁定及原根累计配额；没有协作授权返回 403，固定定义过期或配额用尽返回 409。父试运行只获得本次申请交集，子任务再次按父能力、固定副定义和委派参数求交，并移除 delegate 与 mcp。

`delegate_agent`、`wait_agent`、`adopt_agent_changes` 的原工具编号、工具名和参数摘要必须属于父运行成功模型请求；wait/adopt 只接受规范的 `subtaskId`。子任务使用独立工作副本，原根现场保持原输入；父任务只有另行获得 write 授权才可采纳子成果，采纳仅写入父试运行副本。单层委派覆盖要求至少一个成功直接副任务，以及父成功请求明确等待该副任务的持久回执；引擎自动收束未等待的子任务不算覆盖。write 可来自父实际写入，或有原成功子写入账本的已确认采纳。发布核验全部直接子任务、请求、操作和 Worker 租约已收尾，UNKNOWN 或来源不一致继续阻止发布。

v3 详情增加 `subtasks`，包含子执行、原请求、原证据、等待和采纳事实，不增加 `teamOperations` 字段。子证据沿用既有证据结构，可能不含 `taskId`，其 AgentRun、根尝试、派发、试运行与候选摘要仍须一致。授权摘要排除持续增长的 `collaboration.spawned`；`collaborationSpawnedBefore/After` 单独保存本次累计变化，并与实际创建数量一致。后续合法委派不会仅因累计计数增长废止旧成功试运行；输入、授权、定义版本、停止决定和来源变化仍会使发布失效。

v4 继承上述单层委派约束。父运行的 `rootAuthorizedCapabilities` 在根完成约定有 write 且 `mcpAuthorization.bindings` 非空时增加 mcp，再与候选、本次申请及范围求交。直接子任务继续移除 delegate 与 mcp。独立副本隔离本地文件，外部固定动作按用户确认的参数实际调用服务。

任务详情的“重新授权 MCP 动作”向 `POST /api/tasks/{id}/mcp-authorization` 提交 expectedVersion、完整 mcpBindings 和 mcpBudget。允许 DRAFT、PAUSED、WAITING_INPUT、FAILED、AWAITING_ACCEPTANCE，须等待原执行完整停止并核对未决 MCP。成功后授权版本增加，旧授权存入历史，已用模型额度和 MCP 累计消耗继续保留。非 DRAFT 任务转为 PAUSED，验证与审查置为 NOT_RUN。保存授权后，用户在候选对话框另行预览并确认试运行。

动作读取端点返回 protocolVersion、taskId、candidateId、candidateDigest、mcpAuthorizationVersion、mcpBudgetLimits、mcpBudgetBefore 和 actions。每项 action 带完整固定绑定、selectable、disabledReason，以及已有原操作的 id、state、dispatchState、stopState。读取和预览只核对当前事实。服务定义或配置过期时，先重新探测服务，再由用户确认完整根授权。

v4 预览与启动均必填 `mcpActionKeys` 数组。申请 mcp 时选 1–16 项规范的 64 位小写十六进制动作摘要，拒绝重复并按动作摘要排序。未申请 mcp 时传空数组。选定动作须属于根任务当前完整授权，服务身份、配置版本、工具定义、项目范围和固定参数均须有效。缺少必需 read 或动作键格式错误返回 400。超出候选或根授权、缺少 write 或完整读写范围的 MCP 申请返回 403。根 MCP 剩余额度须覆盖全部选定动作，否则返回 409。

| v4 字段 | 固定内容与校验 |
| --- | --- |
| mcpActionKeys、mcpBindings | 本次排序后的动作集合及完整固定快照，含服务、工具、参数、Schema、身份、配置版本、定义版本、alias 和 timeoutMs |
| mcpAuthorizationVersion | 预览时的根固定动作授权版本，启动及执行时重新核对 |
| mcpBudgetLimits | 根工具预算 maxCalls、maxDurationMs，与模型请求上限 maxCalls 分别计数 |
| mcpBudgetBefore | 预览冻结的 usedCalls、committedDurationMs，启动重算预览并核对 expectedPreviewDigest |
| mcpBudgetAfter | 试运行最终收尾时保存的累计消耗，失败与 UNKNOWN 同样保留已登记消耗 |
| mcpOperations | 详情中的本次原操作，包含固定动作、原结果、父运行、模型请求、工具调用、候选、根执行及 Worker 来源 |

每项固定参数最多 16 KiB，单次超时为 1000–60000 毫秒。模型通过选中 alias 以空对象 `{}` 发起请求，宿主使用绑定的 fixedArguments 调用服务。派发核对该父运行 SUCCEEDED 的 MODEL_RESPONSE、唯一 toolCallId、精确 alias 和原空参数摘要，并在获得任务及服务锁后重查原执行、Worker 租约、写入归属、授权和取消状态。进程账本与外部等待沿用同一试运行和候选来源。

原动作身份为规范 `hash({taskId, actionKey})`，actionKey 来自 serverId、name、固定参数的规范摘要。只要该根任务已有该动作的原记录，该动作就无法用于新试运行。更换试运行、候选、请求编号、授权版本或超时仍沿用原动作身份。同一原试运行、父运行与 Worker 来源内重复引用已确认结果时返回原回执。意图登记与根 MCP 调用数、完整超时承诺在同一事务保存，失败和取消保留已登记消耗。

MCP 覆盖要求全部选定动作的 state、dispatchState 为 ACKNOWLEDGED，stopState 为 CONFIRMED，结果有效且 isError 非 true，并保留 completedAt、localStoppedAt。STDIO 还须有同源进程会话、原 PID 与出生时间、实际进程观察及确认停止记录。UNKNOWN、业务失败、未停止或来源不一致继续阻止发布。v4 的固定选择、完整绑定、预算前后值、原操作和 STDIO 停止证据进入 sourceDigest，发布时重新核对。选取固定 MCP 动作的试运行结束后，根开发预算或根 MCP 累计消耗变化会使其失去发布资格。纯文件和委派试运行继续允许原输入、授权与证据有效时的后续合法委派。

每次普通或压缩请求继续从原根累计开发预算承诺，失败不退款，不使用验证预留。试运行不自动新建样例、翻转原 confirmed 或重置预算。原计划、完成约定、团队及 Workflow 快照、验证和审查结论保持；试运行成功不替样例补造任务验收。取消、暂停、授权撤回、在途 UNKNOWN 与失败根收尾阻止发布；试运行已标记成功但根仍在收尾时，cancelable 仍可为 true。

发布重新核对候选、当前正式基准、原样例输入与授权、路由和节点/仓库绑定、实际成果现场、原操作、完整请求及 Worker 停止回执。正式职责 CAS、真实历史归档、候选 PUBLISHED 与原发布回执在一个 SQL 事务提交。相同发布请求返回原版本回执；即使正式职责后来已更新，也不借最新版本替代。修改任何发布参数返回冲突。候选内容、基准或输入发生变化时另建候选或明确重新试运行。

界面将试运行与发布分开确认；连接变化、参数变化、冲突及未确认回执清除原确认，先沿原请求编号读回事实。刷新页面可从候选列表恢复；自动读取不会发起新执行或发布。交付 ZIP 附带 `agent-definition-candidates.json` 和 `agent-definition-trials.json`，与原 Agent、请求、派发和 Worker 来源一同保存。首版实现范围及未覆盖能力见[设计与验证记录](research/agent-definition-trial-design-2026-12-04.md)，完整 T32 继续验收。

`POST /api/tasks` 增加可选 collaboration 对象：

```json
{
  "enabled": true,
  "definitionIds": ["agent-developer", "agent-reviewer"],
  "definitionVersions": {"agent-developer": 1, "agent-reviewer": 1},
  "allowedRouteIds": [],
  "maxActive": 6,
  "maxDepth": 3,
  "maxTotal": 24
}
```

界面提交所展示的全部所选版本，版本变化返回 409，刷新后重新核对。API 省略 definitionIds 时使用当时可用的内置/自定义定义；显式空清单会被拒绝。定义使用额外模型路由时，必须在 allowedRouteIds 中确认该路由，其引擎、模型、供应商和路由仍须满足根硬锁。任务保存完整定义、版本和 routeSnapshot；摘要状态省略完整定义，详情及执行前计划保留它们。

| 限制 | 默认值 | 范围与计数 |
| --- | --- | --- |
| maxActive | 6 | 2–6，含当前父执行者及所有活动/排队/等待后代 |
| maxDepth | 3 | 1–4，根阶段深度 0，直接副任务深度 1 |
| maxTotal | 24 | 1–64，根累计创建数；完成、取消或重建不会归零 |
| 定义 maxCalls | 8 | 1–1000，一次副运行的调用上限，仍受原根预算约束 |

委派创建本身不消耗模型调用额度，但新副任务必须有可用根开发额度。后代不能使用验证与独立审查预留。全部模型请求的持久身份、AgentRun 调用计数和根额度在同一事务承诺。

alpha.33 新任务根预算默认 128，验证与独立审查预留默认 6；已有任务预算与固定定义快照不改写。副运行的上下文压缩调用同样消耗该副运行 `maxCalls`、根开发额度与可观测用量，不增加其成功 assistant 响应轮数，也不增加 `maxTotal`。每个 API AgentRun 独立检查 99 响应轮或消息 1,000,000 字节提前阈值，硬上限为 1,500,000 字节；检查包含下一普通请求前已纳入的收件箱资料，并保持工具调用组完整。压缩保留系统规则、初始目标和最多 8 个近期完整轮；来源只累计该副运行此前成功的普通请求。摘要失败、取消、UNKNOWN 或预算不足后停止该运行继续请求，不能通过委派取得额外预算。具体摘要状态与引用约束见[模型请求协议](./model-request-contract.md#api-上下文压缩)。

## 实际工具权限

根完成约定的 scope 是修改范围；根执行者可读取项目资料，现有敏感文件和路径穿越保护继续生效。动态副任务的读取范围与修改范围分别保存为多层约束。

副任务能力是父运行实际能力、固定定义和本次委派请求的交集。每一个范围层都必须匹配，不能把多个层的 glob 合成并集。定义中的 verify 或 mcp 不会自动增加父运行缺失的权限；根必要验证由引擎独立执行。

窄读取或写入范围不能证明命令和外部 MCP 的文件访问边界，因此移除 verify 和 mcp；这些动作由获授权的根阶段处理。枚举和检索先过滤允许范围再应用返回上限。运行器同时裁剪工具定义并验证实际调用，模型伪造未开放工具名称仍会被拒绝。

已确认 collaboration 提供根阶段委派授权。普通任务已确认的 MCP 固定动作在拥有写入能力的实现/修复执行者中开放，v4 父试运行另按上述明确选择与来源约束开放。独立 PROPOSAL 和 REVIEW 没有共享团队工具和收件箱，持久层也拒绝其发布团队消息。

从 alpha.81 起，`send_team_message` 和 `list_team_agents` 要求实际权限含 `delegate`，发布消息时存储层再次核对发件运行的权限。仅获 `read` 的副任务可以接收资料。获准委派的只读研究员可以发信和查询团队。

新建固定圆桌的 `CRITIQUE` 阶段移除委派权限并关闭共享团队工具。收件箱先筛选用户广播和发给当前运行的用户消息，再按序号分页。三位质疑者分别评议相同的提案，汇总者按授权读取质疑成果。历史圆桌沿用原团队交接规则。[圆桌阶段交接](./task-dispatch-contract.md#圆桌阶段交接)

## 工作流团队恢复

工作流节点使用任务所属团队跟踪运行。即使原草稿关闭了动态协作，固定流程时也需要建立团队记录。启动迁移先补齐历史会话，再为已固定流程摘要、有 `teamId` 且缺少团队记录的任务恢复团队，沿用原项目、任务和会话归属。后续消息从该团队现存最大序号加一开始。重复启动保留已有团队、消息及任务状态。原来处于 `UNKNOWN` 的操作仍须人工核对。

## 受控委派、等待与采纳

模型使用以下受控工具，核心从该次成功模型回执派生 parentRunId、requestId 和 toolCallId。工具参数不能指定根身份、路由、预算或增加授权。

| 工具 | 参数 | 行为 |
| --- | --- | --- |
| delegate_agent | definitionId、title、goal、scope；可选 capabilities、dependsOn、maxCalls | 原子创建 Subtask、AgentRun 和根累计计数；以原父模型回执和工具调用身份去重 |
| wait_agent | subtaskId | 等待自己的直接副任务，返回原证据、成果版本与 agentState；等待期间不占模型容量 |
| adopt_agent_changes | subtaskId | 有写入能力的父运行核对并采纳成功的直接写入副任务；只读结果留作证据 |
| send_team_message | content，可选 recipient | 保存实际发件运行、原模型请求和工具调用；空收件人广播 |
| list_team_agents | 无 | 读取该根任务下的实际副任务状态 |

dependsOn 最多 12 项，只能引用同一父运行中已经创建的副任务。依赖关系因此不能回指父执行者、后代或未来节点。依赖成功后，调度器把允许读取的实际文件变化整合到新副任务副本，再保存更新后的输入基线和来源；依赖失败不运行后续副任务。

模型/路由/平台进程容量只包围实际 HTTP 传输和协议回执；文件工具、快照准备、等待和采纳发生在回执后。工具与必要写入资源另行申请，父子没有共用可写现场。同一路由仍有其并发限制，增加 Agent 数量不会增加路由容量。

采纳先核对副成果版本与全部待变更文件，再检查父文件是否仍等于委派基线或目标成果。冲突会在任何写入前拒绝；无冲突后逐项再次核对，保全父现场其他修改及已暂存 blob，交接增加、删除、Git 模式和 POSIX 执行位。写入中断不能回滚为“未执行”，操作保留 UNKNOWN。单次交接最多 100 个文件，每个变更文件不超过 256 KB。

采纳操作的 ACKNOWLEDGED 回执与副任务 integrations 在同一数据库事务追加。DISPATCHED 或 UNKNOWN 不能重放，新工具编号也不能绕过未核对效果。子任务的 SUCCEEDED 只表示本次执行结束并核对范围，根验证、独立审查与人工验收分别完成。

## 查询、消息与来源

`GET /api/tasks/{id}/team` 返回 `{team, agents, runs, limits}`。未启用委派时 team 为 null。每个副任务保留根/团队/项目/会话身份、父运行与可选父副任务、实际运行、原请求/工具来源、定义版本、路由、深度、依赖、权限层、状态、输入/成果版本、证据及采纳回执。运行中的副任务状态来自实际 AgentRun。

`GET /api/tasks/{id}/team/messages?after=0&before=0&limit=40` 返回 `{messages, cursor, hasMore}`，最多 100 项。默认最新倒序，before 读取更早页，after 读取更新记录并正序返回；两种游标不能同时为正，负值返回 400。界面读取历史时不跳回最新，模型收件箱从序号零正向分页，不漏掉较早消息。

`POST /api/tasks/{id}/team/messages` 仅接受用户 requestId、content 和可选 recipient 作为业务输入。用户 requestId 匹配 `[A-Za-z0-9_-]{8,100}`，content 为 1–6000 个 UTF-16 字符。发件人为认证 USER，原模型请求与工具来源为空，客户端提供的 sender 等字段不能伪造模型身份。相同编号与正文返回原消息，改变正文或收件人返回 409。团队最多保存 2000 条消息。

消息只作为带来源的资料，活动收件人在下一次模型请求读取；已结束成员的定向消息留档。收件人必须属于当前 Team。UI 保存草稿和待确认编号到会话存储，切换页面和重载后可沿原编号重试；明确结束重试再发送会生成新消息。

所有端点受本机管理令牌鉴权，项目 MCP 只读令牌不能调用。实际子运行的请求可通过[模型请求协议](./model-request-contract.md)按 runId 查询。子执行固定 MCP 动作时保存实际 agentRunId、modelRequestId、toolCallId、rootTaskId、teamId、subtaskId 和定义来源；父运行引用已确认动作返回原来源，并不重复派发或扣预算。

alpha.12 新建副任务、父子运行、团队操作、模型/MCP 来源和 Worker 租约继承原 `taskExecutionId`、`dispatchActionId`。根尝试在核对后显式继续时更换身份，历史运行和工具原来源保持原样；见[根派发协议](./task-dispatch-contract.md)。本机根队列不替代动态副任务自己的依赖、预算和停止边界。

交付 ZIP 增加 team.json、team-messages.json、team-operations.json、mcp-operations.json，保留已有 agent-runs.json、model-requests.json、operations.json、task.json、补丁及事件。未知状态、原证据和原来源随交付保留。

## 停止、重启与范围

根取消、暂停、时限、存储故障以及相关定义/路由撤回向所有后代传播。副运行默认总时限十五分钟，实际在途 HTTP 停止本地等待时仍为 UNKNOWN。新模型请求、工具和委派在发现任何根 UNKNOWN 操作时停止；人工核对前确认后代与 MCP 已停止。

重启把未结束运行、请求、快照/依赖准备及采纳操作保留为 UNKNOWN，已结束事实不覆盖，不自动重新启动。人工核对后恢复使用新的运行身份，原副任务和原回执继续保存。

初始快照和依赖输入准备期间失联时，原操作已经写为 `UNKNOWN`，子任务及其 AgentRun 也以 `UNKNOWN` 收尾；普通异常不能将其改记为 `FAILED` 或留下未结束的子运行。若收尾回执与失联封闭同时发生，以最后持久保存的原操作状态为准。独立准备现场可能已有文件写入，原准备不自动重新派发，尚未开始的子模型不产生请求或新预算。

本版本的版本化 Workflow DAG 见[Workflow 协议](./workflow-contract.md)；运行时动态改写流程、远程 Worker、任意跨父依赖、外部参数化 MCP、原生 CLI 动态委派和独立副任务恢复仍未提供。隔离副本不是操作系统沙箱，依赖本机可信项目和已确认的验证命令；历史未启用 collaboration 的固定阶段保持原路径，不能据此声称全部历史工具已执行新能力交集。完整 F01–F21 和计划 M0–M3 继续实施。
