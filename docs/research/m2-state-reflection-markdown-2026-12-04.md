# M2 协作状态、证据自检与职责模板研究

核查日期：2026-12-04。该记录支持选定的第 3 种实施方案：保留 Java 核心、独立 Worker 与现有账本，逐步完善协作执行。源码阅读不等于已运行或验收参考项目。

## 固定来源与许可证

| 项目 | 固定提交 | 上游许可证 | 本次阅读 |
| --- | --- | --- | --- |
| [OpenMausBot](https://github.com/milind-soni/OpenMausBot) | `325c5c843e397740aef9382aef50dfe9791e245e` | Apache-2.0 | `server/board/state.ts`、`server/board/dispatcher.ts`、`server/bot-folder.ts`、`server/bot-folder-files.ts` |
| [orca](https://github.com/stablyai/orca) | `117597b0609da963a122b303155b9cca5aa16b74` | MIT | `docs/site/content/docs/cli/orchestration.mdx`、`src/shared/bot-soul.ts` |

逐文件固定链接、字节数与 SHA-256 见[来源清单](m2-open-source-sources-2026-12-04.json)。本次采用设计思路，自行实现 Java 与 React 代码，没有复制上述项目的源代码。

## 可复核的观察

1. OpenMausBot 的 `board/state.ts` 将依赖检查、环检测与允许的状态迁移集中在确定性函数中；`take` 只允许调度方从 `ready` 发起。`board/dispatcher.ts` 根据实际活动、等待时间与额度判断派发或核对，仍保留定时协调。不能由此推断它是完全无轮询的持久状态机。
2. OpenMausBot 的 `bot-folder.ts` 明确说明 `SOUL.md` 是 `BotRecord.soul` 的镜像，放在机器人可写工作目录以外。外部编辑形成漂移，不能自动成为权威职责；`soulSystemPrompt` 明确职责文本不是工具授权或秘密披露许可。
3. orca 的编排文档区分 Run、Task、Dispatch 与 Worker。Task 的结果已结算不代表进程已销毁；`stop_unknown`、`release_unknown` 与失联仍需核对，静默或超时不能证明退出。该边界与本项目已有 UNKNOWN、原 Worker 身份及操作账本相符。
4. orca 的 `bot-soul.ts` 用 Markdown 正文保存机器人的职责描述，并从首个非标题段落派生简介。该文件没有规定本项目的 YAML frontmatter 字段、授权模型或职责版本治理协议。

## 对本项目的实施决策

| 决策 | 采用的经验 | 本项目边界 |
| --- | --- | --- |
| Workflow 节点状态机 | 显式迁移与依赖就绪判定 | 持久 `WorkflowLedger`、节点尝试与原 Worker 证据继续作为恢复依据；内存状态机与有界唤醒辅助本次派发，收尾保存审计摘要 |
| 有界证据自检 | 保留未知、将结论与执行事实分别存储 | 明确证据缺口或重复提案文本触发最多一次只读补充核查；受原节点额度与根开发预算限制；未决项不能因模型成功响应而变成通过 |
| Markdown 职责交换 | 职责正文可读、宿主权限独立 | 本项目定义 `schemaVersion: 1` 的 YAML frontmatter + Markdown 契约；导出不携带宿主路由与项目绑定，导入先预览再按版本保存；不兼容导入任意上游 bot 配置 |
| 后续混合运行器 | Dispatch/Worker 生命周期分别核对 | 继续沿用现有进程身份、能力探测、授权交集与 UNKNOWN；实际 Codex/Claude 兼容必须另行验证 |

## 尚未得到证明的事项

- 本次核查材料不足以证明 orca 存在此前讨论中提到的“反思循环”。反思门禁是本项目针对计划书第 18.1 节证据不变量增加的设计，不归因为复制 orca 的实现。
- 文本相同可以发现重复回显；文本不同不能证明原始证据独立。审计保留去重后的输出数量，并将独立支持度保持未验证；完整原始来源链与语义复述识别继续实施。
- 内存状态机不能替代持久事务、进程停止证明或运行期资源等待环检测；T25、T26、T32、T33 仍须完成各自的完整验收。
- 导入的有限疑似凭据模式与宿主已知凭据脱敏不能保证识别所有秘密；导入职责不会获得密钥、操作系统权限或新的任务授权。
