# 任务用户查询授权契约

日期：2026-12-02。alpha.42 将任务查询主体连接到实际任务完成约定、执行授权与已准备的隔离现场；alpha.49 将该主体接入本地桌面 HTTP 同步/异步查询、分页与取消路由。此项交付仍不代表统一检索产品或 T31 完整完成。

## 主体与冻结策略

`LOCAL_OWNER` 只表示当前本地桌面令牌，不是操作系统登录身份，也不直接授予文件读取。`PROJECT_USER` 通过当前项目、仓库绑定与节点解析；`TASK_USER` 表示用户查询该任务现场，不借用 AgentRun、Worker claim 或 ROOT_STAGE。项目限定 MCP grant 必须使用当前 grant resolver 重验，不能转成任务主体。当前 grant 投影移除源目录、没有文件读取谓词；实际 MCP 查询服务和受控捕获仍待接入。

创建任务与显式执行重新授权时，宿主生成 `execution.queryPermissions`，忽略客户端同名字段。策略固定协议 1、`TASK_USER_CONTRACT_SCOPE_V1`、执行授权整数版本、合同 id/整数版本、`contract.permissions` 中 read/search 的交集，以及规范排序去重的合同 scope。执行查询时合同必须已确认且同时具有 read/search；从当前合同重算的策略须与已保存策略完全一致。旧任务缺少策略时返回 409，须明确重新授权，不能默认 `**`。

任务主体分别保存：执行授权整数版本、合同 id/整数版本、字符串 `workspaceVersion`、物理现场身份摘要、scope 摘要与可执行谓词。`workspaceVersion` 是任务记录中的工作区指纹，不冒称本次重新读取了全部工作区内容；捕获来源的确切内容仍须由后续有范围的快照独立证明。项目本身没有被杜撰为数值版本，而由当前身份字段摘要绑定；绑定和节点继续使用其真实正整数版本。

## 事实、物理归属与重验

数据库事实在 `ExecutionStore` 原锁内投影并冻结，物理目录与 Git 元数据核验在锁外，返回后再次在锁内读取同一组授权事实。任务只冻结相关身份/合同/执行/准备字段，合法的其他任务内容（例如 MCP 固定参数中的小数）不进入整数限定的授权 JSON。与授权有关的版本或字段异常仍拒绝。

任务允许选择本项目的非默认仓库绑定；执行绑定、节点、版本、启用状态与源路径均须匹配。项目目录解析后的规范路径必须仍为原绑定路径；目录被链接重定向时要求重新绑定，不因数据库版本没变就接受新目录。

物理核验只接受核心真实数据根下的 `workspaces/{taskId}/work`，不回退项目源目录。核对目录/fileKey、准备回执确切字节与摘要、Git marker、真实 Git/common 目录与 top-level，并在结束前复验观察到的身份：

- 所选 clone/locked detached worktree：要求 `selection.json` 为 READY、选择和 ownership 与当前任务一致，并复用 `requireWorkspaceOwnership` 检查注册、关联与 worktree 锁。
- 默认独立 clone：要求 `preparation.json` 为 READY，task/source/baseline 匹配，`.git` 必须为本现场独立目录，Git/common 目录也都指向该目录。

查询归属核验不调用全工作区 fingerprint，不读取项目正文来证明授权，因此不会先扫描范围外正文再做范围判断。Git worktree 锁是 Git 注册/清理语义，不代替根任务写入保护或敌意本地路径沙箱。多次观察与事实重验不证明消除所有 ABA 或与后续内容读取构成原子操作。

## 当前接线与剩余

alpha.49 已提供本地桌面主体专用的 `/api/tasks/{id}/queries`、异步创建、状态读取、候选分页和取消路由。路径参数只选择要查询的任务；项目、隔离工作区、合同和 scope 均由服务端事实重算。捕获使用 `TaskQueryPolicy` 作为 `TextSnapshotCapture.Scope`，在可见文件属性与正文之前筛除越权路径；范围外路径不计入 captured/omitted 计数或公开诊断。异步领取、捕获后发布、读取与取消重新验证主体；持久来源记为 `TASK_WORKSPACE`，并将 task id 写入账本与幂等范围。核心重开时未完成查询按当前队列策略中断，不自动重放。

项目 MCP grant 仍不能访问任务路由或变为 `TASK_USER`。TASK_USER 查询不包含 memory/session 语料、模型上下文选择/真实请求绑定、诊断 UI、反馈、语义检索或 144 次固定评测。完整核心、最终 JAR 和准确提交三平台 CI 仍须独立验收。alpha.49 本地查询/路由/授权/schema 定向测试为 **58/58**，schema v16→17 的失败回滚与重试包含在内；证据和已知限制见 [alpha.49 QA](qa/alpha49-task-query-win32.json)。alpha.42 的主体解析和物理归属证据仍见 [alpha.42 QA](qa/alpha42-task-query-authority-win32.json)。

固定开源依据见[任务查询授权研究](research/task-query-authority-2026-12-01.md)。
