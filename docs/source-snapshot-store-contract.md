# 私有 SOURCE 快照元数据存储契约

日期：2026-11-30；工作区版本 `0.2.0-alpha.36`。这是语言分析输入链的持久化基础，尚未接入实际 SOURCE 捕获、对象库或产品查询入口。测试及准确提交 CI 状态见[本轮回执](qa/alpha36-source-store-win32.json)。

## 存储与状态

`ExecutionStore` schema 由 13 升至 14。`source_captures`、`source_snapshots` 使用专用表，不通过通用 `entities` 接口公布。建表、索引及 `user_version` 在同一初始化事务提交；开启外键后，snapshot 的 capture、预留 snapshot、task 和 authority 身份通过复合外键关联。

`beginSourceCapture` 只预留两个唯一 UUID、taskId 和 authorityDigest，不要求最终 manifest，也不存源码。初始 capture 为 `CAPTURING/revision=0`，同一 capture 或预留 snapshot 冲突返回 false，不替换已有记录。该操作不证明实际任务、执行者或权限存在。

| 对象 | 允许的状态变化 | 同一事务中的动作 |
| --- | --- | --- |
| capture | `CAPTURING → PREPARED` | 按 captureId、预留 snapshotId、taskId、revision、state、authorityDigest 的 SQL CAS；插入 snapshot；追加 `SOURCE_SNAPSHOT_PREPARED` 事件 |
| capture | `CAPTURING → REJECTED/FAILED/UNKNOWN` | 按 captureId、taskId、revision、state、authorityDigest 的 SQL CAS |
| snapshot | `PREPARED → INVALIDATED/CORRUPT/DELETED` | 按 snapshotId、taskId、revision、authorityDigest 的 SQL CAS；追加对应审计事件 |

CAS 未命中不发布 snapshot 或事件；已结束的 capture、snapshot 不能恢复原状态。成功写入递增 revision。终态不能用于自动重放原捕获；目前也没有启动恢复器将遗留 `CAPTURING` 自动归类。

`prepareSourceSnapshot` 在 SQL 写入前校验 manifest、coverage 与摘要。capture 更新、snapshot 插入、事件任一步抛异常均显式回滚整个事务，存储封闭新写入并返回 503；只有 `commit()` 正常返回才交付成功。提交异常后的 UUID 核对与恢复仍由未来捕获服务负责，不自动重试文件读取。该事务不覆盖尚未实现的外置对象文件。

## manifest v1

以下对象均为封闭结构，未知字段或缺少字段返回 400。JSON 最大 1 MiB、嵌套最大 32 层、每个数组最多 10,000 项；拒绝重复键、多个根值、浮点、超出 signed long 的整数和孤立 UTF-16 代理项。

顶层必填字段为 `schemaVersion,captureId,snapshotId,taskId,authorityDigest,workspace,scopeDigest,view,files,lookups,coverage`。`schemaVersion=1`，capture/snapshot/task/authority 必须与登记参数相同。

- `workspace` 为带标签联合：`REPOSITORY_BINDING` 仅包含 kind、bindingId、identityDigest；`TASK_WORKSPACE` 仅包含 kind、selectionKind、taskId、identityDigest，selectionKind 为 `TASK_OWNED/SELECTED`，taskId 与顶层一致。
- `view` 仅包含 protocolVersion、engine、engineVersion、optionsDigest、libraryManifestDigest，当前固定 `1/typescript/5.7.2`。这里的摘要是结构化身份，不能自行授予 compiler 或标准库信任。
- `files` 每项必填 sourceId、path、role、state、byteLength、contentSha256、objectId、reason。role 为 `SOURCE/RESOLUTION_METADATA/LIB`，sourceId 唯一，路径不区分大小写去重；不接受正文、text 或其他 payload 字段。
- `CAPTURED` 文件的 reason 必须为 null，byteLength 为非负整数且不超过 2 MiB，contentSha256 为小写 SHA-256，objectId 必须严格等于 `sha256:` 加该摘要。所有已捕获文件合计不超过 16 MiB。
- `OMITTED` 文件的 byteLength/contentSha256/objectId 必须为 null，reason 必须为 `FILE_LIMIT/BYTE_LIMIT/UNSUPPORTED_FILE_TYPE/EXCLUDED_SENSITIVE/CHANGED_DURING_CAPTURE/SYMLINK_OR_REPARSE/SPECIAL_FILE/UNSUPPORTED_ENCODING/UNREADABLE/PATH_COLLISION` 之一。

相对路径使用 `/` 分隔，不允许绝对路径、反斜杠、冒号、控制字符、空组件、`.`、`..` 或 `.git` 组件；最大 1,024 个 UTF-16 code units。该路径门禁不执行文件系统规范化、符号链接检查或权限校验。

