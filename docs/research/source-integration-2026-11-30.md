# SOURCE 接入：固定 TypeScript 来源与设计取舍

日期：2026-11-30。研究用于 alpha.37 的 API 根阶段 SOURCE 捕获、登记与模型工具接入；不替代执行回执、跨平台验证或 M1/T31 验收。具体接口见 [SOURCE 分析契约](../source-analysis-contract.md)。

## 固定来源与本次核验

优先读取已有的官方 TypeScript 5.7.2 源码快照，再对照本项目的捕获、Registry、worker 和 Java validator 接口。原始下载记录分别保存在 `.runtime/alpha37-source-integration-prep/research/research-receipt.json` 与 `protocol-v2/research/downloads.json`；没有执行下载的上游代码或运行上游测试。

本次再次执行 `git ls-remote` 查询 `refs/tags/v5.7.2` 及 `refs/tags/v5.7.2^{}`，实际只返回标签目标 `d701d908d534e68cfab24b6df15539014ac348a3`，没有独立的解引用行。随后从该固定 SHA 的 raw URL 读取以下三份文件，逐字节比较均与已保存的标签下载相同。这里记录观察到的固定目标与文件等价性，不额外声称标签签名或 Git 对象类型已经验证。

| 固定源码 | 字节数 / SHA-256 | 直接相关的行为 |
| --- | --- | --- |
| [moduleNameResolver.ts](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/compiler/moduleNameResolver.ts) | 180,708 / `7a6199c2bbdc47b0970211fc9a721bd5cfb9ebcfd5ceb0d323d4f7aed0941e35` | `resolveModuleName` 接受 `ModuleResolutionHost` 与 resolution mode；package metadata 通过所提供的 host 读取。 |
| [program.ts](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/compiler/program.ts) | 289,371 / `2ab0fadcc071684a4c94eaa4e4ec816d1a2a04c273d509023e88e7c42ae40364` | 优先采用 `resolveModuleNameLiterals`；Program 的读取能力来自 host，并非必须使用默认磁盘 host。 |
| [types.ts](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/compiler/types.ts) | 483,489 / `6c92c8aa90fa504be784d675a88544d08c8715e37aa7e2fd5d6e98291e7c1acf` | 固定版本的 `ModuleResolutionHost` 与 mode-aware literal callback 签名，避免照搬其他版本的接口。 |

另读取官方 [Using the Compiler API](https://github.com/microsoft/TypeScript/wiki/Using-the-Compiler-API) 作为接口背景。保存副本的 SHA-256 为 `ed163af14c998fec7ff9ac20df5932f8d1cbe7a99d460320a0ffee5eb07e4ff8`，对应 `protocol-v2/research/wiki-receipt.json`；wiki 可变，不能当作固定 5.7.2 规范，其中 `ts.sys` 的磁盘示例没有被采用。

## 应用到本项目的选择

1. **把解析能力放在捕获 map 内。** worker 使用固定版本的标准 `resolveModuleName`、`resolveTypeReferenceDirective`，由自定义 host 提供 PROJECT 的已捕获 SOURCE 与 `package.json`。不手写 import、exports 或 typesVersions 的猜测规则，也不让解析器回落实际 workspace、cwd、项目 node_modules 或 `ts.sys`。
2. **metadata 与源码保持不同角色。** `package.json` 仅作为 `RESOLUTION_METADATA` 参与解析，不成为 ScriptSnapshot、根源码或符号结果；不执行 scripts、插件或配置继承。可信 LIB 使用独立命名空间，项目中同名的 `lib.es5.d.ts` 仍是 PROJECT/SOURCE。固定的 95 份 LIB 在捕获登记时已计入，不能在分析时隐式补入。
3. **保留引擎语义，同时收窄产品选项。** worker 协议可验证不同 module resolution 模式，NodeNext 的 import/require 模式也由固定 API 传递。alpha.37 宿主固定 ES2022、CommonJS、Node10、Preserve、strict=true，模型查询不开放编译选项；worker 夹具支持某种模式不等于产品已经支持项目 tsconfig。
4. **让可重解算的宿主身份决定读权限。** TypeScript 的 host 接口不提供项目权限证明。本项目从原 operation、根尝试、AgentRun、派发动作、Worker 私有 claim、有效租约、节点与实际 workspace 解算 authority；持久 digest 或模型自报路径不能代替这条来源链。文件枚举、读取和对象核验在 store 锁外，登记和最终接受前重新核验宿主事实。
5. **区分快照 UUID、分析 view 与单次查询。** manifest 登记捕获 UUID、实际对象、角色、namespace、范围与 coverage。分析 view 另以固定 options、库 manifest、排序后的捕获文件身份及原 captureCoverage 求摘要；查询、requestId、generationId、timeout 不进入 view。worker 和 Java validator 独立复算 view，查询不能偷偷扩大输入。
6. **把未知覆盖保留下来。** 当前实际捕获排除 node_modules、构建产物和敏感内容，仅捕获支持的 TypeScript 文件及 package metadata；它不证明依赖闭包。每份捕获明确保留 `DEPENDENCY_CLOSURE_UNPROVEN`，合并 coverage 因而保持 PARTIAL。分析器成功或空结果都不能把未捕获依赖提升为完整范围无匹配。

SQLite 的事务与对象文件不共享原子提交，继续采用[已有固定 SQLite 研究](source-snapshot-store-2026-11-30.md)中的选择：先写入并验证对象，再事务公布捕获、快照和审计引用；未登记对象不可消费。新增 authority/view 的持久引用仍须按原 operation 重新验证，不能用新增表把过期授权恢复为当前授权。

## 研究不证明的能力

这些来源支持标准解析器与 host 接口的取舍，不证明本项目已经正确接线；产品验证仍须覆盖真实 Engine 的模型请求、`source_symbols` 回调、登记快照消费和监管退出。文件系统检查仍使用路径及多次系统调用，不能据此声称抵抗敌意并发改名、ABA、任意 native loader 替换或构成操作系统沙箱。可信 data root、运行时和宿主账号仍是边界前提。

Java compiler runtime 的已有准备不等于 Java 分析 worker；本增量没有 Java 查询、跨并发 Prepared 的 exactly-once、overlay/代次发布、统一检索 API/MCP/UI 或完整 M1/T31 验收。测试数字、历史失败、实际平台结果及发布 SHA 由当轮 QA 与实施记录分别给出。
