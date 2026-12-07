# 未决 API 模型请求预约协议

适用目标版本：0.2.0-alpha.63。本协议规定一个 `DATA_DIR` 内、持有排他 core lock 的单个核心如何保留 API 模型与路由预约，关联原请求、恢复原授予，并沿原任务显式核对。它补充[模型请求追踪](model-request-contract.md)、[资源持有与等待](resource-diagnostics-contract.md)及[外部等待与持久保护](external-waits-contract.md)。实际实现与运行验收须以最终源码、JAR、生产 Web 和独立证据绑定；本文不代替验收回执。

## 范围与一次全量授予

所有生产 API 请求通过同一逐请求观察入口准入，覆盖根任务、Team、Workflow、独立 review 和职责试运行的普通、selected 及上下文压缩请求，不以工具清单是否为空决定是否预约。CLI 仍按原 `CLI_SESSION` 记录一次会话，不推测其内部模型请求，也不创建伪造的逐请求预约。

每次 API 调用只提交一个原 ResourceManager request，需求精确为 `model: 1`、`process: 1` 和 `route:<原 routeId>: 1`。等待时只有一个 waiter；全部容量可用之前不占用任何部分。授予在同一 RM 临界区完成，产生两份真实句柄：

| 原授予 | 精确资源 | 所有权与用途 |
| --- | --- | --- |
| `remoteLease` | `model: 1`、`route:<routeId>: 1` | 绑定请求后交由持久模型预约账本管理 |
| `localProcessLease` | `process: 1` | 由原本地调用作用域收尾，持久快照保留历史授予事实 |

两份授予的 `leaseId` 不同，`requestId`、`owner` 和 `grantedAt` 相同，资源之和精确等于原申请。新授予先取得 local sequence，再取得 remote sequence；两者都是原正整数序号，local 小于 remote。holder 以 `leaseId` 唯一，waiter 以 `requestId` 唯一；两兄弟共享一个 requestId 合法，不能因此合并成一份 holder。每个句柄独立幂等关闭，关闭一份不归还另一份的容量。

`routeId` 必须是非空稳定编号，不能含空白或冒号；完整的 `route:<id>` 资源键不能作为 routeId 传入。沿用本核心的容量规则，model 默认 2，单路由默认 1。这些值只约束参与该核心准入的本机预约，不保证供应商实际在途请求数。既有 declared 专用恢复规则和非空节点资源与 `delegate`/`mcp` 组合拒绝规则继续适用。

## 持久身份与来源

SQLite schema 为 19，含新持久保护的数据库拒绝旧核心降级打开；整体 HTTP API 版本仍为 1，私有 WorkerWire 升至 2，本协议 GET 的 `protocolVersion` 为 1。

新实体类型为 `modelRequestLease`，实体 `schemaVersion` 为 1；`version` 是随记录变更单调递增的正整数。原 `ModelRequest` 保存反向引用 `modelRequestLeaseId`。预约的主要字段如下：

| 字段 | 含义 |
| --- | --- |
| `id`、`modelRequestId` | id 等于原 remote leaseId，关联原模型请求，不生成替代身份 |
| `taskId`、`rootTaskId`、`projectId` | 实际请求所属任务、根任务与项目 |
| `taskExecutionId`、`dispatchActionId`、`agentRunId` | 原根执行尝试、队列动作与实际 AgentRun |
| `routeId`、`routeVersion` | 实际使用的固定路由与版本，不以今日配置补写 |
| `engine`、`unit` | 固定为 `API` 和 `API_REQUEST` |
| `state` | `HELD`、`UNKNOWN` 或历史 `RELEASED` |
| `createdAt`、`updatedAt` | 原创建时间与记录更新时间，使用 UTC instant |
| `unknownAt` | 保存或恢复为 UNKNOWN 时记录的 UTC instant；GET 保留原字段，未记录时保持缺失，不据此推断远端停止 |
| `source` | 从原可信执行事实复制的白名单来源 |
| `remoteLease`、`localProcessLease` | 两份不可变的原授予快照，包含各自编号、原申请、owner、资源、sequence 和 grantedAt |

完整历史保留释放与人工核对事实。原授予快照不因请求结束、核心重启、人工核对或新任务尝试改变。`owner` 保存原 `ownerId/taskId/taskExecutionId/agentRunId/operationId`，Agent 主体为 `agent:<taskId>:<agentRunId>`。授予时原 operationId 为空就保持空值，不能回填后来的操作。

`source.operationId` 表示原 model、review、team 或 workflow operation，不是 modelRequestId。白名单只包括：

