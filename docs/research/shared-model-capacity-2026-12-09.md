# 同机共享 API 容量：固定开源来源与实现选择

日期：2026-12-09。本文记录 T25 同机、不同 `DATA_DIR` 的 API 容量预约设计依据，不代表完整 T25、跨机器资源池或供应商额度验收。具体测试、真实 JAR 场景和发布版本由当轮 QA 回执记录。

本次优先重读已保存的 OpenMausBot、orca 固定版本原文，并逐字节重新计算 SHA-256 与既有清单比对。没有更新上游 commit，没有执行上游代码或上游测试。固定 URL、字节数、摘要、实际阅读范围和本地快照路径见[来源清单](shared-model-capacity-sources-2026-12-09.json)。

| 来源 | 实际阅读及可采用的经验 | 应用边界 |
| --- | --- | --- |
| OpenMausBot `325c5c843e397740aef9382aef50dfe9791e245e` 的 [server/board/state.ts](https://github.com/milind-soni/OpenMausBot/blob/325c5c843e397740aef9382aef50dfe9791e245e/server/board/state.ts) | 完整阅读；`boardNeeds` 校验同组依赖与循环，`needsMet`、`promote` 仅让已完成依赖推进，`allowed` 根据 person、bot holder、dispatcher 决定状态转移权限。调度状态需要明确的所有者和转移条件。 | 依赖 ready 不代表模型容量已经授予；本项目仍由共享事务在派发前核对完整容量。 |
| 同 commit 的 [server/board/dispatcher.ts](https://github.com/milind-soni/OpenMausBot/blob/325c5c843e397740aef9382aef50dfe9791e245e/server/board/dispatcher.ts) | 完整阅读；`botFree`、`holdsActive`、`capped`、`modelReady` 在启动前分别检查执行者和限制；`running` 防止 tick 重入，onChange 只 poke timer；拒绝启动和缺模型分别进入有界重试。 | 这些代码描述一个服务内的 bot 调度，不能当作跨进程、跨 `DATA_DIR` 的原子计数证明。其 `BOARD_LEASE_MS` 与线程 idle 后的 `lost` 属于上游 turn 语义，不适合作为本项目远端 UNKNOWN 自动释放依据。 |
| orca `117597b0609da963a122b303155b9cca5aa16b74` 的 [docs/site/content/docs/cli/orchestration.mdx](https://github.com/stablyai/orca/blob/117597b0609da963a122b303155b9cca5aa16b74/docs/site/content/docs/cli/orchestration.mdx) | 完整阅读的是官方仓库指南。Core model 区分 durable Run、Task、单次 Dispatch；完成回执同时携带 taskId、dispatchId。When a worker ends 区分 settled、ended、destroyed，明确 silence、timeout、unverifiable 都不能证明退出。 | 指南为生命周期与回执设计提供依据，没有从这些文字推断上游已有共享 API 模型信号量实现，也没有声称阅读了未取得的 runtime 实现。 |
| SQLite `a4643b451a2941f5e6965ab095d3057bc7cb2222` 的 [test/trans.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/trans.test) 与官方 [Transaction](https://www.sqlite.org/lang_transaction.html) 已存快照 | 重新阅读测试 189–240 行和文档事务、错误章节。官方文档说明跨连接、跨进程只允许一个同时写事务；`BEGIN IMMEDIATE` 立即开始写事务，其他 writer 可令其返回 `SQLITE_BUSY`；COMMIT 失败不能视为已提交。测试记录无事务 COMMIT/ROLLBACK 及嵌套 BEGIN 的失败。 | 文档快照已重新核对摘要，在线页面可变；没有运行 SQLite 上游测试，也不将这些来源等同于 JDBC 或本项目实际运行验证。 |

## 本项目的实现选择

1. **本地模型请求与服务分桶分开。** 全局模型上限与按真实 endpoint/model 计算的服务上限是两个独立维度。服务 key 排除 DATA_DIR 内的路由 ID、显示标签和凭据，避免改名或任意 label 绕过共享限额；不同 endpoint/model 可并行，真实 endpoint+model 合并计数。该 key 仍是保守的 endpoint 身份，并不证明供应商账户或实际 quota 一致。
2. **先原子预留，再提交本地请求和授予绑定，再发 HTTP。** SQLite `BEGIN IMMEDIATE` 在计算旧记录和写入预留之间持有单写事务。容量不完整或锁忙时不返回部分预留；锁竞争采用无等待失败，让调用方归还本地镜像并按既有队列调度重试。
3. **本地资源管理器继续负责单核心调度。** 共享 SQLite 是跨核心、跨 DATA_DIR 的额外准入账本，不替代本地资源管理器、路由桶、队列或进程租约。本地保留兼容镜像用于各自核心 UI 与等待者；共享额度不再次叠加在镜像计数上。
4. **状态记录保存原来源，恢复只接受所有者核对。** 每个预约持久保存原 remote grant、请求、DATA_DIR 物理身份、核心 owner session、route/version，以及本地绑定摘要和状态投影摘要。重启时先在原 DATA_DIR 锁内完整验证整个本地集合，再统一投影 UNKNOWN/RELEASED。只清理原 owner 尚未绑定任何本地提交的 PREPARED；未知状态不因 TTL、PID 消失、连接关闭或客户退出而释放。
5. **物理数据库身份用独立元数据锚定。** DB 文件 identity 同时记录于 SQLite metadata、JSON ledger marker 和持久初始化锁文件；客户端在打开/事务/提交边界核对 DB file identity、目录 identity 与锚点，阻止旧快照通过 rename 继承相同 ledger ID 后清除未知预约。目录和 DB 全部被删除、且全部锚点一并丢失时，单目录文件无法证明历史存在，不能声称覆盖此情形。该检查也不防同一文件对象被原地恶意改写或具有目录写权限的攻击者同步改写所有锚点。
6. **诊断受限于账本观察。** 诊断按共享账本状态分页，并移除 endpoint、授权头和凭据，不把一次读数声称为跨 DB、核心内存 ResourceManager、外部 wait queue、OS 进程或供应商计费的原子快照。

## 验证边界

测试应分别证明：并发初始化只产生一个 ledger ID；并发预留不突破全局与服务限制；SQLite busy 不形成部分授予；旧身份、损坏记录、数据库快照替换和身份锚丢失均 fail closed；原 owner 才能把合法的原 UNKNOWN 投影为人工核对释放。真实 JAR 场景另验证 HTTP 是否实际发送、两种容量桶、核心重启和生产诊断呈现。源码测试或工具脚本语法通过都不能代替这些行为证据。

本轮完整核心 verify、完整生产 Web、同一最终 JAR 的三核心共享容量及受影响场景均已完成本机验收，原失败和准确证据见[发布 QA](../qa/alpha69-shared-model-capacity-release-win32.json)。提交、推送和准确提交的跨平台 CI 单独核对；本机结果不代表完整 T25/T26、跨主机资源池、供应商终态或项目整体完成。
