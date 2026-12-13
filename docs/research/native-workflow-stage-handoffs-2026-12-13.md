# 版本化流程中的原生 CLI 节点与交接证据

2026-12-13 · M2 任务 8。API 根任务可以把指定实现节点交给 Codex 或 Claude。每次节点尝试使用独立工作区，后续节点可读取声明的文字交接和授权范围内的祖先文件。根任务负责整合、必要验证和独立审查，最后由用户验收。[计划书](../多Agent智能研发工作台计划书.md) [迭代计划](../m2-iteration-plan-2026-12-04.md)

## 开源依据

核对了以下两个固定提交的四份源文件，逐份复算了字节数、SHA-256 和 Git blob 标识。

- LangGraph 的 `Send` 为目标节点单独指定输入。`PregelRunner.commit` 按任务记录取消、错误、中断和普通结果，还记录成功执行但没有业务写入的 `NO_WRITES`。这为分别核对节点输入、执行结果和文件产出提供了参考。[Send](https://github.com/langchain-ai/langgraph/blob/3a1796ecf072b9f3bb429d5835179c15e92d719a/libs/langgraph/langgraph/types.py#L738-L813) [PregelRunner.commit](https://github.com/langchain-ai/langgraph/blob/3a1796ecf072b9f3bb429d5835179c15e92d719a/libs/langgraph/langgraph/pregel/_runner.py#L575-L615)
- Codex 的 MCP 配置支持必需服务、启动就绪条件、工具清单和通过环境变量提供 Bearer。JSONL 事件分别报告工具条目完成、工具调用结果和整轮终态。这些语义用于判断 CLI 是否确实取得阶段输入。[MCP 配置](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/config/src/mcp_types.rs#L246-L296) [Bearer](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/config/src/mcp_types.rs#L703-L709) [回合与条目事件](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/exec/src/exec_events.rs#L12-L36) [工具结果](https://github.com/openai/codex/blob/68bee04c62461278e97c4b88a9b04770aaa8539b/codex-rs/exec/src/exec_events.rs#L268-L299)

## 本项目的实现选择

1. **逐节点确认接收者。** 新建任务、选择流程和重新开始共用选择器。DSL v1 保留节点定义和依赖，任务用 `nodeRouteIds` 指定接收者。选择原生节点后，预检返回 `nodeRouteDigest`，绑定项目、修改范围、流程版本及摘要、根路由、各节点接收者和额外路由版本。即使两个节点只交换路由，原确认也会失效。保存时复核用户确认的 `allowedRouteVersions` 和摘要，将实际绑定写入任务快照。纯 API 流程沿用原请求格式。[选择器](../../web/src/WorkflowPicker.tsx) [路由与快照](../../core/src/main/java/dev/agentworkbench/WorkflowCatalog.java)
2. **按实际权限运行。** 仅未固定职责路由的 `IMPLEMENT` 节点可改用已启用且符合根锁定的原生路由。任务、职责和节点各层均需覆盖整个隔离工作区的读写范围，三者的授权交集须同时包含读取、搜索和写入。两款原生 CLI 均能搜索文件，缺少搜索授权时只能沿用 API 路由。必要命令由根验证阶段执行，委派和固定 MCP 动作仅供有权使用的 API 节点调用。启用严格系统沙箱时，路由网络策略须为 `ALLOW`。[权限交集](../../core/src/main/java/dev/agentworkbench/AgentPermissions.java) [执行协调](../../core/src/main/java/dev/agentworkbench/WorkflowCoordinator.java)
3. **分别交接文件与文本。** `WORKFLOW_INPUTS` 按权限合并祖先文件。CLI 标准输入只提供通用引导，`stage_input` 核对原执行、Worker 领取、输入准备和祖先证据后，返回逐值脱敏的节点目标、职责指令、实际权限、固定规则与声明输入。命名输入限定自动附带的文字资料，节点也能读取已合并的文件。[阶段输入](../../core/src/main/java/dev/agentworkbench/WorkflowStageInputs.java)
4. **按会话计量并核对证据。** 一次原生尝试按一个 `CLI_SESSION` 计入开发预算，内部请求数、令牌量和费用按未知处理。会话期间占用模型、进程及固定路由容量。完成和复用时核对请求、原 Worker、输入消费摘要、进程终态、证据和结果版本。输出标记 `[NEEDS_EVIDENCE]` 时进入 `WAITING_INPUT`。仅握手或终态无法核实时进入 `UNKNOWN`，阻止自动重放。[节点账本](../../core/src/main/java/dev/agentworkbench/WorkflowLedger.java)
5. **按原尝试处理并发和恢复。** 同一 Worker 可以承载多个会话。原进程和已观察后代均确认退出、管道完整且退出码为零时，缺少终态或输入消费证明的会话独自进入 `UNKNOWN`。复用成功节点时，操作、领取、请求、AgentRun 和尝试必须逐一匹配。任务沿用原职责版本，入队、运行和读取输入时复核职责当前的启用状态及项目归属。[进程收尾](../../core/src/main/java/dev/agentworkbench/ProcessWorkspaceRuntime.java) [接收者核验](../../core/src/main/java/dev/agentworkbench/WorkflowCatalog.java)

## 验证边界

回归样本使用本地测试进程。Codex 节点先写入 `source.txt`，Claude 节点核对前一节点的文件与命名交接后追加第二行，API 节点检查两项成果。样本还覆盖根整合、验证、审查、验收接口、取消、仅握手、待补证据和复用时的来源不一致。[流程交接测试](../../core/src/test/java/dev/agentworkbench/WorkflowNativeStageInputTest.java) [新建与预检测试](../../core/src/test/java/dev/agentworkbench/WorkflowReadinessControllerTest.java)

Windows 官方 Codex 0.177.1 和 Claude Code 2.1.319 通过转发启动器连接本地确定性服务，完成上述文件与文字交接。独立浏览器验收覆盖三种内置模板和双实现节点的草稿、路由互换、过期确认与重启恢复。真实供应商模型和计费、用户凭据环境、跨系统严格沙箱、长时间并发恢复及完整 M2 验收仍需独立验证。[官方 CLI 交接测试](../../core/src/test/java/dev/agentworkbench/OfficialWorkflowNativeStageInputTest.java) [验收记录](../qa/alpha76-native-workflow-stage-input-win32.json)
