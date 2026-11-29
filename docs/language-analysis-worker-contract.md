# 私有语言分析与打包准备契约

日期：2026-11-29。当前文件描述内部基础，不是已经发布的 Catalog、HTTP、工具、MCP 或 UI 能力。计划书的完整语义检索、权限投影、持久代次和 M1 验收仍待实现。

## TypeScript worker

入口为 `core/src/main/resources/symbols/typescript-worker.cjs`。每个进程接受一次 stdin JSON，返回一行 JSON 后结束。启动参数明确传入可信 TypeScript 分发的绝对路径、独立 compiler SHA-256 和独立标准库 manifest SHA-256。当前仅接受 TypeScript 5.7.2；分发替换不能通过修改请求中的自报摘要取得信任。

输入包含协议版本、requestId、snapshotId、generationId、scope、已捕获 files、有效 options 和一次 query。files 提供稳定 sourceId、相对路径、SOURCE/LIB 角色、版本、SHA-256 和原文本。SOURCE 支持 `.ts`、`.tsx` 和 `.d.ts`；LIB 必须属于固定标准库清单。路径不读取实际文件系统；重复身份、大小写冲突、非法路径、重复解码 JSON 字段和非法 Unicode 均拒绝。项目 tsconfig、package、自动类型获取、插件和 emit 不在允许选项内。

固定分发身份：

- compiler：`9e2becd9f76b5b1048ff907b824c61cc164efcfbe1e3b34681c20b9adc912d3a`。
- 95 项标准库的 canonical `{byteLength,path,sha256}` manifest：`b3db88f6ecaa17dd7766c30326204777f4e1bdc69255e289abd44b1a45d8d9ac`。

`symbols` 按引擎匹配及排序取得导航候选，再投影到明确捕获的 SOURCE，之后检查结果额度。位于 node_modules 的 SOURCE 不会因路径被静默排除。结果名称范围必须来自同一 Program 的精确 AST 声明及 checker symbol；不能用字符串同名搜索或整声明范围替代。无法唯一映射的名称返回明确失败。

`definition` 和 `references` 只接受已捕获 SOURCE 上的合法 UTF-16 查询位置，结果可以指向实际参与 Program 的 SOURCE 或可信 LIB。范围为从零开始、右端不包含的 UTF-16 行/字符位置，并携带来源身份、版本与摘要。结果组保留引擎分组；symbolId/groupId 带当前 generation 身份，不声明跨代稳定。

`includeDeclaration=false` 按组的实际符号身份排除全部声明，包括 merged interface 和 overload。缺失的引擎 `isDefinition` 不等于普通引用；shorthand 也可同时定义属性并引用词法值。输出 `role` 采用同一 Program 的 AST 名称/绑定校验，原始标记另存为 `engineIsDefinition`。缺少足够身份时失败，不伪造完整引用集合。

| 状态 | 含义 |
| --- | --- |
| OK | 在请求声明的捕获范围内，相关来源参与分析且没有已知阻断诊断；不证明调用者有权授权这些文件或完整性断言真实。 |
| PARTIAL | 返回可确认的结果，同时保留编译诊断、依赖闭包/源码集不完整或相关来源不可用等限制；空结果的意义为未知覆盖。 |
| INVALID_REQUEST | 协议、内容摘要、路径、位置或允许选项校验失败。 |
| UNAVAILABLE | 固定可信引擎/标准库分发不可用或身份不符。 |
| LIMIT_REACHED | 输入、结果、诊断、输出或分析时间额度触发，结果不被解释为完整空集。 |
| FAILED | 引擎/Program 身份、精确声明映射或执行失败；语义级别为 NONE，不返回伪造分组。 |

当前代码上限为 stdin 32 MiB、单文件 2 MiB、捕获文本合计 16 MiB、10,000 文件、最多 500 结果、256 诊断、1 MiB 输出、分析时间最多 30 秒。时间检查属于协作式预算；生产 supervisor 仍必须提供硬超时、取消和进程回收。声明索引按访问文件缓存；同符号大量声明仍可能增加 checker 比较成本，尚未证明最坏负载性能。

VM 只移除固定可信 compiler 的 ambient Node 能力。项目源码仅解析/分析，不执行；此机制不是任意 JavaScript 沙箱，也不是操作系统的无外发或文件系统隔离证据。独立输入授权、可信 Node 分发与 launcher、持久快照/overlay、撤权、并发代次 publication、失效、取消和统一产品入口目前未接入。

## Java compiler runtime 准备

`tools/manage.mjs` 的 desktop package 路径调用 `tools/packaged-java-runtime.mjs`。准备步骤要求选定 Java 21 JDK，记录 release、java/javac/jlink 和完整 jmods 集合/内容身份。原模块集合中显式增加 jdk.compiler、jdk.zipfs，不依赖外部机器的 javac 来满足已打包应用分析能力。

候选 image 在唯一 operation 目录构建。实际候选 Java 进程运行固定 probe：检查 compiler、解析并分析 record 与非预览 pattern switch、从固定 JAR 读取依赖，再以 Tree API 核验精确方法绑定。缓存依赖内容身份，每次复用仍运行真实 probe；JDK 或 image 变化触发新构建。独占锁不推测 stale，不自动删除其他操作的锁。

候选验证通过后归档旧 image，再发布候选。两次 rename 之间存在固定路径空窗，不能称整体原子更新。命令失败或恢复失败保留已有字节与尽力写入的回执；磁盘故障可能阻止证据写入，不能保证所有异常都自动恢复固定路径。此准备流程不证明敌对祖先路径、native loader 或整个 JDK 供应链安全。

当前真实 Windows 验证覆盖初建、无 jlink 的缓存重探测、普通文件引起的 inventory 漂移重建和旧 image 字节保全；其他平台、强制 rename 恢复失败及完整语义产品链路不由这些结果替代。开源来源见[研究记录](research/language-analysis-foundation-2026-11-29.md)。
