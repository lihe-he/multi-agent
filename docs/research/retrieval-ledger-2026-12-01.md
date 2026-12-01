# 检索账本：SQLite 约束与迁移取舍

日期：2026-12-01。先复用[已固定的 SQLite 事务研究](source-snapshot-store-2026-11-30.md)，再核对同一上游提交的外键与 STRICT 测试，为 alpha.41 schema 提供设计依据。

## 固定开源来源

SQLite `version-3.50.3` 对应提交 `a4643b451a2941f5e6965ab095d3057bc7cb2222`：

| 原始源码 | 本次读取的 SHA-256 |
| --- | --- |
| [test/fkey1.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/fkey1.test) | `a407aef580644667c06d12db92c5545b6fe44d09061af0b65bde5eba4e9c280c` |
| [test/strict1.test](https://github.com/sqlite/sqlite/blob/a4643b451a2941f5e6965ab095d3057bc7cb2222/test/strict1.test) | `b88a974e7f3f71a2368e87b111a34e0f23d7189ee58b4066e6da12b106ab3ef8` |

两份文件通过 HTTPS 从固定提交读取，原始文件保存于 `.runtime/alpha41-retrieval-schema/oss/`。没有运行上游测试，不声称最新版本、标签签名验证或本机 JDBC 二进制等同于上游源码。

## 应用到本项目

- `fkey1.test` 展示多列外键声明和替换/级联导致外键失败的反例。检索候选使用 `(query_id,snapshot_id)` 复合外键，不能只确认快照存在；项目与任务归属从查询头派生，避免重复保存后出现相互矛盾的身份。当前采用默认删除限制，避免隐式级联抹去结果与事件。
- `strict1.test` 验证 STRICT 表对类型的限制。检索新增表使用 STRICT，使序号与修订保持整数；另加状态、JSON 对象和小写 hex 检查。严格 SQL 类型仍不能证明 canonical 条件或摘要语义正确，后续 Java 写入边界仍须独立验证。
- 事务及语句失败语义沿用前轮固定 `vdbe.c`、`conflict.test` 研究：任何初始化语句失败后必须显式回滚整个开库事务。本轮故障测试在最后的检索事件索引制造冲突，核对之前已执行的新表创建一并回滚，并保持旧实体和原 schema 15。
- 候选/遗漏的一基序号主键本身已提供 `(query_id,ordinal)` 有序索引，不再重复创建相同列索引；这为查询内 keyset 提供结构基础，不代表分页 API 已实现。

`TASK_USER` 的独立查询策略、授权重验、幂等条件比较、状态 CAS、结果发布后不可变、取消恢复与 HTTP 接线属于本项目业务契约，不能归因于 SQLite 测试或用这些来源替代产品验证。
