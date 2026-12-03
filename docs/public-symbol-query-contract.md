# 公共 TypeScript 符号名称查询

alpha.54 在原项目、任务检索路由中增加 `TYPESCRIPT_SYMBOL_V1`，保留 `KEYWORD_V1`。知识页可以切换检索方式；符号模式只选项目文件，界面返回上限为 100，API 最多 500。切换方式、项目或查询条件时撤销旧读取和选材，迟到的其他查询响应不能覆盖当前结果。

## 请求与主体

```json
{
  "requestId": "example-symbol-query-01",
  "condition": {
    "kind": "TYPESCRIPT_SYMBOL_V1",
    "query": "deactivateSubscription",
    "sourceKinds": ["PROJECT_FILES"],
    "limit": 100
  }
}
```

项目入口为 `POST /api/projects/{id}/queries`，异步入口沿原 `/queries/async`；状态、候选分页和 revision 取消沿用原路由。`PROJECT_USER` 符号来源必须恰为 `PROJECT_FILES`。任务入口为 `/api/tasks/{id}/queries`，主体仍由当前 confirmed contract、执行绑定、READY workspace 及 read/search 交集解析，来源必须恰为 `TASK_WORKSPACE`。项目 MCP grant 不支持符号分析。

调用方只能提交 requestId、名称、来源和结果上限，不能提交 actor、路径、快照、分析选项、运行时或授权摘要。名称查询由固定 TypeScript NavigateTo 产生声明身份和定位，没有启用项目插件或实时文件回退。公共定义与引用续查仍待实现，ROOT 内部原有定义/引用不受此切片替代。

## 固定输入与监管

公共捕获的 `PUBLIC_TYPESCRIPT_CAPTURE_V1` 清单绑定 queryId、captureId、snapshotId、当前主体、目录 fileKey/nativeKey、范围、固定引擎与选项、各文件内容摘要及遗漏。捕获先检查范围，再检查属性、计数和正文；项目与固定标准库分命名空间。对象读取只验证原对象，不补读实时文件。原 ROOT Envelope、MODEL_RESPONSE、lease、source 表外键和 wire2 约束保持。

私有 `publicSymbolAnalysis` 保存原查询条件、原 revision、主体、完整 manifest/coverage 与 view descriptor、queryDigest 和 proofDigest。无 task 的项目查询不创建假任务或 operation，也不产生模型调用、模型额度或 Worker lease。受监管进程复用全局 process 资源、启动与后代记录；公共 owner 按 queryId 区分，任务 owner 同时服从原任务分析门禁。发进程、接受回执和发布结果都重验当前授权。进程停止情况未知时保留 UNKNOWN，撤权或取消不能把它降为已确认停止。

使用与 SOURCE 相同的[显式运行时配置](source-analysis-contract.md#显式运行时配置)，固定 TypeScript 5.7.2、worker、compiler 和 95 份标准库摘要。缺配置时能力为 `NOT_CONFIGURED`，结果为 FAILED/NOT_EVALUATED。运行失败、超限、超时、拒绝、取消和 UNKNOWN 均不发布候选。仅已受监管并通过 Java 协议校验的 OK/PARTIAL 可发布。

## 结果与历史语义

响应沿原 `{query,page}`。候选保留标准内容摘要、摘录、来源和序号；`location` 保存 symbolId/groupId/sourceId、range（零基行列）、start/length（绝对 UTF-16）、一基展示行、绝对 UTF-8 字节范围和匹配文本。摘录为定位首行最多 512 个 UTF-16 单元，不拆代理对，整行摘要独立保存。`attribution` 记录原 queryKind/view/queryDigest、generation、containerName、符号名称和类别。

`query.result` 保存固定引擎、analysisViewId、semanticLevel、emptyMeaning、原 captureCoverage、analyzerCoverage、合并 coverage 与进程监管回执。当前捕获始终保留 `DEPENDENCY_CLOSURE_UNPROVEN`，不能据 PARTIAL 的空结果推断完整无匹配。结果达到返回上限不证明还有未列出的命中，界面显示总命中数未知；worker 明确返回 LIMIT_REACHED 时以失败收口，不把它伪造为截断成功。

发布后候选按原引擎顺序不可变分页。每页和幂等重放重新核对当前主体、绑定、策略及原目录物理身份；重开读取保留历史捕获观察，不宣称源码仍为实时版本。核心重开把未完成查询记 INTERRUPTED，不自动重放分析进程；原停止未知进程仍受持久门禁约束。

读取、分页、幂等重放、入队和取消响应都先在锁外核对原始查询及物理证明，再在实际返回数据的同一事实锁内比较原 query/proof 的完整版本。期间发生发布、取消修订或证明变化时，宿主重新做完整的锁外核验，最多八次；持续变化返回 `409 PUBLIC_SYMBOL_READ_BUSY`。新版本证明损坏、授权失效或原目录被替换仍拒绝，不能用待处理状态的检查结果放行随后发布的候选。取消先持久记录停止意图并通知监管，再执行响应可见性检查。

## 项目任务选材

客户端仍只提交 `{queryId,candidateId}`。只有当前同项目 PROJECT_USER 的已发布候选可成为新任务资料；TASK_WORKSPACE 结果不经此接口转入任意项目任务。

宿主核对私有 proof、原 view descriptor、声明身份、精确 UTF-16/UTF-8 定位、摘录及整份已捕获 Program 的项目源码和 package 元数据。原项目目录身份及正文、READY 任务副本正文均须一致。任一必要输入不在草稿或当前阶段的 read/search 范围内即拒绝，不能为了核对依赖扩大读取。最终消费前重新读取原登记与候选。来源变化在模型发送与调用额度承诺前拒绝整组选材。

即使已捕获输入全部一致，也只保持原观察的确认绑定，原未捕获来源和未证明依赖闭包继续 PARTIAL。全项目实时索引、公共坐标续查、语义混合检索与完整质量评测不在本切片中。

## 验证

`npm run test:public-symbols` 启动最终 JAR，使用固定本地测试资产完成实际项目 HTTP 查询、分页、超限失败、跨项目拒绝、目录替换、重开与缺配置检查，并保存原输入、响应和进程退出到 `.runtime/public-symbol-http-*/`。该驱动不配置模型或创建任务，TASK 物理授权及符号登记另有核心集成测试。三平台 CI 使用同一驱动并保留证据；本机通过不替代准确提交的三平台终态。实际测试计数、产物摘要与剩余范围见本版 QA 和实施记录。

`npm run test:public-symbols:roundtrip` 显式执行两项 PROJECT 符号选材到确定性本地模型 HTTP 请求、两项 TASK READY 工作区与未知进程门禁，严格核对四个准确测试名称及两套 XML，零跳过。它与原 SOURCE 驱动顺序运行，固定资产摘要、协议版本和原用例期限保持。alpha.53 原 Windows job 实测为 74 分 41 秒，接近旧 75 分钟总额；加入公共捕获及四项真实往返后，CI job 总时限调整为 90 分钟，单个测试和进程超时没有放宽。
