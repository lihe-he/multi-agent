# 多 Agent 智能研发工作台

面向本地 Git 项目的桌面研发工作台。产品规划见[计划书 1.2](./docs/多Agent智能研发工作台计划书.md)与[后续任务清单](./docs/m2-iteration-plan-2026-12-04.md)，当前实现与验证范围见[实施与验收记录](./docs/implementation-status.md)。

平台使用 Java 21、Spring Boot、SQLite、React、TypeScript 和 Electron。任务在独立工作目录中执行，验证和审查记录绑定代码版本，最终由用户验收。验收操作记录用户决定，不会自动提交、推送或改写原项目。

当前工作版本为 **0.2.0-alpha.115**。终端输出发布队列达到 64 项时，读取线程等待空位，按原顺序交付已落盘的片段。Windows 双项目混合负载持续 20 分钟，35,004 个片段共 7,122,049 字节全部发布并经 HTTP 续读核对。原始文件封存后，核心确认完整输出还需约 155 秒。[验证记录](./docs/qa/alpha115-terminal-backpressure.json)

任务详情在离开页面时取消在途读取，同一页面恢复后按已确认游标续读，保留活动筛选和最近 500 条记录。读取失败会显示原因，恢复后更新任务状态。[详情读取与恢复](./docs/task-dispatch-contract.md#任务详情读取与恢复)

在「验证与审查」中展开必要检查，可以对照原命令的基线输出、文件版本和环境信息，查看原有失败、可能新增回归或同版结果不一致。每次检查保留独立回执，供回查和导出。[基线对照](./docs/task-dispatch-contract.md#基线对照)

同一任务在原执行或重新验证后，同一版本和相同记录环境的检查出现相反结果时，最多追加两次复现。核心分别核对每次执行、派发、写入租约和 Worker 原始回执。详情显示追加序号、原检查编号与命令耗时，重新验证与重启后继续累计已用次数。必要验收沿用原始检查和同版本历史失败。[有限复现](./docs/task-dispatch-contract.md#有限复现)

独立审查会单独列出必要命令涉及的文件、测试、构建脚本、检查配置和识别到的断言变更。审查者须逐文件说明原检查如何保留或加强，详情可以查看原始依据。缺少依据时，任务等待处理。[验收检查变更](./docs/task-dispatch-contract.md#验收检查变更)

同一版本在首次检查和两次修复后得到相同的失败结果时，任务详情会显示「重新规划」。可以逐条打开三次原始证据，核对下一步需要补充的依据。任务等待用户决定，原修复次数与预算继续保留。[重新规划](./docs/task-dispatch-contract.md#重新规划)

需求取消、关键前提变化、方案失效或多次尝试没有新证据时，可在详情中选择「停止投入」。运行中的任务先暂停，核对现场后再保存原因和恢复条件。尚未执行的草稿可直接保留计划并结束。[停止投入](./docs/task-dispatch-contract.md#停止投入)

任务暂停、等待输入、执行失败或待验收时，也可选择「部分交付」，写下已确认事实、失败尝试、未解决问题、现有成果和恢复条件。保存后原任务结束，仍可查看证据和导出补丁。首页的「已验收交付」只统计已通过人工验收的完整任务。[部分交付](./docs/task-dispatch-contract.md#部分交付)

新建任务时，填写与本项目已有任务相同的目标，可直接打开原任务核对进度、审查记录或已验收成果。若另一窗口抢先建好计划，当前表单会保留已填约定和所选资料。[相同目标的处理](./docs/task-dispatch-contract.md#相同目标的处理)

勾选「带入当前未提交修改」时，任务副本和独立审查副本会按当前文件名保留已暂存的重命名，也能处理文件与同名目录互换。若 Git 遗漏了本地修改，工作台会在准备阶段提示核对。[带入未提交修改](./docs/workspace-selection-contract.md#带入未提交修改)

新建固定 API 圆桌后，打开「验证与审查 → 汇总取舍与分歧 → 按提案对照质疑」，可以逐条查看汇总者采纳、驳回了哪些质疑，哪些仍待核实。补答遗漏的初稿意见单独保留，便于对照原文和后续验证结果。[逐项取舍](./docs/task-dispatch-contract.md#逐项核对汇总取舍)

在「仓库整合」中选择 `openapi.json` 的文件或代码块，可查看哪些请求会遇到更严的限制，哪些响应可能超出旧客户端的接受范围。预警标明操作、参数或字段位置，便于在采纳前核对调用方。[接口边界预警](./docs/repository-integration-contract.md#接口边界预警)

在固定 API 圆桌的「验证与审查 → 汇总取舍与分歧 → 按提案对照质疑」中，可以查看各条引用对应的改前命令或文件，展开质疑者的读取回执。多次引用同一来源时，工作台会提示独立验证。文件内容相同的副本按一种内容计数，读取记录仍按路径核对。[圆桌来源核对](./docs/task-dispatch-contract.md#核对质疑者的读取回执)

核心重启后，在「资源与设置 → 执行节点与仓库 → 旧进程核验」查看原 Worker 和 MCP 进程。Linux 上若两次观察的出生时间有整秒差，工作台会核对开机标识、命名空间和启动时钟计数，并显示两份时间。旧记录的证据不足时，请先核对原进程，待其退出后重新核验。[进程恢复](./docs/process-recovery-contract.md#linux-跨进程身份核验)

使用 API 路由新建任务或编辑每日计划时，可以在「实施与修复的文件步骤」中指定先读哪些资料、再改哪些文件。每轮修复都从第一步重新读取。任务详情会列出原请求和文件操作编号，方便逐步核对。[固定文件步骤](./docs/file-version-contract.md#固定文件步骤)

API Agent 重复提交相同内容时，工作台保留原文件和读回执，在文件操作记录中显示「内容相同，已跳过写入」。若文件已被别人改动，工作台会提示版本冲突。[文件版本与操作回执](./docs/file-version-contract.md#覆盖新建与删除)

在「验证与审查」展开圆桌汇总的「按提案对照质疑」，可逐项核对各角色的意见、缺项和共用来源。使用本机 Ollama 时，超长单段文本的补答会显示生成上限和实际长度。[按提案核对质疑](./docs/task-dispatch-contract.md#按提案核对质疑)

在仓库整合队列选择 SQL 迁移文件或代码块后，可查看删表、清表、列类型和约束变化。若脚本同时新增外键和删除旧表，只选择外键所在代码块，预览会按所选内容提示外键风险。解析不完整时，队列会列出需要人工核对的文件。确认采纳前可查看所选组合的验证与独立复审结果。[整合预警](./docs/repository-integration-contract.md#所选组合的语义预警)

使用本机 Ollama 的 API 路由新建固定圆桌后，工作台会为只读补答生成 JSON Schema。例如只需精简第二个文本值时，模型只需返回对应的文本字段。补答沿用本次运行和开发额度，初稿和补答可在「验证与审查」中对照。[本机 Ollama 的圆桌补答](./docs/task-dispatch-contract.md#本机-ollama-的圆桌补答)

结构化正文中有文本超过每段上限时，工作台会标出需要精简的文本，保留其他字段与类型。若模型重答时改动了原来的金额或判断值，「验证与审查」会显示初稿正文和拒绝原因。[圆桌结构化正文](./docs/task-dispatch-contract.md#圆桌结构化正文)

如果质疑只缺第二份提案的引文，平台会请模型补交 P2，保留其余两份意见和正文。在「验证与审查」查看「请求补充」，展开「补充字段原文」可对照初稿。汇总缺少某条取舍理由时也能单独补答。[圆桌按缺项补答](./docs/task-dispatch-contract.md#圆桌按缺项补答)

在目标中单独写一句「每段限 150 字。」可启用圆桌正文长度检查。确认任务前核对上限，运行后在「验证与审查」查看最长段落。展开「可用原件」可查看哪些提案共用了同一份检查或文件。[圆桌限字与共用来源](./docs/task-dispatch-contract.md#圆桌限字与共用来源)

在「团队与副 Agent」中展开「查看实际权限与来源」，可核对副任务的读取、检索和写入条件。父运行调用过 `wait_agent` 时，面板会列出收到的证据编号、结果版本及对应请求。[副任务路径与等待回执](./docs/task-dispatch-contract.md#副任务路径与等待回执)

在任务的「验证与审查」中展开「实施答复」或「修复答复」，可以查看同次执行、同版文件的平台检查。展开命令可核对原始输出、证据编号、答复时间和平台确认时间。交付 ZIP 的 `verification-timeline.json` 保留逐条对应关系。[答复与平台检查](./docs/task-dispatch-contract.md#答复与平台检查)

在已验收任务的「仓库整合」页勾选文件，或打开「查看内容与选择代码块」勾选部分改动。预览会按本次选择提示接口移除、新增必填项、配置键或类型变化、枚举缩减、数据库迁移版本冲突和 npm 依赖声明不一致。覆盖不足时，页面会列出具体文件与原因。[语义预警范围](./docs/repository-integration-contract.md#所选组合的语义预警)

点击「验证所选组合并独立复审」。Worker 会在独立副本中组合最新目标和所选成果，执行原约定的必要命令并复审。通过后即可确认写入原项目。分批采纳时，每批都绑定自己的验证版本，剩余文件和未选代码块留在队首。[仓库整合队列契约](./docs/repository-integration-contract.md)

**alpha.80 同版基线与逐轮团队工具**

在流水线、圆桌和主副任务中，获得全工作区读取权限的根阶段可以查看与当前输入版本一致的必要检查结果，用它核对修改前的实际行为。独立审查单独取证。主副任务每轮按开发预算、委派上限和直接副任务状态更新可用工具。[基线与团队工具](./docs/task-dispatch-contract.md#根阶段的基线与团队工具)

**alpha.79 独立审查必读文件**

选择 API 根路由后，新建任务和定时计划都可以填写「独立审查必读文件」。每行填写一个项目相对路径，最多 12 个。可以指定需求、实现和验证脚本。审查者漏读时，平台会提示一次，仍有缺项时任务等待输入。验收时会再次核对文件版本、读取记录和每条验证命令的原始结果。[验收规则](./docs/task-dispatch-contract.md#独立审查必读文件)

**alpha.78 恢复待发修复**

验证失败或独立审查退回后，如果预算不足或任务在发出首个修复请求前暂停，可在任务详情的“恢复与继续”查看待发轮次和原因。按需调整预算，再选择“核验并继续”。核心重启后仍可处理原问题，自动修复最多两轮。[恢复与预算](./docs/task-dispatch-contract.md#待发修复与预算)

工作区或授权发生变化时，选择“重新验证当前成果”，再继续任务。历史证据、已用轮次与调用消耗保留。Windows 上已用生产 Web、Edge 和实际核心验证调额、重启续跑、独立复审与验收。两款原生 CLI 的暂停和预算耗尽场景使用确定性夹具。[Windows 验收](./docs/qa/alpha78-pending-repair-win32.json) [Linux 验收](./docs/qa/alpha78-pending-repair-linux.json)

**alpha.77 原生根任务的源码快照**

使用普通 Codex 或 Claude Code 根任务时，具备读取和搜索权限的模型阶段可通过 `stage_input.source` 查看 TypeScript 快照、项目源码数量和覆盖缺口。需在核心配置可信的 Node、分析脚本、编译器和标准库。配置缺失时，阶段会收到明确的不可用原因，可在授权范围内核对实际文件。[运行时配置](./docs/source-analysis-contract.md#显式运行时配置)

实现过程中复读同一阶段的输入仍指向开始时的版本。审查退回后，修复阶段会重新捕获已修改和新增的源码。独立审查使用单独副本。两款 Windows 官方 CLI 在本地确定性模型服务上完成根任务和混合工作流，修复重捕获由确定性 CLI 夹具验证。[Windows 验收记录](./docs/qa/alpha77-native-root-source-win32.json) [Linux 验收记录](./docs/qa/alpha77-native-root-source-linux.json)

**alpha.76 混合工作流**

新建任务时先选 API 根路由和已发布流程，再为符合条件的实现节点选择 Codex 或 Claude Code。确认页会显示各节点的接收路由和声明输入。任务、职责和节点都须允许读取、搜索和写入整个隔离工作区。更换流程版本和重新开始也可重新选择节点路由。[流程协议](./docs/workflow-contract.md)

实现节点通过 `stage_input` 取得授权资料，还可以读取已合并的上游文件。根任务负责整合、验证和独立审查，最终由用户验收。Windows 官方 Codex 0.177.1 和 Claude Code 2.1.319 已通过本地确定性服务完成同一任务的文件与文字交接，API 节点核对两份成果。生产 Web **739/739** 通过，实际浏览器与核心联测覆盖三种内置模板、路由互换和重启恢复。[alpha.76 验收记录](./docs/qa/alpha76-native-workflow-stage-input-win32.json)

**alpha.75 历史结果**

普通 Codex 或 Claude Code 根任务的调查、实现、修复和独立审查等阶段通过 `stage_input` 获取本次授权的目标、完成约定、上下文和交接。CLI 的标准输入只提供固定引导。阶段成功需要本次资料消费回执，原任务取消或领取到期后授权失效。[实施记录](./docs/implementation-status.md)

官方 Windows Codex 0.177.1 和 Claude Code 2.1.319 分别通过本地确定性服务完成调查、写入、验证、独立审查和验收。Windows 定向 **20/20** 通过，Linux 定向 59 项中 56 通过、3 项 Windows 专属跳过。同源隔离打包的 JAR 通过 **41/41** 项本地协议验收。提交 `55ae1ec` 的 Ubuntu、Windows、macOS 作业全部成功。本机完整核心验证 2,114 项中 2,067 通过、11 失败、36 跳过。[alpha.75 QA](./docs/qa/alpha75-native-root-stage-input-win32.json) [三平台 CI](https://github.com/lihe-he/multi-agent/actions/runs/49083505404)

**alpha.74 历史结果**

第 08 批定向 **71/71** 通过，包含官方 Windows Codex 0.177.1 消费阶段输入并经 shell 写入目标文件、实际 Worker 中 Codex/Claude 协议夹具的两个取消场景，以及实际 stdin 字节、摘要和预览核对。官方测试通过转发 launcher 连接本地确定性 Responses provider，Windows `unelevated` 配置下文件内容及 shell 未继承桥令牌的断言通过。[alpha.74 QA](./docs/qa/alpha74-stage-input-bridge-win32.json)

完整核心 `verify-02` 于 2026-12-13 09:59:26 至 11:43:05（UTC+08:00）自然结束，退出码 1，**2,058 项中 2,021 通过、2 失败、1 错误、34 跳过**，336 项输入在执行期间保持。随后仅修正 Windows 测试夹具转发和 Worker 取消回调测试预期，完整重跑两个受影响测试类为 **70 项中 69 通过、1 跳过、零失败和错误**。按原用例身份组合两批报告覆盖 143 个测试套件、2,058 项，其中 2,024 通过、34 跳过。审计明确记录 `fullVerifyPassed=false`、`singleCompletePassingRun=false`、`cleanBuild=false`，原失败和中断记录继续保留。[alpha.74 QA](./docs/qa/alpha74-stage-input-bridge-win32.json)

最终 `mvn -DskipTests package` 成功，JAR 的 461 个应用条目与原全量归档的生产编译产物及当前 classes 逐字节一致。同一最终 JAR 的本地 HTTP/实际 Worker/API Workflow 验收 **41/41** 通过，运行前后摘要相同，烟测与核心均自然退出码 0。生产 Web 构建、版本和差异检查通过，范围内生产代码审查未发现阻断。[alpha.74 QA](./docs/qa/alpha74-stage-input-bridge-win32.json)

alpha.74 提交 `c68cb25` 的 GitHub Actions Run `49065076073` 失败。Ubuntu 必需沙箱测试 24 项通过、1 项失败，取消用例未抛出预期的 `ExecutionException`，后续核心验证跳过。Windows 核心 2,058 项中 2,026 通过、1 失败、31 跳过，Claude 取消用例预期 `CANCELLED`，实际为 `UNKNOWN`。macOS 作业成功，核心 2,015 项通过、43 项跳过。[alpha.74 CI 回执](./docs/qa/alpha74-ci-c68cb25.json)

流程根任务、默认节点、固定 MCP 动作和 SOURCE 工具查询使用 API。真实供应商、父 CLI 的最终有效配置和完整 M2 仍待验收。严格 OS 路由由有效 `ENFORCED` 外层包装实施权限，官方 Windows CLI 样本的 `strictOsSandboxValidated` 为 false。[沙箱协议](./docs/native-sandbox-contract.md)

alpha.71 沿 T32 增加 v4 职责候选的固定 MCP 试运行。任务详情可明确重新授权固定动作，候选对话框可选择、预览并真实调用本次动作，再核对原结果和完整收尾后发布。原根动作身份、累计预算、模型工具来源和 UNKNOWN 门禁共同约束执行。最终生产 Web **729/729**、最终 JAR 的 HTTP/STDIO 生产浏览器 **19/19**、Markdown HTTP **24/24**、完整原协议集成 **41/41** 与修正后核心兼容定向 **7/7** 通过。alpha.71 准确提交的三平台 CI 暴露 standalone 烟测缺少 v4 `mcpActionKeys` 字段，alpha.72 已修复并在新生产 JAR 上完成本机 standalone 生命周期验收。完整核心测试与准确 alpha.72 提交三平台 CI 仍待验证。完整 T25/T26、T32 与 M0–M3 退出仍未完成，M0–M3 为 **0/4**。范围、原失败和后续工作见[alpha.72 QA](./docs/qa/alpha72-standalone-ci-followup-win32.json)、[实施记录](./docs/implementation-status.md)与[后续实施计划](./docs/m2-iteration-plan-2026-12-04.md)。

alpha.66 的 Workflow 固定 MCP 依赖降级与受控恢复区分确认未发送的服务离线、已确认业务失败与 UNKNOWN；仅阻塞依赖分支，必要门禁保持，未发送离线动作可按原身份恢复，未知副作用禁止自动重放，详见 [MCP 任务固定动作接口](./docs/mcp-task-contract.md)与 [alpha.66 QA](./docs/qa/alpha66-mcp-workflow-recovery-win32.json)。“资源与设置 → 资源与运行状态 → 外部等待与保护”显示实际 MCP 服务持有者、等待者、保留传输，以及原 MCP 门禁、进程恢复候选、写入保护和持久模型请求预约。API 请求保留原模型与路由容量；响应完整时按原事务释放，结果 UNKNOWN 时跨核心重启保留原远端预约，人工核对只释放本机原预约而不改写请求、预算或费用事实。相关边界见[外部等待与保护协议](./docs/external-waits-contract.md)和[模型请求预约协议](./docs/model-request-leases-contract.md)。

同一设置页可以登记适用于明确项目的 Workflow 逻辑容量，并在流程节点的 `resources` 中引用稳定编号。任务固定资源版本；实际节点在首次 Worker 动作前申请整组预约，完整收尾后释放。等待时取消不发送该节点的模型请求或扣减预算；UNKNOWN 保留原预约，核心重启后恢复原租约身份，核对原任务、进程和外部效果后才显式释放。容量、项目范围及完整边界见[节点资源预约协议](./docs/stage-resource-contract.md)。

同一设置页可以读取实际持有租约、待申请动作、Team 依赖、资源不足与最近的循环拒绝，并核对原任务和 AgentRun。容量感知检测只拒绝最新尚未派发的闭环等待，原租约与写入保护由原执行收尾。快照通过手动刷新更新，断连和连接切换清除旧数据；恢复校验失败会显示新资源准入已封闭。范围见[资源诊断约定](./docs/resource-diagnostics-contract.md)。完整 T25、T26 仍须完成自然反向资源链、外部保护等待图及远端 UNKNOWN 的全局占用验收。

职责编辑、Markdown 导入与历史恢复先建立不可变候选，选取已确认且完整收尾的样例，核对权限、范围、路由和调用上限后，在独立 Git 副本真实试运行，再明确发布正式版本。v1 核对 read/search/write，v2 增加原完成约定白名单约束的 verify，v3 增加单层 delegate。alpha.71 的 v4 支持明确选择根已确认的固定 MCP 动作，模型通过空参数 alias 调用，实际参数由宿主固定。全部选定动作须有本试运行的成功结果与确认停止回执，其他声明能力也须分别覆盖。外部动作计入根累计工具预算，本地副本只约束文件现场。试运行沿用样例原根累计开发预算与验证预留，旧候选继续使用创建时协议。版本浏览、完整预览、明确回退与 `.md` 导出入口见[职责协议](./docs/team-contract.md)。

Workflow 的只读 `REFLECT` 和有界证据核查沿用原预算，进入核查后撤销原阶段输入桥；不同提案文本不被解释为独立证据。具体边界见[流程协议](./docs/workflow-contract.md)。alpha.62 的九类核心定向共 109 项（108 通过、1 条件跳过），完整生产 Web 451/451、真实 MCP HTTP/Worker/重启及生产浏览器 9/9 项检查、同最终 JAR 原协议 41/41 通过。原两项页面选择器失败及精确修正分别保留，准确范围见[本版验收记录](./docs/qa/alpha62-external-waits-win32.json)。alpha.61 的[节点资源验收](./docs/qa/alpha61-stage-resources-win32.json)继续按原范围保留，完整 T25/T26 和首发里程碑仍未完成。

alpha.61 准确提交的原 CI attempt 1 已自然结束：Windows、Ubuntu 成功，macOS 完整核心零失败/错误，但生产 Web 430 通过、1 失败。原附件确认配置正文读取超时后没有发送 `/api/state`，职责列表未初始化；有效配置在网络侧已完整返回，正文处理延迟的底层原因仍未确定。后续跳过步骤及原失败见[原 CI 回执](./docs/qa/alpha61-ci-3eb6c00.json)，不以本机 alpha.62 通过推定该问题已修复。

知识页的公共 TypeScript 符号查询已支持定义与引用续查，沿用固定 5.7.2 引擎、不可变输入、当前授权及原查询视图。正常异步状态变化会重新核验，持续竞争、失效授权和损坏证明仍明确拒绝。查询可以分页、重开读取并选入项目任务；缺配置、超限、取消、失败和停止未知均保存独立状态。任务查询 API 仅分析当前获准的 READY 工作区。范围与运行入口见[公共符号查询约定](./docs/public-symbol-query-contract.md)。

固定项目的关键词质量基线继续通过最终 JAR 的公共接口重复查询，独立保存期望来源、实际结果、关键资料召回、来源正确性、过期命中及耗时。运行入口为 `npm run test:retrieval-quality`，适用范围见[质量基线约定](./docs/retrieval-quality-baseline.md)。alpha.53 Windows 三轮正式结果为召回 **36/39**、来源核验 **42/42**、过期命中 **6**，原质量缺口保留在 [alpha.53 QA](./docs/qa/alpha53-retrieval-quality-win32.json)，这些历史数值不代表符号或语义检索质量。

任务「检索诊断」把用户关键词选材与实际 SOURCE 符号、定义、引用调用放在同一处，显示查询、版本、覆盖、耗时及普通/压缩请求的消息绑定。可以标记无关资料或缺失参考，追加更正、撤回并查看历史；意见不修改原检索、任务选材或调用预算。SOURCE 当前读取授权失效时隐藏原定位、覆盖和计数，已保存意见仍可更正或撤回。具体边界见[检索诊断契约](./docs/retrieval-diagnostics-contract.md)。

在「上下文与记忆 → 统一检索」搜索项目文件、有效记忆或会话备注与任务目标，可跨页勾选最多 8 条结果，为同一项目创建任务。确认计划后，主 Agent 在调查（主导模式）或设计（流水线模式）时收到所选资料。你可以在任务详情核对资料的来源、版本和顺序，在「模型请求」核对实际发送记录。如果来源已变或记忆被停用，下一次使用该资料的请求会在发送和扣减调用额度前停止。

显式选材的任务只自动保留项目规则，不再附加所有有效记忆。选中资料的授权仅覆盖上述根 API 阶段，阶段回复也不会自动转发给实现或审查 Agent。符号选材须核对整个已捕获 Program 的项目输入及解析元数据，原项目与任务副本均需一致，且全部必要输入都在任务 read/search 范围内；保留原捕获的 PARTIAL。按计划书第 17 章，首发里程碑 M0 至 M3 完整通过验收为 **0/4**。语义混合检索、完整配对任务评测及三平台发布验收继续实施。详见[实施记录](./docs/implementation-status.md)、[检索诊断证据](./docs/qa/alpha52-retrieval-diagnostics-win32.json)和[检索账本契约](./docs/retrieval-ledger-contract.md)。

SOURCE 运行时须显式配置可信 Node、固定 worker、TypeScript 5.7.2 compiler 与 95 份标准库及各自摘要；缺配置时工具返回不可用，模型阶段可继续。当前捕获保留依赖闭包未证明的 PARTIAL，不将空结果解释为完整无匹配；IMPLEMENT 写入改变原输入指纹后，旧快照查询被拒绝。初次本机隔离定向 **559 项（556 通过、3 条件跳过）**、真实 SOURCE 驱动 **27/27**、原默认监管驱动 **1/1** 通过。worker 实际 **63/63**，原 wrapper 因只识别 TAP 摘要而失败的回执保留，同次 spec 日志另经只读核验。alpha.37 生产 Web 已构建，108 项输入和 20 项产物已冻结，详见 [alpha.37 QA](./docs/qa/alpha37-source-integration-win32.json)。

原提交 `5dc06c3` 的 [CI Run 46363546313](https://github.com/lihe-he/multi-agent/actions/runs/46363546313) 三平台终态失败：Windows/macOS 在严格对象库初始化处失败，Ubuntu 核心通过后，原 36 项协议的第 16 项暴露根工具命令声明缺失。修复在宿主入口解析已持锁的数据根，并用宿主标记保留普通根工具行为；对象库守卫、委派权限、只读、文件范围及命令白名单保持。相同新增测试已在原版复现两处问题，修正版六套 **237/237** 通过；原生运行器套件改用规范化 ASCII 临时目录后 **57 项、56 通过、1 条件跳过**，原中文临时路径下的编码失败仍保留。新的完整核心、最终 JAR/协议、真实 SOURCE 与准确修复提交 CI 分别验收，见[修复回执](./docs/qa/alpha37-ci-repair-win32.json)。本增量不代表统一检索界面、Java 分析 worker、完整 M1/T31 或整个项目完成。

上一轮 alpha.36 的存储、元数据与调度迁移定向测试 **63/63**、既有 TypeScript 与 Java runtime 夹具 **48/48**、生产 Web/UI **294/294** 已通过。schema 修正提交 `b2975c9d8cc1c503bf1b98c2772f40ef811d085e` 的原 CI Run `46348679274` attempt 1 已三平台成功：Ubuntu 核心 1016 项/13 跳过、Windows 1009 项/27 跳过、macOS 1009 项/31 跳过，均零失败和错误；三端 UI 各 294 项通过，本机协议各 36 项通过。原始 job 日志已保存，artifact 仅取得 metadata，未核验 ZIP 字节。本机新 schema 14 JAR 另经实际 **36/36** 协议检查通过；该打包使用 `-DskipTests`，不替代完整核心回归。上一候选的本机全量及三端旧 schema 断言失败原样保留，详见 [alpha.36 QA 回执](./docs/qa/alpha36-source-store-win32.json)。工作区 UI 夹具的生产五秒配置期限及失败重试专测保持；alpha.35 旧 macOS UI 超时的原始根因仍未确认，不据本轮成功推定其原因或完整产品验收。

API AgentRun 每 99 个成功 assistant 响应轮自动压缩上下文，达到 1,000,000 字节时提前触发；摘要与工具来源、调用额度及应用终态分别保存。该轮数只在单次 API 运行中累计，不代表用户会话轮次，CLI 内部轮次仍不可观测。完整规则见[模型请求协议](./docs/model-request-contract.md#api-上下文压缩)与[开源研究](./docs/research/context-compaction-2026-11-28.md)。

显式要求操作系统沙箱的原生 CLI 路由在 Linux 上使用 bubblewrap：只挂载系统运行目录与当前工作区，隔离用户目录、临时文件和继承环境，强制只读或工作区写入及网络权限。启动前实际验证命名空间与 seccomp；能力缺失、外部 Git 元数据或共享对象依赖会在交付提示及承诺模型预算前拒绝。Windows、macOS 的严格策略仍为 `UNAVAILABLE`。Linux 运行要求和验证边界见[沙箱约定](./docs/native-sandbox-contract.md)与[固定开源研究](./docs/research/linux-native-sandbox-2026-11-26.md)。

原生 CLI 根据结构化终态、独立 stdout 和原进程收尾事实判断结果。中间输出、非零退出冲突、截断或缺少终态时保持 `UNKNOWN`，原会话预算保留。Workflow 在首次模型请求前收到暂停时使用原 Worker 的取消回执收尾，已有请求或未确认效果继续保留 `UNKNOWN`。真实用户环境中的官方 CLI 登录兼容性仍待验收。

alpha.25 的内部只读 `stage_input` MCP 桥继续限定在原 Workflow Worker 调用，握手和调用重验任务、流程代次、节点尝试、AgentRun、输入准备回执、固定输入、权限、写入归属与原领取；取消、失联、撤销、过期、输入变化或核心重启后旧令牌失效。桥仍只作为私有 Worker 参数传递，真实 Codex/Claude CLI 消费与混合阶段尚未启用。

alpha.25 本机 Windows 清洁核心回归 **673 项（663 通过、10 项条件跳过）**、生产 UI **272/272**、最终 Jar 本机确定性 HTTP 协议检查 **34/34** 均通过；最终 Jar SHA-256 为 `4e75501991b345ce0073a29c447f843b514d5cb99e494481ba1cfb3cad635724`。详细范围、首次失败和剩余原生阶段边界见[实施与验收记录](./docs/implementation-status.md)、[Workflow 协议](./docs/workflow-contract.md)及[alpha.25 本机验收回执](./docs/qa/alpha25-stage-input-win32.json)。真实 Codex/Claude 混合阶段、任务/领取限定桥的原生消费者、跨平台 CI 和完整 M2 仍继续实施。

此前 alpha.23 请求崩溃恢复与根预算边界通过本机完整核心 **613 项、0 失败、10 条件跳过**，实现提交 `13665a5` 三端 CI 成功；历史失败、首次 Windows 失败与成功重跑均保留。子任务准备失联后的 `UNKNOWN` 收尾另经重新编译的 24 项定向回归与打包验证，原 CI Worker 失联根因仍未确定。稳定预览基线仍为 `v0.1.0`。

实际任务现场、模型、文件工具和验证由独立 Java Worker 执行，核心独占 SQLite、预算、授权与团队调度。私有管道交接原操作租约，界面和导出分别保存 Worker PID 与核心 PID；关闭客户端保留在途执行，失联或回执缺失保持 UNKNOWN，不自动启动替代 Worker 或重放。核心重启后按原 PID/出生核验 Worker 和 MCP stdio，分别记录进程覆盖与任务外部效果；已知仍活着或无法核验的进程不能由人工勾选绕过。协议见[独立进程约定](./docs/worker-process-contract.md)与[进程恢复约定](./docs/process-recovery-contract.md)。

“协作会话 → 网页预览”可绑定本机端口、打开多个网页标签，并在桌面完整退出重开后保留登录数据。核心只保存脱敏地址和标签，浏览数据保存在隔离的桌面分区中；支持清理当前站点和重置整个会话存储。独立 Web 明确显示桌面能力提示。端口授权不证明服务进程身份，远程转发与外部 OAuth 尚待分别验收，具体边界见[会话预览约定](./docs/preview-contract.md)。

在“资源与设置 → 外观”选择纯白、纸墨、经典暖色、青瓷、墨夜或墨夜蓝，选择会应用到当前客户端的全部项目和页面。默认跟随系统，浅色使用青瓷、深色使用墨夜；固定选择会跨重新打开保留。浏览器无法保存时，当前窗口仍可切换，并提示未保存。核心离线时也可调整外观，具体来源与验收见[主题研究](./docs/research/themes-2026-11-12.md)。

拖动侧栏边缘可调整宽度，分隔器支持方向键、Shift、Home/End 与 Enter 收起恢复。宽度和收起选择保存在此客户端；缩小窗口保留大窗口选择，存储失败保留本次窗口布局。外观设置可恢复默认布局，具体行为与验收边界见[侧栏布局约定](./docs/sidebar-layout-contract.md)。

任务“代码差异”页按文件树查看变更，显示实际原行/新行、增删高亮、内容版本与固定 Git 基线。读取变化要求刷新，二进制、敏感路径、超限、空文件和仅执行位变化有明确状态；长行在代码区域内滚动，窄窗口上下排列。手动刷新保留仍有变更的选中文件，协议与边界见[逐文件差异约定](./docs/diff-view-contract.md)。在「仓库整合」页可按文件或文本代码块分批采纳。

任务“检查点与撤销”页可查看准备、阶段和成功文件工具保存的实际文件边界；任务停止并完成原根收尾后，也可手动保存。选择较早检查点会先列出反向改动和冲突，确认后由新的根执行尝试交给原 Worker 撤销。未参与改动的用户后续文件保留，HEAD、累计预算和旧回执保持；撤销成功后任务暂停，当前现场需要重新验证和审查。归档包含原文件、二进制、完整 index 和暂存对象，交付 ZIP 核对全部引用；回执丢失时保留 UNKNOWN、已观察效果和原日志。具体范围与限额见[检查点与撤销约定](./docs/checkpoint-contract.md)。

任务原自动执行收尾后，可在“终端”页建立实际独立目录中的系统 shell。新页面默认仅查看，显式取得控制后可输入、粘贴和调整尺寸；离开、返回或重载保留原 shell，重读输出不会重发命令。终端以当前系统账户运行，原始输出可能含命令回显并随交付包保存。手动停止后任务暂停，当前修改需要重新验证与审查，累计模型预算和旧证据保留；撤权、失联或丢失回执继续保留 UNKNOWN，禁止自动重放。具体边界见[任务终端协议](./docs/terminal-contract.md)，来源和原失败见[终端研究](./docs/research/terminals-2026-11-16.md)。

浏览器的离线提示会触发本地核心的实际连接核验；本地端点仍可达时可以继续读取。终端在页面返回或读取连接恢复后沿原字节游标继续显示，并回到查看模式，重新操作前需点击接管控制。初始化明确失败时使用“重试连接”，草稿和原选择保留。具体范围与验收见[恢复研究](./docs/research/terminal-recovery-2026-11-18.md)。

alpha.19 生产提交 `eb666f4` 的 Windows、macOS、Linux CI 已通过，三份实际证据 ZIP 的大小和 SHA-256 均核对。核心分别为452、454、454项，UI每端196项；原 Worker 逐文件撤权后的部分效果与 UNKNOWN、实际检查点撤销16项、原协议及发行主题/侧栏/内置JRE均验收。条件跳过、原三条CI失败、Windows/POSIX用例展开及验证边界见[三平台正式成功回执](./docs/qa/alpha19-per-file-boundary-ci-success-receipt.json)。

计划确认与显式继续同事务保存根执行尝试和待派发动作。未领取动作可跨重启保留原编号，门禁满足后领取一次；已领取后缺少结果保持 UNKNOWN，核对后继续建立新尝试并沿用累计预算。“任务派发”页和 ZIP 保存完整历史，执行结束与人工验收分别记录。边界见[根派发协议](./docs/task-dispatch-contract.md)。

创建任务可从实际本地或远程分支选择提交，以独立 clone 或锁定的 detached Git worktree 执行。计划保存所选 SHA、源文件与 index 快照，排队期间源变化会要求重新确认；完整 READY 现场在核对原目录、关联、归属和内容后可复用，原未知尝试与规则保留在历史和 ZIP 中。SQLite schema 为 18，API 与 Worker 帧协议仍为 1；旧核心不能打开新库。协议见[启动现场约定](./docs/workspace-selection-contract.md)。

原 Worker 从准备到根收尾持有实际文件锁，写入意图与根领取、授予与操作 ACK 分别同事务保存。模型容量释放和客户端退出保留根保护；丢失回执保持原 UNKNOWN，核对原进程及效果后释放保护，下一次恢复建立新的写入编号。Worker 页、请求/MCP 来源和 ZIP 可查看完整记录，边界见[根写入保护协议](./docs/workspace-write-contract.md)。当前目录执行、跨核心共享现场协调与完整 worktree 归档恢复继续实施。

API Agent 覆盖已有文本前须完整读取并提供原 `readVersion`；删除须提供当前读取或检查回执。用户在读取后修改文件时，旧操作被拒绝，重新读取后才可决定修改；未解决冲突进入等待输入。任务详情“文件操作”页显示版本、冲突和原请求来源，ZIP 包含完整根/副 Agent 历史。协议及外部写入窗口见[文件版本约定](./docs/file-version-contract.md)。

任务可固定一个已有 Workflow 版本，按声明依赖、输入、权限和路由执行真实 DAG 节点。每个节点在独立现场留下原 Worker 和模型来源证据，成功成果按版本检查后才整合；暂停恢复只复用完整成功记录，不重发原请求。可从已有任务生成只读候选，核验原模型输出并在发布前编辑；只有明确发布才产生新 Workflow 版本，版本记录也包含在任务导出中。使用和协议边界见[Workflow 协议](./docs/workflow-contract.md)，各版本实际验收范围见实施记录。

Windows 原 PID 被受限进程复用、Java 句柄无法读取当前出生时间时，核心通过只读系统快照补充出生信息，核对后保留原身份和新的出生。快照无法核验时继续显示未知；请求停止仍逐项检查原 Java 句柄的出生时间。具体边界见[进程恢复约定](./docs/process-recovery-contract.md)。

API 任务可按创建时固定的定义、模型路由和限制实际委派副 Agent。副任务在独立 Git 副本中执行，父 Agent 等待时释放模型容量，核对依赖成果后采纳文件；全部后代共用根模型和 MCP 预算。设置页可编辑版本化定义，任务页显示真实父子状态、权限、依赖、消息、原模型/工具来源和采纳回执。逐轮请求追踪、会话搜索、独立验证/审查及人工验收继续保留；未知效果不自动重放。协议见[动态团队约定](./docs/team-contract.md)、[模型请求协议](./docs/model-request-contract.md)及[Agent 运行协议](./docs/agent-run-contract.md)。远程队列与配对、完整操作系统历史树与资源隔离、项目会话级与远程终端、跨核心动态 Workflow 编排、Token 趋势、原生 CLI 委派、完整备份恢复与正式发布仍在实施。

前后端分离的本机启动、独立构建、配置与客户端退出语义见[独立部署说明](./docs/standalone-deployment.md)。新增需求 F01—F21 及后续节点架构见[架构审查](./docs/research/current-architecture-audit-2026-11-06.md)，本轮来源和范围见[迭代记录](./docs/research/iteration-foundation-2026-11-06.md)。独立入口不代表远程多用户或移动端能力已交付。

## 目录

| 路径 | 用途 |
| --- | --- |
| `core/` | Java 核心、持久任务、调度、工具与运行器 |
| `web/` | 项目、任务、记忆、执行和验收界面 |
| `desktop/` | Electron 窗口与核心进程管理 |
| `tools/` | 启动、构建及验收辅助工具 |
| `docs/` | 产品规划、开发接口和实际验收记录 |

## 使用流程

1. 导入可信任的本地 Git 仓库，检查项目路径、分支、未提交改动和索引状态；导入时建立本机节点与仓库绑定，也可在设置中添加该项目的其他本机 Git 目录。
2. 在资源设置中添加运行器及模型配置，执行能力探测。API 密钥仅存在当前核心会话中；重启后需重新输入。
3. 在“协作会话”中创建或打开会话，保存背景笔记并创建任务；也可直接新建任务，系统自动建立会话。填写目标、允许修改范围、验收条件与验证命令，选择仓库绑定、启动提交、clone/worktree、协作模式、执行路由、调用预算及验证预留。带入未提交修改时使用当前 HEAD，并检查展示的文件和暂存区快照；源变化后刷新并重新确认。API 任务可选择动态副 Agent，核对定义版本、额外数据发送路由和根限制。笔记不会自动启动模型或修改在途任务目标。
4. 检查计划后确认执行。任务运行中可查看派发历史、等待条件、团队依赖、实际权限和通信，以及 Worker 租约、工具活动、代码差异、请求来源、调用计数与持久事件，并可暂停或取消。节点或仓库配置变化后，核对未知效果并更新执行授权再恢复。核心重启后若有旧进程待核验，先在资源设置 → 执行节点与仓库检查原进程及清单覆盖，再到 UNKNOWN 任务另行核对文件与外部效果；原未领取动作在门禁满足后自动继续排队检查。
5. 检查必要验证及独立审查结果。存在未解决问题时保留原始证据，不能把未验证状态视为通过。
6. 验收并导出交付包。将成果采纳回原项目之前，核对原项目是否已发生其他变化。

## 本地开发要求

- Node.js 22 或更高版本，以及 npm。
- Java 21 和 Maven 3.9 或更高版本，用于构建核心。
- Git，供项目识别、隔离任务和差异读取使用。
- 真实 Codex / Claude Code 运行器需要另行安装并登录；API 运行器需要兼容端点和有效凭据。

Windows 开发预览安装包已携带 Java 21 运行时，使用时需要另行安装 Git；源码构建仍要求本机具备上述开发环境。macOS、Linux 与长期运行的验收状态以实施记录为准。

在项目根目录运行：

```powershell
npm run setup
npm run build
npm run start
```

`setup` 准备项目依赖，`build` 构建核心和网页界面，`start` 启动桌面工作台。Windows 也提供 `start.ps1` 启动入口。开发时运行 `npm run dev`。

`npm run verify:core` 执行核心的 `mvn clean verify`，重新编译后运行完整核心测试并打包。`clean` 会删除 `core/target`；若其中保存了待分析的失败现场、日志或旧 class，请先归档。做过源码负对照或恢复文件时间后，不能只凭增量构建或源码摘要断言已执行新实现，应核对实际重编译及 JAR 内 class。

`npm run test:source` 显式运行固定 TypeScript 的真实 SOURCE 捕获与普通/团队根模型工具往返，核对五项 Engine 与二十四项捕获用例；非 Windows 只允许原 junction 专用用例条件跳过。测试使用本机确定性模型 HTTP 夹具。产品运行仍须按[SOURCE 配置表](./docs/source-analysis-contract.md#显式运行时配置)配置 `workbench.analysis.typescript.*` 或对应 `WORKBENCH_ANALYSIS_TYPESCRIPT_*`，不搜索项目运行时。`npm run test:symbols` 检查原 v1 及新增 v2 的 63 项 worker 协议夹具；`npm run test:public-symbols` 通过最终 JAR 的真实项目 HTTP 查询、分页、重启与拒绝路径核验公共入口，使用已安装的固定资产作为显式测试配置。

`npm run test:public-symbols:roundtrip` 单独验证公共项目符号选材进入真实 Worker 的本机模型 HTTP 请求，以及 READY 任务工作区查询和停止未知门禁；两套 Java 往返的准确四项名单与证据要求见[公共符号查询约定](./docs/public-symbol-query-contract.md#验证)。

这些命令的实际验证环境与结果记录在实施记录中；尚未验证的平台不据此视为支持完成。

构建 Windows 安装包使用 `npm run package`，输出为 `release/Agent Workbench Setup <当前版本>.exe`。安装包为未签名开发预览。桌面启动和内置运行时检查使用 `npm run test:desktop`；指定 `WORKBENCH_ELECTRON_PATH` 与 `WORKBENCH_EXPECT_PACKAGED=1` 可检查打包或安装后的程序。

`npm run test:themes:web` 检查实际生产 Web 在入口加载前应用主题，以及系统变化和存储失败。`npm run test:themes:desktop` 用同一独立用户目录启动桌面两次，检查六主题、渲染器重载和完整退出后的偏好恢复；`npm run test:themes:packaged` 对当前系统发行目录执行同样检查。两次启动分别核验原桌面、核心和 Worker 的停止，发行版同时禁用外部 Java 配置。

`npm run test:layout:desktop` 在同一真实启动中执行原六主题 12 项与独立侧栏检查，覆盖鼠标、键盘、拖动中重载、完整退出重开和最小原生窗口；`npm run test:layout:packaged` 对当前发行目录执行同样验收并禁用外部 Java。侧栏报告另保存为 `docs/qa/sidebar-<desktop|packaged>-<platform>.json`。

`npm run test:diff-view` 使用当前最终 Jar、原独立 Worker、真实 clone/worktree 和生产 Web，检查文件修改、原/新行号、旧接口与交付补丁、实际二进制/排除/大小/行限制、版本及 HEAD 冲突、窄屏和显式刷新，并独立核验原 PID/出生停止。实际集成与浏览器协议夹具证据分别保存。

`npm run test:checkpoints` 使用普通最终 Jar、原 Worker 和生产 Web，验证 clone/worktree 的实际文件/index保存、工具请求来源、稳定历史分页、过期预览零写入、撤销与用户后续文件保全、重新验证状态和完整引用 ZIP。两处 SQLite 回执故障分别保留原 APPLIED/ACK/UNKNOWN，重启核对原身份并检查零重放；本机确定性模型、故障注入源码、编译类和完整现场按每次独立运行保存。

构建当前核心和生产 Web 后，`node tools/external-waits-smoke.mjs` 使用独立数据目录、真实 Worker、本地模型与 MCP HTTP 及生产页面，检查原服务等待取消、同调用继续、UNKNOWN、同数据目录重启及原任务显式核对。输出保存实际请求实体、原始来源、自然退出、PID/出生探针和两种宽度截图；它不证明远端费用停止、原生 stdio 未确认停止或完整外部等待环。

`npm run test:agent-mcp-trials` 使用当前最终 JAR、冻结生产 Web、真实 Git、SQLite 和独立 Worker，在 1440px 与 430px 页面完成固定 HTTP/STDIO echo 动作的根重新授权、v4 选择、试运行和明确发布，再同目录重启核对原职责、历史版本、预算与零重放。运行需要 Java 21+ 的 javac、Node、Git 及已安装的 Playwright 浏览器。证据保存在 `.runtime/agent-definition-mcp-trial-*/`，包含输入与输出摘要、HTTP 实体、STDIO 原进程身份、截图和自然退出回执。

`npm run test:previews` 检查端口与导航策略、窄 IPC、配置同步和清理失败边界。`npm run test:previews:native` 启动实际开发桌面、核心与 Worker，用本地 HTTP 登录夹具检查持久 Cookie、项目/会话隔离、多标签、弹窗暂停、站点清理、代次账本与撤权。完成 `npm run package:prepared` 后，`npm run test:previews:packaged` 核对包内 Jar、JRE 与全部桌面/Web 字节，移除 PATH 中的外部 Java/Node 后对实际发行程序运行相同九组检查。两个原生入口在 Linux 均需虚拟显示；安装器生命周期、外部 OAuth 与远程转发分别验收。

![Windows 工作台 · 墨夜蓝](./docs/qa/themes-dark-win32.png)

上图来自 alpha.16 的实际 Windows 桌面主题验收，也可查看[纯白外观](./docs/qa/themes-light-win32.png)。

## 核心接口

核心默认只监听 `127.0.0.1:18765`，管理 API 请求需要启动令牌：

```http
Authorization: Bearer <本次启动令牌>
```

开发接口包括项目导入与搜索、会话、任务计划与执行控制、版本差异、证据、事件续读、记忆治理和运行器配置，见[接口约定](./docs/implementation-contract.md)与[会话约定](./docs/session-contract.md)。独立 MCP 模块提供 `/api/mcp/servers` 管理接口与 `/api/mcp/rpc/{projectId}` 只读服务端。通过 `/api/mcp/access` 签发或撤销项目专属会话令牌，该令牌只能访问指定项目的只读 RPC。API 任务可使用确认计划中的 MCP 固定动作。原生 CLI 使用原调用限定的 `/api/mcp/stage-input/{id}` 读取阶段资料。请勿把启动令牌或 API 密钥提交到仓库。

## 自动化验收

构建完成并确保 `JAVA_HOME` 指向 Java 21 后，可自动启动独立测试核心并执行 29 项集成检查：

```powershell
node tools/ci-smoke.mjs
```

脚本创建独立数据目录、临时 Git 样例和本机模型测试端点，结束后关闭测试核心，不会使用外部供应商，也不需要真实 API 密钥。测试报告保留在终端显示的临时目录，并复制到 `docs/qa/smoke-<platform>.json`。直接执行 smoke 脚本时可通过 `WORKBENCH_REPORT_PATH` 指定报告副本位置。报告会去除启动令牌和测试密钥。核心单元及运行器集成测试使用 `npm test`。

也可以连接自行启动的测试核心。此时请使用独立数据目录，避免测试任务出现在日常工作台中。

PowerShell 示例：

```powershell
$env:WORKBENCH_URL = 'http://127.0.0.1:18765'
$env:WORKBENCH_TOKEN = '<测试核心的启动令牌>'
node tools/smoke-test.mjs
```

此测试确认 HTTP 接口、Java 工具回路、Git 隔离、真实动态委派/依赖/采纳、根预算、MCP 原来源、交付 ZIP、验证、审查和验收行为。外部模型、原生 CLI、安装包以及三端兼容性仍需分别进行真实验证。测试报告和未覆盖事项记录在[实施与验收记录](./docs/implementation-status.md)。

`npm run test:recovery` 另行验证真实核心崩溃、原 MCP 存活、同目录重启、进程门禁、生产界面、预算/请求保全和零重放。它使用本机确定性模型与 stdio 夹具，完整日志及清理前失败事实保存于每次独立运行目录；API 报告与截图按平台保存。该脚本需要已构建的核心/Web 和 Playwright 浏览器，不使用日常数据目录。

`npm run test:dispatch` 验证最终 Jar 的根队列事务、未领取撤回、原编号跨重启领取一次、领取后崩溃 UNKNOWN 与核对后的新尝试。未领取窗口由外部受控执行器夹具建立，其他持久化、Worker、HTTP、生产重开和界面均使用实际路径；每次运行保留独立证据目录。它同样使用专属样例和确定性模型，不调用外部付费供应商。

`npm run test:workspaces` 验证实际分支选择、固定 SHA 的 clone/worktree、原 HEAD/index/config/refs 保全、过期选择的生产界面刷新、归属变化拒绝和 READY 回执恢复。外部队列门建立未领取窗口，SQLite 故障发生在原 Worker 保存 READY 并 ACK 之后；重开使用普通生产 Jar。脚本保留原源码、编译类、两次尝试、停止身份和 ZIP，人工 PREPARED 故障窗口单独标记。它需要已构建的核心/Web 和 Playwright 浏览器。

`npm run test:workspace-writes` 验证普通最终 Jar 的实际根文件锁、第二 JVM 竞争、文件工具写入、Node 验证、READY 复用，以及 clone/worktree 的授予与释放回执数据库故障。生产 Web、原 UNKNOWN/新尝试、预算、两尝试 ZIP 和原 PID/出生停止事实分别保存；该入口需要已构建核心/Web 和 Playwright 浏览器，结果按平台记录。

`npm run test:file-versions` 使用普通最终 Jar 与原独立 Worker，验证相同字节大小且恢复 mtime 的用户改动、旧覆盖/删除拒绝、重新读取后的恢复、未解决冲突等待和原请求/参数摘要。实际八条文件回执与明确标记的旧日志夹具一起验证超过单页的完整历史/ZIP、引号和反斜杠凭据脱敏及原进程停止；样例和原始事实保存在独立运行目录。

完成上述验收和 `npm run package:prepared` 后，`npm run test:bundled-writer` 使用实际发行目录中的内置 Java，加载已核对的最终核心和一次编译夹具，验证原生文件身份、锁授予、借用期间拒绝提前释放、正常释放及原探针退出。Windows 同时核验实际系统进程快照与原探针出生。报告保存包内核心、Java、JNA 和许可摘要；该入口复用已有夹具，不需要内置编译器。

## 开发约束

保留已有 Java 注释原文与格式。新增 Java 文档注释使用多行 `/**`、` * 内容`、` */`，并保留字段、方法和关键逻辑的必要说明。计划主稿与阅读版由原有文档工具维护，不从代码实现反向降低计划验收要求。

## 许可证

本项目采用 [MIT License](./LICENSE)。

alpha.14 使用原字节的 JNA 5.17.0 依赖，选择 Apache-2.0 许可路径；固定源码、产物摘要、包内许可和 JDK 打开模式见[第三方依赖记录](./docs/third-party-dependencies.md)。

文档提交 `e06f770` 的 [run 43851324554](https://github.com/lihe-he/multi-agent/actions/runs/43851324554) 已终态失败：macOS、Linux 的核心454项、UI196项及实际发行核验通过；Windows核心452项、UI196项、真实差异14项、检查点16项与恢复11项通过，在队列 held 根的首次模型调用处保留 UNKNOWN。原请求9ms后记录 ExecutionException，预算和派发各一次，未到强杀核心步骤。三份实际证据ZIP大小与GitHub SHA-256均核对；206份接受产品源码与先前三端成功生产提交完全一致，底层传输原因及原现场缺口仍为UNKNOWN。见[本次独立失败回执](./docs/qa/alpha19-documentation-ci-original-queue-failure-receipt.json)。
