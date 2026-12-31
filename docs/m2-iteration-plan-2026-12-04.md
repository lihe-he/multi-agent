# 多 Agent 工作台后续实施计划

版本为 1.2，制定日期为 2026-12-04，更新日期为 2026-12-31。主产品采用已选定的第 3 种方案，保持现有技术架构，按可验证的迭代完成 M2，随后推进 M3、M4。每版完成实现、必要验证、独立审查、版本同步和文档，再提交并推送 `main`。[计划书 1.2](多Agent智能研发工作台计划书.md)

## 当前结论

alpha.115 在终端发布积压时等待队列空位。Windows 双项目混合负载运行 1,214.067 秒，27 项检查通过，35,004 份片段全部发布，逐帧续读至 7,122,049 字节。暂停、取消的原验证进程均在 1.2 秒内停止。原始终端输出封存后，核心还需约 155 秒确认，继续优化逐段文件核验，并核对发布回调长期停滞时的控制响应。[验证记录](qa/alpha115-terminal-backpressure.json)

alpha.114 优化了终端输出定位、逐段文件核验和任务历史分页。定向回归 156/156 通过，Windows 扩展回归通过 289 项，Linux 完整核心通过 2,813 项，生产网页 943/943 通过。短时混合负载通过 27 项检查。20 分钟负载复现终端发布队列溢出，66 段共 28,077 字节已保存但尚未发布。下一步按相同负载验证有界背压、暂停取消和输出完整性。[验证记录](qa/alpha114-terminal-mixed-load.json)

alpha.113 将 Worker 回调执行与终端完整归档核验从原阻塞路径移开，65 项定向回归及 943 项生产网页检查通过。Linux 完整核心通过 2,742 项、条件跳过 30 项。混合负载的依赖路径与查询声明修正后，仍在并发准备期间复现输出发布积压，原终端命令 UNKNOWN 触发共享 Worker 领取失效。20 分钟负载通过次数为零，继续优化逐段发布与共享数据锁占用。[验证记录](qa/alpha113-worker-rpc-and-terminal-archive.json)

alpha.112 减少 SOURCE 完整祖先链的重复路径解析，四项身份回归通过。Windows 定向核心通过 549 项、条件跳过 4 项，Linux 完整核心通过 2,725 项、条件跳过 30 项，生产网页通过 943 项。两次混合负载试验分别停在单项目准备超时及原生终端输出发布不完整，均未进入有效负载测量。长期负载通过次数为零，继续核对终端发布、并发准备和共享 Worker 的原始回执。[验证记录](qa/alpha112-source-directory-verification.json)

alpha.111 补充 T33–T34 的任务详情恢复与有界续读，页面离开时取消读取，同一页面恢复后保留已确认游标、筛选及最近 500 条活动。同批错误保留原状态并显示原因。生产网页通过 943 项，Windows 定向核心通过 376 项，Linux 完整核心通过 2,721 项、条件跳过 30 项，两端各通过 51 项协议、11 项文件版本及 13 项整合检查。本机复制样例追加 20,000 条持久活动并完成 101 页追赶，8 路约 5 秒读取下等待输入任务取消回执约 42.36 毫秒、界面约 965.22 毫秒。连续原生返回缓存实验出现淘汰，保留一次原文档恢复及全部失败记录。长期混合负载、活动写入者停止、完整恢复及三端发行继续验收。[验证记录](qa/alpha111-task-recovery.json)

alpha.110 补充重新验证后的历史基线对照。每条证据分别核对所属任务执行、派发、写入租约与 Worker 原始回执，同一命令、版本和记录环境的相反结果共用根任务两次追加上限，原始失败与各次输出随任务和导出保留。Windows 定向核心通过 376 项，Linux 完整核心通过 2,721 项、条件跳过 30 项，生产网页通过 935 项，独立账本检查通过 14 项。双端实包各通过 51 项任务协议、11 项文件版本和 13 项仓库整合检查。Windows 同库两次重启后，六份对照、两条追加记录、预算和导出一致。详情见[验证记录](qa/alpha110-verification-history.json)。完整环境固定、真实供应商任务质量和三端发行继续验收。

alpha.109 补充计划书第 11.4 节和 T30 的有限复现。相同执行、命令、文件版本与记录环境出现相反结果时，最多追加两次，原检查和每次结果分别保留。准备意图按根任务、命令与版本落库计数，重新验证和重启继续保留已用次数，组合验证继承原任务归属。Linux 核心通过 2,714 项，Windows 定向通过 369 项，生产网页通过 933 项，独立账本检查通过 14 项。两端各 50 项任务协议、11 项文件版本及 13 项仓库整合检查通过，同库两次重启后证据、预算与导出一致。alpha.108 三端 CI 已全部成功。依赖、测试数据和外部服务的完整环境固定及真实供应商质量继续验收。[验证记录](qa/alpha109-verification-reproductions.json)

alpha.108 补充计划书第 11.4 节和 T29–T30。必要验证与原命令的基线逐条绑定，页面可展开原始输出、版本和环境，分别查看原有失败、可能回归、同版结果不一致及环境变化。旧记录缺少必要字段时保留待核对状态。自动有限复现、完整环境固定和真实模型质量继续验收。[验证记录](qa/alpha108-baseline-comparison.json)

alpha.107 补充计划书第 11.3 节和 T15。修改检查脚本后，独立审查按任务基线逐文件核对，确认原检查如何保留或加强。实包已复现删除原断言后只给出笼统批准仍会进入待验收的问题，修正后任务等待处理。增加检查并提供逐文件依据的任务可正常交付。最终包两次重启与两种屏宽均保留原审查依据，生产网页 910 项、两端各 48 项任务协议及 13 项仓库整合检查通过。更广泛的检查语义和真实模型审查质量继续验收。[验证记录](qa/alpha107-verification-changes.json)

alpha.106 补充 T02 的重新规划。同一次执行中，首次检查和两次修复后的失败结果完全一致时，任务给出一次核对方案，用户可打开三份原始证据。两次重启后核对了审查意见、任务预算和导出包。跨执行或相似失败的归因、跨分支成果复用仍待验证。[验证记录](qa/alpha106-repair-replan.json)

