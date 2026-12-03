# 公共检索账本存储契约

更新至 2026-12-03，`0.2.0-alpha.54`。本地桌面用户可在一个项目关键词查询中选择项目文件、有效项目记忆和会话消息，并将选中的候选交给同项目任务的初始主 Agent。同步与异步入口共用来源选择、发布及读取规则。项目 MCP 的 `project_query` 仅允许 `PROJECT_FILES`，桌面任务查询仅允许该任务的 `TASK_WORKSPACE`。本页描述关键词通道；新增 `TYPESCRIPT_SYMBOL_V1` 的独立捕获、定位及整视图选材规则见[公共符号查询约定](public-symbol-query-contract.md)。

## 项目来源与捕获

`POST /api/projects/{id}/queries` 同步执行，`POST /api/projects/{id}/queries/async` 排队执行。请求由 `requestId` 和 `condition` 组成。`condition.sourceKinds` 选取下表中至少一种来源，`kind` 为 `KEYWORD_V1`，`limit` 为 1 至 500 的整数。关键词最长 256 个 UTF-16 单元，空串、纯空白或包含控制字符、孤立代理字符的输入会返回 400。服务端使用当前项目主体、绑定和范围解算来源。[查询入口](../core/src/main/java/dev/agentworkbench/PublicQueryService.java)

| 来源 | 纳入与排序 | 快照一致性 |
| --- | --- | --- |
| `PROJECT_FILES` | 只在授权范围内枚举和捕获文件，按相对路径、行号排序。 | 文件稳定读取成功后标为 `OBSERVED_STABLE_CAPTURE`。观察到文件在捕获期间变化，来源为 `FAILED`、`CAPTURE_NOT_ESTABLISHED`，不产生文件候选。 |
| `PROJECT_MEMORY` | 读取当前项目的 `memory` 行，要求实体 ID 与正文 ID 相符且状态为 `ACTIVE`。按记忆 ID 的 SQLite `BINARY` 顺序及正文行号排序。 | `TRANSACTIONAL_DB_CAPTURE`。位置含记忆 ID、版本、类别、来源预览。来源最多保留 256 个 Unicode 码点，超出时 `sourceTruncated=true`。完整来源及原始记录参与版本摘要。 |
| `SESSION_MESSAGES` | 只读取 `NOTE` 和 `TASK_GOAL`。消息与所属会话的项目必须都等于当前项目，消息 ID、会话 ID 和所属会话实体须相符。按消息 `sequence`、正文行号排序。 | `TRANSACTIONAL_DB_CAPTURE`。位置含会话 ID、标题及版本，消息 ID、序号、类型和记录中的任务 ID。普通笔记的任务 ID 可为空。 |