```text
operationKind, operationId, workspaceWriteLeaseId, ownerCoreSessionId,
workerLeaseId, workerId, workerEpoch, executorPid, processStartedAt,
corePid, processSessionId, executionNodeId, repositoryBindingId,
bindingVersion, teamId, subtaskId, parentRunId, definitionId,
definitionVersion, depth, workflowRunId, workflowNodeId,
workflowNodeAttemptId, agentDefinitionTrialId, candidateId,
candidateDigest, expectedBaseVersion
```

其中 `workerEpoch`、`executorPid`、`corePid`、`bindingVersion`、`definitionVersion`、`depth`、`expectedBaseVersion` 保留 JSON number 类型；实体 version、routeVersion 和授予 sequence 同样保留数值，不能序列化为文本编号。历史缺失的可选事实保持缺失，不能从当前路由、职责、进程或绑定补写。

来源不含输入输出预览、正文、凭据、claim token、bridge token、HTTP Authorization 或任意供应商错误文本。原 PID、进程出生及 localProcessLease 是历史事实，不断言当前 OS 进程存活或当前持有文件锁。

## 请求提交与结束

取得双 grant 后，原 ModelRequest、根预算、`run.calls`、两份快照、反向引用与事件在同一事务提交。只有提交完成才能返回 READY 并发送 HTTP。授权或预算在绑定前拒绝、或该事务提交失败时，本次零 HTTP，未绑定的两份 grant 都关闭；事务内的新记录与计数不能部分保存。

提交之后 remote 所有权属于持久账本，原 `finally`、`RESOURCE_CLOSE` 或自然 shutdown 只收尾 local。缺少远端确认时不能依据本地作用域结束清算 remote。已承诺额度不退款，不自动重放原请求。

| 观察结果 | 模型请求与预约行为 |
| --- | --- |
| 收到完整 HTTP response | 同一结束事务保存原请求结果和预约 `RELEASED`，提交成功后才关闭原 remote |
| 完整响应为 HTTP 500 或坏 JSON | 请求可以是 `FAILED`，但完整回执事实仍允许按上述事务释放 remote；传输完成与模型结果校验分别记录 |
| 断流、超时、取消、缺少 MODEL_END、丢失 Worker 或核心 | 保存 `UNKNOWN`，保留原 remote 的 model 与 route 数量；本地连接关闭不证明远端停止 |
| UNKNOWN 之后迟到成功 | 不覆盖原 UNKNOWN，不重放、不退款，也不能用错配回执归还其他请求的 grant |
| 存储或提交后的投影失败 | 封闭新增准入并保留保守容量，不能显示为已确认空闲 |

前一请求缺少结束观察时，先保存 UNKNOWN 并停止继续调用，不能直接申请第二份。原成功、失败或 UNKNOWN 请求记录，预算和用量事实仍沿[模型请求追踪协议](model-request-contract.md)保存；`usage.cost` 保持 `UNKNOWN`，预约释放不构成账单结清证明。

## Worker 回调绑定

WorkerWire 2 的 `MODEL_ACQUIRE` 根据原 Claim、epoch、PID、进程出生和回调顺序取得同 invocation 的唯一 token。普通与 selected 的 MODEL_BEGIN 路径必须携带该 token；READY 返回原 `modelRequestId` 和 `modelRequestLeaseId`。selected 仍使用原 `input` 与 `addedMessageBytes` 回执，不改变已选择资料的输入事实。

`MODEL_END` 必须同时携带原 token、request 和 lease，核心逐项复核同一调用身份，不能仅依赖“最近一次已经取得资源”的 boolean。重复或错配回调不能关闭其他 grant。`RESOURCE_CLOSE` 仅关闭本地作用域；缺少 MODEL_END 由原收尾路径保存 UNKNOWN，原 remote 继续保留。token 不进入诊断、持久来源或交付导出。

## 同 DATA_DIR 重启恢复

恢复在 dispatcher 与新增准入之前执行。核心整批交叉检查预约、原 request、run、execution、Worker 来源、两份 grant 快照和总容量；仅恢复原 remote 的 `leaseId/requestId/owner/resources/sequence/grantedAt`。不进行新的 acquire，不生成随机编号，也不从缺失历史推算序号。已匹配的同一原快照幂等，序号不能倒退。

原 `DISPATCHING` 请求与 `HELD` 预约在同一事务转为 UNKNOWN，原终态保持。local 不恢复，`localProcessLease` 继续作为历史授予快照保留。恢复模型预约不放宽 declared 恢复的资源键、身份或容量限制。

