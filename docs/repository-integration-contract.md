# 仓库整合队列契约（alpha.94）

已验收任务进入原仓库的整合队列。用户选择文件或代码块后，Worker 在独立副本中组合最新目标与所选成果，运行原完成约定的必要命令，再交给独立审查会话。用户确认后，平台将同一版本写入目标工作树。[产品计划书 1.2 第 10.3 节](多Agent智能研发工作台计划书.md)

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
| `POST /api/repository-integration-queue/{id}/selection-preview` | 按当前选择重新计算配对文件语义、证据适用范围与选择摘要。 |
| `POST /api/repository-integration-queue/{id}/validate` | 按摘要发起独立组合验证，返回验证任务编号及状态。 |
| `GET /api/repository-integration-queue/{id}/validation?selectionDigest=…` | 读取当前组合的执行、剩余调用次数及复审状态。获批时重新核对版本和证据。 |
| `GET /api/repository-integration-queue/{id}/files?path=…` | 读取本批次前后内容、大小、SHA-256、内容类型及可选代码块。 |
| `POST /api/repository-integration-queue/{id}/adopt` | 按已验证的文件和代码块采纳成果。 |
| `POST /api/repository-integration-queue/{id}/skip` | 记录跳过剩余成果的原因。 |
| `GET /api/repository-integration-queue/{id}/reconciliation-preview` | 读取未知采纳尝试和当前目标完整快照。 |
| `POST /api/repository-integration-queue/{id}/reconcile` | 人工核对未知结果并关闭该项剩余成果，不执行文件写入。 |

选择预览要求 `expectedTargetVersion` 和 `paths`，验证还要求预览返回的 `selectionDigest`。采纳在相同选择和目标版本上另传 `validationTaskId` 和布尔值 `confirmReview: true`。只有采纳可省略 `paths`，此时必须已验证全部剩余文件。显式 `null`、空数组、错误类型、重复路径、非候选路径和额外字段均拒绝。用户可通过 `POST /api/tasks/{validationTaskId}/cancel` 取消验证。

跳过请求只接受非空且不超过 2000 字符的 `note`。未知写入不能直接跳过，必须使用人工核对接口。

人工核对请求必须准确包含 `bindingId`、正整数 `expectedBindingVersion`、`expectedAttemptId`、`expectedTargetSnapshot`、`filesChecked: true` 和非空 `note`（最多 2000 字符）。绑定必须仍属于原项目和执行节点，且其版本、执行授权及物理仓库身份都必须通过复核；尝试编号或完整当前快照变化时拒绝。成功仅将尝试记为 `RECONCILED`、把候选余项关闭为 `SKIPPED`；它不声称未知写入已成功，不补写文件，已发生的部分副作用保持原样。

## 按代码块分批采纳

预览返回 `codeBlockAdoption = TEXT_BLOCKS_V1` 时，可在「查看内容与选择代码块」中勾选连续改动。文件接口返回 `blockStatus = AVAILABLE` 时，每个块包含唯一 `id` 和从 1 开始的原文、新文起始行及行数。行数为零表示空区间。只有前后均为 UTF-8 文本、执行位相同、差异完整且有 2 至 128 个块时才可拆分。其余情况按整文件处理。

选择预览、验证和采纳都传同一份 `paths` 和可选的 `blocks`。每个局部文件对应一项 `{ "path": "app.txt", "ids": ["…"] }`，编号取自当前文件响应。选择整文件时只在 `paths` 中列出路径。一次最多选择 256 个局部块，每个文件至少留一个块未选。服务端按原始行顺序重组，组合结果上限为 64 KiB。

`selectedBlocks` 回显选择，`partialFiles` 记录本批次前后对象及完整结果摘要。写入后文件仍在 `remainingPaths` 中，下一批以刚写入的内容为基线，必须重新读取块编号、验证并复审。整文件完成后才进入 `adoptedPaths`。导出包在 `checkpoints/objects/` 中保留中间对象，便于按验证记录核对实际写入版本。

## 预览、队列和文件变更

预览返回候选当前状态、目标完整快照、仓库级 `conflicts`、`blockerCandidateId`、`canSelect`、`canAdopt`，以及逐文件 `adoptablePaths` 和 `fileConflicts`。如果全部路径不能共同通过运行时前态与对象预检，会按互不依赖的路径组继续预检。父文件和其子路径作为同组处理，以保留文件／目录转换约束。整批预检前后各读取一次完整目标快照。默认选择所有可用路径，存在有效的上次选择时优先恢复它。

自 `alpha.83` 起，预览与采纳记录同时包含以下字段与规则。

