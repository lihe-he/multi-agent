# API 上下文压缩来源与取舍

日期：2026-11-28。此研究服务于 alpha.33 的单次 API AgentRun 上下文压缩。只参考开源项目的设计边界，未复制实现、未增加运行时依赖，也未运行上游测试。固定提交由 `git ls-remote` 取得，以下原始文件已实际读取；字节数、SHA-256 和 Git blob SHA-1 按下载原字节独立计算。

| 固定来源 | 实际观察与本项目取舍 | 原文件核验 |
| --- | --- | --- |
| [OpenCode `packages/core/src/session/compaction.ts`](https://github.com/anomalyco/opencode/blob/eeeeaa0db3c18567bccbd2fca68b9cc6fe6227ee/packages/core/src/session/compaction.ts)，提交 `eeeeaa0db3c18567bccbd2fca68b9cc6fe6227ee` | 区分压缩触发和结果，以结构化检查点交接目标、进展及未决状态，并将摘要与保留的近期尾部组合。其背景摘要可以先生成后应用，保留尾部引用和失败次数边界。本项目借鉴显式检查点与先准备后应用的边界；不实现后台预计算、原生供应商压缩、其 Token 预算算法或自动重试。 | 63,655 字节；SHA-256 `899fb63ccacf59c5c06bb56912250266ffc64f4f8b5f504955ef85ba8660e83e`；blob `eac9415231c91926315e35515d612f7814f99b51` |
| [LangGraph `libs/prebuilt/langgraph/prebuilt/chat_agent_executor.py`](https://github.com/langchain-ai/langgraph/blob/3e3dbd42c5329dd404669ccd923c005c814bee3a/libs/prebuilt/langgraph/prebuilt/chat_agent_executor.py#L243)，提交 `3e3dbd42c5329dd404669ccd923c005c814bee3a` | `_validate_chat_history` 要求每个 AI tool call 都有对应 ToolMessage，并在模型调用前验证历史；执行器另提供 `pre_model_hook`。本项目借鉴请求前检查与工具调用/回执成组保留，不截出半组工具历史；没有引入 LangGraph 执行图、检查点存储或 hook 依赖。 | 39,780 字节；SHA-256 `48a3a452efd8f705203fd7c2d900a61c495f5b22162a8e9c16619c5cfbe04867`；blob `0814d8eb3cb0f7164eff44ca4f89d62305095f48` |
| [Aider `aider/coders/base_coder.py`](https://github.com/Aider-AI/aider/blob/5dc9490bb35f9729ef2c95d00a19ccd30c26339c/aider/coders/base_coder.py#L163)，提交 `5dc9490bb35f9729ef2c95d00a19ccd30c26339c` | 切换编辑格式时尝试摘要既有历史；摘要失败捕获 `ValueError`，保留原消息并告警。本项目借鉴失败不能覆盖原上下文，采用更保守的停止后续请求策略；不沿用上游在该路径继续发送完整历史的行为。 | 86,302 字节；SHA-256 `04a7b38c4f1d2b1684ac958f40bcd81a28b00139eae88afed59d2c970bef1ee1`；blob `56613782b02e756085d930554b8f9deeadeebb28` |

来源检索遇到 GitHub REST 未认证速率限制，故固定身份通过 Git 协议取得，文件通过固定提交的 raw URL 读取；OpenCode 旧猜测路径 `packages/opencode/src/session/compaction.ts` 返回 404，随后通过固定提交树确认现有 `packages/core/src/session/compaction.ts`。这些读取与摘要核验只证明研究来源，不代替产品验收或上游兼容性测试。

## 本项目自行规定的策略

当前产品没有可累计用户对话的完整 transcript。99 轮按单个 API AgentRun 中通过协议校验的成功 assistant 响应轮计数，一轮包含全部工具调用和回执；不跨运行、父子 Agent 或 Workflow 节点合并，CLI 内部轮次继续不可观测。每次下一普通模型请求前先纳入可用团队收件箱，再检查 99 轮或序列化消息 1,000,000 个 UTF-8 字节的提前阈值；1,500,000 字节为硬上限。轮数、字节值及最多 8 个近期完整轮均是本项目政策，并非上游默认值或模型 Token 窗口声明。

摘要采用固定 JSON 结构，分别保存目标、要求、决策、完成项、进行项、阻塞、失败、未知、未决和下一步。除目标字符串外，每项事实必须引用当前 AgentRun 中更早且成功的普通请求身份；允许集合在当前运行内累计，不把压缩请求当作新事实来源。引用使原记录可定位，不保证模型自然语言摘要完全正确，也不将文件或工具输出提升为授权指令。原系统规则和完整初始任务目标直接保留，摘要只作为 assistant 资料，近期工具历史按完整组保留。

摘要请求使用原固定路由、观察器和预算事务，消耗一次根预算、一次 AgentRun 调用与可观测用量，不增加响应轮；成功应用后才重新累计周期。新根任务默认总预算 128、验证与独立审查预留 6；定义和 Workflow 节点单次 `maxCalls` 默认 8、允许 1–1000，不改既有明确额度，也不扩大根预算或后代预留权限。

请求传输终态与摘要应用终态分开：`PREPARED` 表示来源已保存但未确认应用，`APPLIED` 表示通过校验并保存应用结果，`FAILED` 保留明确失败，`UNKNOWN` 保留缺少可证明结果。成功模型响应不自动证明摘要已应用。摘要校验或应用失败、取消、预算不足、传输未知、超限及缺少完整工具组时，保留原上下文并停止后续普通请求；不自动重放、退款或抹掉原成功工具事实。完整字段及生命周期见[模型请求协议](../model-request-contract.md#api-上下文压缩)。

## 验证边界

实现应覆盖 98/99 轮边界、多次成功压缩后的重新计数、字节提前触发、团队消息纳入后的请求前检查、完整工具组保留、同运行成功普通来源限制、摘要传输成功但校验失败、应用回执缺失、取消、预算不足及 UNKNOWN 后零后续派发。持久层还需核对重开后的摘要状态与终态不可覆盖；界面需分别呈现原请求状态与摘要应用状态，并保持脱敏纯文本。实际执行结果、首次失败与准确提交的 CI 以[实施与验收记录](../implementation-status.md)及本轮 QA 回执为准，本文不将待验场景写作已通过。
