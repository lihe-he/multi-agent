# MCP 外部等待与持久保护诊断

alpha.62 增加本核心实际 MCP 服务串行等待，以及原操作、进程恢复候选和工作区写入保护的只读诊断。它与 ResourceManager 的容量快照分别读取；服务锁、传输容量、持久门禁和操作系统状态具有各自的生命周期，不能相互代替。

## 入口与读取范围

`GET /api/resources/external-waits?limit=50` 沿用本机 Desktop Bearer、回环来源和 Origin 检查，拒绝项目 MCP 令牌及查询参数令牌，响应禁止缓存。limit 为 1–200 的整数，省略时为 50，非法值返回 400。

响应的 `protocolVersion` 为 1，`scope` 固定为 `LOCAL_MCP_WAITS_AND_PERSISTED_GATES`。`coreSessionId` 标识当前核心代次，顶层 `capturedAt` 是响应组装时间，各段另有实际读取时间。覆盖说明固定指出：各段与服务锁状态并非统一原子快照；没有恢复旧易失等待、探测 OS 进程或文件锁、读取远端内部状态；循环检测仍只覆盖 ResourceManager 已登记的关系。

`segments` 含六组记录，各组独立应用 limit，返回 `scope/capturedAt/coverage/total/returned/hasMore/items`。`returned` 等于 items 长度；未返回或被截断的关联编号不表示对应事实不存在。

| 分段 | 事实来源与含义 |
| --- | --- |
| serviceHolders | 实际取得本核心 MCP 服务串行锁后登记的调用，含原 invocation、来源、服务身份与已授予的容量租约 |
| serviceWaiters | 真实 timed tryLock 未取得服务锁后登记的调用，含等待时间及本次登记中可见的 holderInvocationId |
| retainedTransports | 关闭已请求但原容量尚未归还的传输，以及最后一次实际停止检查；GET 不重新执行检查 |
| mcpGates | 原持久 MCP 操作处于 PREPARED、DISPATCHED 或 UNKNOWN 的门禁记录 |
| processGates | 按原恢复候选规则选出的持久进程会话及最多 50 条原观察身份，不断言每条都在当前阻塞派发或仍在运行 |
| workspaceProtections | protectionReleased=false 的原写入保护，包括 UNKNOWN；历史 grant 不是当前 OS 文件锁的实测值 |

服务持有与等待两段来自同次登记器读取，另有 `transitionCount`。它表示正在取得或归还服务锁的登记过渡，不能据此补造等待者或判断锁空闲。其它分段有各自的观察边界，同一调用可以在方法返回前同时出现在服务持有和保留传输中。

## 原调用与容量身份

每次实际调用有唯一 `invocationId`，类型为 PROBE、INTERACTIVE 或 FIXED_TASK。容量主体使用 `mcp-invocation:<invocationId>`；原任务、根执行尝试、AgentRun、成功模型请求、toolCallId、Worker 与写保护编号另存于可信 source。相同 Agent 同时发生的两次调用不会覆盖彼此的等待，也不被合并为同一个占用主体。

原固定动作在取得服务锁后复核授权、原来源、已有去重记录和未决门禁，再按既有顺序建立 MCP 操作与预算承诺。服务锁等待本身没有本次 MCP operation、容量租约或 MCP 预算承诺。任务先前为取得工具指令使用的模型请求及预算继续保留，不能称为整项任务零调用。

固定任务在容量申请前持久化 MCP 操作，所以 invocation 与实际租约的 owner.operationId 均关联该原操作。交互入口沿用先授予容量、后持久化操作的顺序：不可变的 `resourceLease.owner.operationId` 可以为空，后来的 `owner.operationId` 则可已有值，二者通过相同 ownerId 和未变的原来源关联。source.operationId 若存在，保留其原执行操作含义，不改写为 MCP 操作编号。

source 只复制明确身份字段，不返回工具参数、结果、凭据、任意外部 URL 或自由错误文本。definitionVersion、bindingVersion 等原数值字段保留数值类型。`serverConfigVersion` 来自固定 binding 或实际调用观察的原配置；新操作持久化该版本，历史操作缺失时返回 null，不用当前配置补写历史。

## 取消、UNKNOWN 与重启

等待服务锁时取消，只移除自身 invocation，不改变原持有者、传输或租约；本次固定动作尚未承诺 MCP 预算，也未发送业务 HTTP。取得服务锁后若在容量或传输阶段取消，则按原操作的真实派发和停止事实收尾，不能回写为从未登记或退还已经承诺的预算。

服务方法归还 Java 锁不等于传输容量已经释放。原本地停止未确认、停止检查异常或停止回执持久化失败时，保留原容量。`retainedTransports.stopConfirmed` 只表示最后一次真实检查，可以为 true 而 `capacityReleased` 仍为 false；后续仍须完成原持久回执及原租约归还。读取诊断不会推动这个过程。

原请求已发送而响应丢失时，继续沿用 UNKNOWN 和原任务效果核对规则。ACK 已收到但收尾未知时保留原结果与派发回执，不能伪称业务未发送。原未知 MCP 操作继续阻止同服务新动作；HTTP 本地连接关闭不证明远端副作用或计费已经结束。

核心重启不恢复旧 Java 服务锁、等待调用或 MCP 的非声明容量租约。新核心按原账本显示 MCP 门禁、进程恢复候选与写入保护，不重放旧调用。原 PID/出生及覆盖检查、MCP 效果和任务写保护核对继续通过各自正式入口完成；图读取、另一等待者取消或本地模型槽归零均没有转移保护的权限。

## 界面与实现边界

入口为“资源与设置 → 资源与运行状态 → 资源持有与等待 → 外部等待与保护”。首次打开已连接页面读取一次，随后由“刷新资源快照”主动读取容量和外部两种快照。两种响应各自校验并显示读取时间和失败；一方失败不清算另一方的保护或证明外部空闲。断连、连接切换和页面暂停清除数据并取消旧请求，恢复后手动读取。原编号在“执行来源”中展示，窄屏可折行。

登记器窄锁只复制内存事实，不在持锁时调用账本、ResourceManager、传输、进程或取消回调。GET 不取得服务锁、不探测锁、不扫尾、不写账本、不执行 stop/reconcile、模型或外部请求。持久进程与写保护投影不增加新 schema。

本版不生成推测的 PENDING 申请者，不解析 waitReason 文案，不将外部投影输入 RM 判环，也不提供自动释放、重放、驱逐或强制接管。非空节点资源声明与 delegate/mcp 的组合仍拒绝。自然反向资源环、完整 T25/T26、远端 UNKNOWN 全局模型/路由占用及恢复、三平台安装和长期负载继续按[任务清单](m2-iteration-plan-2026-12-04.md)验收。
