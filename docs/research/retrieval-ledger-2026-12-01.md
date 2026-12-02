# 检索账本：SQLite 约束与迁移取舍

2026-12-01 核对外键与 STRICT 测试，用于 alpha.41 检索表。2026-12-02 补查同一固定提交的 WAL 并发读取用例，用于 alpha.50 项目记忆与会话消息捕获。既有写事务回滚依据见[固定 SQLite 事务研究](source-snapshot-store-2026-11-30.md)。

## 固定开源来源

SQLite `version-3.50.3` 对应提交 `a4643b451a2941f5e6965ab095d3057bc7cb2222`：

| 原始源码 | 本次读取的 SHA-256 |
| --- | --- |
| [test/fkey1.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/fkey1.test) | `a407aef580644667c06d12db92c5545b6fe44d09061af0b65bde5eba4e9c280c` |
| [test/strict1.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/strict1.test) | `b88a974e7f3f71a2368e87b111a34e0f23d7189ee58b4066e6da12b106ab3ef8` |
| [test/wal.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/wal.test) | `4236885cbfeb44b7e9378977a470dd1816098cb822bd209445f00765d6e7c070` |

前两份文件通过 HTTPS 从固定提交读取，原始文件保存于 `.runtime/alpha41-retrieval-schema/oss/`。`wal.test` 的摘要按同一提交的 HTTP 原始响应字节计算。上游测试仅作源码核对，本项目的运行验证使用仓库声明的 xerial `sqlite-jdbc 3.50.3.0`。本次未执行 SQLite 的 Tcl 测试套件。[原始 wal.test](https://raw.githubusercontent.com/sqlite/sqlite/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/wal.test) · [JDBC 依赖](../../core/pom.xml)

## alpha.41 表结构与迁移

- `fkey1.test` 展示多列外键声明和替换/级联导致外键失败的反例。检索候选使用 `(query_id,snapshot_id)` 复合外键，不能只确认快照存在；项目与任务归属从查询头派生，避免重复保存后出现相互矛盾的身份。当前采用默认删除限制，避免隐式级联抹去结果与事件。
- `strict1.test` 验证 STRICT 表对类型的限制。检索新增表使用 STRICT，使序号与修订保持整数；另加状态、JSON 对象和小写 hex 检查。严格 SQL 类型仍不能证明 canonical 条件或摘要语义正确，后续 Java 写入边界仍须独立验证。
- 事务及语句失败语义沿用前轮固定 `vdbe.c`、`conflict.test` 研究：任何初始化语句失败后必须显式回滚整个开库事务。本轮故障测试在最后的检索事件索引制造冲突，核对之前已执行的新表创建一并回滚，并保持旧实体和原 schema 15。
- 候选/遗漏的一基序号主键本身已提供 `(query_id,ordinal)` 有序索引，不再重复创建相同列索引；这为查询内 keyset 提供结构基础，不代表分页 API 已实现。

`TASK_USER` 的独立查询策略、授权重验、幂等条件比较、状态 CAS、结果发布后不可变、取消恢复与 HTTP 接线属于本项目业务契约，不能归因于 SQLite 测试或用这些来源替代产品验证。

<a id="alpha50-wal"></a>

## alpha.50 的 WAL 读事务

`wal-10.$tn.4` 中，第二个连接 `db2` 执行 `BEGIN` 和第一条 `SELECT`，读到 `{1 2 3 4}`。随后 `db` 提交一行 `(5, 6)`。`.5` 断言同一读事务里的 `db2` 再次查询仍返回 `{1 2 3 4}`，`.6` 断言第三个连接 `db3` 查询得到 `{1 2 3 4 5 6}`。这组断言把可见版本固定在已经开始读取的事务内。[SQLite wal.test 第 495 至 511 行](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/wal.test#L495-L511)

`ExecutionStore.captureDatabaseSources` 为一次查询选中的两个数据库来源开启同一个 JDBC 读事务。记忆先枚举合格记录的位置和长度，再按预算取正文；消息还要读取所属会话的归属、标题及版本。这些查询都使用该事务的连接，避免把旧记忆与捕获途中提交的新消息或新标题组合到一个数据库视图。文件捕获发生在数据库事务开始前，其 `OBSERVED_STABLE_CAPTURE` 和两个数据库来源的 `TRANSACTIONAL_DB_CAPTURE` 分别公布。[事务入口](../../core/src/main/java/dev/agentworkbench/ExecutionStore.java) · [捕获与复核实现](../../core/src/main/java/dev/agentworkbench/ProjectDatabaseSources.java)

项目回归 `bothSourcesObserveOneCallerTransactionAcrossConcurrentCommits` 先由读连接取得可见版本，再通过另一连接修改记忆、追加消息并提交。原读事务捕获到旧记忆与原消息。结束事务后，新捕获反映两项修改。行级测试还验证了改写和删除后的候选，公共入口测试则在停用记忆后从详情、分页和重放读取。各页开启新的读事务，例如在第一页之后停用记忆，后续读取同一候选时仍保留原序号，但只返回 `STALE` 投影。查询头的命中数和覆盖描述发布时的观察，宿主会在每次读取之前核对当前授权。[数据库来源测试](../../core/src/test/java/dev/agentworkbench/ProjectDatabaseSourcesTest.java) · [公共读取测试](../../core/src/test/java/dev/agentworkbench/PublicQueryServiceTest.java) · [账本契约](../retrieval-ledger-contract.md) · [alpha.50 QA](../qa/alpha50-project-query-win32.json)
