# 公共符号查询的开源依据

日期：2026-12-03。先核对固定 TypeScript 实现，再复用仓库已经验证的 worker v2。上游 tag `v5.7.2` 经 `git ls-remote` 解析为 `d701d908d534e68cfab24b6df15539014ac348a3`；原文件与 HTTP 获取回执保存在 `.runtime/public-symbol-design-20261203/`，未执行下载源码。

| 固定来源 | 原文件摘要 | 采用点 |
| --- | --- | --- |
| [types.ts：IScriptSnapshot](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/services/types.ts#L192-L241) | SHA-256 `c47e3817baa2980f7c53a61131e494b1ea04f475c5934c53365a2af85852aa5c`；75,486 bytes | 快照取得后可观察内容不可变，无法提供 changeRange 时完整重解析。各文件版本使用原正文摘要。 |
| [services.ts：synchronizeHostDataWorker](https://github.com/microsoft/TypeScript/blob/d701d908d534e68cfab24b6df15539014ac348a3/src/services/services.ts#L1701-L1723) | SHA-256 `0cf7f141470a98c807d984f218c75e826b9970774919435f5a13a76b9a9e4b02`；158,709 bytes | projectVersion 未变时引擎可复用 Program，不能拿项目名称或授权版本冒充内容版本。 |

现 worker 已使用内存 ScriptSnapshot、每文件正文版本及完整 analysisViewId。公共入口继续使用这个 view 摘要与固定选项，不新增 LSIF 服务、项目插件、实时 tsconfig 或文件系统解析回退。公共 registry 另外绑定 queryId、当前 authority、固定引擎身份和名称/limit 的 queryDigest；这些权限事实不进入引擎自身缓存授权。

上游只说明引擎快照和缓存语义，不能证明本项目的授权、对象库、撤权、分页、选材或进程清理。对应实现分别通过宿主当前事实复核、独立 public proof、固定对象读取和原进程监管验证。开发中独审暴露的 UNKNOWN 降级与同名定位篡改问题分别修正并保留反例，不用开源引用代替本地证据。

交付边界为公共项目/任务符号名称查询及项目结果选材；公共 definition/references、语义排序、模型采纳和完整任务效率仍按计划后续实施。协议见[公共符号查询约定](../public-symbol-query-contract.md)。
