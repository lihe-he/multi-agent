# 仓库整合队列契约（alpha.83）

本文件描述当前首版行为，不改变[产品计划书 1.2](多Agent智能研发工作台计划书.md)第 10.3 节的完整验收标准。当前能力支持已验收任务成果的原项目预览、顺序控制和按文件显式采纳；它不完成组合版本的自动验证、独立复审或所有语义冲突判断。

## 注册和来源

候选在用户验收任务时，与验收记录及队列计数器在一个 SQLite 事务中提交。注册失败时这些记录共同回滚。原项目不会在验收操作中自动写入。

候选使用该任务最早的 `WORKSPACE_READY` 检查点作为原始文件基线，并使用最新 `EXECUTION_END` 检查点作为结果。注册前检查任务、检查点清单、工作目录、版本、Git HEAD、元数据、执行编号和派发编号的一致性。缺少或不匹配的事实会留下持久 `BLOCKED` 候选，不猜测可采纳差异。没有文件变化的候选以 `NO_CHANGES` 结束，不占后续队首。

如果目标仓库在登记前已发生变化，系统仍保留基线与结果检查点及文件清单供预览。当变化可由同队列、同物理工作目录的连续已应用（`APPLIED`）前序整合链唯一解释时，候选直接登记为 `PENDING` 并绑定前序尝试编号；存在外部修改或断链时登记为 `BLOCKED`（`TARGET_CHANGED_BEFORE_REGISTRATION`）。

队列按执行节点和 Git 公共目录的物理身份标识；同一物理仓库经不同项目或绑定访问时共享序号和队首。已有非终态记录占用同一规范路径时，即使检测到路径下已经换成其他物理仓库，也保留旧记录的阻塞作用，避免未知写入因移动或替换仓库而被绕过。父目录可以使用系统别名，但仓库入口本身必须为普通目录；仓库内部目标路径仍逐层拒绝链接或重解析点。

## HTTP 接口

以下路由只供本机桌面令牌调用，并禁用缓存。项目工具令牌、远端请求和 URL 查询令牌不授权读取或修改队列。

| 方法和路径 | 用途 |
| --- | --- |
| `GET /api/repository-integration-queue?bindingId=…&after=0&limit=50` | 按绑定读取同一物理仓库的候选页，返回队列键、候选、总数和位置游标。 |
| `GET /api/repository-integration-queue/{id}/preview` | 重新检查授权、仓库完整快照、队首资格和文件可应用性。 |
| `GET /api/repository-integration-queue/{id}/files?path=…` | 读取检查点原归档中的单文件前后内容、大小、SHA-256 和内容类型。 |
| `POST /api/repository-integration-queue/{id}/adopt` | 按明确列出的文件采纳成果。 |
| `POST /api/repository-integration-queue/{id}/skip` | 记录跳过剩余成果的原因。 |
| `GET /api/repository-integration-queue/{id}/reconciliation-preview` | 读取未知采纳尝试和当前目标完整快照。 |
| `POST /api/repository-integration-queue/{id}/reconcile` | 人工核对未知结果并关闭该项剩余成果，不执行文件写入。 |

采纳请求需要 `expectedTargetVersion` 及布尔值 `confirmReview: true`。`paths` 可以省略（表示全部仍待采纳文件），也可以传入非空且无重复的文件路径数组。显式 `null`、空数组、错误类型、重复或非候选路径均拒绝。其他字段拒绝。

跳过请求只接受非空且不超过 2000 字符的 `note`。未知写入不能直接跳过，必须使用人工核对接口。

人工核对请求必须准确包含 `bindingId`、正整数 `expectedBindingVersion`、`expectedAttemptId`、`expectedTargetSnapshot`、`filesChecked: true` 和非空 `note`（最多 2000 字符）。绑定必须仍属于原项目和执行节点，且其版本、执行授权及物理仓库身份都必须通过复核；尝试编号或完整当前快照变化时拒绝。成功仅将尝试记为 `RECONCILED`、把候选余项关闭为 `SKIPPED`；它不声称未知写入已成功，不补写文件，已发生的部分副作用保持原样。

## 预览、队列和文件变更

预览返回候选当前状态、目标完整快照、仓库级 `conflicts`、`blockerCandidateId`、`canAdopt`，以及逐文件 `adoptablePaths` 和 `fileConflicts`。如果全部路径不能共同通过运行时前态与对象预检，会按互不依赖的路径组继续预检。父文件和其子路径作为同组处理，以保留文件／目录转换约束。UI 默认只选择可采纳路径，并把有冲突的路径禁用；其他独立文件可以部分采纳。

自 `alpha.83` 起，预览与采纳记录同时包含以下字段与规则。

