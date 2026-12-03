# 公共异步符号读取的并发复核

日期：2026-12-03。alpha.54 准确提交 `4a7f0ebaf960144041fae43ad79c1d0d4688b4ea` 的原 CI attempt 1 在 Ubuntu、macOS 的公共 HTTP 驱动失败，Windows 成功。原驱动没有重试 409；保留此行为，使服务端正常并发读取必须成功，而非由客户端掩盖错误。

## 开源依据

先检索并只读核对 [OpenJDK 21u StampedLock](https://github.com/openjdk/jdk21u/blob/jdk-21.0.13%2B9/src/java.base/share/classes/java/util/concurrent/locks/StampedLock.java#L66-L83)。本轮获取固定发布标签 `jdk-21.0.13+9` 的文件共 56,715 bytes，SHA-256 为 `2591b3f110de788952d696dc5ec8ee0483524c4f26bd4a15c66140445d867d28`，原文件与获取回执在 `.runtime/alpha55-openjdk-research/`。下载文件没有编译或执行。

该实现说明乐观观察只能在版本校验后使用；写入使观察失效时，应重新观察或取得一致读取。采用这一原则：本项目继续使用原 catalog→store 授权锁，物理目录校验保持在锁外；锁内发现 query/proof 已变化时重新做锁外校验。没有引入 StampedLock，也没有将物理 I/O 移进 SQLite 监视器。

## 原失败与可证伪验证

Ubuntu 原 artifact `15713805146` 的 zip 摘要与 API 元数据相符。其 HTTP 请求 `configured-2-restart/requests/0048-request.json` 是异步查询 GET，响应为 `409 PUBLIC_SYMBOL_SOURCE_UNAVAILABLE`；前一 GET 为 CAPTURING。macOS 原 artifact `15713627584` 第二次下载与原元数据摘要相符，原失败响应同为 `409 PUBLIC_SYMBOL_SOURCE_UNAVAILABLE`；第一次下载超时回执独立保留。两份失败堆栈都指向驱动的异步终态轮询。HTTP 本身不能证明具体内部线程交错，确切窗口另由可控回归验证。

宿主可控用例在锁外核验与最终事实锁之间分别执行真实账本发布和证明登记。修复前五项正常变化均抛出相同 409，六项证明损坏/目录替换反例保持拒绝。修复后正常变化重新核验全部新事实，返回当前版本；损坏证明和物理根替换仍拒绝，不启动第二次分析或模型调用。

读取最多重新观察八次，持续变化返回明确的 `PUBLIC_SYMBOL_READ_BUSY`。该上限只约束一次 HTTP 读取，不更改引擎期限、查询生命周期、结果上限、授权或进程门禁。诊断和任务选材仍使用严格的 `requireCurrentFacts`，不把与当前事实不一致的检查结果用于消费。

最终 JAR 的 HTTP 驱动额外对同一异步查询并发执行 GET、分页、同步重放和异步重放，要求均为 200，且查询登记和分析进程各只增加一条。它覆盖实际并发链路，可控核心回归独立保证指定窗口确实发生状态变化。实际终态、次数和产物摘要见 alpha.55 QA；本研究不证明完整三平台发行验收或整个计划完成。
