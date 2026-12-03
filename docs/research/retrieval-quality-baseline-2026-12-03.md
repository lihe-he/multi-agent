# 固定项目检索质量基线：来源与实现取舍

核验日期：2026-12-03。本研究面向 alpha.52 任务检索诊断之后的有限迭代，支撑项目专属用例、独立金标准与可重复质量报告。本文是设计依据，不表示评测工具、质量改善或完整 M1/T31 已验收。研究期间只读取上游源码，没有执行下载代码或增加运行时依赖。

## 计划范围

计划书第 5.5 节要求业务表述与代码命名不同、关键架构决策及过期资料的项目专属用例，分别评估关键资料召回、来源正确性、过期内容命中和耗时。第 6.2 节要求查询、覆盖、候选、选入及原来源可追溯；人工反馈是可审核的改进数据，不能直接改写事实或提高证据等级。第 12.4 节要求固定代码、环境、需求、验收、知识及缓存条件，并区分检索失败与后续推理失败。

第 12.4 节的“十二个任务、四种配置、每种三次，至少一百四十四次运行”是运行量计算示例，第 18.3 节另规定代表任务与四组效率比较。检索 fixture 的数量、JUnit 断言数、HTTP 请求数、人工意见数或 SOURCE 工具调用数，都不能替代这些任务运行；额外冷热组合和复现需要重新计算总量。付费运行必须事先展示任务、配置、重复次数、总量及预算范围，并按已配置授权执行。此基线不启动未经配置的模型或嵌入付费实验。

M1 要求关键词与符号基础诊断；M3 完善覆盖与运行状态诊断；M4 完整交付混合检索校准、对照评测与效率改进。小型本机基线提供基础观测，不能据此宣布完整里程碑退出。当前计划第 6.2 节和第 12.1 节的 99 轮计数明确属于单个本地 API AgentRun，不推断用户与工作台的对话轮数；跨请求聊天不应被这个评测切片附带增加为功能要求。

## 已在线核验的固定来源

先以 `git ls-remote` 解析标签，再从固定 commit 的 raw URL 读取原始字节并计算 SHA-256。下表的大小和摘要来自本次实际 HTTP 读取；研究没有运行上游测试，也没有将上游框架作为本项目依赖。

三份原始字节另在 `.runtime/retrieval-quality-upstream-20261203/` 留存为 `llamaindex-retrieval-base.py`、`llamaindex-retrieval-metrics.py` 和 `beir-retrieval-evaluation.py`。同目录 `fetch-receipt.json` 记录固定 URL、commit、HTTP 状态、下载时刻、原大小及摘要；其 SHA-256 为 `60759f002883696d2f7122ada204055cfa94dde9b978ce99eb16a363c6803f4e`。留存字节与下表逐项相同，未执行这些文件。