- 前序整合链与顺序推进：存在前序阻塞候选时，后序候选保持 `PENDING`，不会因前序已改变目标仓库而被提前标为 `STALE`。后序候选成为队首后，若目标仓库快照与原登记快照不同，系统核对同队列、同物理工作目录的唯一连续 `APPLIED` 前序链。前序链完整且仍有可采纳文件时，保留 `originalTargetSnapshot`，将当前候选 `targetSnapshot` 推进至最新目标快照，记录 `predecessorAttemptIds`，并标记 `revalidation = "REQUIRED"` 返回 `READY`。如果剩余文件全部与前序整合冲突，或检测到外部改动与非 `APPLIED` 断链，则候选转入 `STALE`。
- 版本门禁与任务反链：预览与采纳均校验任务处于 `COMPLETED`、任务与候选双向关联一致、`acceptedVersion == task.version == acceptanceRecord.version == resultCheckpoint.version`，并在采纳写前重新校验 `expectedTargetVersion` 与最新目标快照一致。采纳尝试与返回结果保存规范化选择摘要 `selectionDigest`、`acceptedVersion`、`predecessorAttemptIds` 与 `evidenceScope`。
- 证据范围与语义冲突预警：预览返回 `evidenceScope`（包含原验收版本、前序整合数量，以及原验证与独立审查不自动适用于新组合的声明）、`semanticWarnings` 与 `semanticCoverage`。当前语义核对覆盖同目录 `package.json` 与 `package-lock.json`（`lockfileVersion` 2 或 3 的 `packages[""]` 直接依赖声明）。当锁文件版本不受支持、JSON 无效或超出大小上限时，返回 `semanticCoverage.status = "INSUFFICIENT_COVERAGE"` 与具体原因，不静默放过。

检查点归档文件预览根据原始 blob 和 SHA-256 提供 `UTF8_TEXT`、`BINARY`、`TOO_LARGE` 或 `ABSENT`。文本仅在严格 UTF-8 解码且不超过 64 KiB 时返回完整正文；其他格式只显示类型、字节数和摘要。读取预览不会触碰目标文件。

目标 HEAD、分支、索引、文件内容、物理目录身份或冻结授权改变时，原候选转入 `STALE` 并要求用户重新处理任务。首版不自动 rebase，不静默修改检查点，不把其他任务成果自动组合成新验证证据。

显式采纳锁定原仓库队列并对完整目标快照及所有所选文件执行写前检查。进度意图先持久化，再执行单文件写入；保持原 Git index、HEAD、分支、配置、未选择文件和用户未跟踪文件。文件／目录转换只有在所需删除路径完整选中、没有未选择内容时才允许。平台无法忠实保留的执行位变化会拒绝。

部分采纳更新已采纳列表、剩余文件列表和目标快照；该候选继续占用队首，直到余项采纳、跳过或符合条件的未知核对关闭。每次写入期间核验冻结授权；最终成功提交前，在存储锁内再次核验授权并比较运行时完整结果快照。该窗口发现变化时保留 `ADOPTION_UNKNOWN`，不把它记录为已成功。

## 状态、失败和重启

- `PENDING`、`READY`、`PARTIALLY_ADOPTED`：候选尚有文件；实际可采纳性由最新预览决定。
- `BLOCKED`：登记时缺少基线、执行结果、授权或完整来源事实。
- `STALE`：冻结的目标或授权已变化。
- `ADOPTING`：采纳意图已保存，正在逐文件执行。
- `ADOPTION_UNKNOWN`：核心、写入或结果保存中断；阻塞之后候选且禁止自动重放。
- `ADOPTED`、`SKIPPED`、`NO_CHANGES`：队列终态。

启动恢复会把未完成的 `ADOPTING` 转为 `ADOPTION_UNKNOWN`，保留原尝试的已尝试／已写入路径。只能由用户检查原目录、文件与尝试事实后核对并关闭余项；人工核对不回滚或重新播放未知写入。

任务导出包包含 `repository-integrations.json`，并沿候选的基线和结果检查点引用保存原 manifest、文件 blob、索引与暂存对象。ZIP 生成结束时再次读取整合历史；期间任何候选或尝试变化都会拒绝导出，避免与新任务事件形成混合时间点。

## 当前实现边界

`integrationQueueProtocolVersion: 1` 表示客户端可使用当前队列接口。队列能够检查文件前态及直接冲突，但不实现语义冲突的完整分析、代码块级采纳、跨仓库联合版本，也不替代整合后在新组合上运行必要验证并绑定独立审查。UI 明确要求重新验证和独立审查；原任务的验收、测试和审查只适用于原任务工作区版本。因此，本契约只对应计划书第 10.3 节及 T17 的一个可验证增量，不代表 T17、M3 或首发 M0–M3 已完整通过。
