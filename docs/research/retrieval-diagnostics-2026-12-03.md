# 检索观察、实际请求与人工判断

核验日期：2026-12-03。实现基线为已推送的 alpha.51 `f7384d4759247255ddecf2d6c159772c034cce14`，本研究支撑 alpha.52 的任务诊断与人工意见切片。完整行为约定见[检索诊断契约](../retrieval-diagnostics-contract.md)。本记录不把源码存在、确定性用例成功或局部 UI 验证当作完整 M1/T31 退出。

## 固定上游及字节

先用 `git ls-remote` 解析版本标签，再分别下载标签 URL 与固定 commit URL 的同一原始文件。两种 URL 的字节与 SHA-256 一致；2026-12-03 再从本机留存复核如下。未执行远端下载代码。

| 项目 | 固定版本与 commit | 文件、大小与 SHA-256 |
| --- | --- | --- |
| Langfuse | `v3.0.0`；`1211de3efb1a8811ad587dcecb4722ffd7f77d68` | `packages/shared/prisma/schema.prisma`；37,428 字节；`1aa00f21d0346e6ad50c874ab9dfeb029e2bd78183b67452278c2b0830b54f26` |
| TypeScript | `v5.7.2`；`d701d908d534e68cfab24b6df15539014ac348a3` | `src/services/navigateTo.ts`；7,961 字节；`31fcaf726ff97fc59b828779e803e9f6851e54913b023f1f813392fe07a81dae` |

本机原件为 `.runtime/alpha52-t31-reference-20261203/langfuse-schema-v3.0.0.prisma`、同目录 `langfuse-schema-tag-v3.0.0.prisma`、`.runtime/alpha52-typescript-navto-v5.7.2.ts` 和前述目录的 `typescript-navto-tag-v5.7.2.ts`。这些是本次工作区留存位置，不是运行时依赖或发布附件。

复核命令：

```powershell
git ls-remote https://github.com/langfuse/langfuse.git 'refs/tags/v3.0.0' 'refs/tags/v3.0.0^{}'
git ls-remote https://github.com/microsoft/TypeScript.git 'refs/tags/v5.7.2' 'refs/tags/v5.7.2^{}'
Get-FileHash -Algorithm SHA256 -LiteralPath '.runtime/alpha52-t31-reference-20261203/langfuse-schema-v3.0.0.prisma'
Get-FileHash -Algorithm SHA256 -LiteralPath '.runtime/alpha52-typescript-navto-v5.7.2.ts'
```

## 采用的思路