- 前序整合链与顺序推进：存在前序阻塞候选时，后序候选保持 `PENDING`，不会因前序已改变目标仓库而被提前标为 `STALE`。后序候选成为队首后，若目标仓库快照与原登记快照不同，系统核对同队列、同物理工作目录的唯一连续 `APPLIED` 前序链。前序链完整且仍有可采纳文件时，保留 `originalTargetSnapshot`，将当前候选 `targetSnapshot` 推进至最新目标快照，记录 `predecessorAttemptIds`，并标记 `revalidation = "REQUIRED"` 返回 `READY`。如果剩余文件全部与前序整合冲突，或检测到外部改动与非 `APPLIED` 断链，则候选转入 `STALE`。
- 版本门禁与任务反链：预览与采纳均校验任务处于 `COMPLETED`、任务与候选双向关联一致、`acceptedVersion == task.version == acceptanceRecord.version == resultCheckpoint.version`，并在采纳写前重新校验 `expectedTargetVersion` 与最新目标快照一致。采纳尝试与返回结果保存规范化选择摘要 `selectionDigest`、`acceptedVersion`、`predecessorAttemptIds` 与 `evidenceScope`。
- 证据范围与语义冲突预警：预览返回 `evidenceScope`（包含原验收版本、前序整合数量，以及原验证与独立审查不自动适用于新组合的声明）、`semanticWarnings` 与 `semanticCoverage`。当前语义核对覆盖同目录 `package.json` 与 `package-lock.json`（`lockfileVersion` 2 或 3 的 `packages[""]` 直接依赖声明）。当锁文件版本不受支持、JSON 无效或超出大小上限时，返回 `semanticCoverage.status = "INSUFFICIENT_COVERAGE"` 与具体原因，不静默放过。

仅所选文件使用候选结果，未选中的配对文件从目标工作树有界读取。清单上限 64 KiB，锁文件上限 2 MiB。重复 JSON 键、尾随内容、非对象根节点、错误依赖段、非字符串版本和非整数锁文件版本都会产生覆盖不足提示。两边都缺失时不做配对。单独删除锁文件、留下孤立锁文件时提示配对缺失。直接依赖的空版本区别于缺少声明。

检查点归档文件预览根据原始 blob 和 SHA-256 提供 `UTF8_TEXT`、`BINARY`、`TOO_LARGE` 或 `ABSENT`。文本仅在严格 UTF-8 解码且不超过 64 KiB 时返回完整正文；其他格式只显示类型、字节数和摘要。读取预览不会触碰目标文件。

目标 HEAD、分支、索引、文件内容、物理目录身份或冻结授权改变时，原候选转入 `STALE` 并要求用户重新处理任务。首版不自动 rebase，不静默修改检查点，不把其他任务成果自动组合成新验证证据。

## 所选组合的语义预警

自 `alpha.86` 起，预览以本次选中代码块组合出的文件或选中的整文件为准。预警标出受影响的资源、类型与原因。配置预警只记录键路径和文件摘要。局部写入后，下次预览从当前版本重新计算。

| 文件 | 核对范围 |
| --- | --- |
| `openapi.json` | OpenAPI 3.0、3.1 的操作移除、新增必填输入、请求与响应模型变化、状态码和媒体类型移除。按位置和名称合并路径与操作参数，HTTP 头名称忽略大小写。 |
| `*.schema.json` 及 OpenAPI 的 `components.schemas` | 核对字符串枚举声明移除、原值缩减或替换，递归检查 `properties`、`items`、`definitions` 和 `$defs`。 |
| `config.json`、`appsettings.json`、`application.json` | 核对对象键移除和类型变化。使用 JSON Pointer 转义键名。数组按整体类型比较。 |
| 各模块 `db/migration/V数字版本__说明.sql` | 核对已有迁移改写、移除、同目录版本重复及表结构变化。点号和下划线均可分段，忽略前导零和末尾零段。新脚本按本批删除、修改和新增后的清单比较。 |
| 同目录 npm 清单与锁文件 | 依照上文规则，未选中的配对文件取自目标工作树。 |

自 `alpha.93` 起，接口预警分别按请求和响应判断兼容方向。请求从 `number` 收紧为 `integer` 时，原来的小数会被拒绝。响应从 `integer` 扩为 `number` 时，旧客户端可能无法接收小数。参数、请求体和响应按使用位置核对类型、空值、格式、字符串枚举、必填字段、对象属性和数组元素。请求侧忽略只读属性，响应侧忽略只写属性。模型声明中的枚举缩减另有独立预警。

