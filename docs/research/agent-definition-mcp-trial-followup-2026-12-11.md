# 固定 MCP 职责试运行的后续研究

日期为 2026-12-11。本记录补充 alpha.71 的会话收尾、等待失败和发布验证依据。研究与驱动编写本身不证明功能验收通过，运行结果须绑定实际源码、生产 Web 和最终 JAR。

## 固定来源与采用范围

本轮完整读取 AutoGen 提交 `8390985108cb1e3881f5f7297765758d8ad2540c` 的下列三份源文件。

| 源文件 | UTF-8 字节数 | SHA-256 |
| --- | --- | --- |
| [`_session.py`](https://raw.githubusercontent.com/microsoft/autogen/8390985108cb1e3881f5f7297765758d8ad2540c/python/packages/autogen-ext/src/autogen_ext/tools/mcp/_session.py) | 2971 | `d4c7e3b3dae9b792f767635d5a52a46bac22b666215c30ebeabb83fa6c35fd60` |
| [`_actor.py`](https://raw.githubusercontent.com/microsoft/autogen/8390985108cb1e3881f5f7297765758d8ad2540c/python/packages/autogen-ext/src/autogen_ext/tools/mcp/_actor.py) | 12346 | `ad1c659e2139060c53bc80a1fccda07bdb285014f3535080023f747fcbe40e89` |
| [`_workbench.py`](https://raw.githubusercontent.com/microsoft/autogen/8390985108cb1e3881f5f7297765758d8ad2540c/python/packages/autogen-ext/src/autogen_ext/tools/mcp/_workbench.py) | 21457 | `fa06069fed60c078ed337dab860b89d169d92d870ae5ce8beda8ca5ec4467a57` |

`McpSessionActor.close()` 在收到 shutdown 回执后继续等待原 actor task，使 session 上下文完成退出。actor 外层失败会排空队列，并向未完成 future 传递异常。`McpWorkbench.call_tool()` 将取消关联到原结果 future。这些行为用于核查本项目的调用方等待、Worker 回调和传输收尾。实际采纳为验收驱动分别核对原操作回执、原进程身份和最终会话停止，并在失败时保存等待中的原始记录。未复制上游实现。

AutoGen 没有提供本项目的持久固定动作账本、根累计预算和 UNKNOWN 恢复证明。其将部分传输异常转换为工具业务错误的处理不能作为本项目的副作用结论。原有 OpenMausBot 职责与授权边界，以及 orca 写事务内重读执行身份、精确进程 incarnation 的采用范围继续按[原来源清单](agent-definition-mcp-trial-sources-2026-12-10.json)保存。本轮完整读取原清单中的四份文件，并重新取得 orca 固定进程身份文件，摘要与原清单一致。

## 原提交 CI 核验

远端 `main` 在本次核验时为 `0232ae70bff5cc8ac4ead32500a4058ee3a063e8`。该 alpha.70 提交的 [Run 48506554085](https://github.com/lihe-he/multi-agent/actions/runs/48506554085) 已结束。

| 平台 | 原 job | 实际观察 |
| --- | --- | --- |
| Ubuntu | `149013815788` | 59 个步骤中，仅正常平台条件步骤跳过，其余成功 |
| macOS | `149013816358` | 59 个步骤中，仅正常平台条件步骤跳过，其余成功 |
| Windows | `149013816345` | Core package、职责 Markdown 和生产 UI 成功，第 33 步原生终端控制取消，后续发行步骤跳过 |

Windows 注解报告达到 `1h50m0s` job 上限。首次匿名 REST 请求受 403 限制，先从公开 job HTML 的 `data-name`、`data-number` 和 `data-conclusion` 核对原提交。随后通过本机 Git 凭据服务在内存认证，成功取得准确 job 的原始日志，387817 字节，SHA-256 为 `9a0c3bb760ab4d6b851f886ddf3eea3407a1a6cc38456fb65ff4a425bc461801`，保存在 `.runtime/alpha71-final-validation/previous-windows-job-log/job.log`。

原 Windows 作业在 UTC 08:38:45 启动，核心步骤用时 71 分 16 秒，完整 UI 用时 10 分 37 秒。终端 UI 驱动在 10:28:18.1327583 才启动，10:28:27.509 已通过生产 Web、JAR 与真实 Worker 的认证检查，10:28:45.910 记录取消，恰逢整个作业的 110 分钟上限。该记录支持总作业期限耗尽，终端 UI 本身只获得约 28 秒运行时间。后续 Windows 桌面与发行步骤跳过，独立终端行为仍需在新提交中验证。

alpha.71 将 Windows 的总 CI 预算调整为 180 分钟，Ubuntu 与 macOS 继续使用 110 分钟。原 Ubuntu 全程 36 分 56 秒，macOS 全程 69 分 41 秒，当前没有同样的总期限耗尽证据。这个调整保留工具、进程、模型与测试夹具原有期限。新增 HTTP/STDIO 验收的完整耗时及 Windows 剩余发行步骤仍以新提交的实际终态为准，180 分钟是本次交付选择。[原 CI 回执](../qa/alpha70-ci-0232ae7.json)

本轮还逐字符核验本地及固定远端提交的 SQLite 版本、官方 Actions 标识和 Git 子命令，确认原字符合法，当前 SQLite POM 在 Maven Central 返回 HTTP 200。显示层的替换文本没有作为修改依赖的依据。

## 新增验收驱动

`tools/agent-definition-mcp-trial-smoke.mjs` 已实现完整运行流程，复用既有 Java 运行时选择、隔离子进程环境与原 PID/出生时间探针。驱动使用同一最终 JAR 和冻结生产 Web，贯通普通样例、任务详情明确重新授权、v4 候选选择、预览、真实试运行、全选原回执覆盖和明确发布。HTTP 使用两个不同且明确确认的固定 echo 动作，STDIO 使用一个固定 echo 动作，并在原响应返回前独立核对实际 PID、出生时间和账本来源。原 Markdown 驱动继续承担其已有兼容范围。

驱动在 1440px 与 430px 页面执行对应场景，再自然停止核心并使用同一 SQLite 数据目录启动新核心，重新读取原预算、试运行和发布回执，重新打开生产 Web 中的原记录。浏览器记录恢复期间只读取原数据，实际服务调用计数与模型请求计数必须保持一致。普通样例和职责试运行各有 240 秒收尾期限，固定工具动作仍使用原本次确认的 20000 毫秒超时。

运行前需要当前 `package.json` 版本对应的核心 JAR、同源码生产 Web、带有 `javac` 的 Java 21 或更高版本、Node.js、Git，以及已安装的 Web Playwright 依赖和浏览器。默认读取 `web/dist`，也可通过 `WORKBENCH_MCP_TRIAL_WEB_DIST` 指向冻结产物目录。Windows 默认使用 Edge，`PLAYWRIGHT_CHANNEL` 可显式选择已安装的浏览器。仓库根目录执行 `node tools/agent-definition-mcp-trial-smoke.mjs` 后，证据保存在独立 `.runtime/agent-definition-mcp-trial-*/reports` 目录。

`inputs.json` 固定驱动、核心源码、Web 源码、五份版本清单、JAR 和生产 Web 的字节摘要。场景证据保留原预览、启动请求、每项原操作、STDIO 进程事实与发布回执。`api-transcript.json` 记录核心读写请求，`receipt.json` 汇总检查、自然退出、原进程身份核验和失败原因，`output-manifest.json` 对最终保存的证据文件计算 SHA-256。运行中输入变化、强制清理、停止未确认或检查失败均不能得到通过结论。

首次最终 JAR 的 HTTP/STDIO 生产浏览器验收已完成，19/19 检查通过。HTTP 两项和 STDIO 一项固定动作分别发布正式 v1，同 SQLite 重启后原预算、试运行、来源摘要、职责与历史回执可读，模型和工具调用数保持。两次核心自然退出，58 个原进程身份均确认停止。原输出清单的 54 份文件已逐项核对摘要。[首次 MCP QA](../qa/alpha71-mcp-trial-win32.json)

同一 JAR 的 Markdown HTTP 兼容验收为 24/24，两次核心自然退出。审查这批与 alpha.67 的真实回执时，发现前端成功子任务解析额外要求 taskId，而原后端证据结构允许该字段缺省。已允许字段缺省，继续拒绝显式错误的任务编号，并保留其他来源校验。修正后的解析核对了两批 26 条原试运行、6 条补全正确编号和 6 条显式错误编号的变体，均符合预期。最终生产 Web 完整 729/729、同一 Web 与最终 JAR 的 MCP 19/19、原协议集成 41/41 均通过。两次原集成总等待超时、各自实际进展和两个复杂场景的 240 秒期限选择分别记录。[最终发布 QA](../qa/alpha71-release-win32.json)

该驱动覆盖本机确定性协议链路。外部模型业务适用性、自然反向资源环、长期负载和三端实际发行仍按主计划分别验收。准确通过数、原失败和平台限制以驱动生成的 `receipt.json` 为准。
