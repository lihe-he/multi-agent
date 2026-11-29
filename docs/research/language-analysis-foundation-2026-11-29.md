# 语言分析基础：开源来源与边界

日期：2026-11-29。本文支持 Java compiler runtime 打包准备与私有 TypeScript worker；不表示符号检索产品入口、操作系统隔离或 M1 已交付。

先读取仓库已固定的 TypeScript 5.7.2 分发源码，独审据其调用链发现两项真实语义缺陷，再追加固定预期回归和修复；另从官方开源仓库取得标签对应提交并下载下列原始文件复核。没有执行下载的源码或增加运行时依赖，也没有运行上游测试。

| 固定来源 | 实际读取身份 | 本项目取舍 |
| --- | --- | --- |
| [TypeScript `navigateTo.ts`](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/services/navigateTo.ts)，`v5.7.2`，提交 `d701d908d534e68cfab24b6df15539014ac348a3` | 7,961 bytes；SHA-256 `31fcaf726ff97fc59b828779e803e9f6851e54913b023f1f813392fe07a81dae` | `excludeLibFiles` 同时按路径排除 node_modules，不能代表宿主授予的 SOURCE 范围。worker 保留引擎排序和绑定，再按明确的 SOURCE 角色投影，之后检查结果预算，避免标准库匹配先占额度。导航返回的整声明跨度还需在同一 Program 中以精确 AST 声明和 checker 身份映射到名称跨度。 |
| [TypeScript `findAllReferences.ts`](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/services/findAllReferences.ts)，同一固定提交 | 138,142 bytes；SHA-256 `346dd7e8548a1b47d4dc1154435bf52db89be1d6d059de364ea25b5914feba83` | 使用点查询可能不附 `isDefinition`；该标记又与查询起点有关，不能直接充当每个结果组的最终声明身份。worker 在同一 Program 内按 AST 名称跨度及该组 checker symbol 验证 merged/overload 的全部声明；shorthand 属性的声明不能吞掉对另一词法符号的引用。原引擎标记保留为独立字段。未复制上游内部实现，仍调用固定版本 Language Service。 |
| [OpenJDK `jdk.compiler` 模块描述](https://github.com/openjdk/jdk21u/blob/ba94eace682733f66e623c089bcafcf4a1b8e39c/src/jdk.compiler/share/classes/module-info.java)，`jdk-21.0.13+9` 解引用提交 `ba94eace682733f66e623c089bcafcf4a1b8e39c` | 14,603 bytes；SHA-256 `4fce0eed7e292ff6aca10a837453265f4dcfb3f1c5d70d10204b033e7d1607b8` | 模块声明包含 compiler provider、公开 Tree API 与 ZIP filesystem 依赖。打包显式保留 compiler/zipfs，并让实际候选 image 解析、分析固定 Java 21 源码、读取固定 JAR，核验一次真实方法绑定；不以模块名常量或非空 ToolProvider 替代真实探测。 |

标签通过 `git ls-remote` 获取，OpenJDK 标签对象为 `10a4adb7b3e073d5f8e4369914af82f9130e69c0`。下载回执、原字节与标签观察保留在 `.runtime/alpha34-language-research-01/`。上游 tag/source 身份不是本机安装 JDK 的完整供应链证明，也不证明其全部 native loader 输入未被替换。

## 当前实现的取舍

TypeScript 只在固定可信 compiler 的无 ambient Node VM 中分析已捕获文本，不执行项目源码，不读项目 tsconfig、package、插件或 cwd。该 VM 不是执行任意 JavaScript 的安全沙箱。完整输入授权、独立标准库 pin、可信运行时分发、硬超时、进程树回收、网络/文件系统约束和发布时复核仍应由后续 supervisor 实现。

对未捕获依赖、编译错误、未分析源码和调用者声明的不完整范围，响应保留覆盖限制。失败、超限与无法确认的名称映射不返回“完整范围没有匹配”。独立提供的内容摘要只证明自洽，不能代替项目权限或独立分发来源。

Java runtime 准备是可信仓库与可信 JDK 下的构建步骤，不是敌对工作区沙箱。候选通过后先归档旧 image，再发布新 image；两次 rename 不构成整体原子切换。异常候选与旧 image 保留，恢复失败需依据回执处理，不声称所有崩溃均可自动恢复。

接口及未实现项目见[私有语言分析契约](../language-analysis-worker-contract.md)。准确执行、首次失败、修复及 CI 状态以[实施记录](../implementation-status.md)为准。