alpha.105 补充 T02 的停止投入处理。用户可以在执行前保留草稿，或先暂停当前执行，再按四种原因之一结束任务。旧窗口确认暂停时核对执行编号。实包验证了同库重启、重复提交、保留预算与证据、导出和计数。Windows 和 Linux 各通过 45 项任务协议、11 项文件版本、13 项整合检查。多次尝试无新证据时的重新规划和跨分支成果复用继续验收。[验证记录](qa/alpha105-stop-decision.json)

alpha.104 补充 T02 的部分交付。已停止的普通任务可以保存成果、遗留问题和恢复条件，再次提交同一说明时返回原记录。Windows 实测同库重启、核对证据和两次网页导出，已验收数量保持为 5。两端各通过 44 项任务协议、11 项文件版本和 13 项整合检查。继续核对需求失效、关键前提变化和多次尝试没有新证据时的处置。[验证记录](qa/alpha104-partial-delivery.json)

alpha.103 补充 T02 的重复任务处理。同项目相同目标可回查进度和已验收成果。两平台各通过并发建单及验收后重复提交检查，创建窗口在冲突时保留原资料和约定。需求失效、部分成果结束和更广的成果复用判断继续验收。[验证记录](qa/alpha103-duplicate-goals.json)

alpha.102 补充第 9、11 项的工作区验证。任务和审查副本可带入已暂存的重命名及文件与目录互换。Git 遗漏本地修改时，版本核对会阻止错误副本进入 READY。两平台各通过 15 项准备与恢复、13 项整合检查。Linux 固定样例的仓库快照、父子差异检查和多文件复制减少了 Git 调用，长期调度与三端实测继续验收。[验证记录](qa/alpha102-workspace-copy.json)

