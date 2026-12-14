# 修复轮次恢复与原生阶段配置

计划书第 11.2 节要求每轮修复后重新验证和复审，自动修复最多两轮。首次修复请求在排队或预算检查时可能停止。恢复需要分别回答三个问题。哪个阻断结论触发了本轮，工作区是否仍对应原输入，模型请求是否已计入根预算。[计划书](../多Agent智能研发工作台计划书.md) [派发协议](../task-dispatch-contract.md#待发修复与预算)

## 按原任务恢复

LangGraph 按任务和中断顺序匹配恢复值，节点从开头执行，成功写入可在恢复时复用。工作台将业务轮次和运行尝试分别记录。一次预算拒绝可以对应一次零调用的尝试，之后仍可处理原轮次的原问题。[中断顺序](https://github.com/langchain-ai/langgraph/blob/3a1796ecf072b9f3bb429d5835179c15e92d719a/libs/langgraph/langgraph/types.py#L908) [恢复时匹配任务](https://github.com/langchain-ai/langgraph/blob/3a1796ecf072b9f3bb429d5835179c15e92d719a/libs/langgraph/langgraph/pregel/_algo.py#L615) [复用写入](https://github.com/langchain-ai/langgraph/blob/3a1796ecf072b9f3bb429d5835179c15e92d719a/libs/langgraph/langgraph/pregel/_loop.py#L686)

Temporal 在同一次更新中提交工作流状态和相应事件。工作台使用两次有明确业务含义的 SQLite 事务。第一次保存未通过的验证或审查结论、待发轮次及事件。第二次在首个匹配请求计费时移除待发安排。已领取动作缺少收尾回执时，用户先核对原执行结果。两次事务之间追加的等待回执可供核对，修复仍读取安排时的证据范围。[关闭事务](https://github.com/temporalio/temporal/blob/873017418f37729b74e6d939f1d77a385914b82d/service/history/workflow/context.go#L1045) [持久化](https://github.com/temporalio/temporal/blob/873017418f37729b74e6d939f1d77a385914b82d/service/history/workflow/context.go#L1111)

审查问题和失败证据可能位于长历史末尾。交接超过 70,000 字符时优先保留阻断问题和最近失败，各选至多八条，长字段保留首尾。转义后仍超长时按整条缩减。摘要核对使用原交接内容，账本保留完整证据。

## 核对原生阶段的配置来源

Codex 0.177.1 对用户层和项目层分别决定是否加载，TOML 表按键递归合并。命令行指定一个 MCP 服务器时，其他来源仍可能提供服务。阶段桥继续使用 `--ignore-user-config`、`--ignore-rules` 和显式工具清单，并通过 `--disable` 分别关闭 `plugins`、`apps` 和 `hooks`。[配置分层](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/config/src/loader/layer_selection_tests.rs#L37-L132) [合并规则](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/config/src/merge.rs#L113-L166) [开关解析](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/cli/src/main.rs#L953-L998) [插件加载](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/core-plugins/src/manager.rs#L1097-L1100)

Claude Code 2.1.319 的 `--restricted` 和 `--strict-mcp-config` 分别约束设置与 MCP 服务。插件还可以从环境目录加载。阶段桥在探测和实际执行前移除子进程继承的 `CLAUDE_CODE_PLUGIN_DIRS` 与 `CLAUDE_CODE_PLUGIN_SEED_DIR`。两款 CLI 均在扣费前校验完整帮助输出中的选项声明，避免把说明文字中的选项名当成能力证明。[限制模式](https://github.com/anthropics/claude-code/blob/0ed94698aa0aeee471465fc9c867c2e8434c4d68/CHANGELOG.md#L4149) [严格模式](https://github.com/anthropics/claude-code/blob/0ed94698aa0aeee471465fc9c867c2e8434c4d68/CHANGELOG.md#L4279) [插件目录](https://code.claude.com/docs/en/plugins/loading.md) [环境变量](https://code.claude.com/docs/en/env-vars.md)

Windows 官方 CLI 测试分别在临时用户目录和项目中声明额外的本地 MCP 服务。每款 CLI 的调查、实现、审查均消费了对应阶段输入，额外服务收到零个请求。验证使用测试启动器和本地确定性模型。系统受信项目、受管配置、实际供应商和官方 CLI 在严格操作系统沙箱中的运行仍需独立验收。[Windows 验收](../qa/alpha78-pending-repair-win32.json)
