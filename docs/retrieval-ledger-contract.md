# 公共检索账本存储契约

日期：2026-12-01。alpha.41 交付 schema 16 的初始化与约束；本契约区分当前数据库基础与尚未实现的业务操作。

## 当前存储结构

`RetrievalLedgerSchema.initialize` 复用 `ExecutionStore` 已开启的 SQLite 事务，创建全部表和索引后，由原开库入口更新 `PRAGMA user_version=16` 并提交。任一 DDL 或索引失败会显式回滚并释放核心目录锁；旧数据库中的实体、SOURCE、会话和调度记录不被转换为虚假的历史检索。

所有新表为 SQLite `STRICT` 表。整数序号与修订不能存入小数；SHA-256 字段要求 64 位小写十六进制；JSON 摘要字段要求合法对象。JSON 的规范字节、语义、摘要是否相符仍须由业务层核验，数据库的形状检查不替代它。

| 表 | 当前约束与归属 |
| --- | --- |
| `retrieval_queries` | 项目身份必填，保存主体描述、条件、授权/策略摘要、能力、状态、修订、覆盖及计时摘要；`(idempotency_scope,client_request_id)` 唯一。`TASK_USER` 必须有任务，项目用户与项目 grant 不携带任务。`LOCAL_OWNER` 是认证入口投影，须先解析为项目或任务主体，不能直接存入查询头。 |
| `retrieval_snapshots` | 每个快照引用唯一查询；项目与任务归属通过查询头派生，避免重复列不一致。来源类型为文件、项目记忆或会话消息。`PREPARED/PARTIAL` 必须有 manifest 摘要和内嵌 manifest 或对象引用之一，并明确捕获一致性。 |
| `retrieval_candidates` | 主键 `(query_id,ordinal)`，另约束 `(query_id,candidate_id)` 唯一；一基序号与协调器一致。复合外键 `(query_id,snapshot_id)` 拒绝借用其他查询快照。保存来源 view、内容版本/摘要、位置、确切摘录/摘要、通道归因和 freshness。 |
| `retrieval_omissions` | 查询内一基序号；必须引用真实查询，可选快照引用也必须属于同一查询。捕获尚未形成快照时，可保存查询级聚合遗漏。 |
| `retrieval_query_events` | 独立于要求非空 task 的普通 events；查询内一基序号、状态枚举、修订与授权摘要。当前只校验状态值，不执行状态转换或 CAS。 |

外键采用默认的删除限制，不级联清除查询证据。候选、遗漏和事件主键可直接支持后续 `ordinal > after ORDER BY ordinal LIMIT limit+1` 的查询内分页；本版本没有公共游标或分页 API。来源的覆盖声明和来源权限不因表中存在引用而自动成立。

## 后续接入门禁

1. alpha.42 已加入真实任务主体基础：核验已准备 workspace、归属回执、物理目录身份、选中绑定和节点，区分字符串 workspace 指纹与整数执行授权/合同版本，并携带独立任务用户查询范围；缺失或变化时拒绝，不回退项目根。后续查询服务仍须实际消费该主体和范围，不能用基础解析器测试代替来源读取门禁，见[任务查询授权契约](task-query-authority-contract.md)。
2. 创建、捕获、发布、读取和取消各边界重解算主体。MCP 必须重验当前 grant；缓存主体、路径与旧 digest 本身不能恢复授权。任务查询策略须在读取内容和生成可见诊断前过滤范围。
3. 幂等创建须在唯一键冲突后比较 canonical 条件与当前授权：相同条件返回原查询，异条件返回 409；不能只以数据库的唯一约束实现完整幂等行为。
4. 状态推进须以 expected state/revision/authority digest 执行 CAS，并和事件同事务保存。合法状态枚举不代表任意两个状态间都可转换。重启时未终结查询要转为中断或未知，不自动重跑。
5. 对象 I/O 在数据库锁外完成；公布前重新校验授权，并一次性公布快照、候选、遗漏与终态摘要。候选发布后不可改写；当前 schema 尚未提供这套业务方法或不可变发布门禁。
6. HTTP/MCP 查询、队列、取消、稳定分页、统一 memory/session、上下文选择和真实模型请求绑定、诊断 UI、反馈及 144 次固定评测仍需实现和逐项验证。旧实时项目搜索不作为新账本验收证据。

固定 SQLite 来源和取舍见[本轮研究](research/retrieval-ledger-2026-12-01.md)。实际测试范围与失败记录见 [alpha.41 QA](qa/alpha41-retrieval-schema-win32.json)，不能用 schema 单元测试代替整个查询产品验收。