资源名包含方法、路径及采用 JSON Pointer 转义的字段位置。例如 `operation:get /orders · response/200/content/application~1json/items/properties/id` 指向订单列表中每项的 `id`。记录保留资源名、原因和两侧文件摘要，枚举值只在比较时使用。

参数、请求体、响应和模型可引用同一文件中对应的 `components` 分组，单条引用链最多 16 跳。遇到外部引用、组合或条件模型及超限等情况，预览在 `semanticCoverage.issues` 列出缺口。单个方向的模型无法展开时，另一方向仍可给出已知预警。正则、额外属性和业务约束需要另行检查。

接口与配置类 JSON 单文件上限 2 MiB，每批最多 64 份，每份最多 4,096 个资源。接口使用位置展开另限 4,096 个字段节点、32 层嵌套和 8,192 项参数计数。预警列表最多展示 256 项，超出时标记覆盖不足。

适用的预警和覆盖信息进入 `selectionDigest`。重新预览时，即使目标版本相同，覆盖范围或预警变化也会使旧审批失效。无适用检查且无预警的组合沿用原摘要规则。前序候选完成后，只有在预检前后目标快照一致时才推进后续候选或确认全部文件冲突。读取快照失败返回 HTTP 409，可重新预览。

### 接口边界预警

`alpha.100` 从调用方的角度核对同一操作下的参数、请求体和响应。选择部分代码块时，工作台以选中块合成的文件作为新版本。只选请求上限所在的块时，预警和审批摘要只反映这次选择。用整文件的摘要发起局部验证会收到 HTTP 409。

| 队列提示 | 需要核对的变化 | 示例 |
| --- | --- | --- |
| 请求边界收紧 `OPENAPI_REQUEST_LIMIT_TIGHTENED` | 新接口可能拒绝原来允许的输入 | `limit` 上限从 100 调至 50，仍提交 80 的旧客户端会失败。 |
| 响应边界放宽 `OPENAPI_RESPONSE_LIMIT_RELAXED` | 新响应可能超出旧客户端接受的范围 | 列表长度上限从 8 调至 9，同时允许重复项，旧客户端要核对容量和去重逻辑。 |

核对项包括数值上下限及 `multipleOf`、字符串长度、数组长度与唯一性、对象属性数。工作台按使用方向比较可发送的类型，类型范围不兼容时先提示类型变化。数值使用精确十进制。OpenAPI 3.0 的排他标记与相应上下限一起使用，3.1 的排他边界为数值，同时存在的边界取较严者。整数和指定倍数的模型按实际可达值比较。例如整数条件 `> 0` 与 `>= 1` 等价，步长 `0.3` 的每个合法输入也满足步长 `0.1`。字符串枚举按 Unicode 码点计长，数组最多有一项时切换唯一性不会引入重复项。对象的必填字段会提高其实际属性数量下限。

预警保留限制类别、字段位置和两侧文件摘要。具体数值可在已授权的文件预览中核对。数值精度和小数位数绝对值各限 512。格式错误、负数长度、非正倍数及无可用取值的数值区间均报告覆盖不足。工作台只比较声明的约束，实际接受的数据还取决于服务器实现和客户端校验。采纳仍需通过所选组合的命令验证与独立复审。