## lookup 与覆盖

lookup 每项必填 path、role、required、status、sourceId，按折叠后的 path 加 role 去重，并与 files 交叉验证：

- `FOUND` 必须引用对应 `CAPTURED` 文件的 sourceId，精确 path/role 相同。
- `MISSING` 的 sourceId 必须为 null，files 中不能有同 path/role 的记录。
- `OMITTED` 必须引用对应 `OMITTED` 文件的 sourceId，精确 path/role 相同。

因此已经捕获的文件不能同时被 lookup 记为不存在或遗漏；遗漏 lookup 也不能丢失具体文件及原因。required=true 的非 FOUND lookup 阻止 dependencyClosureComplete。

coverage 的封闭字段为 `schemaVersion,status,universe,scopeDigest,candidateCount,capturedCount,omissionCount,enumerationComplete,sourceSetComplete,dependencyClosureComplete,gaps`。schemaVersion 为 1，universe 固定 `EFFECTIVE_AUTHORIZED_SCOPE`，scopeDigest 与 manifest 一致。candidateCount 等于 files 项数，capturedCount 等于 CAPTURED 项数，omissionCount 等于 OMITTED 文件项数加 gaps 项数；后者计的是两类遗漏记录，不是去重后的未读文件总数。

gap 必含 path、reason、impact；reason 为上述遗漏原因，另允许 `DIRECTORY_UNREADABLE/ENUMERATION_FAILED`，impact 为 `SOURCE_SET/DEPENDENCY_CLOSURE/BOTH`。同 path/reason/impact 不重复。

`COMPLETE` 需要三个 complete 标志均 true、无 OMITTED 文件、无 gap、无 required lookup 缺失。任何枚举不完整、SOURCE/RESOLUTION_METADATA 遗漏或 SOURCE_SET gap 都不能声称源码集完整；任何文件遗漏、required lookup 缺失或 DEPENDENCY_CLOSURE gap 都不能声称闭包完整。`PARTIAL` 必须有能够由这些记录解释的不完整原因，不能只改状态文字。

这些规则只验证调用方提交的计数和内部一致性；`COMPLETE`、scopeDigest 或 universe 字样不证明授权范围已经实际完整枚举，也不赋予 READY 或完整 no-match 语义。

## canonical 字节与损坏

使用独立固定 Jackson mapper，应用 mapper 的 pretty-print 配置不能改变持久格式。canonical JSON 按 Java UTF-16 顺序排列对象键、保留数组顺序、无格式化空白；数值仅允许 signed long 整数。manifestDigest 是 canonical manifest 的确切 UTF-8 字节 SHA-256，coverage 必须与 manifest 内同名对象的 canonical 字节相同。这是本项目的 v1 格式，不声明兼容其他 canonical JSON 标准。

回读先关闭 SQL 游标，再重新验证结构、关联、摘要及持久 JSON 与 canonical JSON 的确切相等。身份列仍可信的 PREPARED manifest/coverage/digest/canonical 元数据损坏时，按原 revision 原子写 `CORRUPT` 和审计后返回 409；不修复原字节。重复读取或重开后不重复追加损坏事件；损坏审计失败时回滚并返回 503，不能伪称已经标记成功。captureId、taskId、authorityDigest、revision 或 state 身份列校验失败则直接返回 503 并封闭存储，不用不可信身份追加损坏事件。

合法的 INVALIDATED/CORRUPT/DELETED 元数据仍可能被私有回读接口返回，调用方必须检查状态；该接口不是可消费 SOURCE 的入口。

## 后续接入门禁

当前 authorityDigest 不包含可回解的宿主归属字段，不能在重启后仅凭 snapshotId 重建同一 actor。下一步必须持久保存宿主生成的 authority 引用或 envelope，并从原 operation 重解算 task、AgentRun、根执行尝试、dispatchAction、ACTIVE Worker lease/epoch、节点、workspace 和显式 read/search 权限；禁止接受调用方自报 task/path/scope/hash 作为授权。

实际枚举、读取和对象 I/O 应在 store 锁外执行，登记前重新核对授权；对象先写入及验证，再由 DB 事务公布引用。未登记对象不能被消费。首次产品增量仅支持 ROOT_STAGE 的 API-backed Engine，其他 actor 或 CLI 在枚举前明确拒绝。已有 supervisor 必须改为消费已登记且复验的 snapshot，不能继续把任意 CapturedRequest 当成生产授权入口。

本轮没有对象读写、ROOT_STAGE 捕获、overlay、并发代次发布、统一 Catalog/API/MCP/UI、Java worker 或 OS 沙箱，因此不签署 M1/T31 完成。固定 SQLite 开源依据见[研究记录](research/source-snapshot-store-2026-11-30.md)。