alpha.101 为第 9 项增加逐条取舍。固定 API 圆桌按提案和质疑的组合编号记录采纳、驳回或待核实，并关联原质疑、证据和补答。两轮真实模型试验共 99 次请求，六份补丁各通过 14 项断言，逐条复核分别通过 12/26 和 14/26。汇总仍会给出与实施结果矛盾的公式，或采纳复算错误的意见。继续验证如何在实施前识别这些矛盾，以及 Windows 上副任务副本准备与父任务等待的耗时。[本版核验](qa/alpha101-roundtable-verdicts.json) [逐项取舍](task-dispatch-contract.md#逐项核对汇总取舍)

alpha.100 为第 9 项增加 OpenAPI 3.0 和 3.1 JSON 的请求收紧、响应放宽预警。Windows 和 Linux 各通过 13 项整合、42 项打包协议和 11 项文件版本检查，另有 15,206 项边界比对全部相符。修正 Windows 原写入进程停止的测试时序后，该用例连续通过 40 次。首次 Windows 采纳后出现过一次结果未知，已在副本中复验人工关闭和重启，直接原因仍待核查。后续继续验证实际调用方、数据库迁移历史和圆桌反例与取舍。[本版核验](qa/alpha100-openapi-limits.json) [整合规则](repository-integration-contract.md#接口边界预警)

alpha.99 为第 9 项增加质疑者本轮读取回执、来源类型和同内容归并。在两轮 94 次本机模型请求中，六份补丁各通过 14 项断言，严格自动检查各通过 3/3，逐项语义复核通过 8/26 和 12/26。继续核对质疑使用的改前与改后表达式、反例区分能力和汇总对各项异议的处理。第 9 项还需补接口和数据库结构兼容性分析。[本版核验](qa/alpha99-roundtable-sources.json) [交接规则](task-dispatch-contract.md#核对质疑者的读取回执)

alpha.98 已复现 Linux 两个 JVM 的整秒基准差，并在核心重启、写入保护和 Worker 注册中核对原始启动计数。第 5、8 项已能区分原进程仍在运行、PID 被复用和证据不可比三种情形。完整历史覆盖仍需要人工核对。第 9 项继续用实际输出检查反例、同一来源的多次转述以及实施前后的验证时点。[本版核验](qa/alpha98-linux-process-birth.json) [alpha.97 三平台 CI](https://github.com/lihe-he/multi-agent/actions/runs/51965003676)

alpha.97 在任务和每日计划中增加固定文件步骤，按每一次实施、修复和验收核对原件。两轮三模式计价任务均按指定顺序完成读写，严格验收分别为 2/3、3/3，语义复核分别为 15/26、8/26。第 9 项继续核对反例能否区分提案、重复来源计数、异议归属和实施时点的验证依据。另需复核 Linux 跨 JVM 进程出生时间与 Windows 桌面预览的间歇失败。[验证记录](qa/alpha97-ordered-file-edits.json)

alpha.96 在两个平台核对了相同内容写入、版本冲突及重新提交，修复会话来源入口晚于运行记录同步的问题。两次本机三模式评测的 10 个超长单段补答都符合上限。最终候选三份补丁重放通过，严格验收 0/3、语义复核 8/27。第 9 项需继续解决实施与审查步骤串用、修复额外查询及圆桌反例与建议相互矛盾的问题。[验证记录](qa/alpha96-file-roundtable.json)

alpha.95 已支持按提案核对三份质疑、标明初稿和缺项、归并末稿来源，并修复共享模型账本首次并发启动竞态。最后一轮固定任务的三份补丁重放均通过，严格验收 1/3，语义复核 10/28。第 9 项继续处理超长补答、工具顺序、重复写入与反例核算。[验证记录](qa/alpha95-roundtable.json)

alpha.94 已验证按代码块检查 SQL 迁移的表、列和约束变化，两平台核对局部摘要、重审、写入与重启导出。第 9 项继续处理圆桌的共同来源、反例及异议归属，按实际任务回放与语义复核验收。[整合记录](qa/alpha94-repository-integration.json)

alpha.93 按操作核对所选 OpenAPI 文件或代码块的请求与响应兼容方向。Windows 和 Linux 均已验证逆序失败、按块分批采纳、独立复审、重启与导出。第 9 项继续推进数据库结构预警及圆桌语义质量。[整合记录](qa/alpha93-repository-integration.json)

alpha.92 已支持本机 Ollama 只读补答的 JSON Schema 及主副任务交接提示。最后一轮固定样例严格自动验收通过 3/3，语义复核通过 14/26。第 9 项仍需改进圆桌的反例计算、共同来源和异议保留，并继续验证接口及数据库结构变化。[测试记录](qa/alpha92-roundtable.json)

alpha.91 已按正文文本位置合并补答，拒绝覆盖原有金额、布尔值或短文本的重答。Qwen3 4B 第二轮的三份补丁均通过重放，严格自动验收 2/3，语义复核 10/26。圆桌仍有一份补答格式无效，另有反例计算、同源依据和异议归属错误。[正文约定](task-dispatch-contract.md#圆桌结构化正文) [回执与限制](qa/alpha91-roundtable.json)

alpha.90 已支持圆桌按缺项补答，修复流程首次请求前的暂停回执，并对任务详情等面板按需加载。Qwen3 4B 计价任务首次运行有两项操作结果未知。第二次运行三份补丁均通过独立重放，严格自动验收通过 2/3，语义复核通过 8/26。圆桌补答仍可能丢失正文对象的字段和类型，汇总也会混淆原实现与建议的计算结果。[补答规则](task-dispatch-contract.md#圆桌按缺项补答) [回执与限制](qa/alpha90-roundtable.json)

alpha.88 按本次委派范围提供文件工具，团队面板可核对等待回执。相同 Qwen3 4B 样例的严格自动验收通过 2/3，逐项语义复核通过 13/26。主副模式的只读副任务只读取指定规则，父运行正确引用等待证据。圆桌还需核对篇幅、反例和共同来源，流水线仍需检查分析与实际修改是否一致。[副任务路径与等待回执](task-dispatch-contract.md#副任务路径与等待回执) [本轮回执](qa/alpha88-delegation.json)

alpha.87 在任务详情和交付包关联实施、修复答复与平台命令。Qwen3 4B 的三模式重放均通过，严格自动验收 1/3，逐项语义复核 12/27。流水线完成验收，圆桌需要解决互相矛盾的方案及来源判断，主副模式需要让副任务收到与实际委派一致的文件范围和停止条件。[答复与平台检查](task-dispatch-contract.md#答复与平台检查) [本轮回执](qa/alpha87-verification-timeline.json)

alpha.84 在整合队列接入逐次组合验证与只读独立复审。所选文件与目标工作树组合后运行原命令，检查失败停止复审。真实 Git 与生产 Web 已验证两次局部采纳、用户暂存保护、版本失效及重启导出。完整 M0–M3 退出仍为 0/4。[仓库整合契约](repository-integration-contract.md) [验收记录](qa/alpha84-repository-integration.json)

alpha.83 已落地仓库整合队列的任务候选完整性与版本门禁、同队列同物理目录连续 `APPLIED` 前序链推进、`selectionDigest` 与 `evidenceScope` 记录，以及同目录 `package.json`/`package-lock.json` 直接依赖语义冲突预警与覆盖不足提示。本版完成版本校验、Web 生产构建、Web 队列 Playwright 63/63、核心打包定向回归 184/184、`RepositoryIntegrationRuntimeTest` 28 通过（2 跳过）、真实浏览器与独立 Worker 仓库整合烟测 9/9 及确定性协议烟测 41/41。首轮 `RepositoryIntegrationQueueTest` 35/37 暴露的两项问题已修复并定向复验 5/5 通过，组合自动重跑验证仍为 `NOT_IMPLEMENTED`，完整 M0–M3 退出仍为 0/4。[仓库整合契约](repository-integration-contract.md) [验收记录](qa/alpha83-repository-integration.json)

alpha.82 已落地固定 API 圆桌 v3 交接协议，支持按 `P1/P2/P3` 原文短引与 `evidenceId` 绑定逐项质疑、按同源 `S` 编号归并引用、最多一次只读补证、初稿异议留存及恢复时定点复核文件读取回执与模型请求。最终候选 `checked-05` 完成 Windows 236/236、Linux 离线全量 2,347 项（2,318 通过、29 跳过、必需沙箱 25/25）、隔离探针 4/4、协议烟测 41/41 及 Web 92/92 与归档回放 4/4。本地 Qwen3 4B 三模式执行 46 次请求，三份补丁重放均通过 14 项检查（3/3），v7 严格验收 0/3、人工语义复核 2/27 通过。上版 alpha.81 三平台 CI（Actions #142）全部通过。[交接规则](task-dispatch-contract.md#圆桌阶段交接) [验收记录](qa/alpha82-roundtable-handoff.json) [alpha.81 CI](qa/alpha81-ci-176dd18.json)

alpha.81 已验证固定圆桌的同轮隔离、首笔计费前的版本检查与检查点恢复。最终候选在 Qwen3 上执行三种模式，45 次请求完成三份首轮补丁，重放各通过 14 项检查。v7 严格验收 0/3，语义复核 6 项通过、20 项失败。三位质疑者都收到完整提案，九项逐提案回应均缺少对应依据。[交接规则](task-dispatch-contract.md#圆桌阶段交接) [验收记录](qa/alpha81-roundtable-handoff.json)

计划书尚未全部完成。已有本地 API 的三种固定协作、独立 Worker、根预算、取消、版本化 Workflow、检索与诊断等基础实现；M0–M3 的完整退出条件仍未全部满足。历史通过项以[实施与验收记录](implementation-status.md)中的实际范围为准，不用测试数量换算产品完成率。

alpha.80 让根模型阶段获得同版必要检查的原始结果，每轮按实际剩余预算和副任务状态更新团队工具。使用上一批相同的 Qwen3 模型和 v6 脚本，74 次请求中流水线、主副完成场景验收，圆桌停在待验收。7 份圆桌分析均正确区分实收与应收，但全部超长，交叉质疑缺少逐项反例，汇总遗漏异议和未知项。[协议](task-dispatch-contract.md#根阶段的基线与团队工具) [批次记录](qa/alpha80-baseline-team.json)

alpha.79 为 API 根任务和定时计划增加独立审查必读文件。交付前及用户确认时按约定核对每条命令、审查原件及对应的 Worker 和代次。Workflow 追溯命名产物和实际文件写入。三批本地 Qwen3 任务分别使用 87、94、83 次请求，协作验收依次通过 0/3、1/3、0/3。最终批次中三个补丁重放均通过 14 项业务检查，9 份审查读取原件有效。alpha.78 的两批模型请求分别为 120 次和 92 次。[验收规则](task-dispatch-contract.md#独立审查必读文件) [批次记录](qa/alpha79-review-evidence.json)

alpha.78 已验待发修复的重启续跑、调额和主动重新验证。两款原生 CLI 的确定性夹具均覆盖预算耗尽和等待容量时暂停。两款 Windows 官方 CLI 连接本地确定性服务，合成用户与项目中的额外 MCP 服务均收到零次请求。提交 `a3de73a` 的 Ubuntu 与 Windows 作业成功，macOS 第 27 步读取预约详情时本地进程租约编号仍隐藏。[待发修复](task-dispatch-contract.md#待发修复与预算) [Windows QA](qa/alpha78-pending-repair-win32.json) [Linux QA](qa/alpha78-pending-repair-linux.json) [三平台 CI](qa/alpha78-ci-a3de73a.json) [macOS 原件](qa/alpha78-macos-step27-verified.json)

alpha.77 已为普通原生根任务提供授权的 SOURCE 快照和覆盖摘要，验证旧策略草稿、权限收窄、视图撤销、同次根尝试中的修复重捕获和两款官方 CLI 消费。本机按打包源码完整验证 2,107 通过、37 跳过。提交版 Ubuntu 与 macOS 作业成功，Windows 第 44 步在 WORKTREE 重新验证后读到写入保护仍为 `HELD`。[SOURCE 契约](source-analysis-contract.md) [Windows QA](qa/alpha77-native-root-source-win32.json) [三平台 CI](qa/alpha77-ci-7bd68a1.json)

alpha.76 已为 API 根下的实现节点接入 Codex 和 Claude Code。两款官方 Windows CLI 连接本地确定性服务，先后完成文件写入、读取、追加和命名交接，再由 API 节点核对。恢复时复核原节点的证据和结果版本。[流程协议](workflow-contract.md) [alpha.76 QA](qa/alpha76-native-workflow-stage-input-win32.json)

alpha.76 本机完整核心验证有 3 项检查点准备超时，同源定向复验 21/21 通过。Ubuntu 和 Windows CI 通过，macOS 核心有 1 项并行 MCP 测试超时。alpha.77 的夹具按实际请求到达顺序响应，Windows 两项通过，Linux 强制两种顺序的四项通过。[原提交 CI](qa/alpha76-ci-5ab5438.json) [顺序验证](qa/alpha77-native-root-source-win32.json)

alpha.75 已为普通 Codex、Claude Code 根任务接入本次调用限定的 `stage_input`，并处理原进程与后代收尾时的取消竞态。两款官方 CLI 通过本地确定性服务完成独立根任务，Windows 定向 20/20、Linux 必需沙箱 25/25、同源隔离 JAR 本地协议 41/41 通过。提交 `55ae1ec` 三平台 CI 成功。本机完整核心验证 2,114 项中 11 失败、36 跳过。团队与工作流复验通过，终端基线等待仍有超时。[alpha.75 QA](qa/alpha75-native-root-stage-input-win32.json) [三平台 CI](qa/alpha75-ci-55ae1ec.json)

alpha.74 已将阶段输入桥接入原生 Codex/Claude 适配器和实际 Worker 协议，具有原调用限定的 MCP 配置、消费回执门禁、取消收尾和实际 stdin 输入审计。最终定向第 08 批 **71/71** 通过，官方 Windows Codex 0.177.1 经测试转发 launcher 和本地确定性 Responses provider 完成阶段输入消费及 shell 文件交付，内容和桥令牌继承断言通过。fixture 使用 `workspace/cli-temp` 和明确的 TMPDIR、`/tmp` 排除配置，`strictOsSandboxValidated` 为 false。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

完整核心 `verify-02` 于 2026-12-13 09:59:26 至 11:43:05（UTC+08:00）自然结束，退出码 1，143 套共 **2,058 项，2,021 通过、2 失败、1 错误、34 跳过**，336 项输入保持。随后仅修正两个测试源文件并完整重跑两类，**70 项中 69 通过、1 跳过、零失败和错误**，自然退出码 0。两批按原用例身份组合覆盖 143 套、2,058 项，2,024 通过、34 跳过，`fullVerifyPassed=false`、`singleCompletePassingRun=false`、`cleanBuild=false`。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

最终跳过测试的 Maven 打包成功，461 个 JAR 应用条目与原全量归档生产产物及当前 classes 一致。同一最终 JAR 本地 HTTP/实际 Worker/API Workflow 验收 **41/41** 通过，摘要保持，烟测与核心均自然退出码 0。生产 Web 构建、版本与差异检查通过，范围内生产代码审查无阻断。原失败、中断与各批证据继续保留。原生 Workflow 阶段、根原生 SOURCE 输入、官方 Claude、真实供应商、跨引擎交接和严格 OS 沙箱完整验收继续推进，M0–M3 完整退出为 **0/4**。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

alpha.74 提交 `c68cb25` 的 GitHub Actions Run `49065076073` 失败。Ubuntu 必需沙箱测试 24 项通过、1 项失败，取消用例未抛出预期的 `ExecutionException`，后续核心验证跳过。Windows 核心 2,058 项中 2,026 通过、1 失败、31 跳过，Claude 取消用例预期 `CANCELLED`，实际为 `UNKNOWN`。macOS 作业成功，核心 2,015 项通过、43 项跳过。[alpha.74 CI 回执](qa/alpha74-ci-c68cb25.json)

产品 Workflow 仍只允许 API，节点工具会话与根 SOURCE 输入准备保留 API 限制。下一步接入产品原生阶段选择和执行，核验最终 MCP/环境配置和父 CLI 环境边界，再完成真实供应商、官方 Claude 与跨引擎交接。完整 M2 和 M0–M3 退出条件继续按计划逐项验收。[实施记录](implementation-status.md)

alpha.73 增加原生 Worker 阶段输入桥的独立配置校验，作为后续 Codex/Claude 适配器的前置能力。Java 21 定向测试 **6/6** 通过，尚未接入 Worker 或原生 CLI，不能替代真实两种 CLI 消费、成果交接和根整合验收。准确 alpha.72 提交的三平台 CI 另行核验。[alpha.73 QA](qa/alpha73-stage-input-bridge-configuration-win32.json)

alpha.73 提交 `c065d753f44246b29bb16f426b5f69d1318922a3` 的 Run `48924902942` 总体 Success 及 Ubuntu、macOS、Windows 三个 verify job 成功已由公共 GitHub 页面核实，步骤级测试数量与 artifact 内容待验。[alpha.73 CI Run](https://github.com/lihe-he/multi-agent/actions/runs/48924902942)

alpha.71 沿任务 6 实现 v4 固定 MCP 职责试运行，包括根任务明确重新授权、候选动作选择与预览、真实 HTTP/STDIO 来源、全选成功覆盖和明确发布。真实子任务证据缺省 taskId 的前端兼容已修复，最终生产 Web **729/729**、同一最终 JAR 的 MCP 生产浏览器 **19/19**、Markdown HTTP **24/24** 和原协议集成 **41/41** 通过，原失败和定向修正分别保留。完整核心尝试中断前九类报告为 **94 项**（91 通过、2 失败、1 错误），修正后的兼容定向 **7/7** 与最终打包通过，完整本机核心结论仍未建立。准确提交三平台 CI Run `48812776828` 最终失败，三个作业均在 standalone 场景因烟测请求缺少 v4 必需的 `mcpActionKeys` 字段返回 HTTP 400。alpha.72 已补字段并在新的生产 JAR 上通过完整 standalone 场景，准确提交的三平台完整 CI 另行核验。外部业务适用性及完整 T32 继续验收。[alpha.71 发布 QA](qa/alpha71-release-win32.json) [alpha.72 修复 QA](qa/alpha72-standalone-ci-followup-win32.json)

alpha.72 修正 standalone 的 v4 候选预览与启动选择字段，保留 API 错误正文，单独延长试运行详情读取时限，并在样例超时时保存任务/派发状态。Java 21 打包跳过 Maven 测试用于构建精确版本 JAR；生产 Web 构建及同一 JAR 的完整 standalone 端到端场景通过，核心自然退出码 0，JAR SHA-256 保持。准确 alpha.72 提交的完整核心及三平台 CI 待验，不能以本机打包或独立生命周期 smoke 代替。完整 T25/T26、T32 和 M0–M3 仍未完成。[standalone 回执](qa/standalone-win32.json) [本版 QA](qa/alpha72-standalone-ci-followup-win32.json)

alpha.69 准确提交的三平台 CI 出现 Linux 取消测试、macOS 配置初始化和 Windows Playwright 清理阶段失败。alpha.70 针对初始化后再打开职责历史、显式重试、Worker 取消异常信息及浏览器断连时刻补充回归和诊断。最终源码生产 Web 完整 **652/652**、生产定向 **21/21** 通过，零失败、跳过和 flaky；源码和产物摘要保持，历史截图恢复。核心 `package` 已发现两项职责试运行等待超时，完整 Java 与准确新提交三平台 CI 待验。开发模式的重复首效应、等待竞态和错误分页次数关联已分别留证与处理，详情见[alpha.70 排查 QA](qa/alpha70-ci-followup-win32.json)。本机浏览器通过不替代对应 CI 环境证据。

alpha.56 已提交公共 TypeScript 定义/引用续查与异步重试；alpha.57 已验证状态迁移审计、有界证据自检和 Markdown 职责模板交换的本机局部范围。两次核心定向回归分别 30/30 与 61/61，共 91 项，生产 Web 341/341；最终 JAR 的 Markdown HTTP 9/9、原协议 41/41 和公共符号 HTTP 13/13 通过。准确范围及原失败见 [alpha.57 QA](qa/alpha57-m2-workflow-markdown-win32.json)，不据此宣布完整核心或里程碑通过；M0–M3 完整退出仍为 0/4。

alpha.58 完成职责历史、完整预览与明确回退的本机验证，并修复原 alpha.57 Ubuntu CI 暴露的预算排空竞争。功能定向 Java 107/107、SQL 表别名调整后相关 54/54、最终 JAR 职责 HTTP 17/17、原协议 41/41、生产 Web 353/353；范围及原失败分别见 [alpha.58 QA](qa/alpha58-agent-definition-versions-win32.json)与[原 CI 记录](qa/alpha57-ci-84dd76a.json)。准确 alpha.58 提交的原 attempt 1 已三平台自然成功，完整核心零失败/错误，Web 各 353/353；条件跳过与完整步骤见[原 CI 回执](qa/alpha58-ci-9c67d95.json)，不将其结果归给后续源码。

alpha.59 已完成职责候选的实际 read/search/write 试运行与明确发布。本机两批受影响核心分别 294/294 与 98/98，最终同 JAR 职责 HTTP 20/20、原协议 41/41 和独立客户端生命周期通过；生产 Web 387/387，1440px/430px 真实浏览器完成候选至发布。边界及夹具原失败见 [alpha.59 QA](qa/alpha59-agent-definition-trials-win32.json)。准确提交的原 attempt 1 为 Windows/Ubuntu 成功、macOS 一项配置初始化失败；[原 CI 结论](qa/alpha59-ci-c905aec.json)保留。

alpha.60 已将真实资源持有、待申请和 Team 依赖接入原执行来源，并提供容量感知循环拒绝及只读 HTTP/生产界面。首批受影响 Java 176 项有两个新增 503 测试期望失败，生产 UNKNOWN 行为正确；仅修正测试后定向 6/6 和打包通过，两个批次生产源码相同且分别留证。同最终 JAR 的原协议 41/41、真实资源 HTTP/浏览器 6/6 项检查、完整生产 Web 402/402 通过，双父与完整圆桌包含在已通过的 Team 14 项中。准确范围见 [alpha.60 QA](qa/alpha60-resource-diagnostics-win32.json)。第 5 行下一步优先补齐阶段资源声明到真实申请及自然环/取消链路，再推进外部等待图与远端 UNKNOWN 全局占用；完整 T25/T26 和其他能力的 T32 仍待验收。

alpha.61 已将明确登记的本核心逻辑容量接入 Workflow 节点声明、固定版本、首次动作准入、整节点持有和原任务核对释放。生产 Web 431/431、真实 HTTP/Worker/核心重启及 1440px/430px 浏览器 10/10 项检查通过，证明等待取消无该节点的新请求与预算、正常释放、原 UNKNOWN 租约身份恢复及竞争节点门禁。准确核心批次、最终包与原失败见 [alpha.61 QA](qa/alpha61-stage-resources-win32.json)。资源预约不取得外部数据库锁或账号权限；首版非空声明与 delegate/mcp 能力的组合拒绝。第 5 行下一项继续自然反向资源链和外部等待关系，再验证远端 UNKNOWN 全局占用。alpha.60 的准确原 CI 已自然终态，Windows/Ubuntu 成功，macOS 连接初始化失败；[原回执](qa/alpha60-ci-12ef3cd.json)保留，alpha.61 的连接阶段诊断不视为根因修复。

alpha.62 已完成真实 MCP 服务持有/等待登记，以及保留传输、原 MCP 门禁、进程恢复候选和写保护的六段只读诊断及生产界面。九类核心定向 109 项（108 通过、1 条件跳过）、完整生产 Web 451/451、实际 JAR/Worker/HTTP/核心重启及两种宽度页面 9/9 项检查、同最终 JAR 原协议 41/41 通过。两项原页面选择器失败及精确修正分别保留，范围见 [alpha.62 QA](qa/alpha62-external-waits-win32.json)。本版没有将外部历史投影加入 RM 判环，未覆盖原生 stdio 未确认停止或完整自然反向资源环；远端 UNKNOWN 的全局模型/路由预约与原身份恢复继续实施。

alpha.63 已实现每个实际 API 请求的持久模型/路由容量预约、同 DATA_DIR 重启后原远端身份恢复、显式逐请求核对、只读全局预约诊断和任务核对界面。当前源码完整核心回归为 1,870 项，1,839 通过、31 条件跳过、零失败和错误；320 个构建输入与运行前清单一致。清洁 Maven 构建最终 JAR SHA-256 为 `1202e2cd1e1894175fd6aeeed2e5b1af4a398463d8cfbee7a2a4c47173c9eb4b`，已用此确切 JAR 重跑生产请求预约验收 10/10。生产 Web 完整 UI 为 526/526，零跳过、重试与 flaky。准确绑定见[alpha.63 当前核心回执](qa/alpha63-core-win32.json)、[alpha.63 最终 JAR 验收](qa/model-request-leases-win32.json)及本地完整 UI `receipt.json`。运行矩阵仍以旧冻结 JAR 执行，保留 checkpoint 与 terminal HTTP 两项失败以及其他场景的首次失败记录；不把它们归到当前 JAR。alpha.63 仍限单 DATA_DIR/排他 core lock；供应商状态、计费、跨核心协调和完整自然外部等待环未覆盖，不能据此宣布 T25/T26、M2 或 M0–M3 完成。

alpha.63 准确提交的原 CI attempt 1 后续以三平台均失败终态结束：Windows `Core tests and package`、macOS `Standalone browser and attached desktop lifecycle`、Ubuntu `UI interaction tests`。GitHub 原始日志下载返回 403（需仓库管理员权限），故根因保持未证实。[alpha.63 原 CI 回执](qa/alpha63-ci-a44dd11.json)绑定于该提交，不以 alpha.64 的本机验证覆盖。

alpha.64 沿任务 5 为真实 MCP stdio helper 增加可控停止请求延迟的集成验收。测试保存并比对 OS PID/出生时间、原 invocation/process-session/operation/任务/服务身份；原进程仍活着时，诊断保留原容量，probe/call 和任务/进程核对拒绝越门；真实进程退出后才释放容量并核对原操作，随后新任务可执行而旧副作用不重放。停止 adapter 仅在包级测试构造中注入，延迟后仍调用原 OS 停止实现，不等同于操作系统拒绝终止。当前源码清洁核心回归 1,871 项（1,840 通过、31 条件跳过、零失败和错误），最终 JAR stdio 崩溃/重启/核对验收 11/11，生产 Web 526/526 通过；完整范围见 [alpha.64 QA](qa/alpha64-mcp-stdio-win32.json)。完整 T25/T26 及里程碑仍未通过，三平台发布仍待验证。

alpha.65 沿任务 6 推进 T32：新候选改用 v2 协议，验证命令必须来自原完成约定白名单，申请修改能力并使用完整读写范围；能力覆盖还需绑定原成功模型请求中的工具身份与参数摘要，以及完整成功的命令回执。v1 候选继续使用历史摘要及原覆盖规则。候选摘要已将 v2 协议版本纳入完整性校验；验证命令未覆盖、未授权命令、失败回执、额外参数及窄范围均不能发布。职责历史 UI fixture 固定配置读取，避免无关运行时配置时序导致初始化测试失败。当前验收范围及准确提交 CI 终态以 [alpha.65 QA](qa/alpha65-agent-definition-verify-win32.json) 为准；T32 的委派、MCP、外部质量及完整三平台产品验收仍待完成。

alpha.65 准确提交 `cb0a56f2412c0cb4189a57c6d1859f210cdfab42` 的原 CI Run `47780756020` attempt 1 已三平台全部自然成功（Ubuntu、macOS、Windows 均通过），结果保存在 [alpha.65 原 CI 回执](qa/alpha65-ci-cb0a56f.json)，仅绑定该提交。

alpha.66 沿任务 7 推进 T33（MCP 依赖降级与恢复）：Workflow 节点遇到确认未派发的服务离线（`NOT_SENT` + `SERVICE_UNAVAILABLE`）或确认收到的业务错误（`ACKNOWLEDGED` + `isError=true`）时，仅将当前节点置为 `WAITING_INPUT`、下游依赖置为 `BLOCKED`，无关并行分支继续完成并保留证据，根整合与必要门禁不跳过；存储失效或授权变化时立即封闭门禁停止新增派发；已派发中断或回执格式非法的 `UNKNOWN` 严格禁止 `resume`、`mcp-authorization`、`workflow-restart` 自动重放。确认未派发的离线动作支持同代 `resume` 或重新授权后跨代 `workflow-restart`（含 `approve` 与 `resume`）按原链路重试；移除离线可选绑定或修正业务失败参数后重开流程可按新授权恢复并保留历史账本。受影响 Java 78/78、最终 JAR 进程恢复 11/11、原协议 41/41、生产 Web 定向 30/30 通过，详见 [alpha.66 QA](qa/alpha66-mcp-workflow-recovery-win32.json)。上述本机结果限于受影响定向范围；准确提交 `2e54e04` 的原三平台 CI 已自然通过，见 [CI 回执](qa/alpha66-ci-2e54e04.json)。外部真实 MCP 长期运行仍待验收，M0–M3 完整退出仍为 0/4。

alpha.61 准确原 CI 已自然终态：Windows/Ubuntu 成功，macOS 完整核心零失败/错误但 Web 430 通过、1 失败。原附件已核验，直接失败链为配置正文读取超时、初始化未加载职责列表和历史按钮缺失；23 字节有效配置已完整返回，JavaScript 正文处理延迟的底层原因仍待证实。[原 CI 回执](qa/alpha61-ci-3eb6c00.json)保留失败及后续跳过，不因 alpha.62 本机成功而改写。

alpha.66 准确提交 `2e54e04` 的原三平台 CI 已全部自然通过，见 [CI 回执](qa/alpha66-ci-2e54e04.json)。alpha.67 已沿任务 6 增加 v3 单层受控 delegate 试运行：已有协作根授权、固定 API 副定义、父子权限交集、原模型委派/等待/采纳来源及独立副本共同限制执行和发布。候选生产 Web 完整回归 **556/556**、职责候选定向 **63/63** 和后端职责集成类 **26/26** 通过；完整核心 `clean verify` 已完成 **1,889** 项（1,858 通过、31 条件跳过、零失败和错误），同一 JAR 的职责 Markdown HTTP **24/24** 和原协议 **41/41** 通过。全量 Web 首轮的一项错误测试断言已修正，初次失败与完整通过重跑分别保留在 [alpha.67 QA](qa/alpha67-agent-definition-delegate-win32.json)。此前后端间歇失败和超时仍留档，触发原因未确认。准确提交 `458d745` 已推送，绑定提交的三平台 CI 全部通过；alpha.66→alpha.67 同一 DATA_DIR 的项目、会话、消息和知识记录升级读写及重启验收通过，兼容性结论限于本次样本。MCP 职责试运行、完整 T32、外部质量仍待完成。范围以 [alpha.67 QA](qa/alpha67-agent-definition-delegate-win32.json) 与[实施记录](implementation-status.md)为准；不以旧提交 CI 或定向界面通过替代当前源码验收。

alpha.68 沿 T17 交付文件级仓库整合队列：按执行节点及 Git 公共目录物理身份共享顺序，保留同路径不同物理仓库之间的未知候选阻塞；支持检查点文件预览、逐文件部分采纳、index/用户工作保护、未知写入持久化与人工恢复绑定核对，并将整合账本及引用对象导出到 ZIP。Java 受影响类 **66 项**（64 通过、2 条件跳过）、生产 Web 定向 **140/140**、最终 JAR 真实 Git/Worker/浏览器验收 **9/9** 通过。原替换路径队列键错误、三项 UI 选择器错误及 smoke 任务响应字段假设均保留并分别修正重验。完整范围和未完成项见 [alpha.68 QA](qa/alpha68-repository-integration-win32.json)。这只是 T17 文件级增量；完整语义冲突、代码块采纳、联合版本验证/独立复审仍待实现。准确提交 `b6175ebf97ed44ff76394785197df0fc7a3e1aff` 的原 CI Run `48233716460` attempt 1 已终态：macOS 成功；Ubuntu 第 **45** 步 `Standalone lifecycle with virtual display` 失败，退出码 1；Windows 第 **31** 步 `Actual final Jar native terminal and forced core crash recovery` 取消，其后正式步骤跳过。失败根因与取消原因均未证实，准确记录见 [alpha.68 原 CI 回执](qa/alpha68-ci-b6175eb.json)，不以 alpha.69 本机结果替代；M0–M3 完整退出仍为 **0/4**。

alpha.69 已完成任务 5 中同机多 DATA_DIR 的共享 API 模型容量、原目录恢复核对及只读诊断的本机验收，约束见[共享容量契约](shared-model-capacity-contract.md)。同一物理共享目录内总模型并发 2、实际 endpoint/model 服务并发 1；UNKNOWN 由原物理 DATA_DIR 恢复，原请求逐项确认后才释放。最终完整核心 **1,993 项**（1,960 通过、33 条件跳过、零失败和错误）、完整生产 Web **651/651** 通过；同一最终 JAR 的三核心共享容量 **8/8**、原模型预约 **10/10**、Workflow 节点资源 **10/10**、原协议 **41/41** 及独立浏览器/桌面生命周期场景通过。定向 Web **175/175** 是完整 651 项的子集。原失败、构建来源限制、输入摘要及自然退出分别保存在[发布 QA](qa/alpha69-shared-model-capacity-release-win32.json)。提交推送与准确提交的 CI 继续单独核验；本机通过不表示完整 T25/T26 或里程碑退出。

## 有序任务清单

| 顺序 | 工作 | 当前状态 | 完成所需的证据 |
| --- | --- | --- | --- |
| 1 | 核对两个参考项目并固定来源 | 已完成源码阅读 | 固定提交、具体文件、摘要与[采用边界](research/m2-state-reflection-markdown-2026-12-04.md) |
| 2 | Workflow 显式状态迁移、依赖就绪与事件唤醒 | alpha.57 已验证本机局部范围 | 已验拒绝回退/重复派发、恢复不重放 UNKNOWN、失败/取消收尾；轨迹仅覆盖本次协调执行，完整持久恢复及运行期等待环继续验收 |
| 3 | 有界证据自检与重复回显审计 | alpha.57 已验证本机局部范围 | 已验只读核查、无团队写入工具、节点及根预算限制、99 轮压缩兼容、未决停止与原始输出保留；原始来源独立支持度仍未证明 |
| 4 | 职责 Markdown 导入、预览与导出 | alpha.57 已验证本机局部范围 | 已验严格 YAML/类型/范围校验、版本冲突、无宿主绑定导出、预览不写、认证路由、实际 UI 动作及核心重启；三平台实际运行继续验收 |
| 5 | T25 等待释放及 T26 运行期资源等待环 | alpha.60–alpha.64 已验真实租约、Team/Workflow 等待、循环拒绝、MCP 持有/等待及真实 stdio 身份与停止门禁；alpha.67 已验单 DATA_DIR 请求预约 10/10；alpha.69 新增同机独立共享账本，三个同时运行核心、三个 DATA_DIR 的共享容量/UNKNOWN 原身份恢复与严格核对 8/8，原模型预约和节点资源各 10/10；完整核心 1,993 项（1,960 通过、33 跳过、零失败/错误）、生产 Web 651/651，详见[发布 QA](qa/alpha69-shared-model-capacity-release-win32.json)；完整 T25/T26 待完成 | 补自然反向资源链路和完整外部等待图。共享容量仅覆盖同一物理共享目录内的同机 API 核心，跨主机、其他用户目录和供应商额度不在本轮范围。当前生产执行路径未证实存在自然可触发的反向资源环，不能用合成线程替代 T26 证据。测试 adapter 延迟停止请求不证明操作系统拒绝终止；供应商执行/计费状态仍未知；新提交的三平台 CI 另验 |
| 6 | T32 职责模板修订、固定版本、试运行与回退 | alpha.58–alpha.67 已验职责历史、候选实际读写、verify 与单层 delegate，准确历史结论见各版 QA。alpha.71 已实现并验证 v4 根固定 MCP 选择、重新授权、原来源、全选覆盖与明确发布。最终生产 UI 729/729、HTTP/STDIO echo 及生产浏览器 19/19、Markdown HTTP 24/24、原协议集成 41/41、修正后核心兼容定向 7/7 通过，原失败分别保留 | 提交推送及准确三平台 CI 继续执行。补外部业务质量和完整 T32，完整本机核心尝试中断的事实保留 |
| 7 | T33 MCP 依赖降级与恢复 | alpha.66 已验证本机 Workflow 分支降级、未发送跨代/同代重试、业务错误持续阻塞及重新授权恢复；准确提交 `2e54e04` 的三平台 CI 已通过，真实外部服务与长期运行仍待验收 | 可选故障只影响依赖节点；必要门禁不跳过；存储或授权失败停止新增修改；恢复不重放未知副作用 |
| 8 | Codex / Claude Code / API 的混合阶段 | alpha.75–77 已验普通原生根、混合实现节点、命名交接、补证据复用、未知结果门禁及 SOURCE 快照。alpha.78 已验待发修复重启恢复及原生配置的部分来源，Windows 源码分析 44/44、官方 CLI 3/3、工作区写入 22/22，完整核心 2,139 通过、37 跳过，Linux 必需沙箱 25/25。[alpha.78 QA](qa/alpha78-pending-repair-win32.json) | 真实供应商、受管环境与最终有效 MCP 配置、路由和凭据隔离、实际 CLI 严格沙箱、长时间并发恢复与三平台验收 |
| 9 | 三种模式真实任务与整合门禁 | alpha.99 至 alpha.101 已在相同计价样例核对圆桌引用、读取回执及逐项取舍。整合支持接口边界预警、组合验证、复审与导出。[模型回执](qa/alpha101-roundtable-verdicts.json) [整合回执](qa/alpha100-openapi-limits.json) | 继续核对反例、同源证据、异议归属与指令遵循，扩展实际调用方和数据库迁移历史的兼容性分析 |
| 10 | M3 资源池、凭据及跨账号接管 | 待补齐 | 系统凭据服务、额度组、硬锁定、预算取消归属与真实接管核对 |
| 11 | M3 日常工作区、备份恢复和生命周期 | alpha.85 已在 Windows、Linux 核对代码块分批采纳、独立复审、中间版本导出与重启，保留原仓库暂存、未暂存及未跟踪内容。[回执](qa/alpha85-repository-integration.json) | 人工接手、完整备份引用、磁盘治理、休眠及网络恢复 |
| 12 | M3 长期负载与三端发行 | 已验任务详情恢复、终端索引定位和锁外核验。alpha.114 的 20 分钟试验复现终端队列溢出，alpha.115 已通过满队列原生回归和一次双项目 20 分钟混合负载。[页面回执](qa/alpha111-task-recovery.json) [原负载](qa/alpha114-terminal-mixed-load.json) [背压与续读](qa/alpha115-terminal-backpressure.json) | 继续核对归档确认耗时、慢回调下的控制响应、单项目准备延迟、共享 Worker 会话失效、长期负载、缓存淘汰后的重入、休眠与核心重启，以及 Windows/macOS/Linux 实际安装和任务交付 |
| 13 | M4 混合检索、效率与策略回退 | 关键词基线和 TypeScript 能力已有，完整评测待完成 | 原始来源链、语义可选降级、多语言、固定项目用例、配对质量/时间/成本及全部失败开销 |
| 14 | M4 跨仓库工作集与验收后重开 | 待实现 | T35 联合版本及部分失败；T36 当前基线修复、历史验收保留、被推翻经验复核 |

## 每个迭代的交付约束

1. 修改前核对当前实现和相应验收场景；先复用现有账本、授权、预算、恢复和进程边界。
2. 完成具有实际用户行为的纵向功能，同时检查失败、取消、过期版本及 UNKNOWN。定向测试证明相应行为，完整里程碑必须有对应完整证据。
3. 文档区分已实现、已验证、未覆盖和依赖外部条件的范围；原始失败与后续成功分别保留。
4. 同步根包、Web 包、两份 lock 和 Maven 版本，完成适用的 Java/HTTP/Web 验证，再提交推送 `main`；不新建分支。
5. 每次交付后按本清单继续推进。实际外部 CLI、付费供应商、系统授权或其他平台环境不可用时保留准确限制，同时推进可独立完成的工作。

## 完成判据

首个日常使用版本必须满足主计划 M0–M3 的全部退出条件以及适用的 T01–T34；M4 按原计划另行推进。T35、T36、完整效率对照评测与三端实际发行等要求仍保留，不能以 alpha.57 的局部实现代替。