方向与精确倍数比较参考 oasdiff，兼容分类参考 OpenAPITools。计数和边界测试参考 JSON Schema Test Suite。[oasdiff](https://github.com/oasdiff/oasdiff/blob/b5074e7c2022a8d5c00060393b69ac9c0a5081c1/checker/internal/bound/integer_multiple.go) [OpenAPITools](https://github.com/OpenAPITools/openapi-diff/blob/3111b297b8a64b16112c1d3c9e027f4e6a0e9103/core/src/main/java/org/openapitools/openapidiff/core/model/schema/ChangedMultipleOf.java) [JSON Schema](https://github.com/json-schema-org/JSON-Schema-Test-Suite/blob/5010d028b8ad1ae1cce4ee85e495730cd38f374a/validation/tests/maxLength.json)

### SQL 迁移的结构预警

自 `alpha.94` 起，队列用 JSqlParser 5.4 解析原脚本和选择后的 UTF-8 文本。整文件取检查点中的原件，局部选择取按块合成的字节。解析前核对两侧 SHA-256。脚本仅供静态分析。结构预警记录路径、表列或约束名、风险类别、原因及文件摘要，表达式和默认值只在内存中处理。原始文件仍可在检查点和已授权的文件预览中查看。

| 所选变化 | 预警 |
| --- | --- |
| 删表、清表、改表名 | `SQL_TABLE_DROPPED`、`SQL_TABLE_TRUNCATED`、`SQL_TABLE_RENAMED` |
| 删列、改列名、修改声明类型、要求非空 | `SQL_COLUMN_DROPPED`、`SQL_COLUMN_RENAMED`、`SQL_COLUMN_TYPE_CHANGED`、`SQL_COLUMN_REQUIRED` |
| 新增或改写主键、唯一约束、外键、检查约束或唯一索引 | `SQL_CONSTRAINT_ADDED` |
| 删除约束、放宽非空要求 | `SQL_CONSTRAINT_DROPPED` |

新增表的初始列与约束作为声明记录。改写原有迁移时，按同名建表声明或新增列声明比较前后定义。显式删除和重命名会抑制对应的重复删除推断。相同操作按出现次数逐次抵消，同一资源的约束替换只计一次。移除整个脚本会提示核对迁移历史。仅选择外键所在代码块时，预警绑定组合后的摘要，未选中的删表操作留待后续选择重新核对。

迁移清单最多 4,096 个文件。每批最多核对 64 份所选脚本的结构，单侧最多 64 KiB、512 条语句，单次解析限 1.5 秒。开始下一份前检查 8 秒批次时限。达到批次限制后继续核对版本号和脚本改写。脚本不可读、摘要不符、编码不合法、超限、未知语句或无法展开的表定义均记入 `semanticCoverage.issues`。部分解析成功时仍展示已识别的操作，所选脚本解析不完整时停止推断缺失声明已被删除。

核对范围限单文件内的声明与可识别的结构操作。数据读写语句、存储过程、动态 SQL、跨脚本最终状态、数据库方言及线上存量数据需要用实际项目的验证命令和独立复审核验。

## 组合验证、独立复审与写入

`combinationValidation = REQUIRED` 时，`READY` 与 `canSelect` 表示可以选择文件。仅当 `validation.status = APPROVED` 时才可勾选写入确认。新候选的 `schemaVersion` 为 2。旧记录也须核对原验收的完成约定编号、版本与必要命令，缺失时预览返回 `BLOCKED` 和 `VALIDATION_CONTRACT_UNAVAILABLE`。用户可以检查原文件并跳过余项。

1. 核心按固定键顺序序列化候选、原验收、执行来源、基线和结果检查点、前序尝试、完整目标快照及按路径排序的所选归档对象，计算 `selectionDigest`。路径包含换行或分隔符时仍能精确区分。
2. 候选反链、验证任务、根执行和派发动作在同一事务保存。同一选择处于执行中或已有有效批准时复用原任务。另一选择占用中或存在未知效果时禁止发起新验证和跳过候选。取消及失败的记录保留，新的验证有独立编号。
3. Worker 从当前 HEAD 创建独立 `CLONE`，带入目标已有改动。校验副本基线后仅应用所选文件。准备、必要检查、复审和结算分别复核队首、原授权、目标版本与副本内容。保留原命令次序和重复项，任一失败即停止进入复审。同版本历史失败或未知记录阻止偶然成功直接获批。
4. 复审使用独立只读工作目录和新的会话，沿用原任务固定路由、职责和必读文件。每次模型调用同时计入本次验证和原任务的总额，预算不足时停止。状态接口提供 `remainingCalls`、`commandCount`、`routeName`、执行阶段及错误。执行结果未知时必须在原验证任务核对进程和外部效果，核对后从候选发起新验证。
5. 写入前后复核同一内容版本、准备操作原件、Worker 租约、执行与派发终态、必要检查、独立复审和副本指纹。回执中 `combinationEvidence` 包含验证任务、执行、准备操作、选择摘要、版本、必要检查证据、复审证据和复审 Agent 运行编号。结果版本与批准版本一致才将 `revalidation` 记为 `PASSED`。再次采纳剩余文件时以写后快照形成新选择。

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

任务导出包包含 `repository-integrations.json`，记录 `candidates`、`validations` 和 `attempts`，并沿候选的基线和结果检查点引用保存原 manifest、文件 blob、索引与暂存对象。验证历史保留每次选择、执行编号、证据和问题，包括失败组合。ZIP 生成结束时再次读取整合历史，期间任一候选、验证或尝试变化都会拒绝导出。

## 当前实现边界

`integrationQueueProtocolVersion: 1` 声明队列入口，预览的 `combinationValidation` 声明组合门禁。当前支持单仓库整项、文件及文本代码块选择。跨仓库联合版本、完整接口类型兼容性、数据库实际迁移历史与业务约束仍需单独核验。组合复审只判断当前固定版本，阻断问题保留在验证任务中。用户可以调整选择，或用新的开发任务修复问题。
