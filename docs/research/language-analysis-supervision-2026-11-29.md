# 私有语言分析进程监管：固定开源来源与实施边界

日期：2026-11-29。范围是 alpha.35 工作区候选的单请求 supervisor，不是符号检索产品、操作系统沙箱或完整 M1 验收。测试与发布状态以独立 QA 回执为准，本文的源码研究不能替代执行证据。

## 固定来源

本轮读取 OpenJDK 官方 `jdk21u` 仓库的历史标签 `jdk-21.0.5+11`，不是寻找或声明最新 JDK。标签对象为 `fe08f4e315d6eb01296bc5c66f8e1ec5803ce302`，解引用提交为 `dfcd8d2eecfe62e91070244d8eb10906dc3c812d`。标签与提交 URL 分别读取同样四份源码，四组原始响应字节 SHA-256 一致；这不是标签签名或本机 JDK 分发的供应链验证。

| 官方源码（固定提交） | 原始字节 SHA-256 |
| --- | --- |
| [Process.java](https://github.com/openjdk/jdk21u/blob/dfcd8d2eecfe62e91070244d8eb10906dc3c812d/src/java.base/share/classes/java/lang/Process.java) | `a11aeac21e10ada8b344ad0fdc5486358a008f89390882bcc1822b1799b2f3ac` |
| [ProcessHandle.java](https://github.com/openjdk/jdk21u/blob/dfcd8d2eecfe62e91070244d8eb10906dc3c812d/src/java.base/share/classes/java/lang/ProcessHandle.java) | `0a54016f3f6ab2735a5c06eec975a6f791e2ab51909ee2f2c2b90e1c0e4e9e95` |
| [Windows ProcessImpl.java](https://github.com/openjdk/jdk21u/blob/dfcd8d2eecfe62e91070244d8eb10906dc3c812d/src/java.base/windows/classes/java/lang/ProcessImpl.java) | `aa3e7fb7f16744212b0435c8912ff785b8af0ca8d62bc51b58b81fa0a93a1d76` |
| [Unix ProcessImpl.java](https://github.com/openjdk/jdk21u/blob/dfcd8d2eecfe62e91070244d8eb10906dc3c812d/src/java.base/unix/classes/java/lang/ProcessImpl.java) | `3c501366c6ebfe3699da9a4bc4c68bbe8dd0df48b49d5984efb3c0954549a71f` |

原始下载、HTTP 时间和响应头、首次 GitHub API 403 限流正文、只读标签解析及逐行摘录保存在 `.runtime/alpha35-open-source-research-01/`。有效索引为 `receipt.json`（SHA-256 `6f60f4c31b1134f843bc539dc5c750ef9b79ee735d7a7a804e4cfca3ad4bf418`），有效报告为 `report-v2.md`（SHA-256 `cc0a3b6a6e63d484b0509eb176e2166fcf58c962dbfba441f8c82a65597302d5`）。初稿摘录的范围生成错误已保留，索引明确排除旧稿。

## 对实现有约束的发现

1. `Process.java` 对标准管道有限缓冲和阻塞作出警示。候选因此分别排空 stdout/stderr，在独立任务写 stdin；父侧计时不等待输入写完或首行响应才启动。输入、输出、保留的 stderr 分别有字节额度，stderr 达保留上限后继续丢弃排空。
2. `waitFor` 只等待其表示的目标进程。`ProcessHandle` 的强制停止返回值也不是已经完成退出的证明。候选分别记录协议响应、根退出、已观察后代停止和资源释放，不用有效 JSON 或发送停止信号替代实际停止核验。
3. `descendants` 提供快照，不提供从启动到结束的完整历史。候选先保留观察到的 PID/出生时间，再保存到账本；清理仍只声明 `OBSERVED_ONLY`。空列表不证明完整枚举，无法核验的出生身份不能当作可安全终止的新 PID。
4. Unix `destroy(boolean)` 在发送终止后直接关闭管道；退出钩子也存在 monitor 与关闭锁协调。已读 AIX 代码另有延迟关闭策略。这些事实支持把停止请求与管道关闭分开，不支持宣称本项目已复现死锁或任何关闭操作有统一时限。
5. 已读 Windows Java 层的终止路径调用 `terminateProcess(handle)`，没有 Unix 同方法中的三次同步关闭。未读取相关 native 或完整流实现，不能把 Unix 锁行为推广为 Windows 必然行为，也不能据此推断 Windows 关闭时限。

## 候选复用及未解决边界

候选复用核心的 `ExecutionStore`、`ManagedProcessLedger` 和共享 `ResourceManager`。账本先保存启动意图，实际启动后先保留句柄、登记 PID/出生时间，再发送已捕获文本。独立 watchdog 只做内存 fence 和排队清理，不在任务状态门禁中枚举操作系统进程。启动仍在返回句柄时保留容量；句柄迟到后停止原进程，禁止发送新输入。已观察身份停止后可以释放实际进程容量，但持久 `UNKNOWN` 继续要求现有覆盖核对，不自动写 `RECONCILED`。

最终当前 owner 检查和接受 CAS 在同一 store monitor 内串行化。已接受后发生的取消不改写该接受顺序。持久化抛错时不交付可消费响应；**最终接受之后若存储调用永久阻塞，当前方案尚不能保证 Future 按父期限完成**。本轮不把独立 watchdog 描述成任意存储挂死或操作系统故障下的实时完成保证。将接受改为可撤回候选的临时方案仅经过静态讨论，因需要重新定义最终 owner/交付边界而撤回，未执行或发布。

固定 TypeScript launcher 使用显式绝对路径、独立摘要、已审核 worker/compiler/95 个标准库清单，清除环境继承并使用每次操作的 HOME/tmp。未配置时返回不可用，不能回落 PATH、项目 Node、Electron 或项目插件。测试驱动中当前 provisioned Node 的路径和当次摘要只绑定本次执行，不等于生产 Node 分发信任已经交付。

以上约束不解决独立 SOURCE 权限捕获、overlay、持久快照与并发代次发布、Java 分析 worker、统一 Catalog/API/MCP/UI、OS 文件及网络隔离、严格 RSS/CPU 配额、任意后代零逃逸或最坏负载性能。
