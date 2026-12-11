# 真实 CLI 消费阶段输入桥的后续研究

研究日期为 2026-12-11。本文对应有序任务清单第 8 项，性质为源码与官方来源研究，真实兼容性验收状态为未执行。本地实现核对基于提交 `0232ae70bff5cc8ac4ead32500a4058ee3a063e8` 之上的 alpha.71 工作树。alpha.71 的验证结果继续由独立 QA 回执记录。[后续实施计划](../m2-iteration-plan-2026-12-04.md)

本次仅执行本机 CLI 的命令定位及 `--version`，阅读仓库与固定上游源码，抓取官方文档。生产源码、测试、版本号均未修改。登录状态、凭据有效性、模型访问、额度、计费和真实 MCP 连接均保持未验证。

## 当前可直接复用的能力

私有输入桥已经有原调用、领取与固定输入门禁。每次 `RUN` 的 `Invocation` 可创建短期随机 Bearer，保存 token 摘要，并把相对路径与 token 放入私有 Worker 参数。HTTP 线程通过原 `Invocation` 读取，重新核对领取、任务执行、节点尝试、工作区归属、授权及输入摘要。正常收尾、取消、领取失效、只读追加核查和核心重启等边界会使旧授权失效。[ProcessWorkspaceRuntime](../../core/src/main/java/dev/agentworkbench/ProcessWorkspaceRuntime.java) [StageInputMcpRegistry](../../core/src/main/java/dev/agentworkbench/mcp/StageInputMcpRegistry.java)

`WorkflowStageInputs` 已从账本投影声明输入、祖先原证据、节点描述和固定仓库规则，并逐文本值脱敏。现有桥要求实际 `read` 权限覆盖整个工作区，借此避免向窄读取节点交付无法逐项证明来源的根资料。`stage_input` 只接受空参数，不接收模型提供的任务身份。现有固定参数外部 MCP 动作具有另一套来源与预算约束。[WorkflowStageInputs](../../core/src/main/java/dev/agentworkbench/WorkflowStageInputs.java) [StageInputMcpController](../../core/src/main/java/dev/agentworkbench/mcp/StageInputMcpController.java)

原生运行路径已有 CLI 会话软预算、独立 stdout/stderr、Codex JSONL 与 Claude result envelope 的结构化终态处理、PID/出生身份及已观察后代停止核对。Linux 已有可选择的 bwrap 策略。它们可支持后续适配，但现有测试夹具与代码存在仍分别需要真实官方 CLI 运行证据。[原生终态研究](native-cli-receipts-2026-11-21.md) [OS 沙箱协议](../native-sandbox-contract.md)

## 本机外部条件

| 检查项 | 本次实际结果 | 尚未建立的事实 |
| --- | --- | --- |
| Codex 命令定位 | `C:\Program Files\WindowsApps\OpenAI.Codex_26.1201.5006.0_x64__2p2nqsd0c76g0\app\resources\codex.exe` | 桌面发行物与公开 tag 的逐字节对应关系未核对 |
| `codex --version` | `codex-cli 0.174.0-alpha.17`，退出码为 0 | 登录、模型、供应商端点与任务所需参数的实际兼容性未验证 |
| Claude 命令定位 | `C:\Users\Zeng qi he\.local\bin\claude.exe` | 当前本机制品的完整摘要未读取 |
| `claude --version` | `2.1.319 (Claude Code)`，退出码为 0 | 登录方式、Key、订阅额度、模型和任务所需参数的实际兼容性未验证 |
| 当前主机 | Windows，仓库原生沙箱接口对此平台返回 `UNAVAILABLE` | Windows 严格 OS 沙箱的原生阶段验收未建立 |
| 外部访问 | GitHub Git transport 可取得固定 tag 和源码，Claude 官方五份 Markdown 文档抓取成功 | 本次 OpenAI 开发者网页访问遇到 TLS/DNS 错误，Claude 固定 manifest 域名解析失败 |

