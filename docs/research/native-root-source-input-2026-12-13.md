# 普通原生根任务的源码快照输入

2026-12-13。工作台需要在模型调用时说明阶段读取的代码版本、原授权和覆盖范围。阶段开始时可读取的文件与实现写入后的现场可能不同。修复需要实现后的源码，独立审查需要自己的副本。[计划书 5.5](../多Agent智能研发工作台计划书.md#55-检索质量与索引诊断) [SOURCE 分析契约](../source-analysis-contract.md)

## 开源实现与取舍

| 来源 | 上游行为 | 在工作台中的应用 |
| --- | --- | --- |
| [Aider 排序与预算](https://github.com/Aider-AI/aider/blob/5dc9490bb35f9729ef2c95d00a19ccd30c26339c/aider/repomap.py#L668-L706) [按文件定位](https://github.com/Aider-AI/aider/blob/5dc9490bb35f9729ef2c95d00a19ccd30c26339c/aider/repomap.py#L748-L779) | 依照预算选择已排序的标签，再按文件与关注行生成有限上下文。 | 从已授权清单中计数，单文件遗漏和目录缺口按原因合并。模型接收覆盖摘要，排除路径留在核心。 |
| [LlamaIndex 引用片段](https://github.com/run-llama/llama_index/blob/68f8ea390b70e9e9fe97ac4e4bca6d97cc0190eb/llama-index-core/llama_index/core/query_engine/citation_query_engine.py#L217-L234) [检索与合成](https://github.com/run-llama/llama_index/blob/68f8ea390b70e9e9fe97ac4e4bca6d97cc0190eb/llama-index-core/llama_index/core/query_engine/citation_query_engine.py#L285-L304) | 合成回复时沿用标注过来源的节点。 | 将实际发送的 `source` 放入完整 `stage_input`，以同一个摘要核对桥接领取、CLI 会话和阶段证据。 |
| [Codex MCP 完成事件](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/core/src/mcp_tool_call.rs#L834-L843) [事件截断调用](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/core/src/mcp_tool_call.rs#L1207-L1221) [截断实现](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/utils/output-truncation/src/lib.rs#L99-L157) | 事件正文超限时可缩成预览并清除结构化内容。 | 用模型服务实际接收的输入、原回执和生成文件核对消费。CLI 展示事件用于排查调用。 |

以上四份文件按固定提交核对原始字节、SHA-256 和七处行号。另核对本机 Node.js 24.18.0 内置 HTTP 服务源码。默认空闲保活期为 5 秒，计时器另加 1 秒缓冲。本地协议首轮第 5 个请求在上轮响应后约 6 秒遇到 EOF，服务仅记录 4 次到达。时间吻合，关闭连接的直接原因仍待确认。本地模型夹具每轮返回 `Connection: close`，后续工具和检查点耗时可跨过空闲期限。[Node.js HTTP 服务](https://github.com/nodejs/node/blob/v24.18.0/lib/_http_server.js#L1106-L1116) [来源摘要与复验](../qa/alpha77-native-root-source-win32.json)

## 工作台的验证方式

1. 对有 `read` 和 `search` 的普通原生根模型阶段，在原操作派发后捕获一次。每次复读都核对 Worker 领取、原权限、快照与视图。读取回调只核对已登记的事实。
2. 使用有项目源码、仅有解析元数据、仅有可信库三种样本，核对清单中的 `PROJECT/SOURCE` 项、SQLite 视图和实际写出的摘要。撤销领取、收窄权限、作废快照或改变视图后拒绝复读。
3. 由确定性 CLI 触发流水线第一次审查退回。核对设计和实现各自登记的原始 `.ts`，再核对同一根尝试中修复阶段捕获的已修改 `.ts` 与新增 `.tsx`。独立审查只领取审查资料。
4. 两款官方 CLI 通过测试转发启动器访问本地确定性模型，分别校验调查、实现、审查三个阶段的实际消费和最终文件。供应商计费、受管配置以及暂停和重启后的修复续跑另行验收。