重复、错来源、非法资源数量、RM holder/waiter 冲突或总容量错误均拒绝整批应用，不恢复一部分后宣称恢复完成。失败时封闭新准入并显示恢复问题。原预算和费用未知不重置，也不重新派发原请求。local 未恢复不能证明旧 OS 进程已停止，旧执行仍沿原 PID、出生和后代覆盖事实核对。

锁顺序为 catalog → store → RM；可能阻塞的 acquire 位于 catalog/store 锁外。RM 持锁时不调用 store、取消回调、HTTP、Worker 或 OS。

## 只读查询与分段范围

全局查询为 `GET /api/resources/model-request-leases?limit=50`，limit 缺省为 50。原任务查询为 `GET /api/tasks/{id}/model-request-leases?limit=200`，limit 缺省为 200，使用同一顶层协议并返回该原任务的未决预约与恢复问题。两个入口的 limit 均为 1–200 的整数；任务界面也明确传入 200。

两个入口沿用桌面认证、loopback、Origin 和 no-store 约束。GET 只读取持久事实，不 acquire、release、reconcile、probe、sweep、restore 或 dispatch，也不发送模型和供应商状态查询。

| 顶层字段 | 含义 |
| --- | --- |
| `protocolVersion` | 整数 1 |
| `scope` | `PERSISTED_API_MODEL_RESERVATIONS` |
| `capturedAt`、`coreSessionId` | 响应组装时间及当前核心会话 |
| `taskId` | 全局查询为空字符串；任务查询为精确原任务编号 |
| `admission` | `blocked` 与核心生成的 `reason`，表明新资源准入是否封闭 |
| `recovery` | `state: READY` 或 `BLOCKED` 及 `reason`，表明模型预约恢复门禁 |
| `coverage` | 下列固定观察边界 |
| `reservations`、`issues` | 各自独立的分段结果 |

```json
{
  "atomicWithResourceManager": false,
  "atomicWithExternalWaits": false,
  "osProcessesProbed": false,
  "providerStateProbed": false,
  "billingProbed": false,
  "localProcessRestored": false,
  "scope": "SINGLE_DATA_DIR"
}
```

两段各自返回 `scope/capturedAt/total/returned/hasMore/items`，独立应用本次 limit。`returned` 精确等于 items 长度且不超过 limit，`hasMore` 精确等于 `total > returned`。顶层 capturedAt 是组装时间，不代替各段采样时间。

| 分段 | scope 与内容 |
| --- | --- |
| `reservations` | `PERSISTED_UNRELEASED_API_MODEL_RESERVATIONS`；只包含 HELD 或 UNKNOWN，字段与原实体及授予来源一致 |
| `issues` | `API_MODEL_RESERVATION_RECOVERY_ISSUES`；包含原模型预约的恢复问题 |

issue 字段固定为 `code/modelRequestId/modelRequestLeaseId/taskId/agentRunId/routeId/reason`。损坏历史中本来缺失的编号使用空字符串，reason 为核心生成的安全说明，不复制任意数据库内容或供应商错误文本。全局恢复门禁可以在任务查询中仍显示 BLOCKED；该状态与本任务 issues 的范围分别解释。

本响应不与 ResourceManager 容量快照或 alpha.62 的六段外部等待快照原子同步。未返回、截断或读取失败均不能解释为零未决。原 ModelRequest 查询通过 `modelRequestLeaseId` 保留关联，任务 ZIP 的 `model-request-leases.json` 保存包括 RELEASED 在内的完整预约历史；任务 GET 不以历史 RELEASED 项填充未决列表。

## 原任务显式核对

人工核对沿用 `POST /api/tasks/{id}/reconcile`。原 `processesStopped: true`、`sideEffectsChecked: true` 和非空总说明 `note` 继续必需，原实际进程、Worker、工作区 writer 与外部效果门禁仍须满足。

请求体新增 `modelRequestReconciliations`，必须是该任务所有未决预约的精确完整集合；没有未决预约时提交空数组。每项明确携带原请求、原 remote 租约、当前记录版本与该请求的核对依据：

```json
{
  "processesStopped": true,
  "sideEffectsChecked": true,
  "note": "已核对该原任务的进程、写入与外部效果",
  "modelRequestReconciliations": [
    {
      "modelRequestId": "original-model-request-id",
      "modelRequestLeaseId": "original-remote-lease-id",
      "expectedVersion": 2,
      "remoteExecutionChecked": true,
      "note": "该原请求实际检查的对象、结果与核对来源"
    }
  ]
}
```