本次没有读取用户登录文件、Keychain、供应商凭据内容或环境变量值。版本命令成功只证明程序可启动。需要实际模型调用的后续验收仍依赖已授权的路由、凭据、模型可用性和联网条件。现有 Linux 严格策略使用新的私有 HOME，凭据需通过受控会话入口另行传递。[OS 沙箱协议](../native-sandbox-contract.md)

## 固定上游来源及适配结论

### Codex

本次通过官方仓库 `git ls-remote --tags` 解析 `rust-v0.174.0-alpha.17`，tag 对象为 `9b68de713ac181a6680e33b3bb3b58cb79441eaa`，解引用提交为 `097a2c3a077df104c771fd85e4707ed8030b0579`，并实际读取该提交。版本号与本机输出一致，尚无本机二进制摘要绑定。[固定发行 tag](https://github.com/openai/codex/releases/tag/rust-v0.174.0-alpha.17)

| 固定来源 | 本次确认的行为 | 对输入桥的影响 |
| --- | --- | --- |
| `exec/src/cli.rs` 第 64–75 行 | `--ephemeral` 控制会话文件持久化，`--ignore-user-config` 跳过用户 config，认证仍使用 `CODEX_HOME`，`--ignore-rules` 限于用户/项目 execpolicy rules | 新 HOME、配置发现、认证和仓库规则需分别建模。[源码](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/exec/src/cli.rs#L64) |
| `config/src/mcp_types.rs` 第 215–251、291–297、704–715 行 | HTTP 配置支持 `bearer_token_env_var`，支持 `required=true`、`startup_readiness=connection` 和 `enabled_tools` | 可显式注入当前原调用的绝对 HTTP URL、私有 token 环境变量名及 `stage_input` 白名单，并要求实时初始化成功。[源码](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/config/src/mcp_types.rs#L215) |
| `codex-mcp/src/rmcp_client.rs` 第 1193–1225、1469–1500 行 | Bearer 环境变量缺失/空值会失败，初始化参数明确使用 `2025-06-18` | 当前桥支持该协议版本，仍须以实际 HTTP 握手及工具调用验证具体发行物。[源码](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/codex-mcp/src/rmcp_client.rs#L1469) |
| `exec/src/lib.rs` 第 415–420 行与 `config/src/loader/mod.rs` 第 214–300、353–452、467 行起 | exec 的 loader override 设置忽略用户 config 与 rules，系统/云配置、项目层和 managed 层另有加载路径 | 有效配置检查仍须核对额外 MCP、hook、plugin、skill、provider 和项目配置来源。[exec](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/exec/src/lib.rs#L415) [loader](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/config/src/loader/mod.rs#L214) |
| `config/src/merge.rs` 第 113–166 行 | TOML table 递归合并同名键 | 增加 `mcp_servers.workbench_stage` 后，还需核对最终有效服务器集合。[源码](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/config/src/merge.rs#L113) |
| `exec/src/exec_events.rs` 第 286–294 行 | MCP tool item 包含 server、tool、arguments、result/error 和 status | 可从独立捕获的 CLI 输出提取有界 MCP 消费事实，并与核心的原调用记录核对。[源码](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/exec/src/exec_events.rs#L286) |

`required=true` 处理初始化失败，实际输入消费还需成功的 `tools/call(stage_input)` 和对应成果。`--strict-config` 的固定源码说明是拒绝未知配置字段，其职责与配置来源隔离不同。读取范围继续由本次实际策略确认，现有通用只读参数不足以建立窄路径读取授权。[CLI 参数源码](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/exec/src/cli.rs#L39) [权限源码](https://github.com/openai/codex/blob/097a2c3a077df104c771fd85e4707ed8030b0579/codex-rs/protocol/src/permissions.rs)

### Claude Code

官方 tag `v2.1.319` 固定到提交 `0ed94698aa0aeee471465fc9c867c2e8434c4d68`。本次实际读取固定 `CHANGELOG.md`，其中记录了 `--safe-mode`、`--bare`、`--restricted` 和严格 MCP 的行为及修正。公开仓库提供发行记录，核心 CLI 完整源码审计状态仍为未建立。本次当前官方网页用于补充配置说明，网页中注明高于 `2.1.319` 才支持的能力须另行匹配发行版本。[固定 CHANGELOG](https://github.com/anthropics/claude-code/blob/0ed94698aa0aeee471465fc9c867c2e8434c4d68/CHANGELOG.md)

| 官方行为 | 后续候选与约束 |
| --- | --- |
| safe mode 禁用自定义 MCP，部分 managed 配置继续适用 | 当前生产启动参数中的 `--safe-mode` 与 HTTP 输入桥消费存在能力冲突，适配需要独立的桥接配置策略及有效配置验证。[官方配置排查](https://code.claude.com/docs/en/debug-your-config#test-against-a-clean-configuration) |
| bare 跳过自动发现，只连接命令行显式 MCP，hooks 仍被关闭；文件和命令工具需另行限制 | 可研究 `--bare --restricted --strict-mcp-config` 加显式 HTTP MCP，组合兼容性尚未实际执行。[Headless](https://code.claude.com/docs/en/headless#start-faster-with-bare-mode) [CLI](https://code.claude.com/docs/en/cli-reference#cli-flags) |
| restricted 忽略 user/project/local settings，保留 managed 与显式 settings，约束内建文件工具到工作目录及 CLI 自身少数文件 | 首个支持组合需固定 working directory、显式工具清单、managed 策略与实际文件边界，拒绝无法满足的权限组合。[CLI](https://code.claude.com/docs/en/cli-reference#cli-flags) |
| bare 的 Anthropic API 认证使用 `ANTHROPIC_API_KEY` 或显式 helper，claude.ai/Console 登录及 OAuth token 在该模式下不可用 | API Key 路径可作为待验候选，订阅/OAuth 适配继续保留独立状态。本机是否存在这些凭据未检查。[Headless](https://code.claude.com/docs/en/headless#start-faster-with-bare-mode) |
| HTTP MCP headers 支持 `${VAR}`，未设置变量可能保留字面量 | 平台在启动前核对私有 token 存在，使用独立桥变量，并通过受控环境注入实际值。[MCP 环境变量](https://code.claude.com/docs/en/mcp#environment-variable-expansion-in-mcp-json) |
| `--strict-mcp-config` 限制 MCP 来源，`--tools` 限制内建工具，managed MCP 可拒绝动态配置 | 后续以一项私有只读工具为有效 MCP 集合，独立核对内建工具和企业限制，启动拒绝时返回具体阶段原因。[CLI](https://code.claude.com/docs/en/cli-reference#cli-flags) [Managed MCP](https://code.claude.com/docs/en/managed-mcp#servers-passed-with-mcp-config-or-strict-mcp-config) |

当前 `--output-format json` 的终态解析可继续复用。若后续改用 `stream-json` 保存初始化/MCP 过程证据，需为该协议建立独立完整性校验并保留既有 JSON 路径。官方文档说明 invalid flag 在启动前写 stderr，运行中的认证失败则可能作为 stdout result 返回，失败归类需同时保留退出与协议事实。[Headless](https://code.claude.com/docs/en/headless) [现有解析器](../../core/src/main/java/dev/agentworkbench/runtime/NativeCliReceipt.java)

## 当前实现缺口与返回位置

| 位置 | 当前事实 | 最小切片需要的行为 |
| --- | --- | --- |
| `WorkbenchCatalog.saveAgentDefinition` 与 `WorkflowCatalog.routeBlocker` | 动态职责路由与 Workflow 节点均限制 API | 从阶段能力检查中明确原生阶段支持组合，并继续核对职责版本、根锁和额外路由版本确认。创建前原因沿已有 readiness/node blockers 返回。 |
| `WorkflowLedger.queue` | AgentRun 固定保存 `engine=API`、`callUnit=API_REQUEST` | 保存实际引擎与 `CLI_SESSION`。旧 API 记录继续按原语义读取，成功复用核对实际引擎、输入与终态来源。 |
| `TeamCoordinator.Session.stopRequested` | 路由检查会解析 `baseUrl` 并按 API 凭据路径判定 | 运行有效性按引擎与认证策略核对，阶段权限/current 检查与动态父工具可用性分别表达。现有停止与 UNKNOWN 门禁继续覆盖原生路径。 |
| `WorkflowCoordinator.executeNode` 与 `WorkspaceRuntime.runWithMcp` | Workflow 总是传入 session，原生入口拒绝 session 和外部固定 MCP，scope 实参为 `**` | 按固定节点事实识别原生阶段，核对实际根/职责/节点权限交集。原生阶段获取整个存活期的 model/process/route 容量。 |
| `ProcessWorkspaceRuntime.Invocation.openStageInput` | 私有参数只有相对 endpoint 与 token | 核心从实际绑定回环端口建立绝对 URL，固定 origin 与 path 后随原领取传给 Worker。默认端口值不能替代实际监听端口。 |
| `WorkerProcessMain.execute(RUN)` | 未读取 `stageInputBridge`，原生进程环境没有该桥覆盖 | Worker 为本次命令生成显式 MCP 配置及私有环境覆盖，配置中只引用 token 变量名。作用域随原调用收尾并撤销。 |
| `WorkspaceRuntime` 原生参数与 `executeNative` | 原生只显式传 model，普通路径继承非 `WORKBENCH_` 环境；route 的 apiKey 参数只在 API 分支使用 | 版本化认证/配置策略将 provider、model、endpoint 与私有凭据实际绑定。配置继承与宿主环境的有效结果纳入能力证据。 |
| `StageInputMcpController` | initialize、ping、tools/list、tools/call 都先执行读取器，暂无方法级消费回执 | 在成功 `tools/call(stage_input)` 边界记录原 invocation/领取、输入摘要和有界方法事实。握手读取与模型取得工具结果分别核对。 |
| `RequestObservation` 与反思门禁 | API 成功来源、追加只读核查及外部 MCP 来源已有专门校验 | 原生成功按原生终态记录，输入桥消费与成果单独绑定。原生输出含未决证据标记时进入既有阻塞位置，支持组合明确后续核查方式。 |
| `TaskWorkflow` 与节点证据 | 尝试详情已有 state、reason、输入/结果版本及证据按钮 | 原生失败保留节点/尝试、实际 CLI 版本、配置策略、桥消费状态、退出/协议/停止事实，并可由同一尝试入口定位。 |

上述入口均为本次源码静态观察。后续实现优先复用当前 Workflow、领取、资源、进程、预算和证据账本。[WorkflowCatalog](../../core/src/main/java/dev/agentworkbench/WorkflowCatalog.java) [WorkflowLedger](../../core/src/main/java/dev/agentworkbench/WorkflowLedger.java) [WorkflowCoordinator](../../core/src/main/java/dev/agentworkbench/WorkflowCoordinator.java) [WorkspaceRuntime](../../core/src/main/java/dev/agentworkbench/runtime/WorkspaceRuntime.java) [TaskWorkflow](../../web/src/TaskWorkflow.tsx)

## 可推进的最小垂直切片

建议的首个实现目标为 API 根任务串联 Codex 阶段、Claude 阶段和 API 下游核对，原生节点完成当前阶段后交回成果。两种原生适配器各完成一次实际文件修改，随后根任务整合、执行完成约定中的必要验证、独立审查并等待人工验收。首个支持组合限定为经过明确授权的完整独立工作区读写、固定版本路由和内部只读 `stage_input`。所需能力与实际策略不匹配时由 readiness/启动门禁返回具体原因。[原生混合阶段研究](native-mixed-stages-2026-11-19.md)

1. 固定 API 根路由、两种原生路由、职责版本、工作区完整范围和声明输入。为每个原生运行保存实际 CLI 路径/版本、配置及认证策略、`CLI_SESSION` 与原领取身份。当前支持组合继续使用既有硬锁定和额外发送确认。
2. 核心在原模型 operation 派发前建立当前回环绝对地址，并在原 `Invocation` 内生成桥授权。Worker 通过显式配置把该授权映射到一个固定 MCP server，环境覆盖包含本次私有 token。既有 `WORKBENCH_` 环境清理可保留，私有覆盖在清理后注入。
3. Codex 使用固定 HTTP MCP URL、`bearer_token_env_var`、`required=true`、实时 connection readiness 和 `stage_input` 白名单。Claude 使用已匹配发行版本的显式 HTTP MCP 与受控模式组合，所选认证方式必须实际可用。额外配置源与企业限制在此组合的能力检查中给出结果。
4. 原生初始提示提供取输入工具的必要指令。验收样本将一项本次阶段专属的普通业务输入仅通过 `stage_input` 提供，避免提示和工作区副本提前包含同一值。要求真实 CLI 据此形成实际文件成果，核心方法回执、可取得的 CLI 工具事件及最终文件版本共同关联原尝试与输入摘要。
5. Claude 阶段通过声明祖先取得 Codex 的实际版本与原证据，再产生第二项文件成果。API 下游核对接收自己的声明输入，验证原来源与成果。根整合后的必要命令和独立审查绑定最终产物版本。
6. 在运行中取消、桥读取中取消、CLI 明确失败、结构化终态缺失、Worker 断链和核心重开边界验证原状态。退出码、协议终态、已观察后代停止、桥授权和文件现场分别留证，已派发且回执不足的尝试保持 UNKNOWN 并禁止自动重放。

本次选择顺序串联作为最小实现形态，其目的为验证两种真实原生运行器与 API 之间的固定成果交接。模型容量二下多链推进、完整三模式真实任务、供应商故障和长期运行继续按各自退出条件验收。

### 权限、输入及停止门禁

首个支持组合应在扣预算和发送提示前核对完整读取范围、写入范围、CLI 配置能力、私有桥 URL/token、认证策略和沙箱模式。当前 `WorkflowStageInputs` 要求完整读取范围，后续继续按此能力门禁返回。节点所需的外部固定 MCP 动作还依赖原生调用来源适配，当前 API 来源校验需持续保留其约束。

严格 OS 模式要求真实策略 `ENFORCED`。当前 Linux 网络 `DENY` 无法连接模型端点和回环桥，`ALLOW` 具有宿主网络访问能力。后续回执应保存实际网络模式及该边界。Windows/macOS 的严格请求按当前 `UNAVAILABLE` 结果返回，其他受支持策略的范围需要单独说明。[OS 沙箱协议](../native-sandbox-contract.md)

原生 CLI 存活及等待内部 MCP 期间持续持有实际模型/进程/路由容量。根取消、节点超时和 Worker fence 沿原进程身份与已观察后代停止链收尾，停止未确认时保持写入归属及相关 UNKNOWN 阻塞。单个 CLI 会话内部请求量、token 与费用继续按现有软预算口径保存未知值。

### 失败返回位置

| 失败边界 | 用户可定位的位置 | 状态与回执要求 |
| --- | --- | --- |
| 创建前路由、权限或配置组合不支持 | 流程选择已有的节点阻塞原因 | 明确是哪一节点、哪项能力及所选路由版本不满足，零 CLI 会话预算承诺。 |
| CLI 启动前参数、沙箱或认证策略无法建立 | 原节点尝试 reason 与 operation | 保存拒绝阶段和脱敏原因，区分本地预检与实际 CLI 已启动。 |
| 原生 CLI 返回明确失败 | 同一节点尝试与节点证据 | 保存原生终态原因、进程退出、原请求及配置身份，后续依赖保持阻塞。 |
| 必需桥缺失、只握手或工具结果未能取得 | 同一节点尝试与桥消费证据 | 完成门禁要求本次成功消费事实，保留原文件现场和已用会话预算。 |
| 取消、失联、丢回执或停止未确认 | 同一节点尝试、Worker/进程与 UNKNOWN 核对入口 | 根据已观察事实保存 CANCELLED 或 UNKNOWN，原身份与预算可核对，旧授权不可继续使用。 |
| 输入变化、权限撤回或祖先版本变化 | 原尝试 reason、输入来源及固定版本 | 旧授权失效，旧成功证据不得移作新输入版本成果。 |

## 后续验收需要收集的证据

| 范围 | 必要证据 |
| --- | --- |
| 两种官方 CLI 的真实消费 | 各自发行版本、实际受控配置、成功 `tools/call(stage_input)`、原尝试和输入摘要，以及由该输入形成的真实文件版本。 |
| 成果交接 | Codex、Claude、API 的原节点/尝试/证据关联，声明祖先范围和最终整合版本，合同验证、独立审查及人工验收状态。 |
| 权限与配置 | 授权内正常工作、范围不支持时启动前拒绝、额外 MCP/hook/plugin/宿主哨兵边界、managed 策略拒绝原因及凭据脱敏。 |
| 原生故障 | 取消、超时、明确失败、缺终态、丢回执和核心重开后的原身份、停止事实、预算保留、旧 token 失效和零自动重放。 |
| 容量 | 会话实际存活与 model/process/route 资源持有一致，未知停止的恢复释放依赖原身份核对。 |

本轮完成的是上述实现入口、固定来源和外部条件的研究。实际 CLI 的 MCP 消费、真实模型成果、受控认证和跨引擎故障闭环均保留未验收状态。

2026-12-11 23 时的只读复核显示本机 Codex 已更新为 `0.177.0-alpha.2.1`，`codex login status` 返回 1 并明确未登录。Claude 仍为 `2.1.319`，`claude auth status --json` 返回已登录，认证方式为 `oauth_token`，服务为 `firstParty`。复核只保存版本、退出码和认证状态，不保存账户标识或凭据。本次未发起模型请求。该版本变化与认证状态仍需在实际适配和模型调用时再次核对。

## 来源快照记录

Codex 固定源码从官方 tag 的实际解引用提交读取，Claude 固定 CHANGELOG 的本地检出内容为 1,176,779 字节，SHA-256 为 `7c124cc46a362ab85dddb66b6b9b18efef761578def15c761c164447a125ad03`。固定 Git 提交是本文引用源码的版本依据。

以下为本次成功取得的官方网页 Markdown 字节摘要。网页包含后续版本资料，具体能力仍需与选定发行物匹配。

| 官方页面 | 字节数 | SHA-256 |
| --- | --- | --- |
| [CLI reference](https://code.claude.com/docs/en/cli-reference.md) | 53,395 | `78c791020f15f6269b362d4d011f25dd96fad4b5bc4a6ec5a793e965981b6875` |
| [Headless](https://code.claude.com/docs/en/headless.md) | 41,603 | `a8b7b9d67e2d0c4a4d1e5b0efba464f7e115f115ee2564990d84b2d3b30c475a` |
| [Debug your config](https://code.claude.com/docs/en/debug-your-config.md) | 19,644 | `b67b7278ff6316c8b6b9bf22458d3cad8bb358041e34401a8610822084f75c97` |
| [MCP](https://code.claude.com/docs/en/mcp.md) | 191,220 | `8cf7e451a967147f4a596fe9cb67d37fa175afb4f325ba04bbb0a4af635a58d3` |
| [Managed MCP](https://code.claude.com/docs/en/managed-mcp.md) | 48,885 | `259453bf815f874e34fbf810916d52307c6ca863d9075c7b47934c45eaeef336` |