| 来源 | 固定版本及提交 | 原始字节与 SHA-256 |
| --- | --- | --- |
| [LlamaIndex RetrieverEvaluator](https://github.com/run-llama/llama_index/blob/49416d288626930a16fdf8776e9ca617ddb51404/llama-index-core/llama_index/core/evaluation/retrieval/base.py) | `v0.12.0`；标签对象 `91f76c3d2b9fdac1c32f14ca14f18dc90ed695c8`，解引用 commit `49416d288626930a16fdf8776e9ca617ddb51404` | 6,422 字节；`59c63b6f7c1441f10644791f54f570c88161dcc5c70cf181c8cce2b6b4892bf0` |
| [LlamaIndex retrieval metrics](https://github.com/run-llama/llama_index/blob/49416d288626930a16fdf8776e9ca617ddb51404/llama-index-core/llama_index/core/evaluation/retrieval/metrics.py) | 同一固定 commit | 17,216 字节；`73323e37ed27a3eb82b5c253f68fd073f02f8f04efd1962cffce1d7a09ff73f4` |
| [BEIR EvaluateRetrieval](https://github.com/beir-cellar/beir/blob/c3334fd5b336dba03c5e3e605a82fcfb1bdf667d/beir/retrieval/evaluation.py) | `v1.0.1`；commit `c3334fd5b336dba03c5e3e605a82fcfb1bdf667d` | 4,974 字节；`d07270470ce67262234aff7f2f1e81d0e7893bd9234389b1280550f454dad455` |

固定 raw URL：

- [LlamaIndex base.py 原始字节](https://raw.githubusercontent.com/run-llama/llama_index/49416d288626930a16fdf8776e9ca617ddb51404/llama-index-core/llama_index/core/evaluation/retrieval/base.py)
- [LlamaIndex metrics.py 原始字节](https://raw.githubusercontent.com/run-llama/llama_index/49416d288626930a16fdf8776e9ca617ddb51404/llama-index-core/llama_index/core/evaluation/retrieval/metrics.py)
- [BEIR evaluation.py 原始字节](https://raw.githubusercontent.com/beir-cellar/beir/c3334fd5b336dba03c5e3e605a82fcfb1bdf667d/beir/retrieval/evaluation.py)

复核标签命令：

```powershell
git ls-remote https://github.com/run-llama/llama_index.git 'refs/tags/v0.12.0' 'refs/tags/v0.12.0^{}'
git ls-remote https://github.com/beir-cellar/beir.git 'refs/tags/v1.0.1' 'refs/tags/v1.0.1^{}'
```

### 采用的思路和不采用的假设

LlamaIndex [`RetrievalEvalResult`](https://github.com/run-llama/llama_index/blob/49416d288626930a16fdf8776e9ca617ddb51404/llama-index-core/llama_index/core/evaluation/retrieval/base.py#L39)与 [`aevaluate`](https://github.com/run-llama/llama_index/blob/49416d288626930a16fdf8776e9ca617ddb51404/llama-index-core/llama_index/core/evaluation/retrieval/base.py#L133)把查询、期望 ID、实际 ID 与指标分开。可采用独立金标准和逐例报告结构；不采用模型自动生成期望答案作为已确认金标准。其 [Precision/Recall](https://github.com/run-llama/llama_index/blob/49416d288626930a16fdf8776e9ca617ddb51404/llama-index-core/llama_index/core/evaluation/retrieval/metrics.py#L147)先转换为集合，适合提醒本项目按声明来源单位去重。部分上游指标对空列表抛错，本项目必须自行区分合法零结果、空金标准及执行失败，不能直接照搬。

BEIR [`evaluate`](https://github.com/beir-cellar/beir/blob/c3334fd5b336dba03c5e3e605a82fcfb1bdf667d/beir/retrieval/evaluation.py#L44)将独立 qrels 与结果交给评测器，分别统计不同 cutoff 的指标，再按查询聚合。可采用判定与结果分离、逐例与聚合并存的结构；本项目必须保留所有预定用例的执行状态与分母，不能因某例失败未进入评分器而从报告消失。当前关键词结果按固定来源与位置排序，不能把这一次序描述为已经校准的语义相关性排名。

上游实现不证明本项目的宿主授权、当前读取、快照、凭据脱敏、来源版本、SOURCE actor、模型请求绑定或预算事务正确性；这些仍由本项目服务与独立回归验证。来源正确率也不能由“结果 ID 在期望集合中”一个条件代替。

## 当前代码可复用的边界

以下定位按研究时 alpha.52 源码，后续增删可能改变行号。

| 接点 | 当前能力与 harness 用法 |
| --- | --- |
| [`PublicQueryService`](../../core/src/main/java/dev/agentworkbench/PublicQueryService.java) 的 `create`、`createTask`、`get`、`candidates`、`candidatesTask` | 服务构造器接 `ExecutionStore` 与 `WorkspaceRuntime`；使用 `QuerySubject.localOwner()` 后由宿主重解算项目或任务主体。执行端不能从 fixture 金标准直接创建已解析主体、伪造 authority 或向账本插入候选代替检索。 |
| [`QueryCondition`](../../core/src/main/java/dev/agentworkbench/publicsearch/QueryCondition.java) | 当前只接受 `KEYWORD_V1`，显式声明非空 `sourceKinds` 与 1—500 的 `limit`。公开项目来源为文件、有效记忆和当前项目会话；任务查询限定任务工作区。用例记录条件原文及摘要。 |
| [`PublicQueryServiceTest`](../../core/src/test/java/dev/agentworkbench/PublicQueryServiceTest.java) | 已有临时项目、独立数据根、节点/绑定/项目事实与真实服务的构造示例；也有捕获观察钩子。可以复用夹具准备方式，不把已有正确性测试数量汇总成检索质量。 |
| [`QueryCoordinator`](../../core/src/main/java/dev/agentworkbench/publicsearch/QueryCoordinator.java) 的 `candidateId` | 文件候选 ID 含快照、查询、路径、位置与文件摘要，查询或快照变化会改变 ID。金标准应保存独立来源身份和版本，不能把一次运行生成的候选 ID 直接回填为期望。 |
| [`ProjectDatabaseSources`](../../core/src/main/java/dev/agentworkbench/ProjectDatabaseSources.java) 的捕获及读取投影 | 记忆用 `memoryId/memoryVersion`，会话用 `sessionId/messageId/sequence` 及内容版本；读取时重验，失效候选为 `STALE` 并隐藏摘录。评测应保留投影事实，不绕过服务补读已隐藏正文。 |
| [`RetrievalPublication`](../../core/src/main/java/dev/agentworkbench/RetrievalPublication.java) | 三类来源轮流分配同一个结果上限，覆盖区分扫描、来源集合与结果截断。逐例报告应保存各来源覆盖，分页读取全部已发布候选后再评分，不把第一页等同于完整结果。 |
| [`RetrievalDiagnosticsService`](../../core/src/main/java/dev/agentworkbench/RetrievalDiagnosticsService.java) 的 `diagnostics` 与 `export` | 可读取已有任务观察及实际请求绑定；读取和导出仍经过当前授权。元数据观察不表示模型理解或采用，也不提供对隐藏来源的评测旁路。 |
| [`SourceAuthorityResolver`](../../core/src/main/java/dev/agentworkbench/SourceAuthorityResolver.java)、[`SourceSnapshotCapture`](../../core/src/main/java/dev/agentworkbench/SourceSnapshotCapture.java) | SOURCE 仍只接受真实运行中的 API 根阶段；捕获明确要求 `ROOT_STAGE/TASK_WORKSPACE`。基线不能把 `PROJECT_USER/TASK_USER` 升级成 ROOT，也不能使用已停止操作的 claim。公共符号查询是独立后续迭代。 |
| [`SourceEngineRoundtrip`](../../core/src/test/java/dev/agentworkbench/SourceEngineRoundtrip.java)、[`language-analysis-smoke.mjs`](../../tools/language-analysis-smoke.mjs) | 有真实 Worker、固定 TypeScript 资产、localhost 确定性协议提供端、原查询/请求/预算及进程收尾证据。若扩展 SOURCE 评测，沿用这种显式运行路径；本机协议夹具不等于真实模型或交付质量评测。固定资产缺失应独立报告，不伪造成功结果。 |

## 可落地的有限 harness

建议首个切片只评估已公开的关键词服务及其三个项目来源，SOURCE 先保留为已有独立监管证据；如本轮没有实现 SOURCE 评分适配，报告明确写为未评测，不把已有符号 fixture 并入关键词召回率。公开符号、语义、混合排序和持久索引校准留给各自实现与验收。

1. **独立版本化输入。** 用固定 corpus、用例及 gold 三份输入，分别记录 schema、版本和 SHA-256。corpus 只描述允许建立的项目文件、记忆与会话，gold 由人工事先声明期望来源、版本、排除的旧来源和评分单位。执行端只收到查询条件，不把 gold 文本、目标路径或判定标签注入检索或模型。
2. **按例冻结现场。** 每例使用独立临时数据根或显式记录的同一快照，准备真实节点、仓库绑定与项目事实，再通过服务创建查询。数据库夹具构造允许建立来源实体，不能直接构造检索结果。来源更新、停用和旧查询读取分为明确时序，分别记录捕获时和读取时事实。
3. **采集真实结果。** 保存原 queryId、条件、状态、能力、授权摘要、来源快照/manifest、覆盖、原时间与所有候选页。游标必须单调推进，重复页、跨查询候选或缺页使运行失败，不能静默丢弃。为每个候选独立解析来源键、版本与范围；未知或越界定位保持错误证据。
4. **确定性评分。** 评分器只接冻结 gold 与已保存实际结果，不调用查询或模型。来源单位可选“文档/实体”或“确切范围”，必须在用例中固定。同一来源多行、多页、重复候选不能重复增加召回分子；重复数另行报告。先限制到声明的 cutoff 再按固定规则去重，保留原始数量和排名，避免重复结果挤占上限后被隐藏。
5. **证据报告。** 分开保存数据/用例/gold/评分器/执行器版本、运行环境、命令、开始结束、退出状态与摘要；逐例显示所有原失败、未执行及重试。报告写入独立运行目录，不能覆盖上次结果；质量分数与 harness 正确性断言分别统计。若提供 Node 入口，参考现有脚手架记录真实进程 `exit/close` 与唯一报告，不将已有旧报告当成本次执行。

本轮最终选择 Node 黑盒 HTTP 驱动：启动当前版本的实际最终 JAR，经项目导入、记忆、会话及查询接口建立和读取固定现场，评分器只处理保留的响应与独立期望集合。没有为评测修改生产 Java、增加公共路由、SQLite 表或上游 Python 依赖。前述服务定位用于独立核验协议语义，不表示 harness 直接调用 Java 私有接口。数据构造、评分和驱动分别验证，避免预期结果与被测匹配算法使用同一实现；实现范围、运行方式及报告口径见[质量基线契约](../retrieval-quality-baseline.md)。

### 指标与特殊情况

| 项目 | 必须声明的口径 |
| --- | --- |
| 关键来源召回 | 同一固定版本内，去重的预期来源中实际找到的比例。合法正例零返回为 0，不能删去该例。未完成执行与合法零返回分别列示；可评结果均值必须同时显示预定总数、实际计分数和排除原因。 |
| 相关性 precision | 只有 gold 已声明完整相关/不相关判定的来源集合时才计算；未判定来源单列。来源身份自洽与相关性是不同指标。 |
| 来源正确性 | 核对候选的项目、来源种类、实体或路径、版本/内容摘要及位置能否在冻结 corpus 内对应；发现错属、错误版本、越界或不一致摘要单列错误。不能仅由命中 gold 推导通过。 |
| 过期内容命中 | gold 显式标记的旧来源或失效版本被实际返回、可见与被选入分别统计。文件的 `CAPTURED_OBSERVATION` 与数据库的 `CURRENT/STALE` 保持原服务语义；不能把历史文件观察直接改称实时有效或篡改原账本。 |
| 空金标准 | 正例缺少期望来源是数据校验错误，不计 100% 召回。明确事先声明的负例独立报告误报数/负例符合情况，召回为不适用；不能事后因没找到而把正例改成负例。 |
| 缺配置/不支持 | 保留能力状态及原因，计入预定用例状态分布。不能当作找到零条的正常完整查询，也不能因缺配置而声称该能力质量通过。 |
| 失败/拒绝/未执行 | 存储异常、授权拒绝、协议错误、捕获失败、超时与未执行分开；需要拒绝的边界用例可以满足行为约定，但不因此获得相关性分数。 |
| 部分覆盖/截断 | 原 `PARTIAL`、来源遗漏、扫描未完成与结果上限分别保留。零结果不证明资料不存在。报告完整集期望与当前覆盖内期望时，必须预先固定两者定义，不能事后缩分母。 |
| 耗时与缓存 | 保留服务与端到端耗时各自边界、重复次数和分布。未实现或未控制的缓存标为未知；不能把进程预热、同 requestId 幂等重放或一例更快当作检索缓存收益。 |

## 能证明与不能证明的结论

首个报告只能说明固定项目、明确来源与当前检索能力，在事先声明用例中的结果和失败。指标回归可帮助确定后续修复是否改进这些用例；开发调参用例与独立验收用例仍应区分并分别版本化，不能以反复迎合相同小型 fixture 宣称普遍优化。

本机关键词、SOURCE 或请求绑定 fixture 不证明模型推理质量、完整任务交付质量、用户人工负担下降、通用语义理解、多语言覆盖、长期索引一致性或 144 次配对效率提升。模型采用、实际交付与付费对照需要另有任务、预算、原始执行和验收证据。任何后续成功均不能覆盖原失败记录。
