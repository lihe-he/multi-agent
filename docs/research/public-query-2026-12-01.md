# 公共查询：分页、CAS 与恢复取舍

日期：2026-12-01。本文记录 alpha.45 公共项目文件查询切片采用的固定开源参考、适用边界和未实现范围。参考代码只用于设计取舍，不表示本项目复制了上游实现或通过了上游测试。

## 固定来源

本轮从固定提交读取并保存原始文件，字节数和 SHA-256 记录在 `.runtime/alpha45-open-source-research/sources.json`：

| 项目与文件 | 固定提交 | 字节数 | SHA-256 |
| --- | --- | ---: | --- |
| [Apache Cassandra `QueryPager.java`](https://github.com/apache/cassandra/blob/3e401819480988006d4f20b242c214b0de933ff2/src/java/org/apache/cassandra/service/pager/QueryPager.java) | `3e401819480988006d4f20b242c214b0de933ff2` | 6613 | `367810a1af6e9db664c834e85585e002a2ec1a7cb7c076f26e885de53c8d13c1` |
| [Apache Cassandra `PagingState.java`](https://github.com/apache/cassandra/blob/3e401819480988006d4f20b242c214b0de933ff2/src/java/org/apache/cassandra/service/pager/PagingState.java) | `3e401819480988006d4f20b242c214b0de933ff2` | 21097 | `b4ba877f3aa466530e33d9aec81d4d51e84a5af4f1342fa54c650e7e7308b379` |
| [Temporal `history_engine.go`](https://github.com/temporalio/temporal/blob/873017418f37729b74e6d939f1d77a385914b82d/service/history/history_engine.go) | `873017418f37729b74e6d939f1d77a385914b82d` | 46642 | `4873026b3645b80063203d864504beb51f830030a6603f53ac71b2b36e9a0304` |
| [Temporal `workflow/context.go`](https://github.com/temporalio/temporal/blob/873017418f37729b74e6d939f1d77a385914b82d/service/history/workflow/context.go) | `873017418f37729b74e6d939f1d77a385914b82d` | 57733 | `fbad3bad7ab18de21777d536f2a7c7193381becdab94baf6cd44036eef8f4cfb` |

没有运行 Cassandra 或 Temporal 上游测试，也没有把其分布式存储、服务历史或协议语义当作本项目的验证结果。

## 采用的取舍

- Cassandra 的查询内状态和 keyset 思路对应本项目候选表的 `(query_id, ordinal)` 有序读取：使用 `ordinal > afterOrdinal ORDER BY ordinal LIMIT limit+1`，并把 queryId 绑定在请求路径中。当前游标是明文 ordinal，不能跨查询复用，也没有声明为不透明公共 cursor；每页限制 1—100 条。
- Temporal 的状态/历史边界对应本项目的 revision、expected state 和 authority digest CAS。状态更新与事件、快照、候选、遗漏和终态摘要在同一个 SQLite 事务内提交；冲突不覆盖已写入证据。核心重开只把未终结查询标为 `INTERRUPTED/CORE_REOPENED_NO_REPLAY`，不会自动重放文件捕获。
- 本项目保留简单的同步服务边界，不照搬分页令牌序列化、分布式一致性协议或 Temporal 的工作流历史服务。文件捕获仍是锁外、观察到的稳定读取；发布和读取前需要宿主事实锁内授权复核。

## 未由参考来源证明的内容

开源来源不能证明本项目的授权解析、文件 realpath 身份、`LOCAL_OWNER` 认证、项目范围过滤、manifest 摘要、SQLite JSON 形状校验或 HTTP 路由。它们由本项目源码和 alpha.45 回归单独验证。MCP/TASK_USER、异步队列/取消、memory/session、上下文选择与真实模型绑定、诊断 UI、反馈、语义检索和 144 次评测仍未交付。
