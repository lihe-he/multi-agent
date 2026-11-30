# SOURCE 元数据存储：固定 SQLite 来源与实现选择

日期：2026-11-30。研究用于 alpha.36 私有元数据存储，不能替代测试或完整检索产品验收。

## 固定开源来源

读取 SQLite 官方仓库历史标签 `version-3.50.3` 对应提交 `a4643b451a2941f5e6965ab095d3057bc7cb2222` 的以下原始文件，均取得 HTTP 200。没有运行 upstream 测试，不声称最新版、标签签名验证、本机安装库字节等同或完整供应链证明。

| 固定源码 | 原始响应 SHA-256 |
| --- | --- |
| [src/vdbe.c](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/src/vdbe.c) | `a183360a9e81d54b388d833da436943c14d49398b6f4812ffcc0859792c5000e` |
| [test/triggerC.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/triggerC.test) | `85deb33e69f773b762bf0631d083a1f89c419bd8dc87b4be08a2749b3ebc0e29` |
| [test/trans.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/trans.test) | `372c4b5533b02c6e32232878a3468df12c1be6e281393f4fb3968428261ef19e` |
| [test/conflict.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/conflict.test) | `7fa79fcb4b02685a1f422bd0d4f54907e2368ec497cacb567fd7a923facd869f` |

原始下载、回执与研究记录保存在 `.runtime/alpha36-source-store-20261130/oss/`，索引为 `downloads.json`、`conflict-download.json` 和 `research-notes.json`。另核对官方 [Transaction](https://www.sqlite.org/lang_transaction.html) 与 [ON CONFLICT](https://www.sqlite.org/lang_conflict.html) 文档，作为语义说明，不把在线文档当作固定版本测试执行。

## 应用到本项目的选择

1. `conflict.test:44–68` 对比 INSERT/FAIL/ABORT 与 OR ROLLBACK，前者保留同事务更早语句的写入；`vdbe.c:4024–4032` 也描述 statement transaction 仅撤销当前 VDBE 的改动。因此准备流程不能把任一 SQL 语句异常当成整个事务已回滚，必须显式 rollback capture 更新、snapshot 插入和事件。
2. `vdbe.c:3956–3997` 的 `OP_AutoCommit` 区分失败与完成，commit 仍可能遇到活跃写入或 halt 相关错误。应用只有观察到 JDBC `commit()` 正常返回才报告 PREPARED；异常后的状态需要按 UUID 核对，不自动重放捕获。
3. `triggerC.test:109–123` 用 `RAISE(ABORT)` 注入失败并检查原行保留。本项目在 snapshot INSERT 和事件 INSERT 上分别设置实际 SQLite trigger，确保 capture UPDATE 已进入事务后再失败，检查全部记录回滚。仅用重复 snapshotId 可能在较早的唯一约束处失败，不能证明这两个后续边界。
4. `trans.test:199–233` 记录无事务 COMMIT/ROLLBACK 和嵌套 BEGIN 错误，支持明确控制事务生命周期；本轮没有增加嵌套事务。
5. `vdbe.c:4010–4032` 的事务针对指定数据库。由此作有限推论：应用另写的对象文件不自动参与 SQLite 事务。下一捕获服务应先完成对象写入和核验，再公布 DB 引用；未登记对象只能是不可消费的 orphan，不能声明 DB 与文件系统整体原子发布。

本轮严格 manifest 结构、canonical JSON 和 coverage 计数来自本项目私有契约，不把这些规则归因于 SQLite。两个非作者审查问题——lookup 与 CAPTURED 记录矛盾、OMITTED 缺少原因——均加入针对性门禁与回归；真实结果以[QA 回执](../qa/alpha36-source-store-win32.json)为准。
