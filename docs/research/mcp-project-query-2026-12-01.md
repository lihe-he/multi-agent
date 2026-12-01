# alpha.46 MCP project query research

日期：2026-12-01。固定源码回执见 [来源清单](mcp-project-query-sources.json)；每份文件按固定 commit 下载并记录 SHA-256。

## 可复用的公开取舍

- MCP specification `tools.mdx` 把工具定义分成名称、描述、JSON Schema 和只读/破坏性等注解，并要求服务端在 `tools/call` 解析工具名和参数后返回内容或错误。工作台因此在 `tools/list` 固定申报 `project_query`，把 `requestId/query/limit` 作为唯一参数集合，并在服务端再次拒绝未知字段。
- TypeScript SDK 的 server 实现把工具定义和调用处理保持在服务端注册表内，调用前完成名称与参数路由；工作台采用同样的服务端固定路由，但把项目授权主体作为 HTTP 过滤器注入的事实，不从 MCP 参数读取 project、路径或令牌。
- Java SDK 的 schema 定义使用结构化 `CallToolResult`、内容项和错误可见边界。工作台继续以 JSON-RPC 内容文本返回现有账本视图，删除绝对 `sourcePath`，并把授权失败映射为 JSON-RPC 参数/访问错误。

## 本轮范围

本轮只把同步 `project_query` 接到 alpha.45 公共查询账本。MCP token 仍仅可访问精确 `/api/mcp/rpc/{projectId}`；过滤器投影 `PROJECT_GRANT`，服务内使用 grant 账本主体和重新解析的项目捕获主体，捕获、发布、读取前均复核 grant 与 project/binding/node 事实。RPC JSON 使用十进制精度保留解析，使 `limit` 的精确整数检查不受二进制浮点舍入影响；捕获策略摘要包含捕获目录哈希和范围摘要，不记录绝对目录。旧 `project_search` 继续作为兼容入口，不把其结果写成新账本证据。异步队列/取消基础类尚未接入该入口。

## 限制

固定源码和本地实现都只证明协议形状、参数门禁和本项目授权边界；不证明外部 MCP 服务身份、跨核心网络认证、OS 级原子文件快照或完整 M1/T31 验收。
