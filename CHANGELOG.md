# 版本记录

## 0.2.0-alpha.93 整合前核对接口请求和响应

- 仓库队列根据所选文件和代码块重新计算 OpenAPI 3.0、3.1 预警，定位到接口、参数、状态码、媒体类型和嵌套字段。预警与覆盖范围随验证和采纳记录导出。[核对范围](docs/repository-integration-contract.md#所选组合的语义预警)
- 修复 Windows 上 Git 父进程先退出时丢失后续输出的问题。修复职责列表轮询在追上预览版本时误清空 Markdown 预览的问题，遇到新版本仍需重新核对。
- Linux 核心通过 2,489 项、条件跳过 30 项，Windows 定向通过 91 项，生产 Web 通过 844 项。两平台各通过 42 项协议检查和 11 项真实 Git 整合检查。[测试回执](docs/qa/alpha93-repository-integration.json)

## 0.2.0-alpha.92 本机圆桌补答与副任务交接

- 本机 Ollama 的固定圆桌按缺项生成 JSON Schema。核心和独立 Worker 共同核对补答字段，原任务继续按创建时的版本执行。[补答协议](docs/task-dispatch-contract.md#本机-ollama-的圆桌补答)
- 所有直接副任务的当前结果都已送达时，主 Agent 会收到引用原等待回执的提示。新增副任务或结果变化后重新判断。
- Windows 核心定向通过 116 项，Linux 全量通过 2,470 项、条件跳过 29 项，生产 Web 通过 843 项，两个系统的协议检查各通过 42 项。Qwen3 4B 计价样例最后一轮严格自动验收 3/3，语义复核 14/26。[本轮回执](docs/qa/alpha92-roundtable.json)

## 0.2.0-alpha.91 圆桌精简结构化正文

- 圆桌提案、质疑和汇总可按文本位置精简超长段落。平台保留原有金额、判断、短文本和数组顺序，并重新核对引文与证据归属。[正文规则](docs/task-dispatch-contract.md#圆桌结构化正文)
- 「验证与审查」列出本轮要补交的文本和实测段长。模型覆盖受保护数据或交回无效 JSON 时，正文沿用初稿，原始补答和缺项可展开核对。
- Linux 核心通过 2,464 项，29 项条件跳过。Windows 定向 78 项、生产 Web 843 项通过。两个系统的协议检查各通过 42 项。真实 Qwen3 4B 复测三份补丁均重放通过，严格自动验收 2/3，语义复核 10/26。[本轮回执](docs/qa/alpha91-roundtable.json)

## 0.2.0-alpha.90 圆桌按缺项补答与流程暂停

- 圆桌质疑和汇总可单独补交缺失的引文、处理理由或正文。「验证与审查」同时展示请求补充的字段和两次原文。补证限一次，沿用本次运行的开发预算。[补答规则](docs/task-dispatch-contract.md#圆桌按缺项补答)
- 修复 Workflow 在节点首次申请模型容量前后暂停时误记操作状态的问题。恢复时复用已完成节点的同版结果，保留根预算累计值。
- 任务详情、协作会话等面板按需加载。实测首页未压缩 JavaScript 从 790,190 降到 321,321 字节，首次进入任务详情后累计 602,551 字节。加载失败时可以继续切换页面。
- Linux 核心通过 2,441 项，29 项条件跳过。Windows 定向 110 项、生产 Web 839 项通过。本地 Qwen3 4B 完整评测的三份补丁重放通过，严格自动验收 2/3，逐项语义复核 8/26。圆桌仍有格式、限字和反例错误。[验收记录](docs/qa/alpha90-roundtable.json)

## 0.2.0-alpha.89 圆桌正文限字与共用来源

- 在固定 API 圆桌目标中单独写「每段限 150 字。」可启用正文长度检查。任务草稿显示上限，证据保留初稿、补答和缺项。超长与其他缺项共用一次只读补证及原开发预算。[使用方法](docs/task-dispatch-contract.md#圆桌限字与共用来源)
- 质疑引用的原件须与提案的实际读取记录对应。展开「可用原件」可以查看共用同一原件的提案。
- 两轮本地 Qwen3 4B 计价任务的最终补丁均通过重放，严格验收各为 2/3。逐项语义复核分别通过 9/26、7/27，第二轮圆桌漏收超额费用，验证失败后修复。
- Linux 核心通过 2,427 项、条件跳过 29 项。Windows 定向 43 项、生产 Web 834 项通过。Windows 和 Linux 各通过 42 项本地协议检查。[验收记录](docs/qa/alpha89-roundtable.json)

## 0.2.0-alpha.88 副任务路径与等待回执

- 文件工具根据父运行、固定职责、委派请求和阶段写入清单显示可用路径。明确的文件名会出现在工具参数中，目录和通配符按层匹配。副 Agent 收到本次委派的目标和交付要求。
- 在团队面板展开「查看实际权限与来源」，可以逐项核对父运行等待时收到的请求、证据和结果版本。[核对方法](docs/task-dispatch-contract.md#副任务路径与等待回执)
- 同一 Qwen3 4B 计价任务下，主副模式和流水线通过严格自动验收。三份补丁均通过 14 项重放检查。逐项复核通过 13/26，圆桌的篇幅控制、共同来源识别和反例判断仍需改进。
- Linux 核心 2,420 项通过、29 项条件跳过，Windows 定向 41 项通过、1 项条件跳过。生产 Web 830 项通过，两个平台均通过独立浏览器与附加桌面的重连验证。[验收记录](docs/qa/alpha88-delegation.json)

## 0.2.0-alpha.87 实施答复与平台检查

- 在「验证与审查」展开实施或修复答复，可查看答复前后每次同版检查的结果、确认时间及原始输出。时间或原件无法核对的条目标记为待核对。交付 ZIP 增加 `verification-timeline.json`。[核对规则](docs/task-dispatch-contract.md#答复与平台检查)
- 调整方案、圆桌和写入答复的交接说明。真实 Qwen3 4B 计价任务的三份补丁重放通过，流水线通过严格自动验收，圆桌和主副模式仍有失败项。逐项语义复核 12/27 通过。
- Linux 核心 2,410 项通过、29 项条件跳过，Windows 定向测试 48 项通过，生产 Web 827 项通过。Windows 与 Linux 各通过 42 项本地协议检查。[验收记录](docs/qa/alpha87-verification-timeline.json)

## 0.2.0-alpha.86 所选组合的语义预警

- 整合预览按实际选中的文件与代码块检查 OpenAPI 接口、配置键及类型、字符串枚举、版本化 SQL 迁移和 npm 依赖。预警与检查范围写入选择摘要，发生变化时要求重新验证。[检查范围](docs/repository-integration-contract.md#所选组合的语义预警)
- 队首推进前复核目标快照。读取失败时保留等待候选，允许重试。已写入的版本、复审记录及预警可在交付包内核对。
- Linux 核心 2,395 项通过、29 项条件跳过，Windows 定向测试 92 项通过，生产 Web 803 项通过。Windows 和 Linux 各通过 11 项真实 Git 整合检查和 41 项本地协议检查。[验收记录](docs/qa/alpha86-repository-integration.json)

## 0.2.0-alpha.85 按代码块分批采纳

- 仓库整合页可在完整文本差异中勾选连续修改块。浏览器与核心分别核对文件摘要、行区间和块编号。每批写入都要通过原命令与独立复审，剩余改动按新基线重新计算。[选择与导出契约](docs/repository-integration-contract.md#按代码块分批采纳)
- 交付 ZIP 保留中间文件、失败组合、每次实际写入与复审记录。重启后仍可核对用户原有暂存区及队列历史。
- Linux 与 Windows 均通过 11 项真实 Git 整合检查和 41 项本地协议检查。生产 Web 802 项通过。Linux 核心 2,371 项通过、29 项条件跳过。[验收记录](docs/qa/alpha85-repository-integration.json)

## 0.2.0-alpha.84 仓库整合的组合验证与独立复审

- 选择文件时按目标仓库重算依赖预警与选择摘要。配对清单严格检查重复键、尾随内容、依赖段类型和锁文件版本，原验收缺失必要命令时阻止写入。[接口及操作说明](docs/repository-integration-contract.md)
- 独立 Worker 从最新目标创建副本，按原约定运行必要检查，成功后在另一份只读副本复审。每次复审调用计入原任务预算。更改选择、替换准备回执或修改复审副本都会撤销当前写入资格。
- 采纳前后核对证据、工作区归属与最终内容标识。重启后缺少结束回执的验证进入人工核对。交付包保留失败组合、两阶段证据和每次实际写入的版本。
- 将真实仓库整合烟测接入三平台 CI。Windows 生产 Web、独立 Worker 与真实 Git 完成反向顺序失败、正确顺序两次采纳、原暂存状态保护和重启导出检查。生产 Web 802/802 通过，Linux 全量 2,351 通过、29 条件跳过，零失败和错误。[本版验收回执](docs/qa/alpha84-repository-integration.json)

## 0.2.0-alpha.83 仓库整合前序链门禁与依赖语义预警

- 仓库整合队列在预览与采纳时统一校验任务处于已完成态、任务与候选双向反链一致、项目与执行来源一致以及 `acceptedVersion` 与任务及结果检查点版本一致，写后反链丢失保留 `ADOPTION_UNKNOWN` 与已写路径。存在前序阻塞时后序候选保持 `PENDING`，成为队首后通过同队列、同物理工作目录的唯一连续 `APPLIED` 前序链推进 `targetSnapshot` 并记录 `predecessorAttemptIds`，外部改动或断链仍转入 `STALE`。[仓库整合队列契约](docs/repository-integration-contract.md)
- 登记前目标仓库变化仍保留基线、结果检查点与文件预览能力，可由已知 `APPLIED` 前序链解释时直接进入 `PENDING`，外部改动则登记为 `BLOCKED`。采纳写前在预览后复核 `expectedTargetVersion` 与最新目标快照，尝试与回执保存规范选择摘要 `selectionDigest`、`predecessorAttemptIds` 与 `evidenceScope`。
- 新增 `RepositoryIntegrationConflicts`，基于严格 UTF-8、大小上限和 SHA-256 校验核对同目录 `package.json` 与 `package-lock.json`（`lockfileVersion` 2 或 3 的 `packages[""]` 直接依赖），不一致时返回 `semanticWarnings`，格式不支持、超限或无效 JSON 返回 `INSUFFICIENT_COVERAGE`。Web 整合队列预览区展示原验收版本、已核实前序整合数、原验证与独立审查不自动适用于新组合、跨文件语义预警与覆盖不足提示。
- 首轮 `RepositoryIntegrationQueueTest` 37 项中 35 通过、2 失败，补齐 `lockfileSpec` 字段并修复授权失效持久化 `STALE` 后定向复验 5/5 通过。最终版本打包回归 184/184（`CheckpointExportHistoryTest` 13、`RepositoryIntegrationRoutesTest` 8、`WorkbenchEngineTest` 162、`WorkbenchVersionTest` 1）、`RepositoryIntegrationRuntimeTest` 28 通过与 2 跳过、Web 队列 Playwright 63/63（1440px 与 430px 截图核验）、仓库整合真实浏览器与独立 Worker 烟测 9/9 及确定性协议烟测 41/41 全部通过。Vite 主 JS 分块 805.61 kB 超过 500 kB 告警。[验收回执](docs/qa/alpha83-repository-integration.json) [实施与验收记录](docs/implementation-status.md)

## 0.2.0-alpha.82 圆桌逐项质疑、同源归并与一次只读补证

- 新建固定 API 圆桌默认启用 v3 交接协议，按 `P1/P2/P3` 原文短引与 `evidenceId` 绑定逐项质疑，按任务、版本、规范路径与内容摘要归并同源 `S` 编号，汇总按 `C1/C2/C3` 记录采纳与异议，并支持最多一次只读补证与初稿异议留存。原生 CLI 保持 v2，旧任务继续兼容。[圆桌阶段交接](docs/task-dispatch-contract.md#圆桌阶段交接)
- 恢复交接时通过 `RoundtableFileReads` 定点复核原文件操作回执、模型请求与当前快照，并校验首末请求标识。非团队 API 圆桌讨论按当前运行权限传入内置工具，权限收窄为只读时首答与补证均不暴露多余工具。
- 独立回归验证 `checked-04` 因实施提示词变更触发 `WorkbenchEngineTest.writingGuidanceRespectsTheTaskAndScope` 两条断言失败，恢复精确措辞并保留原断言后在 `checked-05` 全部通过。隔离探针 4/4、Windows 定向构建 236/236、确定性协议 41/41 通过。
- Linux 离线完整构建覆盖 158 类 2,347 项（2,318 通过、29 项 Windows 专属跳过、必需沙箱 25/25），宿主机回收证据目录全部核对通过。Web 生产构建 Edge 定向回归 92/92、两份真实归档脱敏回放 4/4（重复初稿 20 降至 0、末稿缺失 16 降至 0），主 JS 分块 804.26 kB 超过 500 kB 告警。[构建与验收回执](docs/qa/alpha82-roundtable-handoff.json)
- 最终候选 `checked-05` 在本地 Qwen3 4B 执行三模式共 46 次请求，流水线、圆桌、主副均通过平台验证、独立审查及补丁重放（3/3）。v7 严格自动验收 0/3，人工语义复核 2/27 通过。上版 alpha.81 提交 `176dd18` 三平台 CI（Actions #142）全部通过（167 步成功、13 步平台跳过）。[alpha.81 三平台 CI](docs/qa/alpha81-ci-176dd18.json) [实施与验收记录](docs/implementation-status.md)

## 0.2.0-alpha.81 圆桌阶段隔离与同版恢复

- 新建固定圆桌中，三位质疑者各自收到同一组三份提案，汇总者收到三份提案和三份质疑。等待模型容量期间文件变化时，首笔请求计费前暂停交接。恢复检查点后按最近一份未撤销的原件继续。[圆桌阶段交接](docs/task-dispatch-contract.md#圆桌阶段交接)
- 修复保留本版验证失败和独立审查否决，并核对原运行、工作区和 Worker 租约。切换到 Workflow 时同步建立团队，启动时补齐历史任务缺失的团队记录。[团队恢复](docs/team-contract.md#工作流团队恢复)
- 命令标准流收尾记录各管道和日志回调的结果。上版 Windows CI 失败用例在本机定向复验通过，原始归档只能确认标准流处理未完成。[上版三平台 CI](docs/qa/alpha80-ci-ea51552.json)
- Windows 定向 184/184、确定性协议 41/41 和生产 Web 定向 183/183 通过。Linux 完整构建 2,281 项通过、29 项跳过，含必需沙箱 25/25。[构建与场景回执](docs/qa/alpha81-roundtable-handoff.json)
- 最终候选的 Qwen3 三模式任务共 45 次请求，三份补丁重放各通过 14 项检查。v7 严格验收 0/3。三次实施都有额外工具调用，圆桌逐提案质疑和主副引用仍有缺项。[逐项复核](docs/implementation-status.md)

## 0.2.0-alpha.80 同版基线与逐轮团队工具

- 固定协作模式中的根阶段可在完整读取授权内对照当前输入版本的必要检查。交接核对命令、工作区、证据原件和已确认的 Worker 租约，保留同一命令的成功和失败记录。独立提案各自获得基线。[根阶段输入](docs/task-dispatch-contract.md#根阶段的基线与团队工具)
- 每轮取得模型容量后再更新委派、等待和采纳工具。最后一次开发调用隐藏委派，根预算继续保留独立审查额度。同一批次先成功委派再等待时，平台会按最新副任务状态核对权限。
- 在相同 Qwen3 模型和 v6 场景中，流水线、主副完成验收，圆桌 7 份分析均超过 150 字，质疑和汇总遗漏部分要求。三份补丁分别通过 14 项重放检查。人工复核发现流水线提前报告验证成功，三个实施阶段均有额外工具调用。[任务复核](docs/implementation-status.md)
- Windows 定向构建 191/191、协议 41/41 通过。源码分析首轮 43/44，修正最后一次开发调用的工具预期后 44/44 通过。Linux 完整核心构建通过，2,247 项通过、29 项跳过，含必需沙箱 25/25。[验证记录](docs/qa/alpha80-baseline-team.json)
- GitHub Actions 归档 Linux 必需沙箱和核心构建的 Maven 标准输出与错误。Windows Git Bash 与 Linux 的成功、失败和退出码传递检查 16/16 通过。[上版 Ubuntu 原件](docs/qa/alpha79-ubuntu-step7-verified.json)

## 0.2.0-alpha.79 独立审查必读文件与提案来源核对

- 新建任务和定时计划支持为 API 根路由指定至多 12 个独立审查必读文件。漏读时提示一次，仍缺原件时等待输入。修复大文件转义后读取内容末尾丢失的问题。[读取与验收](docs/task-dispatch-contract.md#独立审查必读文件)
- 验收按顺序核对本轮每条必要命令和最新独立审查的原件、实际版本、工作目录及 Worker 租约。批准 JSON 拒绝重复字段、尾随内容和不完整建议。只读调查与独立审查按各自阶段要求交接。
- Workflow 独立提案沿命名产物和实际写入的文件追溯来源，覆盖只读中继、相同内容合并和恢复复用。[流程协议](docs/workflow-contract.md)
- 生产 Web 通过 756 项测试，2,915 次静态资源请求均返回 HTTP 200。预约详情验收脚本逐项展开并核对执行来源、原模型和本地进程授予。Windows 提交版定向 160/160、协议 41/41 通过。Linux 在补充租约字段核对前通过 2,231 项、跳过 29 项，补齐离线插件依赖后同源打包成功。[验收记录](docs/qa/alpha79-review-evidence.json)
- 三批本地 Qwen3 任务分别使用 87、94、83 次请求，协作验收依次通过 0/3、1/3、0/3。第三批的 9 份独立读取原件有效，三份补丁在干净仓库重放后均通过 14 项业务检查。流水线及圆桌对原始计价有误判，主副模式出现重复委派和首次实现缺少写入。[实施记录](docs/implementation-status.md)

## 0.2.0-alpha.78 恢复待发修复与核对预算

- 验证或审查退回时保存轮次、原版本和交接范围。首个修复请求计费前暂停或预算耗尽，重启后可按原问题继续。任务详情显示待发轮次和触发原因，重新验证保留历史和两轮上限。[派发协议](docs/task-dispatch-contract.md#待发修复与预算)
- 调额后立即按累计用量与剩余预留刷新余额。Edge 与主仓 JAR 联调中，已用 3 次、其中预留 1 次，总额调整到 9、预留调整到 3，接口与页面均显示剩余 6 次、开发可用 4 次。验收时共用 7 次，保留原 3 次请求。
- Codex 阶段关闭插件、应用与钩子，Claude Code 阶段移除继承的插件目录。用官方 Windows CLI 和本地模型服务核对普通根及混合工作流，3/3 通过。两款 CLI 的确定性夹具覆盖等待容量时暂停和预算耗尽后更换 Worker 的恢复。[配置与开源依据](docs/research/pending-repair-and-native-config-2026-12-13.md)
- Windows 定向打包 273/273、源码分析 44/44、主仓协议 41/41、生产 Web 752/752 通过。Linux 定向 1,038 项中 1,023 通过、15 项 Windows 专属跳过，含必需沙箱 25/25。[Windows 验收](docs/qa/alpha78-pending-repair-win32.json) [Linux 验收](docs/qa/alpha78-pending-repair-linux.json)
- 工作区写入验收在根执行结束后核对同一租约，进程启动时间暂缺时按原身份只读复查一次。首轮进程检查失败后，复验 22/22 通过。Windows 完整核心 2,176 项中 2,139 通过、37 跳过，零失败和错误。[实施记录](docs/implementation-status.md)

## 0.2.0-alpha.77 普通原生根任务的源码快照与覆盖范围

- Codex 和 Claude Code 根模型阶段按原 Worker 领取、操作身份及读搜索权限登记 TypeScript 快照。阶段输入附带版本引用、项目源码计数与去重后的覆盖缺口。旧策略草稿在批准时复核原策略。[SOURCE 契约](docs/source-analysis-contract.md)
- 实现写入后，复读仍返回本阶段原输入。流水线审查退回后的修复能获取已修改的 `.ts` 和新增的 `.tsx`。独立审查读取自己的副本。API 的 `source_symbols` 继续核对实际请求与工具身份。
- 两次 Claude 路由探测等待超时后，调整官方 CLI 夹具的探测时限。两款根任务与混合流程 3/3 通过。Windows 源码分析 40/40、定向打包 352/352 通过。隔离 JAR 首轮协议检查遇到 EOF，测试模型服务按轮关闭连接后，同一 JAR 和主仓 JAR 各通过 41/41。[Windows 验收](docs/qa/alpha77-native-root-source-win32.json)
- Linux 定向回归去重后 726 项中 713 通过、13 项 Windows 专属跳过，含必需沙箱 25/25。补充回归中一次 Worker 启动或身份核验异常，后续整组通过。[Linux 验收](docs/qa/alpha77-native-root-source-linux.json)
- 并行 MCP 测试按模型请求实际到达顺序分配两个工具。Windows 正常完成与断连 2/2 通过。Linux 让两个节点分别先取得同一路由，两种顺序共 4/4 通过。断连时仅登记一次工具请求。[顺序复验](docs/qa/alpha77-native-root-source-win32.json)
- 本机按打包输入完整验证 2,144 项，2,107 通过、37 跳过。提交 `7bd68a1` 的 Ubuntu 和 macOS CI 成功。Windows 核心验证通过，第 44 步在 WORKTREE 重新验证时读取到 `HELD`，作业失败。[三平台 CI](docs/qa/alpha77-ci-7bd68a1.json)

## 0.2.0-alpha.76 混合工作流的实现节点与成果交接

- API 根任务可在新建、换版和重新开始时为实现节点指定 Codex 或 Claude Code。预检显示实际接收者和权限要求，互换节点路由或更改范围后需要重新确认。[流程协议](docs/workflow-contract.md)
- 原生节点消费本次 `stage_input` 并接收祖先文件。待补证据后续跑时，核对成功节点的请求、Worker 领取、尝试、证据与版本。每次原生尝试单独计入开发预算。
- 修复三种内置流程在实际创建时遇到的委派权限冲突、修改定义时遗漏项目归属造成的失败，以及一个会话缺少终态时误停同 Worker 其他会话的问题。职责移出原项目后，运行中的节点会重新核对授权。
- Windows 定向打包 129/129、混合流程与取消 24/24，通过官方 CLI 和本地确定性服务核对文件交接。Linux 定向 232 项中 229 通过、3 项 Windows 专属跳过，含 25 项必需沙箱检查。隔离和主仓 JAR 各通过协议 41/41，生产 Web 739/739 通过。[验收记录](docs/qa/alpha76-native-workflow-stage-input-win32.json)
- 本机完整核心 2,130 项中 2,090 通过、3 项检查点基线准备超时、37 跳过。相同输入与时限下检查点复验 21/21 通过。提交 `5ab5438` 的 Ubuntu 和 Windows CI 通过，macOS 核心有 1 项等待首个 MCP 请求超时。[三平台 CI](docs/qa/alpha76-ci-5ab5438.json)

## 0.2.0-alpha.75 普通原生根任务阶段输入与取消收尾

- 普通 Codex 和 Claude Code 根任务按阶段领取资料。调查、实现、圆桌各阶段、修复和独立审查用统一的标准输入引导，`stage_input` 逐次核验任务、Worker、路由、权限和输入版本。固定修复问题与审查证据，对嵌套 JSON 文本逐值脱敏。
- MCP `initialize` 支持 `2025-11-25`。仅完成握手或列出工具时，成功退出的 CLI 仍须核对实际输入消费回执。
- 修复进程退出与最后一次后代检查期间取消可能被记录为成功的问题。并发停止共用原进程身份和已观察到的后代，无法核验停止事实时保留 `UNKNOWN`。Linux Worker 取消测试同时核对预算、原操作、领取和延迟写入。
- 两款官方 Windows CLI 通过测试转发启动器连接本地确定性服务。Windows 定向 20/20 通过，Linux 必需沙箱 25/25 通过，同源隔离 JAR 本地 HTTP 与实际 Worker 验收 41/41 通过。版本检查与生产 Web 构建通过。[验收记录](docs/qa/alpha75-native-root-stage-input-win32.json)
- 提交 `55ae1ec` 的三平台 CI 全部成功。本机完整核心验证 2,114 项中 2,067 通过、11 失败、36 跳过。团队与流程各 14 项复验通过，终端两次复验分别有 1 项和 2 项准备超时。[三平台 CI](docs/qa/alpha75-ci-55ae1ec.json)

## 0.2.0-alpha.74 原生阶段输入桥接入 Worker

阶段输入桥接入原生 Codex/Claude 适配器和实际 Worker 协议。核心实际 loopback 地址、短期令牌和阶段输入摘要绑定原调用。Codex 注入固定 MCP 服务及 shell 环境排除配置，Claude 使用内联 JSON、严格 MCP 配置、restricted 模式和工具白名单。核心构造合法工具结果后登记消费回执，缺少回执的原生成功结果保留 `UNKNOWN` 并清空输出。API 保留原授权及回调生命周期。

补齐 Worker 取消后的 `STAGE_INPUT_STATUS`、`LOG` 收尾，保留原进程在 `waitFor` 返回前快速退出时的取消事实。原生回执解析兼容首 turn 前的合法 completed error 启动诊断。实际 `nativePrompt` 在输入记录前构造，字节数、SHA-256 和预览与 CLI stdin 一致。

最终定向第 08 批 **71/71** 通过，含官方 Codex 1 项、实际 Worker 取消 2 项、回执 64 项及原生桥 4 项。官方 Windows Codex 0.177.1 经测试转发 launcher 和本地确定性 Responses provider 完成 MCP、shell 写入及文件内容断言，shell 未继承桥令牌。Windows fixture 使用 `workspace/cli-temp` 并显式设置 `sandbox_workspace_write.exclude_tmpdir_env_var=true`、`sandbox_workspace_write.exclude_slash_tmp=true`，`strictOsSandboxValidated` 为 false。[alpha.74 QA](docs/qa/alpha74-stage-input-bridge-win32.json)

完整核心 `verify-02` 于 2026-12-13 09:59:26 至 11:43:05（UTC+08:00）自然结束，退出码 1。143 个测试套件共 **2,058 项，2,021 通过、2 失败、1 错误、34 跳过**，执行期间 336 项输入保持。原错误为 Claude help 预检，原两项失败为 Worker 取消回调预期。随后仅修改 `RuntimeIntegrationTest` 的 Windows 原命令转发夹具及 `WorkerCallbackCancellationTest` 两项预期，生产输入保持。两个测试类完整重跑 **70 项，69 通过、1 跳过、零失败和错误**，自然退出码 0。按原用例身份组合两批报告覆盖 143 套、2,058 项，得到 2,024 通过、34 跳过、零失败和错误，`fullVerifyPassed=false`、`singleCompletePassingRun=false`、`cleanBuild=false`。[alpha.74 QA](docs/qa/alpha74-stage-input-bridge-win32.json)

最终 `mvn -DskipTests package` 自然成功，JAR 为 45,419,675 字节，SHA-256 为 `d8d41d8924d1bc8bf550d9137327183f39cbe63a60c29bc2858ecec3c8a8020d`。461 个应用条目与原全量归档生产产物和当前 classes 逐字节一致。同一 JAR 的本地 HTTP/实际 Worker/API Workflow 验收 **41/41** 通过，运行前后摘要相同，烟测与核心均自然退出码 0。生产 Web 的 TypeScript/Vite 构建、版本与差异检查通过，范围内生产代码审查未发现阻断。产品 Workflow 入口仍只接受 API，真实供应商、官方 Claude、跨引擎交接与严格 OS 沙箱完整验收继续实施，M0–M3 完整退出为 **0/4**。原失败、中断及各批独立证据保留在 [alpha.74 QA](docs/qa/alpha74-stage-input-bridge-win32.json)。

alpha.74 提交 `c68cb25` 的 GitHub Actions Run `49065076073` 失败。Ubuntu 必需沙箱测试 24 项通过、1 项失败，取消用例未抛出预期的 `ExecutionException`，后续核心验证跳过。Windows 核心 2,058 项中 2,026 通过、1 失败、31 跳过，Claude 取消用例预期 `CANCELLED`，实际为 `UNKNOWN`。macOS 作业成功，核心 2,015 项通过、43 项跳过。[alpha.74 CI 回执](docs/qa/alpha74-ci-c68cb25.json)

## 0.2.0-alpha.73 阶段输入桥配置前置校验

新增原生 Worker 阶段输入桥配置值对象。它严格校验单次调用的 loopback HTTP endpoint、固定 `/api/mcp/stage-input/{id}` 路径和短期 `stage_` Bearer 格式，并为诊断提供不含令牌的摘要。定向 Java 21 测试 6/6 通过。该能力尚未接入 Worker、Codex 或 Claude 启动流程，真实混合阶段仍按计划继续实现和验收。

提交 `c065d753f44246b29bb16f426b5f69d1318922a3` 的 Run `48924902942` 及 Ubuntu、macOS、Windows 三个 verify job 已由公共 GitHub 页面确认成功，步骤级测试数量与 artifact 内容仍待核验。[alpha.73 CI Run](https://github.com/lihe-he/multi-agent/actions/runs/48924902942)

alpha.72 准确提交的三平台 CI 仍在收尾，Ubuntu 的唯一失败步骤由 Maven Central HTTP 429 引起，Windows 与 macOS 结果待自然结束后记录。

## 0.2.0-alpha.72 独立客户端验收契约修正

独立客户端生产验收中的职责试运行请求补充 v4 必需的 `mcpActionKeys` 空数组，使未申请固定 MCP 动作的 read/search 候选仍符合预览与启动协议。烟测保留非 200 响应正文，为试运行详情轮询设置独立的 20 秒请求时限，并将样例收尾等待提高到 180 秒。若等待仍超时，会保留原任务和派发状态供定位。

alpha.71 准确提交 `e0cd7feac015b712241522614433ebfef9e7b168` 的 GitHub Actions Run `48812776828` 三个平台均仅在 standalone 生命周期步骤失败，原因是上述试运行选择体缺少 v4 字段。本机 alpha.72 最终 JAR 的 standalone 场景通过，核心自然退出且 JAR 摘要未变。完整核心测试随 alpha.72 准确提交 CI 验证，M0–M3 退出和完整混合 CLI 仍未完成。[alpha.72 QA](docs/qa/alpha72-standalone-ci-followup-win32.json)

## 0.2.0-alpha.71 固定 MCP 职责候选试运行

新候选使用 v4，支持显式选择样例根任务已确认的固定 MCP 动作。任务详情增加重新授权入口，候选界面展示固定参数、服务版本、超时和累计预算，分别确认预览、真实试运行和发布。v1–v3 保留创建时协议，直接副任务沿用单层委派约束。

固定调用核对父运行成功模型请求的 alias、原 toolCallId、空参数摘要、候选与原 Worker 来源。原操作身份及累计工具预算沿根任务保存，全部选定动作均成功并确认停止后才覆盖 mcp。业务失败、UNKNOWN、未停止与来源损坏阻止发布。外部等待、STDIO 进程与导出保留同一候选来源。

固定 MCP 动作试运行在发布时核对结束后的根开发预算，纯文件与委派试运行保留后续合法委派后的发布行为。历史协议夹具按创建时协议保存未支持能力，响应丢失后的派发状态沿用 UNKNOWN，并验证同目录重启后原动作不重放。

Worker 已发送回调在原回执返回前保持序列，取消与中断先完成原回执收束再记录结束。试运行停止轮询使用轻量状态检查，实际动作继续完整核对当前输入。Windows 详细快照缓存原 JVM 父身份，每份快照继续验证原 PID 与出生时间。

子任务原证据兼容既有缺省 taskId 的保存格式，显式提供的任务编号仍须匹配原根。界面夹具改为实际后端结构，并用 alpha.67 与 alpha.71 的真实 HTTP 回执核对兼容及错误来源拒绝。原协议圆桌及包含依赖委派、MCP、采纳和根质量门禁的团队验收总等待改为 240 秒，依据原运行中各阶段持续成功的时间记录确定。

新增最终 JAR、冻结生产 Web 与 HTTP/STDIO 本机 echo 的真实发布验收，并接入三平台 CI 和证据保全。最终生产 Web 729/729、MCP 生产浏览器 19/19、Markdown HTTP 24/24、原协议集成 41/41 与修正后核心兼容定向 7/7 通过。完整本机核心尝试中断及两次集成超时的原结果保留，准确提交三平台 CI 另验。最终产物、原失败和范围见[本版 QA](docs/qa/alpha71-release-win32.json)。完整 T32、T25/T26、混合运行器及 M0–M3 退出继续按计划实施。

## 0.2.0-alpha.70 开发候选：alpha.69 三平台 CI 故障复核

职责历史浏览器测试等待本地核心就绪或可见且启用的“重试连接”入口；若初始化明确失败，则显式重试后继续，避免未连接页面上的缺失按钮掩盖真实失败。配置读取次数独立核对，历史保留严格的一次第一页和一次续页，并补充首次配置 HTTP 503 后显式恢复的回归。Linux 原生 Worker 取消用例在断言失败时报告实际异常；候选 UI 用例记录 Playwright 页面关闭与浏览器断连时刻，供 CI 排查清理阶段失败。

alpha.69 准确提交的原三平台失败继续保留：Linux 取消路径返回 `ApiException` 而非预期的 `CancellationException`，具体消息尚未取得；macOS trace 显示 `workbench-config.json` 的 200 响应体处理跨过既有 5 秒期限；Windows 候选测试断言通过，Playwright context 收尾阶段报已关闭对象。alpha.70 最终审查修正后的生产 Web 完整回归 **652/652**、生产定向 **21/21** 通过，零失败、跳过和 flaky；源码和产物摘要保持，历史截图恢复。核心 `package` 已发现两项职责试运行等待超时，完整结论及新提交三平台 CI 待验。开发服务器误用产生的 6 项失败、独立审查修正和核心原超时分别保留，准确记录见 [alpha.70 CI 后续 QA](docs/qa/alpha70-ci-followup-win32.json)。

## 0.2.0-alpha.69 开发候选：同机共享 API 模型容量（本机验收完成）

使用同一物理共享目录的同机核心通过独立 SQLite 账本约束 API 请求：总模型并发 2，规范化实际 endpoint/model 服务并发 1。共享预留、本地请求/预算提交和 HELD 绑定完成后才发 HTTP；等待取消不花请求预算、不持续持有进程。UNKNOWN 在核心退出后继续占位，仅原物理 DATA_DIR 能恢复并精确核对原请求。新增只读认证诊断和生产设置页，schema 升至 20，旧库未决请求缺少共享来源时在升级提交前拒绝。范围与身份锚限制见[共享容量契约](docs/shared-model-capacity-contract.md)。

完整核心 `clean verify` **1,993 项**（1,960 通过、33 条件跳过、零失败和错误），生产 Web 完整回归 **651/651**；定向 **175/175** 是完整回归子集。最终 JAR SHA-256 为 `6c51444a6a53fc6622c016a91d8c6b72525221c2e79e66b38ac23255916c3445`，同包三核心共享容量 **8/8**、原模型预约 **10/10**、Workflow 节点资源 **10/10**、原协议 **41/41** 及独立浏览器/桌面生命周期通过。Standalone 静态白名单补齐 `theme-init.js`，实际浏览器响应核对 200、MIME、字节与摘要。最初 clean 失败和测试路径错误原样保留；详细证据、构建来源限制与未覆盖范围见[发布 QA](docs/qa/alpha69-shared-model-capacity-release-win32.json)。

本轮交付 T25/T26 的同机共享容量切片，完整自然反向等待环、外部等待图、混合 CLI、长期负载及三端实际发行继续验收。M0–M3 完整退出仍为 **0/4**；提交推送与准确提交的 CI 单独核对。

## 0.2.0-alpha.68 开发候选：仓库整合队列与部分采纳（本机验收完成）

任务人工验收会持久登记原仓库整合候选；按执行节点和 Git 公共目录物理身份排队，并用跨队列路径阻塞保护尚未核对的写入。候选文件可预览前后内容、摘要和冲突，也可逐文件部分采纳；采纳保持原 index、HEAD、分支、配置、未选择文件及用户未跟踪内容。写入中断保留 `ADOPTION_UNKNOWN` 路径进度，重启不重放；人工核对须重新检查原项目、执行节点、绑定版本、授权和物理仓库身份。任务 ZIP 包含整合记录及引用的检查点对象。

生产 Web 构建通过，仓库整合/工作区/差异/检查点生产界面定向回归 **140/140** 通过。Windows Java 队列、路由及运行时回归 **66 项**（64 通过、2 条件跳过），无失败或错误。alpha.68 最终 JAR SHA-256 为 `9c3d7ddf7c2528a3201493c7e45595e82e74660b31e2cabfd2b08b9aac155d09`；真实 Git、独立 Worker、CLONE/WORKTREE、浏览器部分采纳、重启和 ZIP 端到端检查 **9/9** 通过。首次 Java 队列隔离失败、UI 选择器失败和 smoke 夹具字段假设均保留原始回执，并在后续批次修正和重验。完整本机范围见 [alpha.68 QA](docs/qa/alpha68-repository-integration-win32.json)。

本版是计划 T17 的文件级增量，不完成完整语义冲突分析、代码块采纳、组合版本验证及独立复审绑定；M0–M3 完整退出仍为 **0/4**。准确提交 `b6175eb` 已推送；原 CI Run `48233716460` attempt 1 的 macOS 成功、Ubuntu standalone 失败、Windows 原生终端/崩溃恢复步骤取消，根因与取消原因尚未证实，详见[原 CI 回执](docs/qa/alpha68-ci-b6175eb.json)。

## 0.2.0-alpha.67 开发候选：单层受控委派试运行（本机验收完成）

新职责候选使用 v3 协议，增加固定 API 副 Agent 的单层委派、显式等待和按写入权限采纳。父子均使用独立副本，子任务移除 delegate/mcp，能力交集与原根开发预算继续约束全部调用。发布核验真实子成果、父等待/采纳来源、固定定义和路由版本、累计委派变化及 Worker 完整收尾；v1/v2 历史协议保持。

原生命令 stdout/stderr 使用独立命名守护平台线程读取，避免阻塞管道读占用虚拟线程载体。

候选生产 Web 完整回归 **556/556** 与定向回归 **63/63**、后端职责集成类 **26/26** 通过，零失败、跳过、重试或 flaky；全量首轮的一项测试断言错误经修正后通过重跑，首轮报告保留。完整核心 `clean verify` 已完成，**1,889** 项中 1,858 通过、31 条件跳过、零失败和错误，Maven 构建成功。同一 JAR 的职责 Markdown HTTP **24/24**、原协议 **41/41** 通过，JAR SHA-256 为 `83e93af51923cdcb4180039980179144089fd2711b0791560c74a987139fd65a`。此前 Java 全类间歇失败及超时原样保留，触发原因尚未证实。准确提交 `458d745` 已推送，Windows/macOS/Ubuntu 三平台 CI 通过；alpha.66→alpha.67 的同 `DATA_DIR` 持久记录读写及重启样本验收通过。MCP 职责试运行、完整 T32 和外部业务质量仍待完成。准确日志和范围见 [alpha.67 QA](docs/qa/alpha67-agent-definition-delegate-win32.json) 与[实施记录](docs/implementation-status.md)。alpha.66 准确提交的原三平台 CI 已自然成功，见 [alpha.66 CI 回执](docs/qa/alpha66-ci-2e54e04.json)，不归于当前开发候选。

## 0.2.0-alpha.66 开发候选：Workflow MCP 依赖降级与受控恢复

Workflow 节点的固定 MCP 动作在派发前确认离线（`NOT_SENT` + `SERVICE_UNAVAILABLE`）或收到业务失败回执（`ACKNOWLEDGED` + `isError=true`）时，仅阻塞当前节点（`WAITING_INPUT`）及下游依赖（`BLOCKED`），无关并行分支继续完成并保留证据，根整合与必要验证门禁不跳过。已派发未确认或回执格式非法的动作保持 `UNKNOWN`，阻止 `resume`、`mcp-authorization`、`workflow-restart` 及人工核对后的自动重放。

同代恢复保留 `workflowRun` 原始创建来源并严格校验活动尝试与租约身份；确认未发送的离线动作支持同代 `resume` 及重新授权后跨代 `workflow-restart`（`approve` 或 `resume`）按原操作链重试，移除离线可选绑定或修正参数后重开流程按当前授权恢复并保留历史回执。任务详情新增“业务失败”“服务离线未发送”状态徽章。

Windows 受影响核心回归 **78/78**、最终 JAR 进程恢复 **11/11**、原协议 **41/41**、生产浏览器定向 **30/30** 通过；原失败与未覆盖边界见 [alpha.66 QA](docs/qa/alpha66-mcp-workflow-recovery-win32.json)。alpha.65 提交 `cb0a56f` 的原三平台 CI 已全部自然通过，见 [alpha.65 CI 回执](docs/qa/alpha65-ci-cb0a56f.json)。M0–M3 完整退出仍为 **0/4**。

## 0.2.0-alpha.65 开发候选：职责验证能力受控试运行

新建的职责候选使用 v2 协议，可在独立副本运行原完成约定已确认的验证命令。试运行须同时申请修改能力并具备完整读写范围；发布覆盖验证能力前，服务端核对原模型工具调用参数、白名单命令、成功状态、退出码和完整输出回执。候选摘要绑定 v2 协议版本；缺少版本字段的历史 v1 候选继续使用原摘要与原覆盖语义。界面展示验证范围约束和实际命令，版本历史夹具固定配置响应以免无关初始化时序影响用例。

超限命令输出以有效的 JSON 预览交付给模型，原回执中的截断标志仍用于发布判断。本机 Java、最终 JAR 和生产浏览器验收范围见 [alpha.65 QA](docs/qa/alpha65-agent-definition-verify-win32.json)。

## 0.2.0-alpha.64 开发候选：真实 MCP stdio 停止确认链路

新增真实 stdio helper 集成验收，绑定操作、原 process-session、PID/出生时间、服务身份与任务来源。可控测试 adapter 延迟原生停止请求期间，诊断保留原传输和容量，probe/call 及任务/进程核对均被阻止；释放门闩后核验同一进程退出、原操作核对及新任务执行，旧副作用不重放。adapter 是测试注入，不能代表操作系统拒绝终止。

完整核心回归、MCP 集成类和最终 JAR/生产 Web 验收完成前，不据本地定向测试声明完整 T25/T26、M2 或 M0–M3 通过；跨核心等待环和远端 UNKNOWN 的全局占用/恢复仍未验收。

alpha.63 准确提交 `a44dd11` 的原 CI attempt 1 后续三平台均以失败结束：Windows 核心测试/打包、macOS 桌面生命周期、Ubuntu UI 交互。Job 日志下载返回 403，根因未证实；[原 CI 回执](docs/qa/alpha63-ci-a44dd11.json)只记录该 SHA 的平台终态。

## 0.2.0-alpha.63 开发候选：API 模型与路由全局预约

## 0.2.0-alpha.60 开发候选：真实资源持有、等待关系与只读诊断

资源申请、持有租约和 Team 的 `wait_agent` / `dependsOn` 等待分别登记原 task、根执行尝试、AgentRun 和操作来源。容量感知检测拒绝闭环中最新尚未派发的等待，保留原租约、工具和持久写入保护；取消只移除原待申请动作。Worker 派发前的明确 4xx 准入拒绝进入等待输入，5xx、已派发和收尾不确定继续保持 UNKNOWN。

“资源与设置 → 资源与运行状态”新增只读持有与等待面板，展示实际数量、原租约、待申请、团队依赖、资源不足和最近循环拒绝。手动刷新、断连清除及连接身份核对防止迟到快照覆盖；HTTP 与嵌套列表均有界，没有强制释放入口。[资源诊断约定](docs/resource-diagnostics-contract.md)

Windows 首批受影响 Java 回归 **176 项、174 通过、2 失败**。两个新增 503 用例错误期待释放，而生产正确保持 UNKNOWN；仅修正测试期望后，实际循环及五个 Worker 准入边界用例 **6/6**，正常打包。两个批次生产源码相同，不合计为一次完整核心回归。最终 JAR 的 432 个应用条目与编译产物逐字节相同；同包原协议 **41/41**、实际资源 HTTP/浏览器 **6/6 项检查**、生产 Web **402/402** 通过，零跳过、重试和 flaky。真实资源链路核对同路由排队取消、零调用预算、原 HTTP 与租约保留、三阶段收尾和原进程退出；1440px/430px 截图已检查。详见 [alpha.60 QA](docs/qa/alpha60-resource-diagnostics-win32.json)。

alpha.59 原提交 `c905aec` 的 attempt 1 已自然结束：Windows、Ubuntu 成功，macOS 在 387 项生产界面用例中有一项配置初始化失败，后续生命周期与打包跳过。[原 CI 回执](docs/qa/alpha59-ci-c905aec.json)保留失败；本版仅为候选协议夹具明确绑定默认公开配置，产品超时、断言和重试策略保持原规则。原浏览器调度超时的具体机制尚未证实，本机成功不替代新提交的三平台 CI。

阶段资源声明到实际申请、外部 MCP/进程/写入保护等待图，以及远端 UNKNOWN 的全局容量和恢复继续实施；完整 T25、T26、M2 尚未完成，M0–M3 完整退出仍为 **0/4**。

## 0.2.0-alpha.59 开发候选：职责候选真实试运行与明确发布

职责编辑、Markdown 导入与历史恢复统一建立不可变候选。用户选择已确认并完整收尾的样例，查看真实目标、完成约定、规则来源、权限、范围、路由和调用上限后，在独立 Git 副本执行，再分别确认发布。正式版本在发布前保持不变；旧任务和 Workflow 保留原快照。纯停用继续允许即时撤权，旧直接保存、导入及回退接口返回明确迁移错误。

试运行使用原根累计开发预算，保留验证预留；实际 read/search/write 的覆盖来自绑定原成功请求与工具身份的 Worker 文件账本。首版尚不覆盖 verify、delegate、mcp，含未覆盖能力或缺少实际工具证据的候选不能发布。发布重新核对输入、授权、原根执行及 Worker 停止事实，在同一 SQL 事务内完成 CAS、历史归档、候选状态与原发布回执。取消、UNKNOWN、冲突和丢回执沿原身份处理，读取恢复不会自动新建执行。

Windows 首批受影响核心回归 **294/294**；补充完整输入预览与事件文案后，最终 **98/98**，零失败、错误和跳过。相同最终 JAR 的职责 HTTP **20/20**、原协议 **41/41**、独立核心与客户端生命周期通过；生产 Web **387/387**，零失败、跳过、重试和 flaky。1440px/430px 真实浏览器均完成候选、试运行与发布，并核对原样例与预算。两个核心批次分别保存，不合并为完整核心回归；准确范围、夹具原失败及摘要见 [alpha.59 QA](docs/qa/alpha59-agent-definition-trials-win32.json)。完整 T32、M0–M3 退出条件仍未全部满足。

## 0.2.0-alpha.58 开发候选：职责历史版本与明确回退

职责卡片新增有界历史浏览、完整职责预览与确认回退。回退只恢复历史职责内容，并创建单调递增的新版本；当前项目、路由、停用状态及已有宿主元数据保留。冲突、迟到或残缺回执不会自动重发，也不会替换当前绑定。

历史读取核对真实归属和版本，缺失版本不从任务快照补造，损坏或重复版本明确拒绝。历史损坏仍允许内容与绑定不变的纯停用；旧内置能力排序和范围表示不会阻挡撤权。Workflow 固定职责使用相同历史核验，进行中任务与授权边界保持原快照。接口及范围见[职责协议](docs/team-contract.md)。

同时修复 alpha.57 原 Ubuntu CI 暴露的预算竞争：开发额度耗尽只停止新派发，已承诺节点继续收尾，实际失败与 UNKNOWN 保持原状态。两项相同字节反例在旧实现失败、修复后通过，原 CI 失败及其他平台结果见[准确提交记录](docs/qa/alpha57-ci-84dd76a.json)。

本机功能定向 **107/107**，SQL 表别名规范调整后相关定向 **54/54**、同 JAR 职责 HTTP **17/17**、原协议 **41/41**、生产 Web **353/353** 通过；新增回退与预算反例、旧候选结果及产物摘要分别见 [alpha.58 QA](docs/qa/alpha58-agent-definition-versions-win32.json)。本版完成 T32 的历史浏览与回退部分；[候选试运行后发布](docs/research/agent-definition-trial-design-2026-12-04.md)继续实施。M0–M3 完整退出仍为 **0/4**。

准确提交 `9c67d95` 的原 attempt 1 三平台 CI 已自然成功，完整核心零失败和错误，Web 各 **353/353**；条件跳过、后续生命周期与打包步骤见[原 CI 回执](docs/qa/alpha58-ci-9c67d95.json)。结果仅属于该提交。

## 0.2.0-alpha.57 开发候选：M2 状态控制与 Markdown 职责模板

职责页新增 YAML frontmatter + Markdown 正文的导出、校验预览与确认导入；更新使用版本 CAS，无编号内容以稳定编号防止响应丢失后的重复创建。模板不携带宿主路由、项目或凭据，实际能力继续取任务授权交集。格式与边界见[职责协议](docs/team-contract.md)。

Workflow 新增只读 `REFLECT`、节点受控迁移及收尾轨迹，以及原模型循环内最多一次的证据补充核查。核查收窄至原 read/search，保留消息、用量、调用限制和 99 响应轮压缩；未决、预算不足及现场变化不会被成功模型响应覆盖。输出文本去重仅用于发现重复回显，原始事实的独立支持度保持未验证。[流程协议](docs/workflow-contract.md)

计划书更新为 1.2，增加从 M2 到 M4 的[有序任务清单](docs/m2-iteration-plan-2026-12-04.md)和[固定开源设计研究](docs/research/m2-state-reflection-markdown-2026-12-04.md)。完整产品验收继续实施，本版不据局部功能宣布 M0–M3 全部退出。

进入证据核查续行时同步撤销原阶段输入桥，旧令牌与原读取器都拒绝继续使用；受控反例在旧包失败、同一测试在新包通过。早先 98 项通过及原产物分别留存。

最终 Windows 两次核心定向回归分别 **30/30** 与 **61/61**，共 **91 项**，零失败、错误和跳过；该范围不代表完整核心回归通过。最终 JAR 的 Markdown HTTP **9/9**、原协议 **41/41**、公共符号 HTTP **13/13** 及生产 Web **341/341** 通过。原编译错误、199 项中的 15 次失败及摘要反例的 11 项/7 失败分别保留，准确批次和边界见 [alpha.57 QA](docs/qa/alpha57-m2-workflow-markdown-win32.json)。M0–M3 的完整退出仍为 **0/4**，职责发布前试运行与回退等剩余工作继续按任务清单推进。

## 0.2.0-alpha.56 开发候选：同视图 TypeScript 定义与引用

公共符号结果支持沿同一分析视图查询定义和引用，保留原捕获输入、查询身份与当前授权；异步重放与续查复用原账本及停止边界。该实现已随 `369dc00` 提交；完整验收范围见[实施记录](docs/implementation-status.md)，未据查询往返测试宣称完整产品验收。

## 0.2.0-alpha.55 开发候选：异步符号读取竞争修复

修复异步查询登记证明或发布结果时，正常 GET、分页及幂等重放误返回 `409 PUBLIC_SYMBOL_SOURCE_UNAVAILABLE`。最终事实锁发现检查版本已变化后，重新在锁外核验当前授权、物理目录和完整证明；最多八次，持续变化返回 `PUBLIC_SYMBOL_READ_BUSY`。证明损坏、目录替换和授权变化仍拒绝，取消继续先保存停止意图。

alpha.54 原 CI attempt 1 的 Ubuntu/macOS 均在同一异步轮询失败，Windows 自然成功。两份失败 artifact 的摘要和原 HTTP 409 响应均已核对，[原始 CI 回执](./docs/qa/alpha54-ci-4a7f0eb.json)保留准确结论。依据 [OpenJDK 乐观读取研究](./docs/research/public-symbol-read-retry-2026-12-03.md)补充五项正常竞争回归，修复前均失败，修复后通过；原六项损坏/替换反例和新增持续竞争上限检查通过。

最终受影响核心回归 95/95，实际固定引擎 PROJECT/TASK 往返 4/4，同一最终 JAR 的公共 HTTP 10/10、原协议集成 41/41，生产 Web 构建通过。新增 HTTP 并发 GET、分页、同步与异步重放检查要求均成功且只增加一次分析。完整范围、自然退出与产物摘要见 [alpha.55 QA](./docs/qa/alpha55-public-symbol-read-retry-win32.json)。同视图定义/引用续查继续实施，首发 M0–M3 完整退出仍为 0/4。

## 0.2.0-alpha.54 开发候选：公共 TypeScript 符号名称查询

知识页可以切换关键词与 TypeScript 符号名称查询，展示固定引擎、分析视图、声明定位、原捕获/分析/合并覆盖和进程回执。公共项目查询与任务查询沿原路由分别限定项目文件和 READY 任务工作区，使用独立 query owner、私有持久 proof 与不可变对象；不制造 ROOT operation、成功模型回执或调用额度。固定开源依据来自 TypeScript 5.7.2 的 ScriptSnapshot 与 Program 同步实现，worker、compiler、95 份标准库及 wire2 pins 保持。

项目符号候选可以选入同项目任务。冻结与每次实际消费均核对原声明身份、精确 UTF-16/UTF-8 定位、原项目物理目录以及整份已捕获 Program 的源码与 package 元数据；READY 任务副本也须一致，所有必要输入都在 read/search 范围内。依赖变化在模型发送和额度承诺前拒绝整组，保留原 PARTIAL 与未证明依赖闭包。

独立审查修正了停止未知被撤权/取消收尾降级、同名引用借用原声明身份，以及取消响应和诊断/反馈页绕过原目录物理身份检查的问题。历史复核与最终读取之间发布新结果的窗口也已收紧，实际返回时在同一事实锁内比较原 query/proof 版本。取消意图仍先持久保存并通知原监管进程，返回历史内容需要重新证明可读；失效的诊断隐藏来源、覆盖与消费资料，原人工意见可继续追加更正、撤回。

新增最终 JAR 公共 HTTP 驱动与显式 PROJECT 选材→模型 HTTP、TASK READY 往返，接入三平台 CI，准确测试名单、原失败和验证范围分别保留。运行与协议见[公共符号查询约定](docs/public-symbol-query-contract.md)。alpha.53 原提交 `e626e7f` 的[三平台 CI](docs/qa/alpha53-ci-e626e7f.json)已自然成功，alpha.52 原 Windows 目录占用原因仍未确定。公共定义/引用续查、语义混合检索、完整配对评测及 M0 至 M3 完整退出继续实施。

## 0.2.0-alpha.53 开发候选：固定项目的检索质量基线

新增无模型依赖的本机检索质量入口，通过当前最终 JAR 的生产 HTTP 查询与完整候选分页执行固定项目用例。人工预置的期望来源独立于实际候选，分别记录关键资料召回、来源身份与内容摘要、过期命中、服务及端到端耗时；业务词漏召回和过期资料仍被命中保留为质量缺口。

数据与知识每轮重建，缓存口径为 `REBUILT_DATASET`；分页、记忆停用、会话版本变化和非法查询拒绝单列，不混入质量样本。评分规则与实际 JAR 基线接入三平台 CI。固定开源依据来自 LlamaIndex 与 BEIR，运行与完成状态见[质量基线约定](docs/retrieval-quality-baseline.md)。本版不启动模型或嵌入评测，SOURCE、语义混合、冷热效率和完整配对任务评测分别保留未评状态。

基线进程隔离继承的 Spring 和 Git 配置，固定本轮 attributes、excludes 与 hooks，核对提交跟踪的全部语料。受控 XDG 编码属性、全忽略规则和 Spring 覆盖同时注入的最终三轮仍正常完成，配置及外层验证回执独立保留。

修复真实 SOURCE 验证驱动的用例名单：alpha.52 新增定义与引用两个用例后，驱动仍按旧的三项计数，导致 Java 测试全部通过后被错误拒绝。现要求准确的五项名称及两套完整 XML，并在 CI 保存驱动回执、失败详情和日志。原失败与修正后的实际驱动结果分别保留，不放宽用例、超时或跳过规则。

对原 Windows 后代进程用例增加五阶段只读留证，在 JUnit 临时目录外保存原进程身份、信号、调用结果与目录状态；原工作目录、超时、断言和临时目录清理继续执行。本机一次定向成功及有限探针尚未复现原 CI 的目录占用，原错误原因仍未确定。

## 0.2.0-alpha.52 开发候选：任务检索诊断与人工意见

任务详情统一展示原关键词选材与根 API 的 SOURCE 符号、定义、引用调用，保留原能力、三份覆盖、版本与耗时；模型请求页可以回到原诊断。宿主从成功 assistant 响应及最终工具消息字节核对真实来源，普通请求和压缩请求分别保存绑定。未发送、仅省略回执、等待传输与远端接收未知各自保留，不据此判断模型已采用资料。

新增无关资料、缺失参考及追加更正、撤回历史；反馈的来源版本由服务端派生，幂等冲突返回 409，不修改原候选、任务资料或额度。当前 ROOT 读取能力或项目绑定失效时只显示诊断身份与原状态，隐藏来源定位、计数和覆盖；原意见仍可沿捕获版本更正、撤回。导出所有历史页在同一当前授权边界内投影。独立审查修正了 SQLite 数字往返造成的合法 SOURCE 终态误拒和多页导出的授权一致性问题。

最终 JAR 定向构建 **211/211**、同包 HTTP **41/41**、完整生产 Web **319/319** 通过；真实 Process Worker 五种 SOURCE 场景均通过。同 hash JAR 的生产浏览器联调完成“退订”备注选材→真实符号、定义、引用→六次工具消息绑定，以及人工意见、更正、撤回与重启留存。原失败、完整口径和准确提交 CI 分别见 [alpha.52 QA](./docs/qa/alpha52-retrieval-diagnostics-win32.json)。固定开源思路来自 [Langfuse 人工注释与 TypeScript NavigateTo](./docs/research/retrieval-diagnostics-2026-12-03.md)，协议见[检索诊断契约](./docs/retrieval-diagnostics-contract.md)。这些局部验证不代替完整 M1/T31、144 次质量评测或首发 M0–M3 验收。

alpha.51 准确提交的 macOS CI 在初始化配置后触发五秒连接期限，未进入检查点业务断言；原失败已保留。本版增加页面返回共享读取、HTTP 200 后 JSON 正文超期的生产页面回归，保持原期限和显式重试。原 trace 缺少应用层异步时序，尚无证据确定生产代码缺陷或 macOS 根因，不能将新回归通过称为原问题已修复。

## 0.2.0-alpha.51 开发候选：从检索结果创建任务

知识页支持跨页勾选最多 8 条项目资料，为同项目的标准 API 任务创建草稿。任务详情展示选材版本、来源与顺序；模型请求页展示实际发给主 Agent 调查或设计阶段的资料回执。显式选材的任务不再自动附加所有项目记忆。后续阶段的交接排除这次分析输出，以免原文随模型回显转发。

普通请求和压缩请求均在承诺调用额度前重新核对选材；来源撤回、授权变化或超出字节上限时不会再发送。压缩的来源摘要纳入所选消息，保留原 99 响应轮周期。具体适用范围、开源依据与本机验证分别见[请求契约](./docs/model-request-contract.md)、[LlamaIndex 研究](./docs/research/task-retrieval-selection-2026-12-02.md)和 [alpha.51 QA](./docs/qa/alpha51-task-retrieval-selection-win32.json)。上一版本准确提交的三端结果已补记在 [alpha.50 QA](./docs/qa/alpha50-project-query-win32.json)。

联调中还修正了正常 Worker 心跳可能触发的错误拒绝：物理目录和现场核验前后的授权比较排除节点 `lastSeenAt`，其他授权事实仍完整比较。相同新增测试在原 class 上复现两条心跳失败，修正后独立 44 项通过；两次早期浏览器拒绝的具体异常未捕获，仍保留原失败证据，不据此断言各自的精确原因。

## 0.2.0-alpha.50 开发候选：项目文件、记忆与会话统一检索

桌面用户现在可以在知识页勾选来源，用同一个关键词查询项目文件、有效项目记忆和本项目会话中的备注、任务目标。各来源轮流提供结果，共用一个返回上限和分页序号。结果页区分已匹配、已返回、本页条数和未覆盖的原因。重新读取原查询时会核对数据库记录；已停用的记忆、已变化的会话不会再次返回旧摘录或来源文本。MCP 项目查询仍限文件，任务查询仍限已授权的隔离工作区。

审查修正了捕获失败文件的一致性标记，并将每条命中的记忆来源预览限制为 256 个 Unicode 码点；预览以外的修改仍会使旧结果失效。修正后的核心定向回归 **99/99**、本机协议检查 **38/38**、生产知识页用例 **9/9** 通过。使用同一份 JAR 的真实浏览器联调验证了跨来源分页、长来源预览、会话变更和记忆停用。范围、原始失败与全量验收边界见 [alpha.50 QA](./docs/qa/alpha50-project-query-win32.json)。

## 0.2.0-alpha.49 开发候选 — TASK_USER 任务工作区检索

接通本地桌面 `LOCAL_OWNER` 的任务查询 HTTP 闭环：在已核验的 READY 隔离工作区中同步或异步检索，支持状态/候选读取和 revision 校验取消。查询主体由服务端从 task、execution、confirmed contract 与物理 workspace 回执重算；捕获前、发布前、排队领取和查询读取均复核当前授权，`TaskQueryPolicy` 在来源属性、正文及诊断进入捕获结果前约束 `read ∩ search` 范围。项目 grant 不能访问任务路由，结果不返回绝对路径。

账本显式记录 `TASK_WORKSPACE` 来源、任务归属和按任务隔离的幂等键。SQLite schema 从 16 升至 17；迁移重建快照及其候选/遗漏子表并检查外键，保留现有行。Windows OpenJDK 21 的查询、路由、授权和迁移定向回归 **58/58** 通过；完整核心回归 **1479 项、0 失败、31 项条件跳过** 通过并产出 JAR（SHA-256 `cd1348833ddf5b809a706c8dabb07888fb4784b01a1d254a23aa9dff648df64f`）。版本声明测试 **4/4** 通过，生产 Web 构建通过。提交 `0b43bc3` 的 [CI](https://github.com/lihe-he/multi-agent/actions/runs/46854510863) 中 Windows 通过；Ubuntu 下载 Maven 依赖时收到 HTTP 429，macOS 未获 runner 后取消。详见 [alpha.49 QA](./docs/qa/alpha49-task-query-win32.json)。

## 0.2.0-alpha.48 开发候选 — 查询取消来源校验

修复异步查询取消路由误取消同步查询的竞态。查询账本在创建事件中区分 `SYNCHRONOUS_QUERY_CREATED` 与 `ASYNC_QUERY_ENQUEUED`；存储层在同一事务中核验异步来源、当前修订、状态与授权摘要，再执行取消 CAS。同步查询取消返回 409 且不写入新事件，捕获完成后仍可按原修订发布；异步排队取消和捕获期间取消继续生效。新增同步捕获拒绝取消并正常发布回归，并确认排队取消不会生成快照或候选。

Windows OpenJDK 21 定向查询、路由和队列回归 **29/29 通过，零失败、错误、跳过**；独立只读审查未发现阻断缺陷。完整核心 alpha.48 验证与准确提交三平台 CI 尚待终态。alpha.47 的完整核心最终为 **1472 项、0 失败、0 错误、31 条件跳过，BUILD SUCCESS**；其准确提交三平台 Actions run 以 Windows `Core tests and package` 失败结束，Ubuntu/macOS 最终 job 结论尚未独立确认。详见 [alpha.48 QA](./docs/qa/alpha48-cancel-origin-win32.json)、[alpha.47 QA](./docs/qa/alpha47-async-query-win32.json)及[alpha.47 CI](https://github.com/lihe-he/multi-agent/actions/runs/46811609343)。

## 0.2.0-alpha.47 开发候选 — 公共异步查询与取消路由

将 alpha.46 的持久检索队列接入项目限定 HTTP `POST /projects/{id}/queries/async` 与 `POST /projects/{id}/queries/{queryId}/cancel`。服务复用已有主体解析、当前授权复核、所有者检查和账本 revision CAS；取消在结果发布前获胜时不保存快照或候选。同步查询创建、只读查询/分页及项目限定 MCP 工具未改动；初版取消路由仍可误作用于同步查询 ID，该缺陷在 alpha.48 中修复。桌面 Bearer 异步创建、状态轮询、过期 revision 拒绝以及捕获期间取消赢得发布竞争均有路由回归。

Windows OpenJDK 21 的异步查询定向回归 **28/28 通过，零失败、错误和跳过**。新增路由测试第一次运行有一项测试断言错误：分页响应没有 `total` 字段；断言改为验证候选列表为空后，同一测试集合通过。完整核心验证最终 **1472 项、零失败、零错误、31 条件跳过，Maven BUILD SUCCESS**，并打包 alpha.47 JAR；生产 Web 构建和版本一致性回归通过。准确提交的 [GitHub Actions run 46811609343](https://github.com/lihe-he/multi-agent/actions/runs/46811609343) 总体失败，Windows `Core tests and package` job 退出码 1；Ubuntu/macOS 最终结论未能独立确认。详见 [alpha.47 QA](./docs/qa/alpha47-async-query-win32.json)。

## 0.2.0-alpha.46 开发候选 — MCP 公共查询与可取消检索队列基础

在 alpha.45 的同步项目文件查询账本上接入项目限定 MCP `project_query` 工具。`tools/list` 申报固定的 `requestId/query/limit` JSON Schema；`tools/call` 严格拒绝未知参数，令牌只能访问精确 `/api/mcp/rpc/{projectId}`，查询使用过滤器注入的 `PROJECT_GRANT`，并将 grant 账本主体与重新解析的项目捕获主体分离。查询创建、重放、发布、失败收口和结果读取都复核 grant 与 project/binding/node 当前事实，响应移除绝对 `sourcePath`；旧 `project_search` 保留为兼容入口，不冒充新账本证据。

新增 `RetrievalQueryQueue` 和对应持久 CAS：按 `created_at/query_id` 扫描 `QUEUED` 查询，支持单次领取、领取前取消、捕获/发布期间取消竞争、有限并发、关闭取消请求和存储故障保护。独立审查后区分授权拒绝与 CAS 竞败，拒绝项以 CAS 收口，避免最老的无效查询饿死队列。MCP RPC 保留十进制原始精度，`limit` 使用精确整数转换；捕获策略摘要绑定实际来源目录的不可逆摘要，不在账本中记录绝对路径。队列目前是可注入执行基础，尚未接入公共路由，因此不宣称异步产品 API 已完成。固定 MCP 规范、TypeScript SDK 和 Java SDK 源码回执见 [MCP 研究](./docs/research/mcp-project-query-2026-12-01.md)。本轮仍未完成 TASK_USER 查询、统一 memory/session、上下文选择/模型绑定、诊断 UI、反馈、语义检索、144 次评测或完整 M1/T31。
## 0.2.0-alpha.44 开发候选 — 授权范围捕获的 no-follow 边界

范围捕获现在将授权范围作为公开投影：范围外普通文件或无法安全分类的子项不会改变状态、覆盖率、原因计数或 manifest。必要祖先只在显式确认的目录或带 `NOFOLLOW_LINKS` 的安全目录句柄探针确认后产生匿名枚举缺口，任何目录探测都不跟随符号链接；精确授权文件属性失败仍保留为可见失败条目。新增 AccessDenied、二次属性失败、目录链接和必要祖先边界回归。固定 OpenJDK 21 隔离与主树定向回归均为 80/80，通过零失败、错误和跳过；交付包 manifest、patch 与源码摘要一致，独立复核为 `PASS_WITH_LIMITS`。公共 HTTP/MCP 查询、业务账本 CAS、不可变发布、memory/session、上下文绑定、诊断 UI、反馈及完整 M1/T31 仍待交付。

## 0.2.0-alpha.43 开发候选 — 保留终端拒绝提示

终端输入动作成功回执不再清除独立产生的输入拒绝或控制提示，避免迟到的 RESIZE ACK 抹掉超限粘贴提示。新增延迟 RESIZE 回执竞态回归，等待动作历史因 ACK 刷新后再确认提示仍可见，且没有派发 INPUT。Web 生产构建通过；终端 UI 套件 40/40 通过，定向终端与粘贴用例 19/19 通过。alpha.42 查询授权和 M1/T31 边界未因此改变。

## 0.2.0-alpha.42 开发候选 — 真实任务用户查询授权

任务创建与显式执行重新授权时，由宿主冻结独立 `TASK_USER_CONTRACT_SCOPE_V1` 查询策略，绑定完成约定、read/search 交集及范围。任务主体现在使用实际 READY clone 或 locked detached worktree，区分执行授权/合同整数版本、任务记录的 workspace 字符串指纹及物理身份摘要。数据库事实在原 store 锁内冻结，目录/Git 元数据核验在锁外，结束前再重验；不借用 AgentRun/ROOT_STAGE，也不为查询授权扫描全部项目正文。非默认仓库绑定仍须属于当前项目。

独立审查发现并修复两项缺口：项目绑定目录被重定向时要求重新绑定；任务只投影授权相关字段后再严格冻结，合法 MCP 小数固定参数不再导致查询误拒。修复前隔离回归分别真实记录 1 failure 和 2 errors，原日志与 XML 保留。修复后 Windows Java 21 十五套定向回归 **293/293 通过，零失败、错误、跳过，Maven exit/close 0**，236 项主树/冻结输入相符；包含 29 项任务查询授权回归和 158 项原 SOURCE 主体回归。范围与证据见 [alpha.42 QA](./docs/qa/alpha42-task-query-authority-win32.json)。

当前 scope 谓词尚未接入捕获、计数与诊断过滤，公共查询 HTTP/MCP、异步队列、账本业务 CAS、不可变结果发布/分页、memory/session、上下文选择与模型绑定、反馈和完整 M1/T31 仍待完成。本轮未执行完整核心/UI/JAR 回归，准确提交三端 CI 另行验收。细节见[授权契约](./docs/task-query-authority-contract.md)与[固定 Git 研究](./docs/research/task-query-authority-2026-12-01.md)。

## 0.2.0-alpha.41 开发候选 — 检索账本 schema 基础

SQLite schema 15→16，新增查询头、来源快照、候选、遗漏和查询事件五张 `STRICT` 专表。快照的项目/任务归属从查询头派生，候选和可选遗漏快照使用同查询复合外键；主体任务形状、合法对象 JSON、小写 SHA-256 hex、整数序号、幂等作用域唯一键及 manifest/一致性约束在数据库层校验。文件来源不能标记为数据库事务捕获。初始化复用原开库事务，末尾索引失败时回滚全部新表、保留旧实体与 SOURCE 记录并释放目录锁。

Windows Java 21 隔离五套定向回归 **72/72 通过，零失败、错误、跳过，Maven exit/close 0**；229 项主树与冻结输入逐项一致，独立复核为 `PASS_WITH_LIMITS`。十份活跃 smoke 脚本的健康 schema 门禁同步为 16，语法检查不替代实际 JAR 验收。首次隔离启动的引号错误、零测试失败回执和此前主 `core/target` 清理部分执行后失败的事实保留。本轮未执行完整核心/UI/JAR 回归，准确提交三平台 CI 另行验收，详见 [alpha.41 QA](./docs/qa/alpha41-retrieval-schema-win32.json)。

本版本只交付数据库结构基础，尚无查询业务写入、状态 CAS、不可变结果发布、取消恢复或公共分页 API。真实任务 workspace 授权、HTTP/MCP 查询、统一 memory/session、上下文选择与模型绑定、诊断 UI、反馈和 144 次评测继续开发，不代表完整 M1/T31 完成。契约与固定开源依据见[检索账本契约](./docs/retrieval-ledger-contract.md)和[研究](./docs/research/retrieval-ledger-2026-12-01.md)。

## 0.2.0-alpha.40 开发候选 — 查询主体与条件契约

新增受约束的 `QueryCondition`、`QueryCapabilities`、`QuerySubject` 与 `QueryAuthorityResolver`。查询条件仅接受固定 `KEYWORD_V1`，严格校验来源类型、UTF-16 长度、结果上限和未知字段；能力摘要明确关键词可用、符号因缺少可证明 actor 而不可用、语义未配置。项目与任务主体从当前项目、仓库绑定、执行节点和任务执行版本重解算，拒绝跨项目绑定、停用节点、版本变化、伪造 ROOT_STAGE、越界路径和无效范围摘要。桌面令牌与项目限定 MCP 令牌在本地过滤器中投影为不同类型主体，MCP 不获得任务主体。

Windows Java 21 定向回归新增 `QueryConditionTest` 5/5、`QueryAuthorityResolverTest` 5/5，并复验 `LocalAccessFilterTest` 12/12；本轮 alpha.40 定向集合共 22/22 通过。该版本仍未接入持久查询账本、异步查询 API、上下文选择、模型请求绑定、反馈或完整 M1/T31 评测。

## 0.2.0-alpha.39 开发候选 — 固定快照关键词查询基础

新增 `QueryCoordinator`，只消费已捕获快照，在 `CAPTURED` 文本上执行受限的大小写不敏感字面关键词查询。匹配契约明确采用 `JAVA_SIMPLE_CODE_POINT_CASE_INSENSITIVE_V1`：对每个码点使用一对一 Java uppercase/lowercase 映射，保留来源位置；不实现 `ß`→`SS` 等 Unicode full case folding 多字符扩展。候选绑定 manifest digest、文件内容摘要、行摘要及确定性候选 ID，提供一基行号、UTF-16 字符范围和 UTF-8 字节范围；扫描覆盖与 top-K 截断分开记录，失败捕获不返回候选。对希腊终 sigma、预览截断和 simple/full 策略区别增加回归。

Java 21 Windows 定向回归：`QueryCoordinatorTest` 10/10、`TextSnapshotCaptureTest` 12/12，共 22/22 通过，零失败、错误、跳过。当前仍无用户主体解析、授权查询 API、SQLite 查询持久化、来源对象发布、上下文选择与真实请求绑定、诊断 UI、反馈或 144 次评测；本增量属于查询基础设施阶段。

## 0.2.0-alpha.38 开发候选 — 统一检索来源基础

新增有界 generic text capture 基础设施，为统一查询的来源、遗漏和覆盖账本提供确定性输入。捕获支持稳定排序、UTF-8 校验、逐项 SHA-256、manifest 摘要、敏感/构建/隐藏/链接排除、文件与总量上限，以及文件/目录身份变化检测。独立审查后修正完整性标记：任何 OMITTED 条目与普通读取失败都会降低来源覆盖，目录不可读还标记枚举不完整；读取期间变化保持 FAILED。增加读拒绝、目录不可读、静态超限和读取期间增长四项回归；Windows Java 21 定向测试 12/12 通过。生产 UI 夹具增加连接状态和目标按钮的显式可见等待，相关回归 2/2 通过并发 10/10 通过。

本候选仍未完成统一查询 API、公共浏览主体、持久化查询/选择/反馈记录、真实 Engine/HTTP 上下文绑定、144 次评测或完整 M1/T31。alpha.37 的准确候选 CI 失败和 Windows supervisor/Team Worker 未确认根因均保留在 QA 记录中。

## 0.2.0-alpha.37 候选 — API 根阶段 SOURCE 分析

将宿主 authority 解算、实际 TypeScript/metadata 捕获、保护对象库、登记快照与 `source_symbols` 模型工具接入 API 普通根和团队根。模型仅提供封闭 query；原 operation、根派发、AgentRun、活跃 Worker 私有 claim、权限与实际 workspace 持续复验。schema 14→15 增加持久 authority、capture 绑定和 analysis view；固定 optionsDigest、可信库 manifest、namespace/文件身份与原 captureCoverage 共同绑定查询视图。v1 保持兼容，产品 SOURCE 显式使用协议 2。

固定 TypeScript 5.7.2 标准解析器只读取捕获的 PROJECT 源码、package metadata 及独立可信 LIB。实际捕获排除 node_modules、构建产物与敏感内容，保留逐文件遗漏及 `DEPENDENCY_CLOSURE_UNPROVEN`，结果保持 PARTIAL。默认 physical verifier 仍比较现场指纹与原 run.inputVersion，IMPLEMENT 写入后拒绝旧 envelope 查询，不静默重捕获或放宽授权。SOURCE 超工具输出上限时返回完整的紧凑拒绝与原监管引用，不截断 JSON 或补造 coverage。

运行时须显式配置可信 Node、固定 worker、compiler、95 库及各自 pin；仅缺配置允许不可用降级，错误 pin、损坏资产、授权与存储错误保持原失败。Windows 对象读写使用原生目录守卫并保留每个原核验点的身份/reparse 检查，仍不声称敌意路径沙箱或消除 ABA。配置、模型工具、覆盖与重放边界见[契约](./docs/source-analysis-contract.md)，固定源码及取舍见[研究](./docs/research/source-integration-2026-11-30.md)。

本机隔离 attempt4 实际 Maven exit/close 0，**559 项：556 通过、3 条件跳过、零失败和错误**；原默认真实监管驱动 **1/1**，新 SOURCE 驱动 **27/27、零跳过** 通过，覆盖普通/团队根、缺配置模型流程及 24 项实际捕获夹具。worker 实际 **63/63**，子进程 exit/close 0；原 wrapper 因仅识别 TAP 而未解析 Node 24 的 spec 报告，保留 FAILED，另对同次原日志独立只读核验，不改原回执或重跑。此前集成与驱动失败原样保留。

生产 Web 已构建，108 项源输入前后相同，20 项产物冻结；157 条原 Java 注释原文和格式保留，72 条新增 JavaDoc 均为标准多行。原配置全量因 CI 暴露的新缺陷被显式替代，实际 exit/close 1，仅完成 24 项，未产生最终 JAR；详见 [alpha.37 QA](./docs/qa/alpha37-source-integration-win32.json)。原提交 `5dc06c3` 已推送，其 [CI Run 46363546313](https://github.com/lihe-he/multi-agent/actions/runs/46363546313) attempt 1 三端终态失败，原日志均保留。

跟进修复由宿主解析已创建并持锁的数据根，直接 authority 测试也先规范化临时目录；`SourceObjectStore` 原路径守卫保持。SOURCE 附加会话使用宿主布尔标记保留普通根内置工具的原语义，默认委派标记仍为 false，MCP 检查、只读、写入范围和命令白名单保持。新增真实目录别名与 Engine/HTTP/独立 Worker 回归，分别在原生产版复现构造失败和缺失 `run_command`。修正后六套 **237/237** 通过；另有原生运行器 **57 项、56 通过、1 条件跳过**。前次 294 项运行仍记为 FAILED，其中三项来自 PowerShell 5.1 按 CP936 读取无 BOM UTF-8 脚本中的中文临时路径，实际 BOM/ASCII 对照探针确认机制；复验仅调整父验证环境。修复另保留 114 条原注释、4 条新增多行 JavaDoc，完整构建/JAR/新 SOURCE 与 CI 继续验收，详见[修复回执](./docs/qa/alpha37-ci-repair-win32.json)。

实际配置 SOURCE 的 Engine 往返仍只证明 workspace 不变的首个 INVESTIGATE 阶段，不证明真实外部供应商或完整任务交付；没有 Java 分析 worker、跨并发 Prepared 的 exactly-once、overlay/代次发布、统一查询 API/MCP/UI 或完整 M1/T31 验收。alpha.36 原验证与失败历史保留在下文。

## 0.2.0-alpha.36 候选 — SOURCE 快照元数据存储

schema 13→14，新增私有 capture/snapshot 表、唯一预留 UUID 及复合外键。capture CAS 更新、snapshot 插入和准备事件同事务，snapshot 失效/损坏/删除为不可恢复终态；回读重新验证 manifest、coverage、摘要和 canonical 确切字节，损坏审计失败封闭存储。

新增封闭 manifest v1，拒绝重复 JSON 键、尾随根、非法 Unicode、浮点/整数溢出、越界路径、未知 payload 字段及矛盾的覆盖声明。独立审查补齐 lookup 与文件状态交叉门禁，以及每个 OMITTED 文件的具体原因；反例重新计算有效摘要后测试对应门禁。

修复后定向测试 **44/44**，既有 TypeScript worker 与 Java runtime 夹具 **48/48**、生产 Web/UI **294/294** 通过，零 UI 失败、跳过或重试。工作区 UI 协议夹具补充固定运行时配置，三组延迟配置/状态对照验证了依赖隔离；该机制复现不证明旧 macOS 的准确根因。首次诊断脚本的按钮精确名称误判及结果文件重名失败保留，修正后在新目录执行。生产期限、重试和原 corpus 断言未改。

修复前正在运行的全量因源码被替换而显式停止，原日志、部分报告及整个 target 保全；该次不是已完成回归。随后候选的全量于 2026-11-30 11:28:40（UTC+8）失败结束，1009 项中 1 失败、0 错误、28 条件跳过，唯一失败为旧 schema 断言；输入漂移已记录。原候选 `c3807df` 的 CI Run `46342625939` 三端也均因同一旧断言失败，原日志保留。修正提交的完整验证、JAR 协议与准确 CI 单独验收，见[QA 回执](./docs/qa/alpha36-source-store-win32.json)。

后续完整回归发现历史调度迁移测试仍断言 schema 13，实际已是 14；原失败保留。测试现从删除 recovery index 与两张 SOURCE 表后的 schema 12 迁移到当前版本，保留原索引断言并增加 SOURCE 表及旧项目保留断言；四套冻结定向 **63/63**、177 项输入前后相同，非作者复审未发现阻断。十份 JAR 验收脚本的健康检查及两份终端回执版本也同步为 14。新本机 JAR 为 44,648,391 字节、SHA-256 `31a4761c411e3ae7e1dd14bd9df1e1a1630fb5ebecf8c516a7f6582ae1c6e1ee`，251 项类/资源与隔离构建一致，原本机 HTTP 协议实际 **36/36**、exit/close 0；构建显式跳过测试，原 target 保全。

准确修正提交 `b2975c9d8cc1c503bf1b98c2772f40ef811d085e` 的原 push CI Run `46348679274` attempt 1 于 2026-11-30 12:48（UTC+8）观察到三端成功。Ubuntu 核心 1016 项/13 跳过、Windows 1009 项/27 跳过、macOS 1009 项/31 跳过，均零失败和错误；三端实际固定 TypeScript 往返步骤、37 项 worker 夹具、36 项本机协议、294 项 UI 及各自适用的桌面/打包步骤通过。原始三份 job 日志与精确提交绑定已留存；artifact 只有 metadata，ZIP 未下载核验。原候选失败不改写，CI 成功不代表外部供应商或 M1/T31 验收。

这只是持久元数据基础，尚无实际 SOURCE 授权捕获、对象库、registered-snapshot 分析消费或统一查询入口，不宣称 M1/T31 完成。后续接入还须补可回解的宿主 authority 归属、UUID 与分析 view 身份映射、resolution metadata 消费及覆盖合并。实现边界与固定开源依据见[契约](./docs/source-snapshot-store-contract.md)和[研究](./docs/research/source-snapshot-store-2026-11-30.md)。

## 0.2.0-alpha.35 候选 — 私有语言分析父侧监管

增加核心私有 `LanguageAnalysisSupervisor` 和固定 TypeScript launcher，复用共享 process 容量与原进程账本，分别核验捕获输入、当前根归属、单行协议、父侧取消/期限、实际退出和已观察后代停止。分析未决事实纳入根任务暂停/取消、检查点、终端收尾及现场写入保护门禁；缺少显式可信配置保持不可用。

新增真实 TypeScript 单方法 CI 驱动，要求实际执行一项且零跳过。验证过程中保留两轮定向失败：128 项中分别为 4 失败/8 错误/1 条件跳过及 1 失败/0 错误/1 条件跳过。最窄夹具修正包括规范化临时路径、为独立任务提供不同 goal，以及按固定引擎语义匹配引用定义显示签名并增加精确范围/角色断言。首次驱动内真实方法 1/1 通过，但驱动因 Surefire 套件后缀格式检查错误仍整体失败；修正和后续执行分别保全。

第二次驱动在 alpha.35 POM 下实际退出 0，真实方法 **1/1、零跳过**；完整 worker 冻结回归 **37/37、零跳过**，输入字节保持并经独立读回。完整核心单次离线 `clean verify` 实际为 **70 套、971 项：943 通过、28 条件跳过、零失败和错误**，其中真实 TypeScript 方法执行一次且零跳过。原外层门禁因固定预期 `969` 与实际 `971` 不符而失败，原记录保留；另设只读门禁核对同一次执行的 760 个方法、参数序号、原始 XML 和冻结输入，经独立接受，没有重跑 Maven 或测试。`969` 的历史推导尚未找到。

新 alpha.35 JAR 的 247 项类与资源逐项匹配隔离构建；相同 JAR 的原本机协议 **36/36 通过**，实际 exit/close 0，并经独立审查。原 428 项 target 保全，只另加新 JAR；原核心启动器仅记录核心 exit 0，不扩展为独立 close 或完整历史后代树终止证明。本机使用 Node 24，不能代替 CI 锁定 Node 22 或三端结果，详见[alpha.35 回执](./docs/qa/alpha35-language-supervision-win32.json)。

全新生产 Web 构建和完整 UI 实际退出 0，**294/294 通过，零失败、跳过和重试**，并经非作者独立复核；113 项输入、13 个实际安装包清单及 20 项构建/冻结/实际服务资产相符，46 张历史截图和原 QA 文档保全。保留原 `timeout=30000/retries=0/workers=2/msedge`，没有 selection、安装或浏览器下载。该本机 Node 24／实际依赖环境不等于 CI Node 22／锁文件安装；准确提交的三平台 CI 继续单独跟进。

覆盖始终为 `OBSERVED_ONLY`，不证明完整历史后代树停止；最终接受后若存储永久阻塞，Future 截止完成保证仍未解决。统一检索产品入口、SOURCE 授权、持久快照/overlay/代次发布、Java 分析 worker、操作系统隔离与完整 M1/T31 均未由本增量交付。来源与实际结果见[监管研究](./docs/research/language-analysis-supervision-2026-11-29.md)、[契约](./docs/language-analysis-worker-contract.md)和[实施记录](./docs/implementation-status.md)。

## 0.2.0-alpha.34 — 私有语言分析与 compiler runtime 准备

增加固定 TypeScript 5.7.2 分发的单请求私有 worker，对明确捕获的 SOURCE/LIB 分析符号、定义和引用；结果携带快照、代次、来源身份及 UTF-16 精确范围，保留 PARTIAL、超限、引擎不可用和失败语义。同名词法绑定、merged/overload 声明、shorthand 及 node_modules 中的显式 SOURCE 均有固定预期回归。最新 worker **37/37** 通过，非作者静态复审未发现已证实阻断；旧失败原始记录保留。

桌面打包显式包含 `jdk.compiler`、`jdk.zipfs`，以 Java 21 源 JDK 内容和实际 image 清单标识缓存，每次复用仍运行候选 Java 的 compiler/JAR 绑定探测。候选验证后才归档旧 image、发布新 image，命令失败即停止后续打包并保留可得回执；两次 rename 之间有固定路径空窗，不声明整体原子更新。11 项模拟生命周期检查通过，真实 Windows 的初建、无 jlink 缓存重探测及 image 内容漂移重建通过，旧 image 字节保持。

新增 `npm run test:symbols`、`npm run test:java-runtime`，并接入三平台 CI。升级版本后的新生产 Web 构建与完整 UI **294/294 通过**，46 张历史截图保全；alpha.34 JAR 离线 fresh package 成功，包内 worker 源码与版本核验一致，该次 `-DskipTests` 打包不代表核心全量通过。同一 JAR 的原本机协议夹具 **36/36 通过、实际退出 0**；准确提交 CI 单独跟进。独立输入授权、持久快照、硬超时及进程回收、Java 分析 worker、统一 Catalog/API/MCP/UI、三平台实际发布和 M1 仍未完成。来源、接口和证据见[研究](./docs/research/language-analysis-foundation-2026-11-29.md)、[契约](./docs/language-analysis-worker-contract.md)和[实施记录](./docs/implementation-status.md)。

准确提交 `05c7238f6c2d2fdef199b56f87fd8884071cc4ee` 的 CI Run `46240877982` 原 attempt 1 已终态失败：Ubuntu、Windows 成功，macOS worker 第 18 项预期 `ENGINE_VERSION_MISMATCH`、实际 `ENGINE_LINK_NOT_ALLOWED`。原日志保留，artifact 仅有 metadata、ZIP 未核验；alpha.35 的夹具修正与新 CI 分别验收。

## 0.2.0-alpha.33 — API 运行内上下文检查点

单次 API AgentRun 每累计 99 个成功 assistant 响应轮自动请求结构化摘要；序列化消息达到 1,000,000 个 UTF-8 字节时提前触发，1,500,000 字节为硬上限。检查在完整工具组及回执结束、纳入团队收件箱后、下一普通请求之前进行；最终回答直接结束。新上下文保留系统规则、完整初始目标、固定结构摘要和最多 8 个近期完整轮，待响应团队消息原样保留。事实引用当前运行中此前成功普通请求的累计身份，不引用压缩请求或其他运行。

摘要请求复用原固定路由、根预算及用量账本，独立持久化 `PREPARED/APPLIED/FAILED/UNKNOWN` 应用状态。实际 Worker 桥在原任务、AgentRun、领取和当前成功请求边界转发脱敏及完成回调；未成功应用的摘要不能放行后续模型、工具或文件检查点。失败、取消、预算不足和未知结果均停止继续派发。

新增任务默认根预算调整为 128、验证预留为 6；定义、委派与 Workflow 节点的单次调用上限支持 1–1000，默认仍为 8，团队成员总上限默认仍为 24。已有任务快照不随默认值变化。请求界面分别展示传输状态和摘要应用状态、来源及摘要。摘要逐字符串脱敏，API 预览逐层解码 JSON 的字段名及文本值后再截断；原始压缩输出不保存。独立审查同时修复了检查点文字前缀碰撞、摘要转义凭据泄漏、UNKNOWN 收尾覆盖和两项测试定位问题。

核心全量验证暴露嵌套团队采纳领取覆盖父 MODEL 来源的问题，已将 AgentRun 来源回写限定为普通 operation 实体，团队操作保留独立租约。新增确定性租约回归，并加强实际 Worker 采纳后继续发送团队消息的来源断言；严格回调来源校验保持。修复后定向 61/61 通过；2026-11-28 18:16:20（UTC+8）结束的第二次全量为 842 项、6 失败、0 错误、28 条件跳过，均为 Team 等待期限耗尽，根因未定，后续业务断言未运行。两次全量失败的完整报告、源码及可得夹具证据分别保留；准确提交 CI 尚未开始。

发布前独立审查又实证发现摘要二次脱敏会改变已校验内容，却仍记录原 digest；边界情况下还会超过已校验的字段长度。已修复为缓存同一准备回执的首次核心规范摘要，APPLIED 精确匹配并复核结构、来源、Jackson Map 字节 digest 和凭据集合代次，不再二次脱敏，同时拒绝孤立 UTF-16 代理项。首次隔离定向 **65/65 通过、实际退出 0**，五个修复文件已从该次归档精确移植主仓库，全部 166 项源码核对一致。新的主仓库七套定向回归于 **2026-11-28 18:32:58（UTC+8）实际退出 0，91/91 通过**，源码前后相同。先前 Team 全量超时仍待诊断，主仓库发布继续阻断，仍需新源码完整验证通过、最终 JAR 协议验收及准确提交三平台 CI。

原 Team 超时用例的一次隔离核心 JFR 诊断 **1/1 通过**，仅观察器路径改为 ASCII 相对路径；首次观察器启动失败证据原样保留。该单项结果不代表六处全量超时已解决。摘要修复后主仓库首次完整 `clean verify` 于 **2026-11-28 21:38:06（UTC+8）实际退出 1**：67 套、872 项中 843 通过、1 失败、0 错误、28 条件跳过，166 项源码及入口前后一致，覆盖和调度校验成立。唯一失败为 `TeamExecutionTest.conflictingParentEditCannotBeOverwrittenByChildAdoption:491` 的原 40 秒 REJECTED 等待耗尽，后续业务断言未运行，根因仍待诊断。

独立终态静态审计状态为 `AUDIT_NOT_PASSED`，仅记录完整测试结果未达到通过目标、完整进程或采集未通过两项问题。失败 `core/target` 已整体移存，1,977 项文件、61,462,263 字节的前后清单哈希一致。原夹具收据记录 141 项文件、3 处复制缺口；仅在新分析副本中执行 SQLite 只读、`query_only` 标量分析，副本 `quick_check=OK`。原逐文件复制不是原子 SQLite/WAL 快照，收据时间不是断言截止快照，副本可读不证明根因、测试通过或历史完整后代树停止。166 项冻结来源的 case01 core/Worker 配对诊断尝试（session 96842）于 **2026-11-28 22:02:46（UTC+8）实际退出 1**，单方法 1 项、1 失败、0 错误、0 跳过，源码及 POM 不变。Windows Surefire 实际使用默认临时 booter 目录，helper 只匹配 case target 路径而未识别 core；core 与 Worker 的 `JFR.start` 均为 0 次，未发生 attach，未取得新 JFR。此次隔离 target 的 560 项文件、8,993,540 字节已整体移存并核对清单哈希不变；该发现失败不解释测试失败根因。

随后单独审查并执行的 case02（session 78015）于 **2026-11-28 22:35:22（UTC+8）实际退出 1**，同一 166 项冻结来源的目标方法仍为 1 项、1 失败、0 错误、0 跳过，原 40 秒等待及业务断言未改。core 与 Worker 各一次 `JFR.start` 命令实际退出 0；失败 target 的 566 项文件、9,021,438 字节已整体移存，两份录制另行稳定封存。四项离线工具均实际退出 0，安全投影含 7,252 个事件、488 条栈字典；独立输出审计 132 项检查及 42 项安全类型计数比较全部通过，DataLoss 为 0，`projectionPartial=false`、`gaps=[]`。原录制仍有 708 个事件截栈和 756 个事件未录栈；36.900341500 秒只是安全事件包络的交集，不证明连续、阶段或原期限覆盖，也不建立根因或将原测试改为通过。

Windows fresh-descendant 快照候选合并一次原生进程元数据查询，核对父进程前后及子进程出生身份，失败时保留原回退。focused01 因 cmd 启动器引号错误实际退出 1、0 项测试；focused02 实际退出 1，41 项中 3 个 Node/Git PATH 环境错误、0 失败、1 条件跳过，两次失败证据分别保留。修正 runner 环境后，focused03 于 **2026-11-29 09:33:05（UTC+8）实际退出 0**，exit 与 close 均已观察到，41 项中 40 通过、0 失败、0 错误、1 既有条件跳过；独立终态审查 PASS。168 项源码/POM 前后相同，原 Team 冲突方法 1/1 通过、套件耗时 20.962 秒，原 40 秒等待和 scheduler 2/2 未改。

该定向结果尚不建立性能改善结论，case02 的 166 项来源仍单独保留。主仓库完整 `npm run verify:core` 于 **2026-11-29 10:36:10（UTC+8）实际退出 1**：68 套、889 项中 860 通过、0 失败、1 错误、28 条件跳过，168 项来源、构建入口、覆盖和 scheduler 2/2 核验一致。原 Team 全套 14/14 通过；唯一错误为物理别名崩溃测试在 `WorkspaceWriteGuard.release` 中未取得原生锁，尚无具体因果证明。实际报告、源码和失败 target 的 1,837 个文件均已保留。

生产守卫的即时拒绝行为保持不变；只在该测试确认子进程停止后、原“旧意图拒绝接管”断言之前，用既有 10 秒/20 毫秒等待核验同一文件的原生锁可得并完整释放。所有原断言和 5 秒停止确认保留；隔离完整守卫套件 **8/8 通过、实际退出 0**，来源前后一致。随后 full02 于 **2026-11-29 12:48:51.438 启动、13:43:08.209（UTC+8）实际退出 0**：68 套、889 项中 **861 通过、0 失败、0 错误、28 条件跳过**。独立终审 **10/10** 核对真实 XML、168 项来源、4 个构建入口、489 项归档和 137 份报告，实际 JAR 与直接归档字节一致；先前失败原样保留，不据后续通过推断其精确原因。相同 JAR 的通用协议于 **14:04:09.692（UTC+8）实际退出 0、36/36 通过**，完整归档独立终审 **12/12** 通过。99 轮 JAR 首次场景虽命中 12 项检查，仍因采集器超出既有 Workflow 列表页大小上限而整体退出 1；原失败完整保留。只修正采集参数并更换证据目录的新尝试于 **2026-11-29 14:25:57.365（UTC+8）实际退出 0、12/12 通过**，采集错误为空，独立终审 **13/13** 在明确本机夹具范围内通过。准确新提交的三平台 CI 尚待推送后核验；旧 V02 仍绑定失败 full01，不得运行。

固定开源依据见[压缩研究](./docs/research/context-compaction-2026-11-28.md)，协议及实际验收范围见[请求契约](./docs/model-request-contract.md)和[alpha.33 QA 回执](./docs/qa/alpha33-context-compaction-win32.json)。本轮计数只覆盖 API AgentRun 内可观测的响应轮，不推断用户对话轮数或 CLI 内部轮次；不代表完整 F01–F21 / M0–M3 退出验收。

## 0.2.0-alpha.32 — 每日计划运维闭环

新增每日计划管理页，支持创建、编辑、启停、查看最近触发历史和关联任务。暂停只影响未来触发；编辑已有计划会保留 UI 未呈现的高级任务字段。

为 `NEEDS_ATTENTION` 增加版本保护、幂等且可审计的单次恢复操作：可以按原 occurrence 快照重试、显式采用当前计划模板重试，或核对并关联已存在的非草稿任务。重试在物化前确认关联任务不存在；已存在的任务不会被再次创建，核对操作不会确认或再次派发任务。恢复审计与 occurrence 状态在同一 SQLite 事务保存，schema 升至 13。

Temporal、Prefect、Airflow 和 db-scheduler 的固定来源与本地边界见[运维研究](./docs/research/schedule-operations-2026-11-27.md)。本机 Maven 全量 `verify` **813 项（0 失败、0 错误、28 项平台条件跳过）**通过；最终 alpha.32 JAR 本机协议验收 **36/36**、生产 Web 构建和完整 Playwright UI **294/294** 通过。独立复审发现并修复同一幂等键未校验原 `expectedVersion` 的问题；旧审计缺少原版本号时，升级后复用该键返回 409 且不重放副作用。详见[alpha.32 调度运维 QA 回执](./docs/qa/alpha32-schedule-operations-win32.json)。该增量仍不代表完整 F21、备份恢复或跨核心/远程调度验收；准确提交 `eac28b77ff81745294ba0c5686b031d58da12f3c` 的 CI Run `46111132645` 已在 Ubuntu、Windows、macOS 三平台终态成功，平台专属步骤按条件跳过且无失败；该历史结果不替代 alpha.33 CI。

## 0.2.0-alpha.31 — 本机持久每日调度候选

增加本机 `/api/schedules` 每日计划与触发记录：计划配置按版本保存，使用严格 `HH:mm` 和 IANA 时区，按本地日期唯一化 occurrence，并在 SQLite 中持久化扫描游标。春季 DST 缺口记录 `SKIPPED_DST_GAP`，秋季重复时刻选择首个 offset；超过五分钟执行窗口记为 `MISSED` 且不补跑。停用或重启后仍会恢复已落库的 `PENDING`，每个日期创建独立 task/session，失败项进入 `NEEDS_ATTENTION`。任务模板的可选嵌套字段在保存时拒绝错误类型，避免触发时静默丢弃配置。

本机定向调度测试 **14/14**（每日时间规则 2、持久调度 12）与 HTTP 控制器测试 **3/3** 通过。最终源码清洁 `npm run verify:core` **806 项（0 失败、0 错误、28 条件跳过）**通过；此前一次 805 项运行中团队容量测试超过 60 秒，单项复跑 1/1 通过但耗时 60.10 秒，原失败与最终清洁全量结果均保留。调度独立审查未发现已证实的阻断缺陷，同时确认 `NEEDS_ATTENTION` 当前缺少修复/重试接口。最终 JAR 的本机协议集成验收 **36/36**、生产 Web 构建及完整 Playwright UI **286/286** 通过。详见[alpha.31 调度 QA 回执](./docs/qa/alpha31-schedule.json)。该版本只覆盖 F21 本机调度子集，不包含调度管理 UI、occurrence 人工恢复、跨核心/远程协调、完整备份恢复、长期负载或 F01–F21 / M0–M3 完整退出验收；准确提交的三平台 CI 待推送后记录。

## 0.2.0-alpha.30 — 持久请求用量趋势

增加项目级 UTC 用量趋势，按 7、30 或 90 天与项目会话、任务范围读取已经保存的 ModelRequest。不同请求单位分别汇总，明确零、未知覆盖、空范围和超出安全精度的累积数值各自保留；输入/输出已含的缓存/推理明细不会重复计算，费用与 CLI 内部请求数继续显示未知。新增数据库时间索引、受限访问接口、响应白名单、图表/日表和可访问的表格筛选。

Windows 后端控制器/存储 **26/26**、实际 Jar 本机协议流程 **36/36**、生产 Web 构建及用量趋势 UI **11/11** 通过。Linux 当前源码 `clean verify` 为 **795 项通过、0 失败、0 错误、12 条件跳过**；两项 PTY 夹具先观察原交互 shell 提示符再发送首行，定向回归 **2/2**，原 200 行完整断言保持。后续修复 StrictMode 重复初始读取及其连接恢复、工作流和用量趋势测试夹具；另修复取消并重开流程检查时复用旧在途请求的问题。本机最终完整 Web UI **286/286** 通过，包含旧请求迟到回归并保留原连接切换回归；之前 Workflow/用量趋势定向回归 **32/32**，发生于该新增回归之前。准确推送 `ffa2d492` 的 CI Run `45781853930` 在 Ubuntu“Mandatory Linux native sandbox boundaries”以及 macOS/Windows“UI interaction tests”失败；详细失败记录待新提交 CI 获取。前一准确提交的 Windows CI 动态委派仍有 Worker UNKNOWN 500，Linux 隔离探针未复现，根因未知；原 fixture、缺失锁文件与 WAL 复制变化边界保留。详见[用量趋势 QA 回执](./docs/qa/alpha30-usage-trends.json)。本版只实现 F21 用量趋势子集；完整定时调度、IANA 时区、价格/CLI 内部计费及其余计划退出条件仍未完成。

## 0.2.0-alpha.29 — Linux 原生 CLI 文件与网络沙箱

Linux 严格路由接入 bubblewrap、独立命名空间与 seccomp；帮助探测和原模型会话均使用清空后的固定环境、新 HOME/tmp 与实际工作区挂载。只读/工作区写入分别强制执行，普通 socket 按网络策略拒绝或只允许 IPv4/IPv6，保留私有 Unix 流式 socketpair；数据报和顺序包 socketpair、宿主抽象 Unix socket、VSOCK、TIPC、io_uring 与嵌套 user namespace 不获得访问能力。

启动前拒绝核心/系统目录重叠、特殊文件、共享硬链接及工作区外的 Git 管理目录或对象依赖。实际能力预检失败时，在提示交付和模型预算承诺前拒绝。独立 clone 是当前工作台集成范围，Windows/macOS 严格策略、真实官方 CLI 登录与混合阶段仍待完成。来源、协议及准确验证范围见[Linux 沙箱研究](./docs/research/linux-native-sandbox-2026-11-26.md)、[运行协议](./docs/native-sandbox-contract.md)与[实施记录](./docs/implementation-status.md)。

最终源码的真实 Linux 必验 **25/25**、生产 Web UI **273/273** 通过。数据报 pair 的旧过滤器负对照 **2/2 按预期失败**，ALLOW 下宿主实际收到四条消息；修复后两种网络模式都拒绝数据报/顺序包创建，流式私有通信保持可用。Windows 本机完整回归和准确提交的三平台 CI 单独记录于[本轮回执](./docs/qa/alpha29-linux-native-sandbox.json)。

Ubuntu CI 发现标准 systemd-resolved DNS 数据由服务账号拥有，初始 root-only 检查使 ALLOW 启动被拒绝。新增仅限两个固定 resolver 路径、专用服务账号及不可组/其他用户写入的兼容规则；其他系统配置与可执行文件保持 root 所有要求。原始失败与修复后验收分别记录。

修正 Worker 首次派发前的取消竞态：本地准备已消耗序号但尚未发送调用时，不再向未登记该领取的 Worker 发送 RELEASE。同一领取一旦尝试派发，后续本地取消仍保留正常释放和失联保护。旧生产红对照复现额外释放导致 `WORKER_RELEASE_RECEIPT_MISSING`；修复后 Linux Worker/Workflow 五组 **44/44**、沙箱必验 **25/25**、Windows Worker 四组 **36/36** 与原暂停单项 **1/1** 通过。原 Windows/macOS CI 失败、完整证据及准确提交后续 CI 分别保留，见[竞态研究](./docs/research/worker-pre-dispatch-cancellation-2026-11-26.md)。

## 0.2.0-alpha.28 — Workflow 首次请求前暂停收尾

Workflow 节点在根暂停时，如果 Worker 已返回 `CANCELLED` 且确认尚无模型请求、请求记录或其他未知效果，直接保存原 Worker 取消回执并结束节点。已开始请求或存在未确认效果时继续采用未知状态保护。

针对 macOS alpha.27 CI 中的暂停用例增加节点操作、Worker 租约、根写入保护和根执行终态断言；共享取消收尾 helper 重构前，本机 Workflow、Worker、账本和租约定向回归 43 项通过；重构后的目标暂停用例再次通过。准确提交 `e3a6b2832a06880185953520418fc8ba306035a9` 的 CI Run `44920453954` 在 Windows、macOS、Ubuntu 三端成功。该结果不反推 alpha.27 两次失败的原始根因；真实官方 CLI 与 OS 强制沙箱仍待验收。

## 0.2.0-alpha.27 — 原生 CLI 结构化终态

Codex JSONL 和 Claude result JSON 按固定公开协议解析。成功必须同时满足明确终态及原执行器的流、退出码和后代收尾事实；中间消息、缺失终态、截断、未知格式或进程冲突保持 `UNKNOWN`。明确失败不能被助手文本覆盖，CLI 中断字符串不直接生成核心取消。

模型请求持久保存经过白名单和脱敏的 `nativeReceipt`，记录协议、原进程状态、最终执行状态、捕获文本摘要及解析原因。缺少有效终态不能发布成功来源，已承诺的 CLI 会话预算保留，内部请求和费用继续未知。短预览保留运行器原有的截断标志。

本机最终清洁定向回归 **140 项（139 通过、1 条条件跳过）**，包含真实子进程与重启后的预算、回执、事件日志脱敏检查；生产 Web UI **273/273** 通过。清洁完整核心 **752 项（742 通过、0 失败、0 错误、10 条件跳过）**，最终 Jar 的本机协议生命周期 **34/34** 通过，Jar SHA-256 为 `16FA6B38D9B7D24F4995EB1D009443D59653188395477AEBEF87369D71D272C4`。Java 注释审计保留 135 条既有注释，7 条新增 Javadoc 均为标准多行格式。固定来源和规则见[原生终态研究](./docs/research/native-cli-receipts-2026-11-21.md)；三端 CI 及后续真实 CLI、OS 沙箱验收单独记录。

## 0.2.0-alpha.26 — 原生 CLI 沙箱策略门禁

路由可显式要求操作系统沙箱并选择网络 ALLOW/DENY；Web 编辑、持久化和 Workflow 路由摘要保留该选择，省略字段的已有路由更新继续继承原策略。API 路由拒绝严格 CLI 选项。

新增 `NativeSandboxPolicy` 接口，实际命令与只读帮助探测都必须经过可信策略包装；不可用、不完整、空决策或未包装命令在提示交付和预算承诺前拒绝。设置探测没有任务工作目录，因此严格路由不会启动 CLI。默认实现明确为 `UNAVAILABLE`；尚未接入 Windows、Linux、macOS 的真实文件/网络强制器，`osSandbox` 回执不等于平台隔离验收。

定向核心 **64 通过、1 条件跳过**，生产 Web **273/273**、实际 Jar 协议 **34/34** 通过。完整本机核心的 **685 项中 1 项超时失败** 及原夹具复制缺口保留，单项复跑不覆盖原失败；准确提交的三端验收单独记录。见[本机回执](./docs/qa/alpha26-native-sandbox-win32.json)。

## 0.2.0-alpha.25 — 原调用限定的 Workflow 阶段输入桥

增加只随原 Workflow Worker 调用传递的内部只读 `stage_input` MCP 桥。每次请求重新核对任务、流程代次、节点尝试、AgentRun、输入准备回执、原 Worker 领取、固定权限和工作区写入归属；令牌撤销、失联、取消、过期、输入或权限投影变化后不可复用。桥只返回白名单身份、节点描述、声明输入和脱敏的固定仓库规则，不接受 task ID、项目 MCP 令牌、管理令牌或其他工具权限。

固定 MCP schema 的 `arguments` 字段可省略；省略与显式空对象均按无参数调用处理，`null`、数组、非空对象、额外字段和其他工具名均拒绝。新增 Jar smoke 检查覆盖未授权入口和不存在的 mint 路径；该桥仍未接入真实 Codex/Claude CLI，不能据此证明原生 CLI、配置继承、外部沙箱或供应商兼容性。

本机 Windows 清洁核心 **673 项（663 通过、10 条件跳过）**、生产 UI **272/272**、实际 alpha.25 Jar 协议 **34/34** 通过。详细证据和首次协议夹具失败保留在[alpha.25 本机验收回执](./docs/qa/alpha25-stage-input-win32.json)。

## 0.2.0-alpha.24 — Workflow 路由确认与声明输入

创建任务或替换流程前，可以查看各节点的实际接收路由、固定版本、声明输入和阻塞原因。提交时重新核对根路由和额外接收者的版本。路由编辑后，迟到的探针结果也会重新核对配置版本。

节点只自动附加声明的根任务资料和祖先交接，适用的仓库规则单独提供。未经修改且仍启用的内置首版会发布 v2，为实现节点明确声明根目标和完成约定，既有任务继续使用原快照。

子任务准备期间丢失 Worker 回执时保留 `UNKNOWN`。新增 `npm run verify:core`，用于清理旧编译产物并执行完整核心验证。验证范围及后续原生阶段见[实施记录](./docs/implementation-status.md)。

实现提交 `26b8ded` 的三端 [CI Run 44665907542](https://github.com/lihe-he/multi-agent/actions/runs/44665907542) 首次运行成功：每端核心 633 项零失败/错误，Windows 条件跳过 8 项、macOS/Ubuntu 各 11 项；每端生产 UI 272/272、实际 Jar 协议 33/33，适用发行与包内运行步骤成功。准确范围和 artifact 只记录上传摘要元数据的限定见[CI 终态回执](./docs/qa/alpha24-ci-final-26b8ded.json)。

## 0.2.0-alpha.23 — 版本化 Workflow

增加版本化 Workflow DSL、定义目录与受限 DAG 执行。任务固定流程与 Agent/路由/权限快照；节点在独立 Worker 现场按祖先产物依赖运行，保存模型请求、证据、原执行租约、版本与整合回执。成功尝试需核对完整来源才能复用，确认尚未请求模型时的暂停可继续，原模型请求已发出但停止边界不明确时保持 UNKNOWN。

增加只读流程候选生成、原请求来源追踪、编辑与显式发布，防止生成内容直接切换任务流程；任务可查看运行/尝试、固定历史版本、复核冲突后换版。ZIP 导出新增 Workflow 运行、尝试、生成和候选记录。DSL/API/恢复约束和 alpha.23 准确验证现状见[Workflow 协议](./docs/workflow-contract.md)与[实施记录](./docs/implementation-status.md)。

实现提交 `5e17fad` 的 [CI Run 44454119818](https://github.com/lihe-he/multi-agent/actions/runs/44454119818) 在 Windows、Ubuntu、macOS 均成功，每端 `WorkflowExecutionTest` 5/5、生产 Web UI 260/260 通过。更新实施记录的提交 `eb26bcb` 的[后续 Run 44463016113](https://github.com/lihe-he/multi-agent/actions/runs/44463016113)同样三端成功；两次 Run 的核心计数、平台条件跳过、原始日志和 artifact 元数据见[CI 终态回执](./docs/qa/alpha23-ci-final-5e17fad.json)。本机 Windows 回归的团队请求时序失败仍记录在[实施记录](./docs/implementation-status.md#020-alpha23-版本化-workflow)。

## 0.2.0-alpha.22 — 请求诊断与页面/终端恢复

模型请求保存最多八层异常类型链，保留未知结果、费用和预算边界；界面可展开并检索原因类型。预览打开操作可跨越宿主连续成功的有界页面元数据更新，相同元数据不重复推进版本，操作错误在成功轮询后继续显示。

初始连接失败后增加明确“重试连接”，手工验证成功后恢复持续轮询；迟到的旧配置与状态不能覆盖后来选择的地址、令牌和项目。配置五秒、状态三十秒期限保留，初始化没有自动重试，恢复不重放任务。完整生产 UI 本机 236/236，实际独立运行及重新打包的十组预览通过；准确输入、原失败与三端结果见[实施记录](./docs/implementation-status.md)和[连接恢复研究](./docs/research/connection-recovery-2026-11-18.md)。

离页或断网暂停定期读取，实际恢复原缓存文档或联网后立即按原游标读取；会话选择、更早记录和未提交内容保留。配置明确失败仍需用户重试，取消信号与原三十秒 API 期限同时生效。本机完整生产 UI 241/241、实际浏览器缓存返回两轮及重新打包的十组原生预览通过；缓存验收使用允许缓存的 HTTP 夹具，真实核心的 `no-store` 没有改动。原负对照、工具失败与准确范围见[页面恢复研究](./docs/research/page-recovery-2026-11-18.md)。

后续修正浏览器离线提示对回环核心的误判，网络变化先核对原端点，超过二十秒的前台返回重新读取。原终端保留 xterm 和排空游标，仅传输失败/HTTP 5xx 的 GET 可重读；恢复撤去控制与未发送队列，迟到的控制回执不能重新取得控制。已接受帧的十五秒排空超时保留停止读取门禁，恢复不会再接受同一帧；显式新查看者才重读保存输出。新增原资产负对照、迟到控制和真实排空期限回归，原 241/248/251 项结果分别保留。最终本机生产 UI 252/252、实际 BFCache 两轮、独立核心/浏览器/附加桌面、开发/包内发行资产终端各七组及真实开发/发行桌面预览各十组通过；历史报告和截图恢复原字节，完整范围见[本机回执](./docs/qa/alpha22-terminal-recovery-win32.json)。预览工具增加原二十秒等待的操作期限及原身份收尾记录；旧 macOS 的七十五分钟取消和未归因调用保持，最新整个提交的三平台 CI 另验，具体证据见[终端恢复研究](./docs/research/terminal-recovery-2026-11-18.md)与[旧 CI 终态](./docs/qa/alpha22-connection-ci-final-b3216d3.json)。

## 0.2.0-alpha.21 — 会话网页预览

修复 Unix PTY 后代枚举在同一 PID 先返回出生时间、随后短暂返回空出生时间时误报终端结果 UNKNOWN 的问题。已观察到可靠出生身份的 PID 会忽略同 PID 的空出生重复项；从未核验的子进程仍保留 UNKNOWN 边界。

协作会话增加原生网页预览、多标签与明确的本机端口授权。核心保存按版本更新的脱敏元数据，Electron 按核心、项目、会话和存储代次隔离真实 Cookie 与本地存储。完整地址直接加载一次，保留登录回调；页面不获得 Node 或工作台桥接，核心管理端口、危险导航、弹窗、权限和下载被拒绝。

支持当前站点清理、会话存储重置、旧进程分区账本清理和撤权销毁；工作台弹窗与任务详情暂停原生页面。独立 Web 显示实际能力边界。新增策略/宿主/IPC 21 项、核心配置 8 项、三个生产界面用例与真实开发桌面九组验收；最终生产 UI 为229项。Windows 实际发行程序在包内 Java、无外部 Java/Node PATH 的条件下完成相同九组检查；三平台 CI 新增独立发行预览入口。

修复 Windows Git worktree 在超过绝对 `GIT_DIR` 字节门槛时初始化子进程失败的问题。先登记锁定的 detached worktree，再从工作目录检出固定提交；保留原长对象路径与源仓库状态核验。

准确生产提交的 Ubuntu/macOS 整条 CI 成功，Windows 核心555项无失败，但协议取消夹具在30秒内未观测到模型请求。跟进保存任务/队列/事件与原始现场，并持有准确 HTTP 响应直到取消返回以核对在途边界；本机完整协议29项通过，原远端原因仍未确定。准确回执、剩余范围和原CI失败见[实施记录](./docs/implementation-status.md)、[预览约定](./docs/preview-contract.md)与[研究](./docs/research/previews-2026-11-17.md)。远程转发、外部OAuth与最新三端发行预览继续验收。

## 0.2.0-alpha.20 — 任务交互终端

增加任务实际CLONE/WORKTREE目录中的系统PTY与独立活动来源。默认查看、显式控制与代次接管分离，离开/重载保留原shell；原输入按请求编号、序号和摘要核对，丢ACK保持UNKNOWN，不重发。输出先持久保存再发布原字节游标，xterm按排空回调恢复显示；实际尺寸、Unicode、ANSI和字面HTML分别核验。

手动停止后任务暂停并要求重新验证和审查，累计预算和旧回执保持。授权撤销、存储故障、核心/Worker失联与原生启动对象丢失保存原UNKNOWN和输出缺口；原Worker调用与实际写入保护贯穿生命周期。

新增锁定pty4j/xterm依赖、原生资源库存、固定私有ConPTY ABI及随包许可/source offer；新增生产dist完整UI、真实native HTTP/核心强杀、Web控制和实际包内JRE/asar验收入口。生产Web226项、本机最终核心545项（535通过/10条件跳过）、实际最终Jar的HTTP4项、Web/native5项、原生命周期与18步发行验收通过，包含禁用外部Java/Node的实际包内终端5项。Windows原生快照复用已有PID及出生事实，读取失败保留原回退，原团队时限与预算保持；中文长路径的Git准备和独立审查按命令启用长路径。

首轮三端CI的原核心失败保留；按实际证据修正尺寸夹具文件完成时序、终端CR/CR/LF逐行匹配、Git查询两流与Windows ASAR路径，增加原PowerShell等待诊断。产品核心/Web字节保持，本机定向通过不能替代修订提交的完整三端验收，Windows两项原等待原因仍UNKNOWN。协议、固定来源和准确结果见[终端协议](./docs/terminal-contract.md)、[终端研究](./docs/research/terminals-2026-11-16.md)及[实施记录](./docs/implementation-status.md)。

第二轮准确提交的三端失败另存：Windows两项原生夹具等待、macOS重载后输出请求计数竞争、Ubuntu强杀探针的停止确认失败。原trace证明第三次输出响应在断言后3.788ms返回；现等待实际输出排空再核对原三次请求。Windows夹具改用.NET直接读取实际进程目录和控制台事实，保持全部业务断言及15/10秒时限；强杀探针改为异步调用，让拥有核心的Node父进程继续处理退出事件，原PID/出生和5秒核对保持。本机原生10项、完整UI226项及真实HTTP/崩溃恢复4项通过；原Windows内部CPU调用栈和原Ubuntu准确OS状态未保存，完整三端仍待新提交验收。见[原失败](./docs/qa/alpha20-ci-second-failure.json)与[本机跟进](./docs/qa/alpha20-ci-execution-followup-win32.json)。

## 0.2.0-alpha.19 — 文件检查点与原Worker撤销

增加实际文件/index检查点、稳定历史、独立撤销预览和原Worker逐文件授权恢复。确认核对原归属、当前文件与HEAD/index，保留未参与的用户修改；成功后暂停并要求新现场验证。原文件回执、SQLite确认和日志分别保存，丢失回执保持UNKNOWN，导出核对完整引用与旧版本门禁。

准确生产提交 `eb666f4` 的三端核心、UI196项、实际撤销及发行/内置JRE验收通过；后续文档提交的独立队列CI失败保留。协议、来源与准确结果见[检查点约定](./docs/checkpoint-contract.md)和[实施记录](./docs/implementation-status.md)。

第四轮准确提交的Ubuntu与macOS CI job成功，Windows核心及实际Jar终端HTTP仍在原20秒中文输出等待处失败，完整artifact和原始失败保留。Windows终端夹具现在以追加阶段标记记录执行进度，并在输出标记之前原子发布环境JSON；Windows PowerShell 5的HTTP/UI脚本四种环境变量组合以及同一最终Jar的HTTP4项、Web/native5项通过。原失败原因没有推断，新的完整三端及发行验收须按后续准确提交重新运行。详见[第四轮失败](./docs/qa/alpha20-ci-fourth-failure.json)、[本机跟进](./docs/qa/alpha20-ci-fourth-fixture-followup-win32.json)和[实施记录](./docs/implementation-status.md)。

## 0.2.0-alpha.18 — 逐文件差异查看

增加文件树、原/新行坐标、上下文、增删高亮与内容版本绑定，完整还原字节并重新核对现场；二进制、敏感、超限和空文件显示明确状态。过期响应不覆盖新选择，409清除旧行，刷新保留文件选择。修复Windows不完整输出的原子身份与收尾诊断。

准确生产提交 `1ead6b2` 的三端UI162项、实际差异与发行回归通过。使用、来源和原失败见[差异约定](./docs/diff-view-contract.md)、[差异研究](./docs/research/file-diff-review-2026-11-14.md)及[实施记录](./docs/implementation-status.md)。

## 0.2.0-alpha.17 — 可拖动侧栏与布局恢复

- 侧栏、主内容和提示位置使用同一宽度。展开宽度为 200–420px，并为内容保留至少 720px；缩小窗口保留大窗口选择，原 980px/450px 图标侧栏断点继续生效。
- 增加真实指针捕获、提交前预览、取消及原样式恢复。无移动点击和其他指针不提交或接管，Escape、取消、丢失捕获、失焦、窗口变化和卸载统一收尾。
- 分隔器支持方向键、Shift、Home/End 和 Enter 收起恢复，明确标注主面板与实际像素尺寸；六主题分别核对两侧焦点背景。外观设置可恢复默认布局。
- 宽度和收起状态在此客户端持久保存，同源窗口读取最新记录。存储失败保留当前窗口意图与提示，恢复事件不覆盖未保存选择。
- 新增真实桌面拖动、渲染器在途重载、原进程完整退出重开和最小原生窗口验收，独立保存侧栏报告；原六主题桌面 12 项继续执行，并接入三端发行目录 CI。
- 核心 API、MCP 客户端/服务端和策略记录统一读取 Maven 构建版本，避免版本迭代后遗留旧声明；构建和打包前核对根/Web/锁文件/POM，原版本不一致与清理错误分别保留。
- 跟进三端 UI 暴露的缩窗竞态：实际尺寸改变先于通知时禁止提交临时宽度，隐藏分隔器的失焦交给侧栏按钮并保留其他输入焦点；新增两项回归，完整 UI 在本机 Edge/Chromium headless shell 各 129 项通过，原失败归档保留。
- 修订生产提交的三平台 CI 通过：每端核心 29 套 / 324 项无失败或错误、UI 129 项通过；实际发行主题 12 项与侧栏 10 项独立计数，完整退出重开、320px / 收起恢复、原生最小窗口、原进程停止及原生命周期门禁均由实际证据 ZIP 核对。条件跳过与初始 CI 失败保留在[正式回执](./docs/qa/alpha17-ci-sidebar-receipt.json)。

固定开源、自审及原失败见[侧栏研究](./docs/research/sidebar-layout-2026-11-14.md)，使用边界见[布局约定](./docs/sidebar-layout-contract.md)，最终结果以[实施记录](./docs/implementation-status.md)为准。F01 的 PTY/终端重连及其他 F01–F21 / M0–M3 条件继续实施。

## 0.2.0-alpha.16 — 六主题与客户端外观恢复

- 增加纯白、纸墨、经典暖色、青瓷、墨夜、墨夜蓝六套外观，63 个语义颜色覆盖已有页面、输入、状态、侧栏、代码与 Diff；设置新增“外观”，核心离线时仍可切换。
- 默认跟随系统，浅色使用青瓷、深色使用墨夜；固定选择跨重载和重新打开保留，同源标签同步最新偏好。外部初始化脚本在 React 入口到达前恢复主题，生产脚本 CSP 保持 `self`，静态 Web 和桌面使用相对路径。
- 浏览器存储被阻止或配额写入失败时保留当前窗口的外观、会话和已验证连接。未保存的主题在页面恢复时保留，并继续显示无法保存；无效存储值回到系统，不进入 HTML/CSS。连接令牌仍使用原 sessionStorage 范围。
- 六主题检查实际文字、输入/占位文字、桌面/窄屏溢出和侧栏键盘焦点。修复经典暖色与青瓷侧栏焦点对比不足，完整轮廓立即显示。
- 修复 MCP stdio 派发前取消绕过服务关闭的问题。请求与通知的检查、派发和等待统一执行失败收尾，取消管道任务、核验原服务停止，并保留原异常及停止核验错误；原 UNKNOWN、进程身份、总期限与已有断言继续保留。
- 新增生产 Web 首次渲染验收、实际桌面两次启动与发行目录偏好恢复验收，并接入三端 CI。原失败、准确源码、产物与最终状态分别保存。

固定 OpenCode/next-themes 来源、原失败与实现取舍见[主题研究](./docs/research/themes-2026-11-12.md)，最终结果见[实施记录](./docs/implementation-status.md)。SQLite 仍为 8，API/Worker 帧仍为 1，文件日志协议仍为 2；其他 F01–F21 / M0–M3 继续实施。

## 0.2.0-alpha.15 — 已读文件版本与完整操作历史

- 完整 UTF-8 读取签发执行/路径绑定回执，已有文件覆盖和删除核对 SHA-256、原生身份、大小、修改时间与权限；同大小且恢复 mtime 的用户修改仍拒绝旧操作。二进制有界检查可授权删除，不能代替完整文本读取授权覆盖。
- 写入使用完成的同目录临时文件，保留 POSIX 权限；新文件硬链接占位拒绝覆盖先出现的目标。未解决冲突进入 WAITING_INPUT，已产生效果后的确认或租约收尾失败保持 UNKNOWN，不重放。
- 根和全部同任务 AgentRun 的文件日志提供 long 稳定游标、筛选及原请求关联。旧/未验证日志、缺失现场明确保留；请求关联取自原来源，不伪造 Worker。有界完整导出超限报错，不按单页截断，JSON 编码前脱敏覆盖引号与反斜杠凭据；格式有效的协议事实保留，短凭据不会破坏状态和游标。
- 独立审查副本的操作清单按副本隔离，跨任务和重复审查不会共用日志；旧共享审查清单无法可靠归属时返回明确错误并保留原文件。
- 日志读取核对实际数据根，允许根之前的合法系统目录别名，继续拒绝根内符号链接及 junction。真实 Jar 验收客户端先等待同一原根结束，再读取完整日志；读取期间发生变化仍保留原错误。
- 任务详情增加“文件操作”页、原读取/修改版本与模型请求定位，支持取消晚轮询和长路径显示。文件日志协议升为 2，API/Worker帧仍为 1，SQLite仍为 8。

固定开源来源及逐轮验证见[文件版本研究](./docs/research/file-versions-2026-11-11.md)，边界见[文件版本约定](./docs/file-version-contract.md)，最终产物与跨平台结果以[实施记录](./docs/implementation-status.md)为准。当前目录、跨核心现场协调、完整备份恢复及其他 F01–F21 / M0–M3 继续实施。

## 0.2.0-alpha.14 — 根现场写入保护

- 根领取与独立写入意图同事务保存，实际 Worker 持有覆盖整次 clone/worktree 根执行的 FileChannel/FileLock；单操作 ACK 与真实授予回执同事务落库，全部实际调用返回后才释放。
- 写入记录固定原根/动作、授权/选择、Worker/核心 PID 与出生及实际目录。模型、证据、MCP、Worker 页和 ZIP 保留同一写入编号，提供状态筛选与稳定历史游标。
- 实际进程退出和锁变为空闲不自动接管未知效果；授予或释放回执保存失败保留原 UNKNOWN，人工核对后另存释放依据，下一次恢复建立新编号并保留原预算、请求与 READY owner。
- Windows 锁文件身份使用 JNA 5.17.0 的原生卷/128位文件编号，持锁期间拒绝删除/改名；Unix 核对原描述符与实际路径 marker。合法旧路径别名按物理目录核验，外国解析目标仍拒绝。
- 根释放等待移出全局存储锁，原心跳继续推进；释放后再次处理迟到的暂停/取消，根结束回执与Control清理一起收尾。孤立历史写入仍参与原进程门禁，公开历史API保留任务存在检查。
- 修复 Unix 路径核对另开并关闭锁文件而解除原 POSIX 锁的问题：marker 从原描述符读取，实际路径通过原 NIO 文件身份与大小核对。原第二 JVM 竞争和释放心跳用例继续执行，首次三端 CI 的实际失败保留。
- Windows 在 Java 句柄缺失当前出生信息时使用有界只读系统进程快照，识别已被受限进程复用的原 PID；布局或出生核验失败继续未知，发送停止信号仍核对原句柄身份。
- SQLite schema 升为8，API/Worker帧协议仍为1；增加真实Jar、四个数据库回执故障窗口、第二JVM竞争、生产Web及原身份停止的验收入口。实际包内Java另行核验文件锁和Windows进程快照，桌面正常关闭后独立核对已记录的原进程才保存通过报告。

固定开源、失败复现及后续验证见[根写入保护研究](./docs/research/workspace-writes-2026-11-10.md)，协议见[根写入保护](./docs/workspace-write-contract.md)，最终产物结果以[实施记录](./docs/implementation-status.md)为准。当前目录、跨核心共享现场、已读版本和完整归档恢复及其他F01–F21继续实施。

## 0.2.0-alpha.13 — 固定提交与 Git worktree

- 新建任务读取绑定仓库的实际本地/远程引用，保存完整 ref、所选 SHA、源 HEAD/分支、文件与 index 快照；创建和执行前拒绝过期选择，生产界面刷新后保留输入与策略。
- 独立 clone 明确获取所选对象，支持仅存在于远程跟踪引用的提交；真实 worktree 使用锁定的 detached 现场，保全源分支、暂存区、引用和共享 Git 配置。
- 任务、根尝试、准备操作和 Worker 租约固定相同选择；保存 PREPARED/READY、实际 Git 关联与 owner。完整 READY 可在人工核对后复用，部分准备或归属变化保留现场并拒绝覆盖。
- 选择历史保存原规则内容，包括明确带入的未提交 AGENTS.md；任务准备回执缺失时仍保留原选择，同源更新授权不会从已变化的源替换规则。
- 活动界面和 ZIP 保存启动选择、实际归属与原未知/新成功尝试。SQLite schema 升为 7，API 与 Worker 帧协议仍为 1；新增真实最终 Jar、生产 Web、SQLite 回执故障和原 PID/出生核验的验收入口，CI 归档准确 Jar/Web、内置核心及隐藏现场。

协议见[启动现场约定](./docs/workspace-selection-contract.md)，固定 Git 源码、审查及逐轮实际结果见[worktree 研究](./docs/research/git-workspaces-2026-11-09.md)。当前目录执行、排他写入租约、完整归档恢复及其他 F01–F21 继续实施，完整结果以[实施记录](./docs/implementation-status.md)为准。

## 0.2.0-alpha.12 — 持久根派发队列

- 计划确认、根执行尝试和待派发动作同事务保存；未领取动作可撤回并跨重启保留原编号，门禁满足后只领取一次。
- 已领取后缺少结束回执保持 UNKNOWN；核对后继续保存新尝试，原请求、预算、领取核心和历史结果保留。验收与导出等待根结束回执。
- 生产界面提供派发历史、状态筛选、游标及等待来源；ZIP 包含完整根尝试与动作，公开 Worker 领取仍去除内部摘要。
- 桌面打包增加固定官方资产、大小与 SHA-512 核对后的缓存回退，保留原下载失败；不自动发布发行包。SQLite schema 为 6，API 与 Worker 帧协议仍为 1。

协议见[根派发约定](./docs/task-dispatch-contract.md)，来源与故障证据见[队列研究](./docs/research/dispatch-queue-2026-11-08.md)和[打包资产研究](./docs/research/electron-builder-assets-2026-11-09.md)。修订 `835d27c450f16b3c0e562e374301c76cb1ccb950` 的[三端 CI](https://github.com/lihe-he/multi-agent/actions/runs/42623675831)已成功；完整计划的其他退出条件继续保留。

## 0.2.0-alpha.11 — 核心重启与原进程核验

- Worker 与 MCP stdio 启动前保存原核心会话和启动意图；实际 PID、出生时间及已观察后代保留持久来源。每次持锁开库生成新会话，区分未尝试启动和已尝试但缺失 PID 回执。
- 重启后核验原 PID/出生时间，仍存活、无法核验或覆盖缺失时阻止任务、Worker 回调与 MCP 新派发。PID 复用保留原身份与新出生信息，停止入口仅处理已核验的原进程。
- 资源设置提供旧进程核验、请求停止与覆盖依据记录；进程覆盖和任务外部效果分别核对。原请求、工具未知状态和已扣预算保持原事实，不自动重放或退款。
- 后代记录失败仍清理已捕获的实际父子进程；启动回执缺失且停止未确认时保留容量。观察失败后的会话保持 UNKNOWN，不能以已知进程退出替代缺失覆盖核对。
- 长进程清单的停止检查按每轮共享系统 PID 快照，避免逐条重复枚举拖慢响应；信号仍核验原出生，未确认记录继续阻止停止声明。
- 交付 ZIP 新增进程会话和完整原观察清单，界面显示上限不截断导出或停止门禁；重复原依据提交去重，迟到后代重新触发核验并保留历史。
- SQLite schema 升为 5，公开 API 与私有 Worker 协议仍为 1。新增真实核心崩溃、MCP EOF 后存活、三次核心启动、生产界面和原证据导出的验收入口；三端 CI 保存恢复及团队容量失败诊断。
- Windows CI 的固定 Electron 下载连续三次 HTTP 504 后，依赖安装增加官方发布 API 回退：资产版本、名称、大小与包内 SHA-256 均复查，通过后写入原 @electron/get 缓存，并仅重试一次原 npm ci/install.js；原失败日志继续保存，后续完整桌面步骤仍是必需检查。

协议见[进程恢复约定](./docs/process-recovery-contract.md)，固定 OpenJDK 源码、自审和实际失败记录见[恢复研究](./docs/research/process-recovery-2026-11-08.md)。具体产物及平台结果以[实施记录](./docs/implementation-status.md)为准；持久队列、远程配对、PTY、workflow 和完整发布验收继续实施。

## 0.2.0-alpha.10 — 独立 Java Worker

- 实际任务现场、API/CLI 模型、文件工具和验证迁移至独立 JVM；核心独占 SQLite、预算、授权、资源和团队调度，私有管道交接原操作领取。
- 保存 Worker 与核心的实际 PID、原出生、执行代次及原序号心跳；模型、MCP、租约、证据和交付记录包含原执行来源。客户端退出保留在途任务，失联封闭原会话并保持 UNKNOWN。
- 普通固定阶段和动态副任务的 MCP 都要求成功模型回执、原工具编号及冻结权限；父复用保留原来源，不重复派发。
- Java 21 阻塞回调、管道写入和资源等待采用 ReentrantLock/Condition；MCP 原生管道读写在受限平台线程推进。完整核心回归限制两条虚拟线程载体，覆盖父子等待和实际取消。
- Windows 平台元数据替换采用原临时文件的有界重试；持续失败保留 UNKNOWN，实际工具和用户文件写入不重放。schema 为 4，公开 API 和私有 Worker 协议为 1。

协议见[独立进程约定](./docs/worker-process-contract.md)，来源、实际复现和修订验证见[Worker 研究](./docs/research/worker-processes-2026-11-08.md)。最终 `c4a7558f56f65336f05c236c717e271cdd243b74` 的[三端 CI](https://github.com/lihe-he/multi-agent/actions/runs/42451935456)已成功，完整计划的其他退出条件继续保留。

## 0.2.0-alpha.9 — 本机执行节点与 Worker 租约

- 节点、项目和仓库绑定使用独立稳定身份；导入原子建立默认绑定，任务固定实际源目录、节点/绑定版本与执行授权。支持同项目其他本机仓库目录，配置变更停止旧授权新增操作。
- 本机 Worker 保存实际 JVM PID、进程开始时间和递增执行代次。根快照、模型、验证、审查快照、副任务准备/依赖/模型及文件采纳领取原操作租约；派发、租约和 AgentRun 归属同事务保存，同一操作不能再次领取。
- 独立心跳续约不占模型容量，客户端退出不停止执行。单调时钟限制无心跳期限，系统时间回退不能延长旧归属。失去归属不能自动续约、确认成功或通过新编号重放；重启保留旧操作未知，迟到观测保留原输出和 observedStatus，副任务终态同步保持 UNKNOWN。
- 证据、操作 ACK、租约结束及副成果采纳回执共用事务，事务失败封闭新增派发。根人工核对同时检查 Worker 在途领取，旧记录保持原样。
- 设置提供节点/仓库版本编辑，创建与执行计划展示固定来源，任务 Worker 页支持状态筛选、历史分页、实际来源和证据定位；新授权显式核对版本并保留原成果。草稿切换绑定时固定新源目录的项目规则，原规则进入历史；未知租约收尾保留最初的执行错误。
- 模型请求与固定 MCP 来源包含实际 Worker/租约；ZIP 增加 execution.json、workers.json 和去除领取摘要的 worker-leases.json。SQLite schema 升为 4，API 仍为 1。
- 修复快速取消回执被迟写的 CANCELLING 覆盖：停止请求与状态原子发布，执行收尾处理最后的停止请求，交付门禁不能覆盖待停止状态。独立运行验收按真实任务状态有界等待，并在夹具清理前保留失败现场。

协议见 `docs/worker-contract.md`；固定提交的 Kubernetes、Temporal 和 VS Code 源码及失败记录见 `docs/research/worker-leases-2026-11-08.md`。当前 Worker 在本机核心进程中运行，独立进程、远程配对/重连、PTY、workflow 与完整发布验收继续实施。

## 0.2.0-alpha.8 — 动态副 Agent 与团队

- API 任务可在执行中实际创建副 Agent，固定允许的定义版本、模型路由与数量/深度限制；子任务、实际运行和根累计数原子保存，全部后代使用原根模型/MCP 预算。
- 实际工具能力及多层文件范围取交集；枚举/检索先过滤再计数，窄范围移除命令与外部 MCP。模型容量在 HTTP 回执后释放，工具、快照、依赖、等待和采纳另走资源保护。
- 副任务使用独立基线与 Git 副本，同父已创建依赖成功后整合实际成果并更新输入基线。父采纳预检全部文件，保全后续修改、暂存 blob、增加/删除及执行位；冲突不写入，部分中断保留 UNKNOWN。
- Team 消息保留认证用户或实际模型/工具来源，沿稳定序号分页；独立提案/审查没有共享团队输入输出。采纳 ACK 与 integrations 同事务保存，原编号或新编号都不能绕过未确认操作。
- 设置页提供版本化副 Agent 编辑，创建计划展示固定版本/路由/限制，任务页显示父子状态、深度、依赖、权限、消息、请求、证据与采纳回执。消息回执丢失后切页/重载可沿原编号重试。
- 固定 MCP 动作记录实际子运行及原请求/工具调用，父复用不重复派发或替换来源；交付 ZIP 增加团队、消息、采纳和 MCP 操作记录。
- 定义/路由停用及根取消向后代传播，在途 HTTP 和重启无回执保留 UNKNOWN，不自动重试或重放。原生 CLI 动态委派暂不可用，原有固定阶段路径保持兼容。

协议见 `docs/team-contract.md`，固定提交的 AutoGen/LangGraph 来源、自审及失败记录见 `docs/research/dynamic-teams-2026-11-07.md`。本轮提供本机 API 团队基础，远程 Worker、PTY、动态 workflow、五档审批、移动/IM、Token 趋势及完整 F01–F21/M0–M3 继续实施。

## 0.2.0-alpha.7 — 模型请求追踪

- 每轮 API 请求或 CLI 会话保存持久身份，并与根预算、AgentRun 调用数同事务承诺；预算拒绝不创建请求，存储失败回滚并停止新增派发。
- 保存本地耗时、HTTP 状态、供应商请求/响应身份、结束原因、输入摘要及脱敏输入输出片段；收到响应后工具失败不改写请求结果。
- 缺失/无效 Token 为 UNKNOWN，明确 0 保留；汇总缺少任一轮字段时保持未知，单独保存已知部分累计。CLI 内部请求数和费用仍未知。
- 任务详情与单次 AgentRun 提供状态/字面查询、稳定翻页和保留历史位置的轮询；交付 ZIP 新增 `model-requests.json`。
- 传输中断、在途 HTTP 取消及重启回执缺失保留 UNKNOWN，不自动重试或重放；结束记录不可覆盖。凭据先脱敏再截断，截断标记按最终文本决定。

协议见 `docs/model-request-contract.md`，固定提交的 OpenTelemetry 来源、自审和范围见 `docs/research/model-requests-2026-11-07.md`。本轮未完成 Token 趋势、计费核对、动态 SubAgent/Teams 或完整 F01–F21。

## 0.2.0-alpha.6 — Agent 运行生命周期

- 每次调查、提案、实现、修复和独立审查生成持久 AgentRun，保存根任务/项目/会话归属、角色与模板版本、路由、权限范围、调用单位、输入输出版本及关联证据。
- 运行调用数和根预算原子计入；记录排队、等待工具、成功、失败、暂停、取消、预算不足与结果未知。重启不重放，重试和复审保留原运行并递增尝试号。
- 任务详情与会话活动提供状态筛选、稳定游标分页、来源任务及原证据定位；交付包包含 `agent-runs.json`。
- 本轮是动态 SubAgent/Teams 的执行基础；动态生成、递归、团队通信与远程 Worker 仍待实现。旧版本记录不推测补造，API 请求级追踪与用量趋势尚未完成。

开源来源、自审和边界见 `docs/research/agent-runs-2026-11-07.md`。

## 0.2.0-alpha.5 — 2026-11-07

- 为项目会话消息增加 SQLite FTS5 trigram 索引，支持跨会话中文子串搜索；两字符以内查询回退到项目范围字面匹配。
- 顶栏按钮与 Ctrl/Cmd K 聚焦当前项目检索；搜索结果带会话、消息序号、纯文本片段和匹配区间，可重新打开关闭会话、分页定位并高亮原消息。
- 新增 schema 2 到 3 的派生索引重建，消息和索引在同一事务更新；索引缺失时从现有会话消息回填。
- 验证短词、中文短语、项目隔离、迁移回填、搜索 HTTP 路由和浏览器消息定位。
- 修正崩溃核对测试的收尾时序：任务变为 UNKNOWN 后等待执行控制实际停止，再完成核对；保留产品对停止未确认时的 409 门禁。

开源参考、设计选择与验收边界见 `docs/research/session-search-2026-11-07.md`。项目符号索引、语义检索和跨仓库搜索仍未完成。

## 0.2.0-alpha.4 — 2026-11-07

- 新增项目级持久会话、会话标签、重命名、历史分页与重新打开；关闭标签不停止后台任务。
- 同一会话可组织多个任务，原目标和任务活动保留真实来源；会话内新建任务固定所属项目，仍需确认计划后执行。
- 新增幂等协作笔记与消息双向游标读取；响应丢失后切换标签重试沿用编号，避免重复记录。
- 旧任务迁入稳定会话，保留状态、证据和预算；SQLite schema 升为 2，拒绝未来数据版本，任务/目标/事件写入共用事务。
- 修复会话轮询覆盖、已取消请求误报和详情返回语义，补充持久层、HTTP 协议和桌面/窄屏交互回归。
- 分开 API 协议与数据库版本，修复数据库升级后附加桌面拒绝连接；真实同源代理验证写入、重载及关闭标签后在途任务保持运行。

笔记保存协作信息，不自动启动模型或修改已确认的任务目标。来源、自审和未完成范围见 `docs/research/session-foundation-2026-11-07.md`；接口见 `docs/session-contract.md`。F01/F12 及完整项目计划仍继续实施。

## 0.2.0-alpha.3 — 2026-11-07

- MCP 探测、交互调用与任务固定动作共用传输生命周期；已确认本地停止后才释放工具、服务和 stdio 进程容量。
- 停止状态未知时阻止新派发和人工核对；持续观察到退出后释放容量，仍保留外部效果 UNKNOWN，禁止自动重放。
- 已收到业务回执但清理未确认时保留结果和 ACKNOWLEDGED 派发状态；重启后仍要求核对，不能沿用回执绕过停止门禁。
- stdio 关闭先终止已观察子进程并留出回收时间，再结束父进程；增加真实挂起服务与子进程取消回归。
- 人工核对入口检查任务执行收尾和 MCP 本地存活状态，拒绝以用户勾选覆盖仍存活的传输。
- UI 核对测试等待实际 POST 响应；失败保留 Playwright trace，便于定位 Windows 偶发的请求调度延迟。

开源来源、复现、自审和未覆盖范围见 `docs/research/mcp-stop-accounting-2026-11-07.md`，本地验证结果见 `docs/implementation-status.md`。动态委派、远程执行节点与 F01–F21 完整功能继续实施。

## 0.2.0-alpha.2 — 2026-11-06

继续按计划书 1.1 与 F01–F21 开发，全部开发集中在 `main`。

- MCP 固定动作等待同一服务时响应取消；排队取消不登记业务动作、不扣工具预算。
- 服务锁内重新读取操作账本；并发选择同一固定动作只返回一份回执，预算和外部副作用均不重复。
- 前一调用结果未知时，排队中的新动作在取得服务锁后被阻止派发。
- 授权、定义或工具预算拒绝动作后立即停止模型回路，根任务进入 WAITING_INPUT，保留具体原因。
- API 实现/修复阶段等待或调用 MCP 前释放模型、路由及平台进程容量；下一次模型请求前重新申请，保留累计调用预算。
- 增加任务创建至引擎和真实本机 MCP HTTP 端点的回归；覆盖回执成功、响应丢失传播根 UNKNOWN、人工核对及恢复后不重放。
- 更新 README 的 MCP 接入状态、审查证据与验证边界。外部供应商、动态委派及完整备份恢复继续实施。
- 构建与集成/独立生命周期验收共用 Java 21 选择逻辑，避免系统 Java 17 使已成功构建的核心启动失败。

本轮验证命令与结果见 `docs/implementation-status.md`。协议端点为本机夹具，不代表外部服务或正式发布已经验收。

## 0.2.0-alpha.1 — 2026-11-06

开发快照，完整 M0–M4 和新增 F01–F21 继续实施。

- 修复打包入口语法错误和未完成 MCP 代码导致的缺失导入，恢复 Java/Web 可构建基线。
- 增加独立核心、Web 构建入口、运行时 API 配置与本机反向代理样例；移除编译期访问令牌入口。
- Electron 支持连接已有核心；退出只断开客户端，已有在途任务继续。附加模式无需本机 Java。
- 原生 CLI 要求配置隔离选项，旧版本在提示派发与调用计费前拒绝；完整外部配置隔离仍待验收。
- 增加真实浏览器/Java/Electron 生命周期检查，CI 扩展三端界面、桌面打包和启动检查。
- 打包命令显式禁用自动发布；CI 只保留构建产物，不要求 GitHub 发布令牌。
- Linux 打包启动测试通过 Xvfb 使用无 sandbox 参数运行；启动错误输出进入 CI 日志。
- 跨平台运行时代理界面测试先确认配置加载，再检查连接提交和 bearer 请求。
- 保存开源检索、21 项需求映射和迁移设计；MCP 固定动作策略仍为未接入执行链的开发代码。

验收命令、通过项、跳过项和限制见 `docs/implementation-status.md`。

## 0.1.0 — 2026-11-05

首个可运行的开发预览，按计划书 1.1 建立基础执行闭环。M0–M3 的完整发布验收尚未完成。

- Electron 中文桌面界面；Windows 安装包包含 Java 21 运行时。
- 导入本地 Git 项目，复制到独立任务目录，保全原项目及暂存状态。
- API 工具回路、Codex / Claude Code 命令适配；负责人、圆桌和流水线固定阶段。
- 根调用预算、验证预留、分类资源、暂停取消、持久操作账本及未知结果核对。
- 真实命令验证、独立审查副本、版本绑定证据、人工验收及二进制补丁交付。
- 版本化职责模板与项目记忆；MCP HTTP/stdio 客户端、项目只读服务端及独立会话令牌。
- Windows 核心测试 60/60、本地协议流程 22/22、界面测试 7/7；安装运行检查与后续权限用例另见实施记录。

动态委派、MCP 自动工具治理、完整备份恢复、选择性采纳、持久凭据、真实外部运行器任务、三端安装与长期性能继续迭代。协议测试使用本地确定性端点，不表示外部模型已通过验证。