两个数据库来源在同一 SQLite 读事务中扫描，首次读取确立可见版本。文件捕获先行，在文件系统上独立完成。因此，混合查询可以包含早于数据库视图的文件观察。每个来源的 `snapshotId`、`manifestDigest`、`consistency` 和覆盖结果分别保存在 `query.coverage.sources`。[数据库来源实现](../core/src/main/java/dev/agentworkbench/ProjectDatabaseSources.java) · [SQLite WAL 依据](research/retrieval-ledger-2026-12-01.md#alpha50-wal)

每个数据库来源最多检查 1,000 行，单行上限 256 KiB，累计读取上限 4 MiB。字节预算按 SQLite 存储的 JSON 计算，会话消息还计入所属会话 JSON。`readBytes` 记录实际读取量，`capturedBytes` 记录已捕获正文的 UTF-8 字节数。预算和计数只针对通过项目、状态、类型及归属筛选的记录。

- 出现第 1,001 行时，`DB_ROW_LIMIT` 表示枚举提前结束，`enumerationComplete` 和 `sourceSetComplete` 都为 `false`。后续未枚举行数未知。
- 超过单行或剩余总预算的行分别记 `DB_ROW_BYTE_LIMIT`、`DB_SOURCE_BYTE_LIMIT`，该行跳过，后面的较小行仍可读取。行已枚举完时 `enumerationComplete` 可为 `true`，遗漏会使 `sourceSetComplete=false`。已纳入范围但缺少有效版本或必需正文的行记 `DB_ROW_INVALID`。

三种来源都按 Unicode 单码点大小写折叠进行字面匹配，每个匹配行只产生第一个命中。`startCharacter`、`endCharacter` 是行内零基 UTF-16 偏移，`startByte`、`endByte` 是原正文零基 UTF-8 字节偏移，结束位置为开区间。查询依次从各选中来源取一条，顺序为文件、记忆、会话，轮流取到公共 `limit`，然后分配查询内的一基 `ordinal`。`query.coverage.query.candidateCount` 是已扫描正文中的命中行数，`returnedCount` 是纳入账本的候选数。只达到返回上限会标 `resultLimitTruncated`。来源未完整覆盖时查询可为 `PARTIAL`，包括零命中的情况。[匹配实现](../core/src/main/java/dev/agentworkbench/publicsearch/QueryCoordinator.java) · [跨来源排序与覆盖](../core/src/main/java/dev/agentworkbench/RetrievalPublication.java)

## 查询与候选读取

`GET /api/projects/{id}/queries/{queryId}` 返回查询头和首页，`GET /api/projects/{id}/queries/{queryId}/candidates` 使用 `afterOrdinal` 和 `limit` 读取下一页，每页 1 至 100 条。同一主体作用域的 `requestId` 在条件和授权均相同时返回原查询，冲突返回 409。任务主体还需匹配任务 ID。读取、同步重放与异步重放均重新核对当前主体、授权版本和捕获范围，然后通过同一候选分页逻辑取数。绑定或范围已变化时，整个查询读请求被拒绝。[公共读取测试](../core/src/test/java/dev/agentworkbench/PublicQueryServiceTest.java)

数据库候选在每次分页的读事务内，按快照的来源及查询头的项目重新定位原行。归属、版本、原始记录摘要、正文摘要、命中位置和摘录摘要仍然一致才显示 `CURRENT`。记忆停用、删除、改版，消息改写、换属，或所属会话改名、改版，均可能使旧候选成为 `STALE`。向同一会话追加另一条消息，仅改变会话更新时间时，已有消息仍可为 `CURRENT`。

`STALE` 返回原候选 ID 和 `ordinal`、空摘录及历史摘要。位置只保留 `memoryId` 与 `memoryVersion`，或 `sessionId`、`messageId` 与 `sequence`。匹配文本、记忆来源、会话标题和任务标签都会隐藏。读取投影不改写账本中的原摘录、覆盖计数或历史排序；各页的 `CURRENT` 仅说明本页读取时的版本。文件候选沿用 `CAPTURED_OBSERVATION`，返回捕获时的摘录。[数据库读取与变更测试](../core/src/test/java/dev/agentworkbench/ProjectDatabaseSourcesTest.java)

## 从项目查询选择任务资料

`POST /api/tasks` 的可选字段 `retrievalSelection` 按发送顺序列出 1 至 8 个 `{queryId,candidateId}` 对。省略字段沿用原任务的默认上下文。显式传空数组、重复项、客户端摘录或其他附加字段均被拒绝。选材必须来自同项目的桌面项目查询，不能借用任务查询、MCP grant 或其他项目的候选。宿主在创建草稿前核对查询、当前项目/绑定/节点、草稿约定以及文件范围。任务只存有序引用和服务端验证的版本元数据，不复制摘录、查询词、自由文本来源或会话标题。带选材的草稿仅自动继承项目规则。[来源核验](../core/src/main/java/dev/agentworkbench/TaskRetrievalSelections.java)

接收范围为标准根 API 任务的 `LEAD/INVESTIGATE` 或 `PIPELINE/DESIGN`。每次实际使用（含压缩）都要核对原根运行、已确认任务、当前阶段 `read/search`、项目绑定与任务的 READY 工作区。文件核对原项目和任务副本的完整内容摘要及命中位置；数据库候选须仍为 `CURRENT`。任一项失败即拒绝整组，不发送部分资料。文件核验是发送前的观察，不能锁定外部文件系统；数据库候选、授权和本地调用承诺在同一个存储边界内复核。已经发出的请求无法因随后撤回而收回。[实际模型请求回执](model-request-contract.md#选中资料的请求回执)

## 当前存储结构

`RetrievalLedgerSchema.initialize` 复用 `ExecutionStore` 的开库事务。alpha.41 在 schema 16 创建检索表，alpha.49 迁移到 schema 17，增加任务工作区来源并保留已有子表引用。alpha.50 使用 schema 17。DDL 或索引失败会回滚并释放核心目录锁，原有实体、SOURCE 和会话记录保持原有归属。[schema 迁移与约束测试](../core/src/test/java/dev/agentworkbench/RetrievalLedgerSchemaTest.java)

所有新表为 SQLite `STRICT` 表。整数序号与修订不能存入小数；SHA-256 字段要求 64 位小写十六进制；JSON 摘要字段要求合法对象。JSON 的规范字节、语义、摘要是否相符仍须由业务层核验，数据库的形状检查不替代它。

| 表 | 当前约束与归属 |
| --- | --- |
| `retrieval_queries` | 保存项目、主体、条件、授权和策略摘要、能力、状态、修订、覆盖及计时；`(idempotency_scope,client_request_id)` 唯一。`TASK_USER` 须有任务，项目用户与项目 grant 仅绑定项目。`LOCAL_OWNER` 在写入前解析为具体主体。`policy_digest` 同时绑定实际来源目录和捕获范围。库内桌面主体可以含绝对 `sourcePath`，面向调用方的 `query.subject` 会移除该字段。 |
| `retrieval_snapshots` | 每个被选中的来源独立登记快照，归属由同一查询头派生。`PREPARED/PARTIAL` 必须有 manifest 摘要和内嵌 manifest 或对象引用之一，并明确捕获一致性。 |
| `retrieval_candidates` | 主键 `(query_id,ordinal)`，另约束 `(query_id,candidate_id)` 唯一；一基序号与协调器一致。复合外键 `(query_id,snapshot_id)` 拒绝借用其他查询快照。保存来源 view、内容版本/摘要、位置、确切摘录/摘要、通道归因和 freshness。 |
| `retrieval_omissions` | 查询内一基序号；必须引用真实查询，可选快照引用也必须属于同一查询。捕获尚未形成快照时，可保存查询级聚合遗漏。 |
| `retrieval_query_events` | 独立于要求非空 task 的普通 events；查询内一基序号、状态枚举、修订与授权摘要。alpha.45 通过 store 事务写入状态转换事件；表自身仍不替代业务层合法转换检查。 |

外键采用默认的删除限制，不级联清除查询证据。alpha.45 的候选读取使用 queryId 绑定的明文 `ordinal > afterOrdinal ORDER BY ordinal LIMIT limit+1` keyset 分页，参数限制为 1—100；它不是不透明的跨查询 cursor。来源的覆盖声明和来源权限不因表中存在引用而自动成立。

## 授权、发布与恢复

1. 桌面任务查询核验准备好的 workspace、归属回执、物理目录身份、选中绑定和节点；任务范围在读取文件和产生可见诊断前生效。项目 MCP 读取时复核当前 grant。alpha.45 旧项目用户查询的兼容读取要求原 subject 目录和范围摘要仍与当前授权匹配。[任务查询授权契约](task-query-authority-contract.md)
2. 状态由预期状态、修订与授权摘要共同推进，并与事件同事务保存。正常路径为 `QUEUED → CAPTURING → RUNNING → COMPLETED|PARTIAL|FAILED`。发布前复核授权，同一个写事务保存全部来源快照、候选、遗漏、查询摘要和终态事件。写入失败时整次发布回滚。如果文件在捕获时发生变化、项目记忆仍有命中，则文件来源记录失败，查询返回 `PARTIAL` 和记忆候选。[发布实现](../core/src/main/java/dev/agentworkbench/RetrievalLedger.java)
3. 异步请求支持按当前修订取消。未领取的查询可直接收口为 `CANCELLED`，已开始的查询先记录 `CANCEL_REQUESTED`，再由原执行流程确认停止。同步查询不接受取消。授权在发布前变化时收口为 `INTERRUPTED`；重启时未终结查询记为 `INTERRUPTED/CORE_REOPENED_NO_REPLAY`。[队列回执](qa/alpha47-async-query-win32.json)

物理目录与任务现场核验前后的节点比较排除正常心跳更新的 `lastSeenAt`；节点其余字段、项目与仓库绑定的比较保留。心跳不改变查询主体或授权版本，真实停用、版本或路径变化仍拒绝继续读取与发送。

目前公开能力为关键词检索，并支持以上限定阶段的上下文选择与请求绑定。符号与语义检索、反馈和 144 次固定评测仍待开发或验收，M1/T31 尚未闭环。验证范围分别见 [alpha.41 schema](qa/alpha41-retrieval-schema-win32.json)、[alpha.49 任务查询](qa/alpha49-task-query-win32.json)、[alpha.50 混合查询](qa/alpha50-project-query-win32.json)和 [alpha.51 任务选材](qa/alpha51-task-retrieval-selection-win32.json)。
