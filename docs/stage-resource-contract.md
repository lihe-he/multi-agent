# Workflow 节点逻辑资源预约

alpha.61 将阶段资源声明接入节点实际执行。资源是用户明确登记的本核心逻辑容量，由参与该核心调度的 Workflow 节点协作使用；它不取得数据库锁、端口、操作系统文件锁或外部账号权限，也不协调另一核心。模型、路由、工具和进程原有的逐动作短租约继续独立申请。

## 登记与项目范围

`GET /api/stage-resources?projectId=` 返回 `protocolVersion: 1`、`scope: LOCAL_CORE_LOGICAL_RESERVATIONS` 和 `definitions`。省略项目返回全部定义，指定项目时核对项目存在并筛选适用定义。读取不会占用容量或调用模型。接口沿用本机 Desktop Bearer 和来源检查。

创建使用 `POST /api/stage-resources`，完整字段为 `id`、`name`、`description`、`capacity` 和 `projectIds`。客户端在提交前生成稳定 UUID；回执丢失后读取同一编号，不自动换编号创建。名称为 1 至 120 字符，说明最多 2000 字符；容量为整数 1 至 64，每个声明编号使用一份容量。项目范围是 1 至 64 个已存在项目的唯一编号。本核心最多登记 64 个定义，重名和重复编号拒绝。

定义的名称、说明、容量和项目范围不可变。变更这些内容需创建另一编号，再明确修改流程声明。`POST /api/stage-resources/{id}/enabled` 只接受 `expectedVersion` 和 `enabled`；版本冲突返回 409，同值请求返回原版本，实际启停产生新版本。任一 `WAITING`、`HELD` 或 `UNKNOWN` 节点预约引用该定义时不能停用。停用不强制结束执行。

定义保存在 `stageResourceDefinition`，每个完整版本另存 `stageResourceVersion`，编号为 `<UUID>:vN`。当前指针和历史同一事务提交。历史版本保留原启用事实，停用后仍可读取旧任务和预约的固定来源。

## 流程声明与固定绑定

DSL v1 节点可选 `resources: ["UUID"]`，最多 16 个不同编号，规范化按编号排序；未知字段、非法类型、重复编号和未登记编号拒绝。缺省与显式空清单均不写规范字段，原无资源流程的 DSL 摘要保持。

保存、校验和实际项目选择核对登记状态及项目范围。全局模板可以引用明确登记的编号，绑定具体任务时仍检查该项目权限。非空资源声明与 `delegate` 或 `mcp` 节点能力的组合明确拒绝；资源声明不能增加文件、命令、委派或外部工具授权。

任务对非空节点固定 `resources` 绑定和 `resourceScope: WORKFLOW_NODE_ATTEMPT`。每个绑定包含 `id/version/name/description/capacity/projectIds/scope`；有资源的任务快照另固定 `projectId`。这些字段进入 `snapshotDigest`。无资源的旧绑定不补空字段，旧快照摘要保持。申请新的节点预约前复核当前启用状态、版本及不可变内容，发生变化时拒绝执行，已经持有的节点保持原绑定。

只读 readiness 返回相同资源投影及节点阻塞原因，不建立预约、不发请求、不占预算，也不证明外部数据库或账号访问已经授权。

## 原节点预约与释放

每个实际节点尝试对应至多一条 `workflowResourceLease`，记录编号等于原 `workflowNodeAttemptId`。它保存原 task、根执行尝试、队列动作、Workflow 代次、节点、AgentRun、固定绑定与快照摘要。资源管理器使用 `declared:<UUID>` 内部键；用户接口不接受任意内部资源键。

首次 `WORKFLOW_SNAPSHOT` 前先提交 `WAITING`，再原子申请整个集合。等待时不持有临时部分预约。取得容量后，原 RM `leaseId/requestId/owner/resources/sequence/grantedAt` 与 `HELD` 同次持久化成功，才允许首次 Worker 动作。Worker 领取也检查原节点的持久 `HELD` 记录。

预约覆盖节点快照、祖先输入准备、模型和工具请求间隔、受控反思、范围和证据核验、后代收尾、`Worker.settleRun` 及节点终态持久化。根准备、节点后的整合和最终验证、独立审查属于其他阶段，不自动继承节点预约。

已知停止或完成后，先提交 `RELEASED` 再关闭原 RM 句柄。未授予时的取消或拒绝保存 `neverGranted: true`，没有该节点的新 Worker 动作、模型请求或预算消耗。UNKNOWN、存储失败和未确认收尾继续保留占用；`endedAt`、页面状态或模型槽归零均不能单独证明可以释放。

## 重启与显式核对

存储结构版本为 18，旧核心不能打开含新持久保护的数据库。启动派发器前先登记明确容量，检查全部待恢复记录及原尝试来源；恢复整组原租约，不生成替代 owner 或 request，不重复累计容量。`HELD` 转为 `UNKNOWN`，保留实际原租约身份和容量，不自动重放模型或节点动作。

`WAITING` 没有持久 grant，且不存在原节点操作时可按未授予释放；原尝试的恢复状态仍独立保留。来源、历史、数量、租约身份或容量不一致时封闭全部新 RM 准入，并在资源诊断的 `admission` 显示原因，不能显示为健康的空闲资源。

未知预约沿原任务显式 reconcile 释放。该路径先核对活动控制、流程、实际进程、Worker、MCP 与外部效果，随后保存原预约的核对说明和释放，再归还同一原句柄；最终才将任务保持暂停。中途失败保留原记录，重启后仍可核对剩余预约，不建立替代尝试。逻辑容量释放不证明远端供应商已经停止计费。

节点尝试分页在各条尝试附 `workflowResourceLeases` 数组；任务导出另含 `workflow-resource-leases.json`，保留声明、固定版本和原租约来源。

完整 T25/T26、MCP 和进程的外部等待图、远端 UNKNOWN 的全局模型与路由占用、自然数据库与模型反向等待及三端发行仍按主计划验收。本协议不以逻辑预约的实现替代这些完整证据。