上述身份与版本是请求体形态示例，实际提交必须使用重新读取的原记录。缺项、重复、跨任务、错 request/lease/version 返回 409。任务自身存在恢复问题、列表被截断、原 handle 缺失或原身份损坏时不能核对，不能凭历史快照制造一个可释放 handle。

模型批次的全量预校验先于原多模块变更；该批 RELEASED、`USER_RECONCILED` 与事件同事务保存成功后，才关闭本任务对应的原 remote。其他任务的预约不变；原请求 UNKNOWN、原累计预算、费用 UNKNOWN、原 grant 和 source 继续保留。多模块 reconcile 不构成一个覆盖外部系统的总事务；中途失败和重试须沿已保存的真实事实处理，不能伪称已回滚外部副作用。

其他任务的 legacy 或损坏记录可能使全局 admission/recovery 继续 BLOCKED。当前任务若完整集合可核验、没有自身 issues 或截断，且原预约句柄有效，仍可显式核对自身。前端不能额外要求全局 recovery=READY，后端不能用新准入门禁代替本任务核验。该核对不清除全局问题，不代表其他任务已核对或全局恢复。

## 界面读取与确认

资源入口为“资源与设置 → 资源与运行状态 → 资源持有与等待 → 未决模型调用”。首次打开已连接页面读取一次，随后由原“刷新资源快照”分别读取容量、外部等待与模型账本；三类回执分别校验并显示各自采样时间和失败。模型区展示原 request、remote lease、route、记录版本与执行来源，另将 local 快照明确标为“历史本地进程授予”，没有直接释放按钮。

每次刷新清除旧展示。断连、连接切换或页面暂停取消原请求并清除本次数据，恢复后手动读取；旧连接或旧请求的迟到响应不能安装。回执版本、范围、数量、重复身份、双授予、不可变来源或单调版本校验失败时显示错误，不能显示为零未决。截断显示 returned/total 与未返回说明，恢复受阻不能解释为空闲。

原任务“核对未知操作”打开“核对结果未知的操作”弹窗，通过 task endpoint 显式读取 limit=200 的原任务集合。“原任务未决模型调用核对”逐项展示原 request、lease 和 version，用户勾选对应确认并填写“请求核对依据”后才可提交。本任务无 issues 且两段均未截断仍是前提；全局受阻另显示原因和本任务核对边界。

原有“我已确认相关执行与子进程停止”“我已核对未确认操作的实际副作用”及总“核对依据”继续必需，不能以模型预约清单为空替代。重新读取、任务或连接变化、页面暂停和提交失败清除旧确认；失败后必须重新读取逐项确认，不能重用旧版本。

## 升级与验收边界

旧库中真正远端未决的 API 请求若没有原 grant，会产生可见 legacy issue 并封闭新资源准入：包括 DISPATCHING，以及 remoteOutcome 不是 `RESPONSE_RECEIVED` 的 UNKNOWN。不能补造历史 lease、随机编号或当前配置。旧 UNKNOWN 若已经持久保存 `remoteOutcome: RESPONSE_RECEIVED`，表示完整回执事实已保存，不作为缺原 grant 的远端未决生成该 legacy issue；原 UNKNOWN 状态仍保留，不据此改为成功或补建租约。DISPATCHING 与 RESPONSE_RECEIVED 同时存在的冲突记录不适用此例外，不能将其视为正常完成或免除原 grant 门禁。旧完整成功/失败不因缺少 remoteOutcome 被误认为未决。

alpha.63 首版不支持任意旧未决库无障碍升级，也不提供忽略或清除损坏历史门禁的按钮；旧未决库的兼容处置需后续单独实现。

最终验收须绑定同一源码、JAR 和生产 Web，覆盖双授予与零部分占用、等待取消、原身份整批恢复、预算和事务失败、Worker 错配与丢失回执、旧库门禁、所有生产 API 入口，以及资源展示和原任务精确核对。真实 HTTP 收全后断响应形成 UNKNOWN、同路由与 model=2 满容量等待、同 DATA_DIR 自然重启及只释放原任务自身均须有独立运行证据。全局 BLOCKED 下健康原任务仍可核对自身也须验证。本文不预写测试通过数、运行结论或发行完成状态。

本机预约不证明供应商实际仍运行或已停止，也不证明费用结清。HTTP socket 关闭、本地 process 归还、旧 OS 进程停止与人工核对均不单独提供供应商计费证明。完整自然 T25/T26、外部资源环、跨核心或跨账号协调、实际供应商行为与三端发行仍沿[任务清单](m2-iteration-plan-2026-12-04.md)另行验收；M0–M3 完整退出标准保持。
