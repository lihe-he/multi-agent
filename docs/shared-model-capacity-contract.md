# 同机共享 API 模型容量

alpha.69 在原请求租约之外增加独立共享账本。本文描述接口和约束；实际测试结果以 QA 回执为准。

## 容量范围与身份

生产核心始终启用共享容量。缺省目录为当前操作系统用户的 `~/.agent-workbench/shared-capacity`；`WORKBENCH_SHARED_CAPACITY_DIR` 可指定其他绝对目录。同一主机的核心只有使用同一物理共享目录，才属于同一容量域。该实现不发现其他操作系统用户的目录，不提供远程协调或供应商账号额度同步。

共享域内 API 请求总上限为 **2**，同一实际 HTTP endpoint 与 model 的服务桶上限为 **1**。服务桶将 HTTP scheme、host、默认端口及路径规范化，并采用运行器实际请求的 `/chat/completions` 端点；`/v1`、`/v1/`、`/v1/chat/completions` 属于同一端点。model 保留大小写。目录内 routeId、provider 显示名、API key 不参与跨目录容量身份，端点和凭据原文不写入共享诊断。

本地 ResourceManager 仍独立约束 model、route 和 process；本地与共享 used 各自计算，不相加。原 DATA_DIR 继续持有核心排他锁；DATA_DIR 归属以真实目录路径和物理文件身份的摘要固定。同路径替换的物理目录不能继承原预约的管理权。

## 请求与释放边界

1. 本地整组容量可用时暂时取得原 remote/local 双授予，在 ResourceManager 锁外尝试一次非阻塞共享 PREPARED。共享容量满或 SQLite 写锁繁忙时，归还整组本地授予，再等待重试。等待不建立模型请求、不承诺预算，也不持续占用 process。
2. 本地模型请求、租约、运行调用数与根预算在原事务内提交。成功后立即将作用域标记为已绑定，再把共享 PREPARED 绑定为 HELD。只有该绑定成功，Worker 才能得到 READY 并发送 HTTP。
3. 本地提交前的拒绝、取消或失败只撤销原未绑定 PREPARED。提交后即使共享 bind 失败，也保留原预约与预算，关闭新准入，交由原目录恢复；不能用作用域结束代替远端请求完成。
4. 收到完整响应或人工核对时，先提交本地 RELEASED，再投影共享释放，最后关闭本地 remote。共享投影失败时保守占位并停止新增准入。HTTP 500 的完整回执也能释放容量；缺少完整回执进入 UNKNOWN。
5. 缺回执的请求结束、AgentRun 收尾及 Workflow 节点收尾都在本地事务后投影 UNKNOWN。UNKNOWN 不通过 TTL、PID 消失、核心退出或 HTTP 连接关闭自动释放。

原预算一经提交不退款；容量释放不修改请求的 UNKNOWN 结果，也不证明供应商计费终态。

## 重开与原目录核对

启动恢复先校验全部本地租约及原请求、运行、执行尝试、Worker 来源和双授予，再以整个集合恢复共享投影。原 DATA_DIR 中没有本地提交的孤儿 PREPARED 可以释放；其他目录不能扫尾。已绑定 HELD/UNKNOWN 缺少原本地记录、共享记录缺失或身份冲突时整批拒绝，不能补造授予。

本地提交成功、共享 bind 未成功的窗口，以原 lease、request、owner 和固定摘要恢复为 UNKNOWN。共享已 HELD 而本地仍 HELD 的重开也保留占位并转为 UNKNOWN。本地已 RELEASED、共享尚未释放时，恢复补投影原释放事实。重复恢复相同事实不增加版本。

人工操作继续使用 `POST /api/tasks/{id}/reconcile` 的完整进程、副作用及逐请求核对。只能向原 DATA_DIR 的恢复核心提交原任务的完整集合，逐项包含原 `modelRequestId`、`modelRequestLeaseId`、`expectedVersion`、确认及依据。其他目录、其他任务、缺项、错版本及重复释放不能核对原预约。

## 只读诊断

`GET /api/resources/shared-model-capacity?limit=50` 使用原桌面 Bearer、回环来源、Origin 和 `no-store` 约束。limit 为 1–200。读取不尝试释放、恢复或查询供应商。

| 字段 | 含义 |
| --- | --- |
| `protocolVersion`、`scope` | `1`、`SAME_HOST_SHARED_API_CAPACITY` |
| `ledgerId`、`capturedAt` | 原共享账本身份及本次采样时间 |
| `localDataIdentity`、`coreSessionId` | 当前 DATA_DIR 摘要及核心会话 |
| `modelCapacity`、`serviceCapacity`、`usedModel` | 2、1、全域未释放预约数 |
| `limit`、`total`、`returned`、`hasMore` | 本次条数上限、未释放总数和有界返回范围 |
| `items` | PREPARED、HELD、UNKNOWN 的原预约 |

每项包含 `leaseId/requestId/modelRequestId/capacityKey/dataIdentity/ownerCoreSessionId/state/version/localVersion/routeId/routeVersion/remoteLease/createdAt/updatedAt`。未绑定 PREPARED 的 modelRequestId 为空。routeId 只在原目录中解释；归属以 dataIdentity、owner 及原授予识别。

原 `/resources/model-request-leases` 与任务租约查询继续保持 v1 字段及 SINGLE_DATA_DIR 观察范围；新增的持久 `sharedCapacity` 引用不混入该 v1 响应。ZIP 仍保留完整原租约历史。共享诊断与本地 RM、外部等待和本地租约快照分别采样，不能合成一个原子全局快照。

## 持久化、升级和限制

alpha.95 按物理目录身份协调同一 JVM 中的并发启动。各进程先取得独立的 `initialization.guard` 文件锁，再检查 `initialization.lock`、`ledger-id` 和 SQLite 文件。协调文件只用于启动，`initialization.lock` 保存原账本身份。普通读取会打开、关闭身份文件，独立的启动锁可避免在部分系统上因关闭另一个通道而提前释放锁。新核心仍申请旧版使用的身份文件锁。两把文件锁和同进程等待共用五秒等待期限。

仅在身份文件、数据库和 `ledger-id` 都不存在时首次建账。身份文件为空、只剩身份文件或原账本缺少身份文件时均拒绝准入。重新打开既有账本时继续核对原数据库物理身份、元数据与每一份未结预约。

共享 SQLite 使用独立数据库、WAL、FULL 和写事务串行化；PREPARED 使用零 busy timeout，满或忙立即返回等待。本地提交后的 bind、投影和恢复允许有界等待，失败后封闭准入。共享账本的缺失、损坏、身份或状态矛盾均禁止自动补造空闲容量。首次初始化使用跨进程锁。

本地 schema 升级为 **20**，防止旧核心打开共享容量数据并忽略原预约。schema <20 的库若包含缺少共享来源的 HELD/UNKNOWN 租约，或没有原授予的远端未决 API 请求，在升级提交前拒绝；原 user_version 和实体保持。应先在原兼容版本完成原请求核对，再升级。已保存完整响应的 UNKNOWN 和历史成功/失败保持原事实，不凭当前配置补造历史来源。

此实现不证明供应商执行状态、计费结清、任意管理员原地篡改数据库的可检测性、跨主机一致性、完整外部等待图或自然反向资源环。完整 T25/T26、账号资源池、混合 CLI 和里程碑退出仍按后续任务清单验收。