Langfuse [`Score` 与 `ScoreSource`](https://github.com/langfuse/langfuse/blob/1211de3efb1a8811ad587dcecb4722ffd7f77d68/packages/shared/prisma/schema.prisma#L471-L508)把 project、traceId/observationId、authorUserId、comment、dataType 与 ANNOTATION/API/EVAL 来源分开保存。可采用的思路是把人工判断挂到某次真实观察，明确“谁以什么来源提出了什么判断”，而不改写被观察对象。

本项目对应为独立 `retrievalFeedback`、`LOCAL_OWNER_ANNOTATION` 和准确 query/diagnostic/candidate 引用。采用来源区分不等于采用上游完整存储方案。该 schema 明确存在 updatedAt、upsert 相关唯一约束；本项目所需的追加更正/撤回、幂等冲突、当前授权、预算不变和证据等级不变，必须由自己的服务、数据库约束和回归验证。

TypeScript [`getNavigateToItems`](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/services/navigateTo.ts#L41-L64)在明确传入的 SourceFile 集合上逐文件检查取消、读取命名声明，按匹配规则排序并限制数量。[结果构造](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/services/navigateTo.ts#L177-L204)保留 matchKind、isCaseSensitive、fileName、textSpan 和容器信息。现有固定 worker 已使用语言服务并核验符号绑定，本轮复用它记录真实调用及版本，不另建基于名称字符串猜测的符号索引。

NavigateTo 的模式匹配不负责业务自然语言理解；它也不实现宿主授权、快照失效、SQLite 提交或模型请求交付。`CONFIRMED_BINDING` 的语言绑定与可选语义检索是不同能力。本轮继续保留公共项目入口 `SYMBOL=ACTOR_UNSUPPORTED` 与未配置的语义能力。

## 本项目需要额外解决的接点

alpha.51 已有关键词查询账本和显式任务选材，SOURCE 的原监管记录只说明分析输入、进程与 outcome。仅凭本地 SOURCE 返回、工具 ID 或截断的模型预览，无法回答“哪一条完整结果实际进入了哪个请求”。本轮因此分别保存：

1. 原成功 assistant 消息的核心规范摘要及真实工具参数摘要；
2. 原 SOURCE 查询、快照、覆盖、候选定位和预期交付消息摘要；
3. 普通/压缩请求中确切 tool content 的 UTF-8 摘要、最终消息索引与整个请求摘要；
4. 独立人工意见及其原捕获版本和追加历史。

SOURCE 完整正文通过既有私有 TOOL 回调在内存中交付，诊断只保存元数据。Runtime 的定位 sidecar 不被信任为消费事实；核心必须把它与同运行 producer、原调用组、当前 authority 和实际正文一起校验。相同 provider tool ID 可跨响应出现，因此 producerModelRequestId 必须参与配对。

超限完整省略回执与原分析全文分别标记。没有下一请求、预算拒绝、取消或 UNKNOWN 不补造消费。压缩请求可包含旧工具全文，裁剪后仅有摘要的普通请求不能继承该全文的消费记录。DISPATCHING 表示本地承诺，供应商回执表示接收端作出响应，两者都不表示模型理解或采用。

历史读取不能重新使用已停止 operation 的私有 claim。当前项目绑定与原 readAuthorization 元数据、当前原 ROOT 阶段能力共同决定可见投影。`CollaborationPolicy.rootPermissions` 的 readScopeLayers 固定 `**`，contract.scope 为 ROOT 写入范围；独立 TASK_USER 的范围规则不用于倒推 ROOT 历史。当前读取失效时隐藏 SOURCE 条件、定位、计数、覆盖和消费，而原状态与编号保留。导出所有页使用同一次授权和数据库锁。

## 已执行的证据与限制

独立 Java21 编译和测试输出保存在 `.runtime/alpha52-source-tests`；没有写共享 core/target。SOURCE 新套件最终29项全过，包含普通/选材的真实 localhost HTTP、工具ID复用、同响应双 SOURCE、WAITING_TOOL、压缩裁剪、超限省略、引号/反斜杠/中文凭据、后登记凭据、无 producer 不能自报 proof、预算拒绝和诊断写入失败。此前把新套件28项与原 SOURCE/选材/摘要/压缩/输出套件合跑109项全过；最终增加的同响应双工具用例另验，不把不同阶段的计数相加当成一次统一执行。

增强后的 `SourceEngineRoundtrip` 五项全过：symbols 普通根、symbols 团队根、definition、references、缺配置。它使用真实本机 HTTP、独立 Process Worker 与明确固定的 TypeScript 5.7.2 资产；每条核对诊断归属、原查询、能力、实际消息索引/摘要及请求预算。有配置时仅启动一次原分析，跨 producer 重用旧工具ID仍拒绝重跑；第一次结果保持 PARTIAL/依赖闭包不完整。后续两个请求分别包含已生成的工具结果，最后本地结果没有后续请求绑定。该夹具只证明 workspace 未改变的首个 INVESTIGATE 阶段，四次模型请求中保留一次原独审预算，根任务最终按预算限制等待输入，不能视为完整任务成功。

审查发现新增不可变 readAuthorization 与 SQLite 数字读回类型的集成错误：Java Long(1) 与 Integer(1) 的对象等式导致正常 finish 被拒。使用最新 Store 的反事实回归为13通过/16失败；改为规范 JSON 比较后29项恢复全过。原失败和修复输出分别保存于 `.runtime/alpha52-source-review/current-store-source-suite-attempt1.log` 与 `attempt2.log`。另修复分页导出逐页释放授权锁可能混入撤权前结果的问题；新实现全部分页共用一次 current 授权，物理核验保持在锁外。失败证据不因后续成功删除。

最终同一 hash JAR 与430px/1440px生产网页还验证了“退订”→架构备注选材→`deactivateSubscription`→真实定义/引用的确定性场景。三条 SOURCE 观察对应六次实际工具消息绑定，含 emoji 路径的正文摘要一致，人工意见不改变原资料和预算，重启不重放。它展示词法查询通过显式备注找到符号的路径，不是通用语义理解或召回率结论。[本轮 QA](../qa/alpha52-retrieval-diagnostics-win32.json)单独记录最终211项定向核心、41项HTTP、319项UI、浏览器整场、失败尝试和准确CI。

以上不等于完成144次配对评测或检索质量评测。完整 T31 仍需期望来源集、过时知识组合、代码/环境/需求/知识快照与冷热缓存方案，分别衡量召回、来源正确、过期命中、耗时及检索/后续推理归因。长期索引更新、多语言、公共符号查询和完整 M1/M0–M3验收继续保留为后续边界。
