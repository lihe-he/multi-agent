# 实施与验收记录

产品基线为多 Agent 智能研发工作台计划书 1.2。本文记录实现和实际验证范围，更新日期为 2026-12-31。[计划书](./多Agent智能研发工作台计划书.md)

## alpha.115 原生终端发布背压

原始字节落盘后，读取线程等待有界队列腾出空位。已保存与已发布的字节数相等、读取与发布线程结束、原生 EOF 和各项清理结果均确认后，终端才可报告完整输出。发布失败时保留可保存的尾部及未确认状态。[终端输出约定](terminal-contract.md#输出与结束)

在相同的五个回归场景中，旧实现有四项因队列满后提前停止而写入失败，另一次在字节计数不一致时返回了 `EXITED`。新实现定向回归 133 项通过。Windows 首批扩展验证只完成 7 项就触发 4 GiB 可用内存保护。第二批使用相同 400 份输入和相同测试范围，294 项通过、1 项条件跳过。Linux 完整核心通过 2,818 项、条件跳过 30 项，其中必需沙箱 25 项全部通过。两端最终 JAR 各通过 51 项任务协议、11 项文件版本、13 项仓库整合和 4 项终端 HTTP 检查。Linux 另通过独立核心启动和 10 项原生预览检查。Windows 生产网页通过 943 项。[验证记录](qa/alpha115-terminal-backpressure.json)

双项目混合负载持续 1,214.067 秒。原生终端、验证命令、两个 TypeScript 查询客户端和八路活动读取并行运行。35,004 份原始片段、已发布引用与 35,005 个 HTTP 帧逐项核对，最终游标为 7,122,049 字节，尾帧为空。14,401 条持久活动与实时读取逐条相同。173 次符号查询均返回部分覆盖。独立复核 27 项通过。有效负载期间最低可用内存约 5.21 GiB，收尾与首次 Windows 验证重叠时独立采样最低约 3.99 GiB。

| 验证任务操作 | HTTP 回应 | 界面首次反馈 | 原进程停止 |
| --- | ---: | ---: | ---: |
| 暂停 | 5.912 毫秒 | 77.402 毫秒 | 1,073.459 毫秒 |
| 取消 | 5.370 毫秒 | 122.190 毫秒 | 1,130.934 毫秒 |

终端 STOP 授权和派发各一次。请求后约 2.345 秒封存原始输出，核心再用 155.111 秒确认完整性，最后 HTTP 续读用时 2.888 秒。满队列等待和中断由原生适配器用例覆盖，长测期间的队列峰值未采样。Worker 的输出回调与控制授权共用顺序锁，仍需核对回调长期停滞时的控制响应。

队列满时的限流和唤醒参考 NATS JetStream 消费者的待确认上限与 OpenJDK 的定时入队。[NATS JetStream](https://github.com/nats-io/nats-server/blob/240e9a41ee009fdc83a845d374bc0ce2139b8942/server/consumer.go#L3591) · [OpenJDK ArrayBlockingQueue](https://github.com/openjdk/jdk21u/blob/ba94eace682733f66e623c089bcafcf4a1b8e39c/src/java.base/share/classes/java/util/concurrent/ArrayBlockingQueue.java#L385)

alpha.114 的 Ubuntu 与 macOS Intel 作业成功。Windows 网页测试 942 项通过、1 项超时。浏览器追踪显示任务详情样式文件 `resource-diagnostics-Cvj2Rj_V.css` 请求出现 `ERR_NO_BUFFER_SPACE`，页面显示加载失败，等待“验证与审查”按钮超时。[Windows 作业](https://github.com/lihe-he/multi-agent/actions/runs/52883347734/job/163717210390)

## alpha.114 终端输出定位与共享数据锁

核心利用已有的偏移索引定位终端输出，逐段发布和读取的文件核验在共享数据锁外完成。返回或写入前重新检查原任务、执行、派发、Worker 和 epoch。任务事件与四类历史分页只查任务行是否存在，保留找不到任务、游标无效及存储故障的错误行为。[终端输出约定](terminal-contract.md#输出与结束)

旧查询在 512 条 SQLite 指令预算内有两项报错，改用偏移索引后该批定向回归 107 项通过。旧历史入口的 29 项测试中有 16 项失败。最终候选的 400 份核心输入经逐项核对，九类定向回归 156/156 通过。Windows 扩展回归通过 289 项、条件跳过 1 项，Linux 完整核心通过 2,813 项、条件跳过 30 项，生产网页 943/943 通过。[验证记录](qa/alpha114-terminal-mixed-load.json)

Windows 与 Linux 最终 JAR 各通过 51 项任务协议、11 项文件版本、13 项仓库整合及 4 项终端 HTTP 检查。Linux 另通过 25 项必需沙箱检查、独立核心启动和 10 项原生预览检查。首次网页验证缺少完整回执，第二次核对了 173 份源输入与 49 份生产资产。

双项目混合负载同时运行原生终端、验证命令、TypeScript 符号查询和八路事件读取。第 1 次出现 66 段、18,909 字节的发布缺口。第 2 次核对了全部 4,530 段，界面计时选择器遗漏“正在暂停”和“正在取消”，首次中间反馈耗时无法确定。修正选择器后，第 3 次短时试跑持续 243.220 秒，27 项检查全部通过。7,160 段共 2,040,691 字节与 7,161 个 HTTP 帧逐项相符。

第 4 次实际测量 1,241.058 秒。暂停和取消的 HTTP 回应、界面反馈与原验证进程停止均在目标内。原终端在发布队列达到 64 项后提前停止，落盘 19,991 段，发布 19,925 段，缺口为 28,077 字节，收尾为 `UNKNOWN / UNCONFIRMED`。27 项检查中 9 项失败，20 分钟验收通过次数为零。36 次符号查询均返回部分覆盖。M3 继续核对队列积压、完整续读和实际停止时间。

索引定位与回归参考 SQLite 的倒序索引遍历及排序测试。JFR 采样用于定位共享锁等待，记录的是等待方取得锁的延迟，持锁线程的 CPU 时间尚未测得。[SQLite 索引遍历](https://github.com/sqlite/sqlite/blob/8ed5e7365e6f12f427910188bbf6b254daad2ef6/src/wherecode.c) · [排序回归](https://github.com/sqlite/sqlite/blob/8ed5e7365e6f12f427910188bbf6b254daad2ef6/test/orderby2.test) · [OpenJDK JFR](https://github.com/openjdk/jdk21u/blob/ba94eace682733f66e623c089bcafcf4a1b8e39c/src/jdk.jfr/share/classes/jdk/jfr/internal/dcmd/DCmdStart.java)

alpha.113 的 Ubuntu 与 Windows 作业成功，macOS Intel 在 110 分钟上限处被取消。alpha.114 将 macOS Intel 作业上限调到 180 分钟，Windows 为 180 分钟，Ubuntu 为 110 分钟。[alpha.113 CI](https://github.com/lihe-he/multi-agent/actions/runs/52730060692)

## alpha.113 回调执行与终端归档核验

Worker RPC 回调使用独立的可复用平台线程。JDK 21 的两个虚拟线程载体被业务调用占用时，回调仍可执行。终端结束的完整归档核验移到共享数据锁外，保存结果前重新检查根执行、派发来源、epoch、完整 owner、输出尾游标、fence 与收尾状态。重复结束保留原回执。[验证记录](qa/alpha113-worker-rpc-and-terminal-archive.json)

原回调实现新增回归明确超时，原归档实现新增回归明确阻塞独立持久事件。最终定向核心 65/65 通过，覆盖并发尾部推进、执行与派发身份变化、真实根执行结束、核心重开、相同及冲突结束、磁盘 owner 改动和调用方修改结束参数。Linux 完整核心通过 2,742 项、条件跳过 30 项，25 项必需沙箱检查通过。生产网页 943/943 通过，173 份源输入与 49 份资产逐项核对一致。中间一批两个幂等断言因内存 Long 与 SQLite 回读 Integer 的类型差异失败，调整为比较持久化回读后通过，原失败保留。

混合负载继续保留失败。依赖目录使用 junction 的试验在 SOURCE 准备时被拒，改为声明同一编译器及 95 份库的物理路径。原查询词在 160 份文件中命中 3,840 个符号，超过产品最多 500 项的限制，随后改用实际命中 413 项且涉及全部 160 份文件的固定词。该批仍在并发准备期间出现发布积压，已发布前缀为 1,066 段、317,206 字节，另外 66 段、19,955 字节已完整落盘。原终端命令以 UNKNOWN 收尾，触发 WORKER_COMMAND_STOP_UNKNOWN，使共享 Worker 领取失效。归档收尾核验已在锁外执行，线程快照中的逐段路径核验与提交仍持有共享数据锁。20 分钟混合负载通过次数为零。

Linux 完整核心的一批执行因 Docker Desktop 后端退出中断，恢复盘中有 2,305 项测试、零失败与错误，缺少原批次完整退出回执。原容器退出码为 137，OOMKilled 为 false。原日志、回执和 XML 已收存，新批次使用相同 398 份核心输入完成全量验证。Windows 回调单独候选的 16 类基线通过 182 项、条件跳过 1 项，最终双修复候选的验证独立记录。

## alpha.112 SOURCE 目录身份核验开销

完整祖先链在核验前后分别解析末级真实路径，每级继续核对无跟随属性、原目录键及 Windows 原生身份。部分列表与乱序列表沿用独立目录核验。新增四项回归覆盖键格式、同名替换、部分与乱序列表，以及真实符号链接或 Windows junction 替换。[目录身份核验](source-analysis-contract.md#目录身份核验)

七级目录链的三组交替 JVM 实测，每组各执行 20 次真实核验，alpha.111 的单组中位耗时为 23.78、25.95、24.67 毫秒，最终候选生产类为 13.84、12.56、14.94 毫秒。Windows 定向核心通过 549 项、条件跳过 4 项，Linux 完整核心通过 2,725 项、条件跳过 30 项，生产网页通过 943/943。两端最终 JAR 各通过 51 项任务协议、11 项文件版本和 13 项仓库整合检查，Linux 独立核心启动及 10 项原生预览检查通过。参考固定版本的 OpenJDK Windows 路径解析与 k6 持续负载实现。[验证记录](qa/alpha112-source-directory-verification.json)

Windows 扩展回归保留三批失败。C 盘默认临时目录的可用空间约为 3.7%，触发现有 5% 任务创建门槛。最终批次使用 D 盘专属临时目录。根 Worker 完整任务的 60 秒测试等待在 alpha.111 与候选版均超时，候选现场曾完成实施、验证和审查。Windows 测试等待调整为 180 秒后，该用例在约 85.67 秒内完成全部断言。中间一批语言分析用例还返回 TIMED_OUT，与预期 FAILED 不符，最终回归已通过该用例。必要验证命令执行上限为 15 分钟，现场准备要求至少 2 GB 可用空间及 5% 空闲比例。

上一版 alpha.111 的原提交已完成 Ubuntu、Windows 与 macOS Intel 三端 CI，全部成功。原生 macOS arm64 发行继续验收。[CI 原始结果](https://github.com/lihe-he/multi-agent/actions/runs/52669514628)

混合负载的两次准备试验均失败。原单项目 160 份 TypeScript 文件的任务准备超过 180 秒，尚未进入测量。随后将任务项目与符号查询项目分开，原生终端输出期间并发准备两项任务，终端结束描述显示落盘 756 段、215,661 字节，已发布 691 段、196,852 字节，完整性为待核对。共享 Worker 失去会话，三项任务保留 UNKNOWN。直接原因继续调查，本版长期负载通过次数为零。该试验的收尾脚本在终端控制返回 409 后遗漏核心关闭，随后按原 PID 与出生时间结束本轮核心，四个原进程身份均已核验退出。单项目准备开销、终端输出发布和长期混合负载继续验收。

## alpha.111 任务详情恢复与有界续读

任务详情接入已有页面轮询，离开页面时取消在途读取，同一页面恢复后沿已确认游标继续读取，保留筛选和最近 500 条活动。同批读取任一失败会取消其余请求，保留原状态并显示原因。先在 alpha.110 复现四项回归失败，修正后两种屏宽的 15 项定向检查通过，最终生产网页通过 943/943。[读取约定](task-dispatch-contract.md#任务详情读取与恢复)

Windows 定向核心通过 376 项，Linux 完整核心通过 2,721 项、条件跳过 30 项，含 25 项必需沙箱检查。两端最终 JAR 各通过 51 项任务协议、11 项文件版本和 13 项仓库整合检查，Linux 独立核心启动与 10 项原生预览检查通过。707 个归档条目逐项核对，511 个生产类一致，生成的 Maven 属性仅存在换行格式差异。[验证记录](qa/alpha111-task-recovery.json)

本机负载使用 i9-14900HX、约 32 GiB 内存，JVM 活跃处理器与虚拟线程调度并行度均设为 2。在已结束协议试验的数据库副本中追加 20,000 条持久活动，详情按 200 条一页完成 101 页追赶。8 路客户端在约 5 秒内完成 5,502 次读取，p95 约 13.15 毫秒。等待输入任务取消的 HTTP 回执约 42.36 毫秒、界面约 965.22 毫秒。原证据、预算和 136 条模型请求记录逐项核对一致。长期索引、生成、终端及日志混合负载，以及实际写入任务的停止时间继续验收。

三次原生返回缓存实验保留原失败记录，其中一次初始任务定位已修正，后两次观察到浏览器缓存淘汰。1440 像素下曾恢复原文档一次。缓存淘汰后的重入、在途读取与窄屏连续恢复、操作系统休眠和核心重启继续核对。开源参考固定为 TanStack Query 的焦点与联网状态管理实现，实际代码复用现有轮询工具。alpha.109 的 Ubuntu 与 Windows CI 已成功，macOS 作业保留容量不足的取消终态。CI 并发组加入提交 SHA，每个版本独立保留作业，准确提交的三端 CI 与 macOS arm64 发行仍待验收。[参考源码与实验范围](qa/alpha111-task-recovery.json)

## alpha.110 重新验证后的历史对照

同一任务重新验证后，必要检查可以对照此前执行的基线。核心分别核对原执行、派发、写入租约和 Worker 命令回执，命令、文件版本与已记录环境一致的相反结果沿用根任务的两次追加上限。详情与导出保留每份原始输出、执行编号和追加记录，历史失败继续参与必要验收。[对照与复现约定](task-dispatch-contract.md#有限复现)

本版先用两项失败回归复现历史对照和追加复现缺失，修正后 Windows 定向核心通过 376 项，Linux 完整核心通过 2,721 项、条件跳过 30 项，含 25 项必需沙箱检查。生产网页通过 935/935，Windows 和 Linux 实包各通过 51 项任务协议、11 项文件版本和 13 项仓库整合检查；Linux 独立桌面和 10 项原生预览通过。Windows 同库两次重启后，430 和 1440 像素页面中的六份对照、两条追加记录、预算和导出保持一致。构建归档的 707 个条目逐项核对，511 个生产类一致，生成的 Maven 属性仅存在换行格式差异。[验证记录](qa/alpha110-verification-history.json)

首次冻结校验发现独立 Git 检出的 316 个核心输入和 133 个网页输入与发布目录的换行格式不同。原记录保留，最终构建和网页回归使用发布目录原始字节重新执行。alpha.109 的 macOS 作业因 GitHub 托管 arm64 运行器容量不足，在首个步骤执行前取消；本版 CI 使用官方支持的 `macos-15-intel`，验证范围为 macOS 15 x64，原生 arm64 另行验收。新提交保留正在运行的同分支验证，后续作业排队执行。依赖、测试数据、外部服务的完整环境固定和真实供应商质量继续验收。

## alpha.109 同版检查的有限复现

同一次执行中的必要检查在相同文件版本、命令及已记录环境下出现相反结果时，最多追加两次复现。每次追加记录原检查、相反结果、序号、文件版本和命令耗时。准备意图按根任务、命令和版本持久计数，组合验证继承原任务归属，取消和未知尝试保留已用次数。必要验收继续核对原始检查和同版本历史失败。[有限复现约定](task-dispatch-contract.md#有限复现)

Linux 核心通过 2,714 项，条件跳过 30 项，含 25 项必需沙箱检查。Windows 定向通过 369 项。生产网页通过 933/933，在独立副本执行后逐文件核对当前源文件和构建资源。两端最终实包各通过 50 项任务协议、11 项文件版本和 13 项仓库整合检查，Linux 独立桌面及 10 项原生预览检查通过。最终 Windows 包的独立账本检查通过 14 项，覆盖组合验证的根计数、取消与准备意图、不同版本和根任务、数据库重开及必要检查选择。两端 707 个归档条目逐项核对，706 项字节一致，Maven 生成属性文件的换行格式有差异，三项属性值一致。[构建与验证记录](qa/alpha109-verification-reproductions.json)

Windows 同一数据库重启两次，在 430 和 1440 像素下逐条打开六份原始检查与两条追加说明，原任务、证据、操作、预算、事件与两份导出保持一致。五条同执行对照保留同版不一致结论，一条重新验证后的跨执行对照保持待核对。首轮重启探针误将待核对项也要求绑定基线编号，修正断言后两次重启通过，首轮记录保留。alpha.108 准确提交 `731df40` 的 Ubuntu、Windows 和 macOS CI 均已成功。[上一版 CI](https://github.com/lihe-he/multi-agent/actions/runs/52524803224)

首次扩展构建的重启测试使用了错误的存储构造入口，修正后回归通过。首轮实包协议夹具请求重新验证后遗漏恢复步骤，原任务按约定保持暂停；补齐现有操作顺序后完整协议通过 50 项。原始失败与两条追加结果保留。模型协议使用本机确定性服务，依赖、测试数据与外部服务的完整环境固定及真实供应商质量继续验收。

## alpha.108 基线失败与本次结果对照

必要验证逐条对应原命令的基线回执，对照文件版本、执行节点、仓库绑定及已记录的系统和 Java 环境。界面可以展开原始输出与检查时间，分别标明相同失败、失败变化、可能新增回归、同版结果不一致和环境变化。回执缺失、失效或无法绑定时保留待核对状态。[对照约定](task-dispatch-contract.md#基线对照)

实包任务同时保留一项原有失败和一项修改后失败，两次修复后的六条检查逐项关联原件。原任务保持等待处理。自动有限复现、依赖和测试数据的完整环境固定继续实施。[构建、原始失败与重启验证](qa/alpha108-baseline-comparison.json)

Linux 核心通过 2,699 项，条件跳过 30 项，含 25 项必需沙箱检查。Windows 定向通过 354 项。生产网页通过 926/926。两端最终实包各通过 49 项任务协议、11 项文件版本和 13 项仓库整合检查，Linux 独立桌面与 10 项原生预览检查通过。Windows 原任务数据库重启两次，在 430 和 1440 像素下逐条查看六份对照，原任务、证据、预算和两份导出一致。

首次 Windows 协议测试在创建独立审查副本时返回 Worker 未知结果。随后对原现场连续创建五份副本成功，31 个原文件保持一致，直接原因仍待确认。首次网页全量测试的一项停止弹窗夹具返回了不同执行轮次和相同时间戳，修正两处快照后连续通过十次定向检查，并完成全量回归。模型协议采用本机确定性服务，开发审查由主会话完成，子代理服务返回 HTTP 403。[原始失败与验证范围](qa/alpha108-baseline-comparison.json)

## alpha.107 验收检查变更

独立审查对照任务开始时与审查前的归档，单独列出必要命令文件、测试、构建脚本、检查配置及识别到的断言变化。批准时逐文件说明保留方式与依据；进入待验收和用户确认时，再次核对原检查点和本次执行。[审查约定](task-dispatch-contract.md#验收检查变更)

实包反例中，删除原断言后命令仍成功，笼统批准曾使任务进入待验收。修正后该任务停在等待处理，增加断言并提供逐文件依据的任务可以完成交付。原数据库重启两次，在 430 和 1440 像素下分别查看两项任务并导出，任务、原始证据、预算和逐文件审查记录一致。

Linux 核心通过 2,675 项，条件跳过 30 项，含 25 项必需沙箱检查。Windows 定向通过 330 项。生产网页通过 910/910。两端最终实包各通过 48 项任务协议、11 项文件版本和 13 项仓库整合检查，Linux 独立桌面与 10 项原生预览检查通过。最终 Windows 包打开原任务数据库，重启两次后再次核对了两项任务及四份导出。源文件与两端打包内容已逐项核对。模型协议使用本机确定性服务，检查语义仍需独立审查者核对。[构建、反例、重启与参考源码](qa/alpha107-verification-changes.json)

## alpha.106 重复失败后的重新规划

同一执行、同一文件版本的首次检查和两次修复后检查均给出相同失败时，详情按必要验证或独立审查展示三个核对步骤。核心先复核原命令、执行环境、输出和各阶段回执。页面按原证据编号打开三次失败，拒绝混入其他派发、租约、验证环境、审查版本或受限记录。[重新规划约定](task-dispatch-contract.md#重新规划)

Windows 实包使用同一数据库重启两次。窄屏和桌面分别打开三份原始意见并导出。任务中有 266 条事件，其中重新规划 1 条，模型请求保持 16 次，已验收任务保持 5 个。两次导出的任务、证据和预算一致。Linux 首次在任务等待输入时立即导出收到 HTTP 409。协议检查改为同时等待根执行结束后通过。

Linux 核心通过 2,647 项，条件跳过 30 项，含 25 项必需沙箱检查。Windows 定向通过 271 项。两端实包各通过 46 项任务协议、11 项文件版本和 13 项仓库整合检查。生产 Web 通过 893/893，Linux 独立桌面通过，原生预览通过 10/10。模型响应来自本机确定性服务。记录时 alpha.104 的 Ubuntu 已通过，Windows 在运行，macOS 因 GitHub 托管运行器容量不足取消。[构建、重启和参考来源](qa/alpha106-repair-replan.json)

## alpha.105 停止投入与执行编号核对

需求失效、前提变化、方案失效或多次尝试没有新证据时，用户可以记录停止原因与五项交付说明。运行中的任务先暂停，确认停止后再结束。草稿可以直接结束并保留计划。已复现旧窗口会暂停新一轮执行的问题。现在暂停确认携带打开窗口时的执行编号，核心在同一把锁内核对编号和任务状态，过期请求返回 HTTP 409。[停止投入约定](task-dispatch-contract.md#停止投入)

Windows 实包用同一数据库和容量目录重启两次，在窄屏保存前提变化说明，在桌面回查并重复提交。两份导出包的任务、预算、证据和停止记录一致。复查原有草稿和部分交付时，已验收数量保持为 5，新增模型请求、根执行和整合候选均为零。

Linux 核心通过 2,644 项，条件跳过 30 项，含 25 项必需沙箱检查。Windows 定向通过 102 项，包含该批用例的扩展验证通过 316/316。两端实包各通过 45 项任务协议、11 项文件版本和 13 项仓库整合检查。生产 Web 通过 884/884，Linux 独立桌面通过，原生预览通过 10/10。模型响应来自本机确定性服务。alpha.103 的 Ubuntu、Windows 和 macOS 均通过 GitHub CI。[构建、重启和参考来源](qa/alpha105-stop-decision.json)

## alpha.104 部分交付与验收计数

已暂停、等待输入、执行失败或待验收的普通任务可以记录已确认事实、失败尝试、未解决问题、现有成果和恢复条件。保存前核对执行、进程、租约、外部操作以及工作区内容。部分交付在原任务中保留证据和补丁，可以按同一目标另建计划。首页的「已验收交付」按人工验收时间和任务结果统计。[部分交付约定](task-dispatch-contract.md#部分交付)

在 Windows 使用实际网页和打包核心处理资料被撤回的任务。两次启动共完成 20 次直接接口核对和一次页面提交，窄屏保存、桌面重开后各导出一次。两次导出的证据和交付回执一致，原库中仅增加一条部分交付事件，已验收数量均为 5。另已验证页面拒绝其他执行轮次的回执。

首次 Windows 文件版本检查收尾时，批量观察的 645 个进程中有一个仍可见 PID，读取不到启动时间。后续按原 PID 和启动时间核对，645 个原进程均已停止。测试脚本仅在启动时间缺失时追加只读核对，六项异常样例均按预期拒绝。重跑时分别确认 Windows 620 个、Linux 247 个原进程已停止。

Linux 核心通过 2,629 项，条件跳过 30 项，含 25 项必需沙箱检查。Windows 通过 87 项定向检查，包含这些用例的扩展批次通过 301/301。两端最终包各通过任务协议 44/44、文件版本 11/11、仓库整合 13/13。生产 Web 通过 879/879，Linux 独立桌面通过，原生预览通过 10/10。协议测试使用本机确定性模型响应。[构建、故障复查和参考来源](qa/alpha104-partial-delivery.json)

## alpha.103 创建任务时核对同项目已有目标

创建窗口按当前项目和目标原文提示已有任务，区分计划、待验收、结果未知和已人工验收。失败、取消记录可供查阅。核心从 SQLite 读取匹配记录的必要字段，避免在每次手动建单时还原所有历史任务和证据。定时触发仍按各自的触发编号创建。[处理约定](task-dispatch-contract.md#相同目标的处理)

Windows 和 Linux 上分别向一个核心并发提交两个目标仅首尾空白不同的请求。两次实测均生成一份草稿，冲突响应指向同一任务。验收后再次提交，任务数和模型请求数保持原值。已复现并修复另一窗口先建单后检索选择失效的问题，用户修改目标时保留原约定，资料或授权失效时仍需重新核对。

Linux 核心通过 2,602 项，条件跳过 30 项，含 25 项必需沙箱检查。Windows 核心定向通过 59 项。两端最终包各通过任务协议 43/43、文件版本 11/11、仓库整合 13/13。生产 Web 通过 875/875，Linux 独立桌面通过，原生预览通过 10/10。协议检查使用本机确定性模型响应。[构建、回归和参考来源](qa/alpha103-duplicate-goals.json)

## alpha.102 带入未提交修改和工作区核对

已复现并修正暂存重命名后副本保留旧路径、嵌套目录与同名文件互换时准备失败、Git 差异列表遗漏本地修改仍可进入 READY 的问题。clone 和 worktree 测试比较了任务与审查副本的内容版本以及原 index 的完整字节。团队调度超时诊断可完整记录资源租约及授予时点。[现场约定](workspace-selection-contract.md#带入未提交修改)

在 Linux 固定样例上分别对 alpha.101 和本版运行三轮，三轮计数一致。主仓库和关联工作树的单次快照各从 16 次 Git 调用降至 12 次，父子副本差异检查从 4 次降至 2 次，混合文件复制从 12 次降至 5 次。计数范围是核心直接启动的 Git 命令。Windows 持续并发时的总耗时和调度稳定性仍需验证。[计数及原始回归](qa/alpha102-workspace-copy.json)

Linux 核心通过 2,601 项，条件跳过 30 项，含 25 项必需沙箱检查。Windows 核心定向通过 128 项，条件跳过 7 项，另行运行的团队和工作流测试通过 12/12。两端最终包各通过工作区准备与恢复 15/15、任务协议 42/42、文件版本 11/11、仓库整合 13/13。生产 Web 通过 870/870，Linux 独立桌面通过，原生预览通过 10/10。alpha.100 的 GitHub 三端检查均已通过。[构建与回执](qa/alpha102-workspace-copy.json) · [alpha.100 CI](https://github.com/lihe-he/multi-agent/actions/runs/52239038476)

## alpha.101 圆桌逐项核对汇总取舍

新建固定 API 圆桌使用交接版本 6。汇总者逐条判断每份提案收到的末稿质疑，可以采纳、驳回或保留待核实。实施前，核心按原答、补答、质疑证据编号和意见摘要重建取舍，并核对遗漏的初稿及必要待办。任务详情和导出包保留原文，页面对照会拒绝含重复键的答复。历史任务沿用原交接版本。[交接规则与开源参照](task-dispatch-contract.md#逐项核对汇总取舍)

本机 Qwen3 4B 两轮共 99 次请求。流水线、主副和圆桌生成的六份补丁各自通过 14 项独立断言，两轮严格自动检查均通过 3/3。针对提案、反例、同源引用和异议归属等问题的语义复核分别通过 12/26 和 14/26。第一轮汇总正文建议减 4，推荐字段却写减 6。第二轮采纳了全部九条意见，其中一条将旧公式在 5 公里的结果误算为 14，实际为 16。两轮实施均正确，T04 与 M2 第 9 项仍需更广泛的任务和语义验证。[逐条复核](qa/alpha101-roundtable-verdicts.json)

Linux 全量核心共 2,621 项，2,591 项通过，30 项条件跳过，含 25 项必需沙箱检查。Windows 核心定向构建通过 106/106，生产 Web 通过 870/870。两平台最终打包协议各通过 42/42，文件版本各通过 11/11。Linux 独立桌面检查通过，原生预览通过 10/10。首次 Windows 协议运行的人工验收请求超过客户端 20 秒期限，停机后原库中已有一次验收和一份关联候选，原文件与基线一致。再次验证使用新的测试目录和任务。[构建及原始失败记录](qa/alpha101-roundtable-verdicts.json)

Windows 另跑了 281 项扩展测试，首次通过 272 项。3 项团队调度和 6 项工作流断言失败。两份线程记录显示失败时还在准备副任务副本，另一个递归委派任务已进入待验收。按相同的 391 个输入，优先使用 Git for Windows 的 `mingw64/bin/git.exe`，在独立目录复测失败方法，团队通过 3/3，工作流含同组参数通过 8/8。两份重建包的 702 个条目均与候选包逐项相同。仍需在持续负载下验证等待时间和容量诊断。

## alpha.100 仓库整合的接口边界预警

整合队列按请求、响应的使用方向核对 OpenAPI 3.0 和 3.1 JSON 中的数值边界、倍数、字符串长度、数组长度与唯一性以及对象属性数。文件或代码块预览中的预警和覆盖信息随选择摘要进入验证、采纳和导出。仓库整合开始时不会建立模型 HTTP 客户端，模型请求会在占用预算前按需初始化客户端。[整合规则与开源参照](repository-integration-contract.md#接口边界预警)

Linux 全量核心 2,615 项，通过 2,585 项、条件跳过 30 项，25 项必需沙箱均通过。Windows 核心定向 120 项，通过 119 项、条件跳过 1 项。两端最终 JAR 各通过 13 项仓库整合、42 项打包协议及 11 项文件版本检查。生产 Web 866 项全部通过。Linux 独立桌面完成两次副任务并采纳一份，原生预览三次启动通过 10 项检查。独立边界比对核对 15,206 个样例，零不匹配。[本版验收](qa/alpha100-openapi-limits.json) [生产 Web](qa/ui-production-win32.json)

alpha.99 的提交 `88e62ea` 在 Ubuntu、macOS 通过，Windows 的核心测试步骤失败。失败方法是 `WorkspaceWriteGuardTest#closedNativeLockKeepsOriginalIntentAndRequiresTheOriginalProcessToStop`。alpha.100 将子进程启动、原生锁回执、原进程停止分开核对，最终在 Windows 原测试连续通过 40 次。生产写入保护仍要求原进程停止的证据。[alpha.99 CI](https://github.com/lihe-he/multi-agent/actions/runs/52113290628) [重复验证](qa/alpha100-openapi-limits.json)

首次 Windows 打包整合在第二次采纳后返回 HTTP 409。写入记录停在 `UNKNOWN`，已核对 `config.json` 的实际字节、原暂存区和其他文件，直接原因未确认。随后仅在证据数据库副本中复验拒绝重复采纳和过期快照。人工关闭未知写入后重启，保留 `SKIPPED` 状态与重新验证要求，原记录和原仓库均未再写入。新批次的正常采纳、复审与重启完成 13 项验证。[原故障与副本恢复](qa/alpha100-openapi-limits.json)

本版推进 M2 第 9 项和 T13 的接口约束预警。实际调用方兼容性、完整数据库迁移历史和跨仓组合仍待验收。M0–M3 的完整退出条件仍未全部满足。

## alpha.99 圆桌逐条核对引用和读取回执

固定 API 圆桌的交接版本升至 5。任务详情按提案并排显示三条质疑，标明改前命令、质疑者完整读取的文件和缺少同版回执的引用。工作台按路径核对原操作和模型请求，按内容归并副本。多条引用只指向同一份命令结果或一种文件内容时，汇总会留下独立验证待办。实施者按自己的读取权限接收材料。历史版本 4 继续使用原审批和交接索引。[交接规则](task-dispatch-contract.md#核对质疑者的读取回执)

Windows 和 Linux 各通过 42 项打包协议、11 项文件版本检查。Windows 核心最终定向 93 项、生产 Web 866 项通过。Linux 全量核心 2,595 项，通过 2,565 项、条件跳过 30 项，包含 25 项必需沙箱。Linux 独立桌面完成两个副任务并采纳一份，原生预览三次启动通过 10 项检查。[验证记录](qa/alpha99-roundtable-sources.json) [生产 Web](qa/ui-production-win32.json)

本机 Qwen3 4B 两轮共 94 次请求，使用相同计价样例。流水线、主副和圆桌的六份补丁各自重放通过 14 项断言。两轮严格自动检查各通过 3/3，六次实施答复均注明待验证，主调查引用了对应的子任务等待证据。逐项语义复核分别通过 8/26 和 12/26。首轮的九条质疑引用同一份源码，三人均漏掉仅改条件时仍然多收费的反例。第二轮的九条引用来自两种文件内容，汇总把与自己复算结果相反的意见写成采纳。第 9 项仍需核对反例和异议归属。[逐项复核](qa/alpha99-roundtable-sources.json)

alpha.98 的提交 `3e0143e` 在 Ubuntu 通过。GitHub 多次未分配到 macOS 托管执行机，该作业已取消。Windows 的 `Core tests and package` 步骤以退出码 1 结束，公开注释未列出具体测试和原因。alpha.99 增加 CI 失败注释，从 Surefire 报告中提取测试类名和方法名。本地以旧失败报告、通过报告及不完整报告验证了提取和去重。[Ubuntu](https://github.com/lihe-he/multi-agent/actions/runs/52100734930/job/161100823484) [macOS](https://github.com/lihe-he/multi-agent/actions/runs/52100734930/job/161100823556) [Windows](https://github.com/lihe-he/multi-agent/actions/runs/52100734930/job/161100823165)

## alpha.98 核心重启后核对同一次进程启动

Linux 核心和独立 Worker 在握手时分别读取进程启动计数和父子身份。重启后，进程恢复、工作区写入保护与原会话导出使用首次登记的证明。若旧 UTC 时间存在整秒歧义，工作台会阻止确认停止，直到查明原进程状态。恢复页面可查看两次出生时间和核验依据。登记单个后代时，SQLite 使用原会话索引计数并按需读取观察来源。[恢复规则](process-recovery-contract.md#linux-跨进程身份核验) [Worker 协议](worker-process-contract.md#执行边界)

本地 Linux 观察到同一 PID 和同一启动计数在两个 JVM 间相差一秒。旧实现回放时，一项 Worker 和两项写锁测试失败。修正后的早期候选在两次自然跨秒回放中分别通过 6 项和 59 项。另一次跨 JVM 重开 SQLite 时，旧根仍在运行，提前确认收到 409。原根与新观察到的后代均退出，经覆盖核对后恢复派发。alpha.97 首轮失败缺少同刻采样，具体归因仍待核实。[测试原件摘要](qa/alpha98-linux-process-birth.json)

Linux 全量核心 2,589 项，通过 2,559 项、条件跳过 30 项，包含 25 项必需沙箱。Windows 核心定向 274 项，通过 266 项、条件跳过 8 项，包含 8 项写锁集成。Windows 生产 Web 862 项通过。Linux 独立桌面完成两个副任务并采纳一份成果。[生产 Web](qa/ui-production-win32.json)

Windows 与 Linux 各自用打包 JAR 通过 12 项进程恢复、42 项协议、22 项写锁、16 项检查点、11 项文件版本、4 项终端和 10 项桌面预览检查。写锁验证覆盖 CLONE 与 WORKTREE 授予和释放时的四个数据库故障窗口。两个平台各核对 10 份交付包、6 次竞争拒绝的具体原因，分别确认 1,600 和 595 份原进程身份已停止。[打包测试记录](qa/alpha98-linux-process-birth.json)

alpha.97 的提交 `f8824815` 已通过三个平台的 CI。[Ubuntu](https://github.com/lihe-he/multi-agent/actions/runs/51965003676/job/160666609215) [macOS](https://github.com/lihe-he/multi-agent/actions/runs/51965003676/job/160666609199) [Windows](https://github.com/lihe-he/multi-agent/actions/runs/51965003676/job/160666608940)

## alpha.97 实施和修复按确认顺序读写文件

任务与每日计划可选填 `contract.editSteps`。例如先读规则、再读实现、最后覆盖实现。每轮修复重新取得读回执。Worker 逐次提供一个工具及本轮路径、版本，核心核对文件日志、原请求、实施前后的完整文件清单和最终交付版本。原模型参数摘要或工具序号变化时，人工验收被拒绝。普通父运行等待副任务时可从原编号清单中选择，错写后须重新指定。[文件步骤](file-version-contract.md#固定文件步骤) [等待回执](task-dispatch-contract.md#副任务路径与等待回执)

两轮本机 Qwen3 4B 计价任务共 108 次请求。六个实施阶段均按顺序执行，共核对 18 条原回执，六份补丁分别重放通过 14 项断言。首轮主调查错写副任务编号，严格验收 2/3，语义复核 15/26。加入直接副任务编号清单后，第二轮严格验收 3/3，语义复核 8/26。三位质疑者都用 4 公里质疑恒定收费 12 元的建议。该建议在 4 公里恰好正确，到了 5 公里会少收 2 元。第二轮另有规则引用误指基线、实施者把预测写成实际执行等问题。两轮的模型回答都有变化，编号清单对整体质量的影响仍需重复评测。[逐项复核及测试记录](qa/alpha97-ordered-file-edits.json)

Windows 核心定向 84 项、生产 Web 860 项、Windows 与 Linux 各 42 项协议、11 项文件操作通过。Linux 独立桌面核对了子任务等待、断线重连和采纳。Linux 首轮完整核心出现 109 个 Worker 启动或身份核验错误和两项跨 JVM 进程出生时间相差一秒的断言失败。首轮缺少实时内核启动时间采样。相同源码重跑 2,572 项，通过 2,542 项，条件跳过 30 项，必需沙箱 25 项通过。重跑期间的 18 条 `btime` 采样一致，首轮原因仍待核实。

alpha.96 的 macOS 和 Ubuntu CI 成功，Windows 在桌面会话预览与持久登录步骤退出 1。Windows 本机用 alpha.96 和 alpha.97 的开发桌面各自重复 10 项检查，两次均通过。原 Windows CI 的失败原因仍待确认。[原任务](https://github.com/lihe-he/multi-agent/actions/runs/51946349833/job/160608084572)

## alpha.96 文件写入回执、圆桌补答与会话来源

API 文件工具会先核对读回执，再判断内容是否相同。重复提交保留原文件及读回执。缺少正文或传入无效文本时拒绝写入。记录页和交付 ZIP 可以区分跳过写入、版本冲突与实际变更。Windows、Linux 分别用原 JAR 和独立 Worker 验证了 11 项行为，包括 CLONE、WORKTREE 和未解决冲突。Windows 首次运行在 WORKTREE 独立审查阶段超出观察时限，第二次完整通过。[文件规则](file-version-contract.md#覆盖新建与删除) [OpenCode 编辑工具](https://github.com/anomalyco/opencode/blob/ffc000de8e446c63d41a2e352d119d9ff43530d0/packages/opencode/src/tool/edit.ts#L39-L42)

本机 Ollama 圆桌按单段设置补答生成上限。两轮 Qwen3 4B 计价任务共发送 97 次请求。每轮 5 个超长文本补答后均满足 150 字限制，6 份补丁分别重放通过 14 项断言。首轮严格验收 2/3、语义复核 4/27。第二轮严格验收 0/3、语义复核 8/27。第二轮三种模式在实施或修复中都增加了指定步骤以外的工具调用。圆桌汇总同时建议固定收费和按超出里程加价，首次实施在 5 公里用例失败，一轮修复后通过。步骤遵循、反例计算与分歧处理仍需改进。[补答约定](task-dispatch-contract.md#本机-ollama-的圆桌补答) [模型与测试记录](qa/alpha96-file-roundtable.json)

alpha.95 的 Windows 和 macOS CI 通过，Ubuntu 在独立桌面流程失败。本地复现时，运行记录先于任务列表返回，点击来源按钮后未打开固定委派约定。修复后入口随本会话任务同步出现，Linux 在 Xvfb 下验证浏览器与 Electron 重连、同一请求和 Worker 租约、两项副任务及一次采纳。[原 CI](https://github.com/lihe-he/multi-agent/actions/runs/51927235696) [会话来源](session-contract.md#分页与续读)

首轮 Linux 核心测试发现只写阶段提示包含读取指引，已按角色收窄工具清单和调用。最终 Linux 全量 2,567 项，通过 2,537 项，条件跳过 30 项，其中必需沙箱 25 项通过。Windows 定向 149 项通过 148 项，跳过 POSIX 权限用例。生产 Web 全量 857 项通过。Windows 协议测试原先等待 30 秒仍处于首个模型请求前的准备阶段。现按普通任务额度等待原请求到达，再独立计时取消。两平台各通过 42 项，Windows 和 Linux 分别在 666 ms、166 ms 观察到取消，均未再请求模型。

## alpha.95 圆桌按提案对照质疑与共享账本并发启动

固定 API 圆桌按每份提案归并三位质疑者的意见，保留末稿、补答遗漏的初稿和缺项。实施前从同版原件重建九项索引。任务详情可展开逐项对照，引用统计按原件去重。参考 LLM Council 的标签映射与 AutoGen 的同轮消息归并。交接版本 3 的历史任务仍可按原授权派发和实施。[圆桌交接](task-dispatch-contract.md#按提案核对质疑)

alpha.94 的 macOS 构建在首次并发创建共享容量账本时失败。堆栈指向身份文件检查。旧实现允许一个客户端看到空身份文件后先于创建者取得锁。alpha.95 在检查和创建身份文件前按物理目录串行启动。旧实现运行扩展后的 20 项测试有 3 项失败，修复后 Windows、Linux 各通过 20 项。两个平台都验证了三个生产核心并发启动、同一账本、原目录重开、未知预约保留、逐项核对和自然退出。[原任务](https://github.com/lihe-he/multi-agent/actions/runs/51917303786/job/160516095112) [容量契约](shared-model-capacity-contract.md#持久化升级和限制)

Linux 全量 2,559 项，2,529 项通过、30 项按条件跳过，必需沙箱 25 项通过。Windows 定向打包 115 项通过。alpha.94 的 Windows 全量运行出现一次子任务写入试跑等待超时，该用例在 alpha.95 单独复跑通过。生产 Web 全量 854 项通过。两平台各通过 42 项固定响应协议检查和 8 项共享容量检查。[验证及模型记录](qa/alpha95-roundtable.json)

本机 Qwen3 4B 三轮共 139 次请求。最后一轮三份补丁在原样例上各重放通过 14 项断言，严格验收通过 1/3，语义复核通过 10/28。主副完成验收。流水线首次修复重复写入相同文件，两次修复都偏离指定工具顺序。圆桌九条末稿引用指向两份原件，汇总误算原程序的 5 公里价格，补答后正文仍超出 150 字上限。当前结果仅覆盖该样例，T04、T25、T26 与 M2 退出条件仍待验收。

## alpha.94 局部采纳前核对数据库迁移

对应计划书第 10.3 节及 T13、T14、T17。整合队列依据所选 SQL 的实际字节核对表、列、类型、非空要求和约束。参考 Atlas 的删表删列检查与 Squawk 的非空列规则。首轮 23 项定向用例有 12 项失败，暴露列选项识别和约束比较的缺口。改为同时解析 JSqlParser 的结构化选项与词元后，29 项 SQL 用例通过。无法完整解析时显示覆盖缺口，数据库方言、存量数据和跨脚本最终状态仍需项目验证。[核对范围](repository-integration-contract.md#sql-迁移的结构预警) [Atlas](https://github.com/ariga/atlas/blob/ac90f89ccf78be195cc9b9116ff0d6c61b2b3bd5/sql/sqlcheck/destructive/destructive.go) [Squawk](https://github.com/sbdchd/squawk/blob/9040e6c64b99e3a7df07c42977b71d5fdd33d3ef/crates/squawk_linter/src/rules/adding_not_null_field.rs) [JSqlParser](https://github.com/JSQLParser/JSqlParser/blob/e847e94bb04671b5483fbe7814d7e9802e58bccc/src/main/java/net/sf/jsqlparser/statement/create/table/ColumnOption.java)

Windows 与 Linux 均使用真实 Git、普通 JAR、独立 Worker 和生产 Web，通过 12 项整合检查及 42 项本地协议检查。单选外键时只出现脚本改写和外键预警，整份文件的确认摘要被拒绝。先采纳迁移与接口时缺少配置前提，原命令失败并停止复审。按配置块、剩余配置、迁移与接口的顺序验证后，三次写入都与独立复审版本相符。两平台共核对 8 份交付 ZIP 和重启记录。Linux 有 4 条、Windows 有 1 条后代进程记录缺少启动时间，只确认导出和收尾时对应 PID 已不存在。Windows 另有 4 条首次结论不确定的进程记录，按原 PID 和启动时间复查已退出。模型服务使用本地固定响应。

Linux Java 21 全量 2,550 项，2,520 项通过、30 项按条件跳过，必需沙箱通过 25 项。Windows 清理旧测试目录时 Maven 无法删除 Git 对象，另取完整源码副本核对摘要并打包，定向通过 113 项。生产 Web 844 项全部通过，46 张历史截图保持一致。Linux 另在 Xvfb 下通过独立桌面连接及原生预览 10 项检查，安装验收另计。[验证回执](qa/alpha94-repository-integration.json)

## alpha.93 整合前核对接口请求和响应

对应计划书第 10.3 节、T14 和 T32。队列将当前目标与所选文件或代码块组合后，按操作展开两侧的本地组件引用，分别判断原请求能否继续使用、旧客户端能否接收新响应。参考 oasdiff 的枚举变化规则与 OpenAPI Diff 对请求和响应的分别判断。[核对契约](repository-integration-contract.md#所选组合的语义预警) [oasdiff 请求](https://github.com/oasdiff/oasdiff/blob/c8204c4df55bc06185235b0d4be3f36d01d78e62/checker/check_request_parameter_enum_value_updated.go) [oasdiff 响应](https://github.com/oasdiff/oasdiff/blob/c8204c4df55bc06185235b0d4be3f36d01d78e62/checker/check_response_property_enum_value_added.go) [OpenAPI Diff](https://github.com/OpenAPITools/openapi-diff/blob/10f9a78c8c1abe5eee499db6f21e1f47fc96a6ec/core/src/main/java/org/openapitools/openapidiff/core/model/ChangedSchema.java#L200-L224)

Windows 的回归用例让 Git 父进程退出后由子进程延迟五秒写完输出，原实现返回两条管道超时。修复后 Git 的输出和后代确认共用原命令剩余时间，最长等待 15 秒。测试核对完整输出和单次执行。生产 Web 全量首轮 842 项通过，1 项失败。桌面和窄屏都复现了职责列表追上预览版本时误清空预览的问题。修复后 Markdown 10 项、生产 Web 全量 844 项通过，46 张历史截图核对一致。

Linux 核心全量 2,519 项，通过 2,489 项、按条件跳过 30 项，必需沙箱通过 25 项。Windows 核心定向通过 91 项。两平台分别用当前普通 JAR、独立 Worker、生产 Web 和带暂存、未暂存及未跟踪内容的 Git 仓库通过 11 项整合检查。先选接口文件会触发验证失败。按配置代码块、剩余配置、接口文件的顺序重新验证后，三次写入版本都与独立复审一致。重启前后共核对 8 份 ZIP 的记录与检查点对象，第二个候选保持过期。两平台的 42 项协议检查和整合检查均使用固定模型响应。真实模型质量仍以各轮专项复核为准。[验证回执](qa/alpha93-repository-integration.json)

## alpha.92 本机圆桌补答与副任务交接

按计划书第 4.3 节和实施计划第 9 项，补答版本 3 面向本机 Ollama 固定 API 圆桌。平台从当前缺项构造响应结构，字段必须齐全，各层对象拒绝额外字段。模型返回后再逐项检查初稿的受保护值、引文、来源和篇幅。实现参考 Ollama 对 OpenAI 格式的解析和 OpenAI Python SDK 的严格对象约束。[补答协议](task-dispatch-contract.md#本机-ollama-的圆桌补答) [Ollama](<https://github.com/ollama/ollama/blob/eec8e0b9458b8a01be0c216a9cc53eefde24ef50/openai/openai.go#L618-L627>) [OpenAI Python](<https://github.com/openai/openai-python/blob/feea9da036222246eecef6fcdd8778c57734be6b/src/openai/lib/_pydantic.py#L50-L62>)

主副调查从每个直接副任务的等待回执核对状态、当前成果版本、证据编号、请求和工具调用编号。全部匹配时提醒父运行引用已送达的证据。新增副任务后，父运行能再次等待新结果。[团队工具](task-dispatch-contract.md#根阶段的基线与团队工具)

Windows 第一轮定向测试在创建独立 Worker 时出现一次错误，复测 101 项通过。前一候选包的两次真实模型运行中，第一次流水线工作区准备缺少完整回执，圆桌有文件检查点未完成发布。第二次三个补丁均可重放，圆桌仍有四份正文超长，主副模式重复等待，严格自动验收仅通过流水线。

加入交接提示并调整补答要求后，同一 v7 计价样例使用本机 Qwen3 4B 执行 48 次请求。四次补答把最长段从 153、155、195、198 字分别缩到 111、125、123、115 字。副任务只委派及等待各一次。三种模式均通过严格自动验收，各份导出补丁重放通过 14 条断言。

语义复核中，流水线和主副各通过 2/2 项，圆桌通过 10/22 项。一份提案与一份质疑把原程序 5 公里计价 16 元误记为 14 元。另一份提案在实施前声称验证通过。三份质疑都识别了共用文件，但都漏掉了共同来源对独立证据数量的影响。完整记录含三次运行和各阶段长度。[模型及测试回执](qa/alpha92-roundtable.json)

最终 Windows 定向核心 116 项通过。Linux 全量 163 套共 2,499 项，2,470 项通过，29 项条件跳过，必需沙箱 25 项通过。Chromium 生产界面全部 843 项通过，含圆桌 22 项。Windows 与 Linux 各自使用同版构建运行本地固定响应协议检查，各通过 42 项。

## alpha.91 圆桌按文本位置精简正文

按计划书第 4.3 节和实施计划第 9 项，新建固定 API 圆桌的补答版本为 2。模型可在一次只读补证里同时精简超长文字、补交意见。位置只从初稿取得，重复文本按出现次序定位。完整重答按键名、数组下标和值类型递归比对，初稿中的数字和布尔值受到保护。参考 JSON Patch 对既有位置的替换语义及 LangChain 对完整答复和流式片段的区分。平台对完整答复检查重复键和尾随内容。[正文约定](task-dispatch-contract.md#圆桌结构化正文) [JSON Patch](https://github.com/java-json-tools/json-patch/blob/55b27b96045baa4ef356b2b183304551f64a18e4/src/main/java/com/github/fge/jsonpatch/ReplaceOperation.java#L49-L77) [LangChain](https://github.com/langchain-ai/langchain/blob/3e218566f2d6b0534ae47c30f834e23b57a4c545/libs/core/langchain_core/output_parsers/json.py#L62-L96)

首轮本地 Qwen3 4B 计价样例共 25 条请求。流水线和主副各交付一份可重放的补丁。圆桌第三份提案准备时，Git 批量对象读取的标准输出和错误输出均超时，另有一个子进程缺少退出确认。前两份补答均多出右花括号，初稿保留。完整三方意见缺失，本轮未评分。

使用同一 JAR、模型、v7 任务及新目录复测，47 条请求均与数据库相符。五次按字段补答中，四份正文从 192、195、219、178 字分别缩至 110、87、138、44 字，最后一份同时补交第三条质疑。另一次补答多出右花括号，初稿 253 字超过 150 字上限，圆桌停在待验收。三份补丁分别重放通过 14 条断言，流水线和主副通过严格自动验收。

按原文、计价规则和同版验证记录复核，流水线通过 1/2，圆桌 7/22，主副 2/2。两份提案会取消超额收费，部分质疑误算原程序的 5 公里费用。另有一份补答只复述精简指令。汇总表达式正确，反例和异议归属仍有错误。

Linux 全量 162 套共 2,493 项，通过 2,464 项，条件跳过 29 项，含必需沙箱 25 项。Windows 定向 78 项通过。Edge 生产界面圆桌 22 项和完整 843 项通过。Windows 与 Linux 的本地协议检查各 42 项、72 次固定响应请求。核对了任务版本、原独立 Worker、派发授权、交付 ZIP 及初稿与补答请求编号。[本轮回执](qa/alpha91-roundtable.json)

## alpha.90 圆桌按缺项补答、流程暂停与按需加载

按计划书第 4、7、12 章和实施计划第 9 项，新建固定 API 圆桌只请求补全缺失或无效的意见、汇总字段和需要重写的正文。平台核对标签、引文和来源，保留初稿、补答原文及未解决的意见。根派发授权固定补答版本。补证仍限一次，计入原开发额度。设计参考了 Haystack 的字段错误定位和 Pydantic AI 的校验反馈。[圆桌契约](task-dispatch-contract.md#圆桌按缺项补答) [Haystack](https://github.com/deepset-ai/haystack/blob/7d51ac80d8248fcb15b51059d76a3672c602059f/haystack/components/validators/json_schema.py#L194-L207) [Pydantic AI](https://github.com/pydantic/pydantic-ai/blob/8c7aa67952add9acc986805b649b9e5d6583c577/pydantic_ai_slim/pydantic_ai/_output.py#L212-L231)

首次本地 Qwen3 4B 计价任务中，流水线完成，圆桌准备和主副实施因缺少完整回执进入 `UNKNOWN`。主副导出返回 HTTP 409，无法从导出重建库内全部 15 条请求。第二轮使用相同 JAR、模型、脚本、题目和全新数据目录，41 条请求全部与数据库相符。三份补丁均一次通过平台检查，分别重放 14 条断言。严格自动验收通过流水线和主副模式。按答复、来源和回执逐项复核，流水线通过 1/2，圆桌 5/22，主副 2/2。

第二轮圆桌四次请求按缺项补答。一次保留了三条质疑，但模型把 JSON 正文改成普通文本，仍超长。一次整份重答后分析仍有 158 字。另两次因混用两种格式、对象末尾多出右括号而无法采纳。汇总声称旧程序 5 公里收 14 元，代入原式得到 16 元。流水线设计也漏掉了超过起步里程的费用。后续需保留原对象的数值和布尔字段，缩短超长文本，并继续核对反例和异议。[核验记录](qa/alpha90-roundtable.json)

首次 Linux 全量回归发现 Workflow 在首个模型请求前暂停时，操作被错误记录为已确认。修复前定向检查复现两项失败。修复后 8 项通过，另重复执行暂停用例 8 次均通过。取消覆盖申请模型容量之前和刚取得容量的两个时点，未绑定的容量随作用域释放。最终 Linux 核心 162 套共 2,470 项，通过 2,441 项，条件跳过 29 项。必需沙箱 25 项、Windows 核心定向 110 项通过。[暂停与恢复](workflow-contract.md)

生产 Web 将任务详情、会话和资源等面板改为按需加载。Edge 对照同一路径，首页未压缩脚本从 790,190 降至 321,321 字节，样式从 148,321 降至 84,488 字节。第一次进入任务详情后累计加载脚本 602,551 字节，返回再进入没有新增脚本。按需加载后首次全量有 7 项失败，补齐页面就绪等待后定向 13 项、完整 839 项均通过。Linux Chromium 完成两次真实往返缓存恢复，Windows Edge 候选和对照均报告 `IgnoreEventAndEvict`。Linux 未打包桌面完成两次启动、12 项主题与 10 项侧栏检查。[React 延迟组件](https://github.com/facebook/react/blob/7aa5dda3b3e4c2baa905a59b922ae7ec14734b24/packages/react/src/ReactLazy.js#L53-L125) [Playwright 动态列表](https://github.com/microsoft/playwright/blob/d1e04e6a123802949452704adbae8126e7f86165/docs/src/api/class-locator.md#L16-L20)

Windows 本地协议检查先后在 Workflow、主流程的 120 秒等待上限和交付 ZIP 的 HTTP 请求处超时。检查脚本将 Windows 普通任务等待上限调整为 240 秒、圆桌及动态团队调整为 480 秒、导出调整为 60 秒。四处导出共用同一入口，逐份检查响应状态、ZIP 文件头与业务内容。最终 Windows 和 Linux 各通过 42 项，分别记录 71 次本地协议请求。Windows 实测圆桌约 167 秒，动态团队约 141 秒，取消时先确认原模型请求确实在途。[本地回执](qa/alpha90-roundtable.json)

上一版 GitHub Actions 中 Ubuntu、Windows 通过，macOS 在外部等待检查失败。本机 Linux 复现了刷新后明细折叠导致原编号不可见的问题。脚本现在按分组等原编号出现，展开后核对真实可见内容。两轮各 9 项通过，均核对两次核心自然退出和 4 个原进程停止。远端 macOS 仍需由新提交验证。[上一版运行](https://github.com/lihe-he/multi-agent/actions/runs/51779662518)

## alpha.89 圆桌正文限字与共用来源

按计划书的圆桌协作要求和迭代计划第 9 项，平台在新建固定 API 圆桌时识别每段上限，确认后随根派发授权冻结。提案、质疑、汇总共七个阶段在各自的原运行里核对正文。超长和来源缺项合并为一次只读补证。质疑引用的原件须出现在对应提案的检查或完整读取记录中。多人共用同一原件时，界面列出实际读者，独立支持仍待复核。[圆桌契约](task-dispatch-contract.md#圆桌限字与共用来源)

首轮 Qwen3 4B 在原 v7 计价题上发出 52 次请求。三份补丁均通过平台检查和独立重放，流水线、主副模式通过严格自动验收。圆桌有一份质疑从 159 字缩短到 118 字，七份终稿均符合 150 字上限。两份提案却把修复后的预期填进原程序实测字段，导致圆桌自动验收失败。逐项语义复核通过 9/26。第二版提示要求先填原始实测字段，再用提案本身的各个分支核对预测。

最终候选在相同题目和权重下发出 50 次请求，其中圆桌 33 次。三份提案都正确填写原始实测字段。七份初稿中三份超长，两份在补答后符合上限。两份质疑补答写错阶段标记，保留原文及缺项，共有五份可测终稿。汇总建议对所有里程收取固定价格，平台在第 5 公里捕获少收 2 元的错误。修复后全部 14 项断言通过，修复阶段多读了一次验证脚本。三份最终补丁重放均通过，严格自动验收仍为 2/3。按原文和回执复核，流水线 1/2、圆桌 4/23、主副 2/2。讨论质量及指令遵循仍未满足 M2 退出条件。[两轮回执](qa/alpha89-roundtable.json)

Linux 最终候选 162 套核心测试共 2,456 项，2,427 项通过、29 项条件跳过，包含 25 项必需沙箱测试。Windows 定向 43 项、生产 Web 834 项通过。两端各通过 42 项本地协议检查。输出包裹和校验反馈的设计对照了 OpenAI Agents SDK 的正文提取与 Pydantic AI 的校验错误回传。[Agents SDK](https://github.com/openai/openai-agents-python/blob/fa042d96fbb2aac9211b34fe4e1d1c3f4d92ad2f/src/agents/agent_output.py#L160) [Pydantic AI](https://github.com/pydantic/pydantic-ai/blob/8c7aa67952add9acc986805b649b9e5d6583c577/pydantic_ai_slim/pydantic_ai/_output.py#L212)

## alpha.88 副任务路径与等待回执

按计划书第 4、7 章和 M2 第 9 项，副任务接收本次委派的目标，读取与写入按各自的权限交集生成文件工具。团队面板把父运行的每次等待回执与当前结果对照，历史记录缺项时保留缺项。实现参考 OpenAI Agents SDK 按运行上下文启用工具和筛选交接输入的接口，以及 LangGraph 的节点专用输入。[工具可用性](https://github.com/openai/openai-agents-python/blob/28adceafc3f9c15b35b9bc66da69467b89221c22/src/agents/tool.py#L520) [交接输入](https://github.com/openai/openai-agents-python/blob/28adceafc3f9c15b35b9bc66da69467b89221c22/src/agents/handoffs/__init__.py#L160) [LangGraph Send](https://github.com/langchain-ai/langgraph/blob/2d0dc8c66c5b11e74e58dbe7fa01a09b28158d26/libs/langgraph/langgraph/types.py#L811)

本地 Qwen3 4B 沿用 v7 原题、模型摘要和样例提交，三种模式合计 39 次请求。副任务从 3 次模型请求减为 2 次，仅请求读取指定的计价单。父运行交回完整规则、编号、等待证据和结果版本。流水线与主副通过严格自动验收，圆桌 7 份分析有 6 份超过 150 字。三份补丁均一次通过平台命令和 14 项重放检查。按原始输出逐项复核，流水线 1/2、圆桌 10/22、主副 2/2。流水线分析漏掉超额计费，圆桌仍有误报验证、错误代入及共同来源判断缺失。M2 真实任务质量仍待验收。

Linux 162 套核心测试共 2,449 项，2,420 项通过、29 项条件跳过。Windows 定向 41 项通过，POSIX 权限一项在 Linux 通过。生产 Web 830 项通过。两端各通过 42 项本地协议检查。独立浏览器和附加桌面在副请求进行中退出并重连，父运行释放模型容量，原请求与 Worker 租约保持一致。核对 13 份 Worker 回执和只读副任务等待来源后完成任务验收。[回执](qa/alpha88-delegation.json)

alpha.87 的 Ubuntu 作业在独立客户端步骤失败，公开页面未提供失败正文。alpha.88 在本地 Ubuntu 24.04 的 Xvfb、Chromium、Electron 组合下通过。Windows 首轮在第 7 次请求后到达原脚本等待上限。文件版本检查前两轮选择 Git 现场时达到请求上限，第三轮仍在处理 WORKTREE 写入。Windows 测试脚本对创建及确认现场最多等待 60 秒，读取原任务至结束回执最多等待 180 秒。[上版 CI](https://github.com/lihe-he/multi-agent/actions/runs/51758121661/job/160006661366#step:48:1)

## alpha.87 实施答复与平台检查

按计划书第 4.3、4.4 节和第 18 章，工作台把实施及修复答复关联到同次执行、同内容版本的命令原件。失败、后到的成功和撤销分别保留。检查记录时间与平台确认时间都可从任务详情和交付包核对。实现参考了 OpenTelemetry 的事件时间、OpenAI Agents SDK 的交接输入与会话原件，以及 LangGraph 为目标节点指定输入的做法。[核对规则](task-dispatch-contract.md#答复与平台检查) [OpenTelemetry](https://github.com/open-telemetry/opentelemetry-specification/blob/0600e6cfbf0b01174c853d478395bc1a099547fa/specification/trace/api.md#add-events) [Agents SDK](https://github.com/openai/openai-agents-python/blob/28adceafc3f9c15b35b9bc66da69467b89221c22/src/agents/handoffs/__init__.py#L96) [LangGraph](https://github.com/langchain-ai/langgraph/blob/2d0dc8c66c5b11e74e58dbe7fa01a09b28158d26/libs/langgraph/langgraph/types.py#L811)

本地 Qwen3 4B 按原 v7 计价任务执行 43 次请求，三份补丁分别重放通过 14 项检查。流水线通过严格自动验收。圆桌首轮建议未保留超出起步里程后的增量收费，首次检查失败，修复后通过。其汇总仍与给出的反例矛盾，6 份可解析分析超长，另 1 份附有额外文本。主副模式中副任务已读到指定文件，随后请求读取范围外源码被拒绝，主调查未交回完整规则。按模型原文及引用逐项复核，流水线 2/2、圆桌 9/23、主副 1/2。M2 三模式真实任务验收仍待完成。

Linux 161 套共 2,439 项，2,410 项通过、29 项条件跳过。Windows 48 项定向测试及 827 项生产浏览器测试通过。两平台各通过 42 项本地协议检查。另解包核对 Windows 本地协议与真实模型的 8 份 ZIP。首次 Linux 复验发现历史租约缺省不兼容，第二次发现测试跨时点读取停止结果，修正后全量通过。上一版 alpha.86 的三平台 CI 已成功。[本轮验收记录](qa/alpha87-verification-timeline.json) [alpha.86 CI](https://github.com/lihe-he/multi-agent/actions/runs/51740646064)

## alpha.86 所选组合的语义预警

按计划书第 10.3 节和 T13、T14，整合预览按所选代码块生成的实际文件核对接口、配置、枚举、迁移脚本和依赖。操作级参数覆盖路径级同名参数，HTTP 头名称按大小写等价处理。迁移脚本按目录比较归一化版本号。实现参考了 oasdiff 的接口与必填参数检查、Flyway 版本比较和 JSON Schema 枚举兼容性分析。[oasdiff](https://github.com/oasdiff/oasdiff/tree/b8a67e667ce1359fa879a9650febc33b6400847f/checker) [Flyway](https://github.com/flyway/flyway/blob/97a7cee037a4ad1a2a5579bbf53ad091f408b242/flyway-core/src/main/java/org/flywaydb/core/api/MigrationVersion.java) [json-schema-diff](https://github.com/getsentry/json-schema-diff/tree/b06e6f41cc8764407f47867b748c2ba171b4a9f9)

真实 Git 场景先选择枚举变更，必要命令因缺少配套调整失败，复审调用为零。随后依次采纳配置类型变更、配置项移除和枚举缩减。三批分别执行必要命令和独立复审。Windows、Linux 均核对重启前后的交付 ZIP，确认各批预警、覆盖范围、实际版本与审批证据一致。快照读取失败会保留前序链，迁移清单无法读取时原选择摘要失效。[整合契约](repository-integration-contract.md#所选组合的语义预警)

Linux 160 套测试共 2,424 项，2,395 项通过、29 项条件跳过。Windows 定向测试 92 项、生产 Web 803 项通过。两端各通过 41 项本地协议与 11 项真实 Git 整合检查。模型响应由本地协议夹具提供。真实模型讨论质量、完整数据库兼容性和三端安装验收仍待验证。[分平台回执](qa/alpha86-repository-integration.json)

## alpha.85 按代码块采纳与中间版本留存

第 10.3 节及 T14、T17 参考 Git 对已选差异的重组与 VS Code 的原文、新文区间映射。核心从归档原件按原始行序组合用户勾选的改动。浏览器核对块编号、未改动行、行尾与完整内容摘要。局部采纳成功后，下一批从刚写入的版本重新预览，交付包保留中间对象。[Git add-patch](https://github.com/git/git/blob/dec13ab65fd1479d0d70a320aeac692fd289dcf2/add-patch.c#L1015) [VS Code 行映射](https://github.com/microsoft/vscode/blob/19e0f9e681ecb8e5c09d8784acaa601316ca4571/src/vs/editor/common/diff/rangeMapping.ts#L19)

初始提交 `8ac1b4e` 的 Ubuntu、Windows CI 均在仓库整合步骤失败，macOS 未获取托管运行器。原脚本仍断言代码块能力为 `UNSUPPORTED`。修正后的验收先确认反序组合验证失败且零复审调用，再依次写入首块、剩余改动及关联文件。原任务从 9 次请求累计到 18 次，原始索引、暂存差异、分支、引用与未跟踪说明文件都保留。Linux 与 Windows 各重读 4 份 ZIP，验证历史、检查点对象、复审编号和实际写入版本一致。[原 CI](https://github.com/lihe-he/multi-agent/actions/runs/51331019607)

Windows 早期运行出现 Git 和流处理超时、预览失败，以及退出进程出生时间不可读。修正后的脚本对缺少出生时间的短命子进程核对原观察来源，并在导出与关停时确认 PID 均已消失。已知出生时间但枚举结果不确定时，保留首份原始观察，再按原身份只读复查。Windows 本轮 6 次复查均确认原进程退出。Linux 与 Windows 各 11 项整合和 41 项协议检查通过，生产 Web 802 项通过，Linux 全量 2,371 项通过、29 项条件跳过。真实模型业务质量和三端安装仍待验收。[验收回执](qa/alpha85-repository-integration.json)

## alpha.84 选择、验证、独立复审与写入同一内容版本

第 10.3 节及 T13、T14、T17 采用两项开源设计。Uber SubmitQueue 在预期合入版本上检查变更，git-mq 在可信执行端确定命令与目标版本。本项目复用已有候选、派发、Worker 和操作账本。用户选择文件，核心决定必要命令并核对已验收的契约和版本，模型只负责只读复审。原请求、目标、预警、执行编号与实际文件写入分别可追溯。[SubmitQueue 固定源码](https://github.com/uber/submitqueue/blob/814b8ae5d7b02586c970de1c2863f556b76dc269/README.md#L9) [git-mq 固定协议](https://github.com/stefanpenner/git-mq/blob/f77195b3d0d77eb9443562eae8894c0a2ec45974/docs/executor-protocol.md#L37-L49)

`selection-preview` 按所选路径取候选结果，配对文件取目标工作树。`validate` 复用同一选择的在途任务或有效批准，拒绝覆盖未知结果。核心核对原任务预算、Worker 准备原件、每条必要命令及独立复审操作。正式写入前后再次验证完整证据和目标版本，发生未确认的写入时保留 `ADOPTION_UNKNOWN`。[整合契约](repository-integration-contract.md)

回归测试先复现了不严格的 JSON 解析、重启丢失执行终态回执仍显示完成、准备原件改变后仍显示批准。真实浏览器首轮等待原任务收尾超时，第二轮暴露队列预览重复扫描 Git 与请求期限不匹配。整批预检改为前后各核对一次完整快照，每组单独核对路径与内容。队列请求有独立期限，写入保留原逐文件保护。第三轮生产 Web、真实 Git、JAR 与独立 Worker 共 10 项通过。先选 `second.txt` 的命令失败，复审请求为 0。先写 `app.txt` 再写 `second.txt` 的两次批准各用 3 次请求，原任务计数由 9 变为 15。四个 ZIP 经独立重读，前后整合历史和归档对象摘要一致。

Linux Java 21 离线完整构建共 159 套、2,380 项，2,351 通过、29 条件跳过，零失败和错误，含 25 项必需沙箱检查。Windows 打包回归 54/54，生产 Web 802/802（含整合队列 95 项），无跳过和不稳定项，确定性本地协议 41/41。Vite 主 JS 分块 814.00 kB，超过默认 500 kB 提示线。真实供应商的三模式业务质量、代码块采纳、其他语义冲突及完整 M0–M3 退出仍需验收。[本版验收回执](qa/alpha84-repository-integration.json)

上一版 `085d19c` 的三平台运行已成功并产出三份桌面包、三份证据。再前一版 `9d601a6` 的运行终态为取消。[alpha.83 CI](https://github.com/lihe-he/multi-agent/actions/runs/49712124205) [alpha.82 CI](https://github.com/lihe-he/multi-agent/actions/runs/49699174342)

## alpha.83 仓库整合前序链门禁与依赖语义预警

本版推进计划书 T14 仓库整合版本门禁与 T13 跨文件语义冲突预警的首个可核对增量。设计参考 Bors 合并队列批准 SHA 核对、Git 持锁旧值核对、Prow Tide 整批成员核对与 Renovate 同目录清单与锁文件关联。队列在 `requireTaskCandidateIntegrity` 中统一校验任务 `COMPLETED`、双向反链 `repositoryIntegrationCandidateId`、项目归属、验收记录、执行来源与 `acceptedVersion` 一致性，写后反链丢失进入 `ADOPTION_UNKNOWN` 并保留 `writtenPaths`。`inspect` 先计算队首与路径阻塞，存在阻塞时保持 `PENDING`，成为队首后通过 `resolvePredecessorChain` 验证同队列同物理工作目录的唯一连续 `APPLIED` 前序链以推进 `targetSnapshot` 并记录 `predecessorAttemptIds`，全部剩余文件冲突或存在外部改动时转入 `STALE`。登记前目标变化仍保留检查点与文件预览能力。采纳写前复核 `expectedTargetVersion` 与最新目标快照，尝试记录与回执保存 `selectionDigest`、`predecessorAttemptIds` 与 `evidenceScope`。[仓库整合队列契约](repository-integration-contract.md) [Bors 批准 SHA 核对](https://github.com/rust-lang/bors/blob/52be3c677e4312bd92b0ae01672de49b4e6576d2/src/bors/merge_queue.rs#L606-L635) [Git 持锁旧值核对](https://github.com/git/git/blob/d82adb61ba2fd11d8f2587fca1b6bd7925ce4044/refs/files-backend.c#L2507-L2533) [Prow 整批成员核对](https://github.com/kubernetes-sigs/prow/blob/b8e11f0643240639bdc942403f5d62697f68188d/pkg/tide/tide.go#L1034-L1098) [Renovate 清单锁文件关联](https://github.com/renovatebot/renovate/blob/9fa726c22be5b3c8f4d60152070314fc30c84a10/lib/modules/manager/npm/extract/index.ts#L61-L99)

新增 `RepositoryIntegrationConflicts` 核对同目录 `package.json` 与 `package-lock.json`（`lockfileVersion` 2 或 3 的 `packages[""]` 直接依赖），使用严格 UTF-8、大小上限（清单 64 KiB、锁文件 2 MiB）与 SHA-256 校验，在格式不支持、超限或 JSON 无效时显式返回 `INSUFFICIENT_COVERAGE`。Web 队列预览区增加 `evidenceScope`、`semanticWarnings` 与 `semanticCoverage` 校验与展示，明确提示原验证与独立审查不自动适用于新组合。队列预览继续返回 `combinationValidation = "NOT_IMPLEMENTED"`，组合自动重跑验证与独立复审留待后续迭代。

首轮 `RepositoryIntegrationQueueTest` 37 项中 35 项通过、2 项失败，分别暴露 `RepositoryIntegrationConflicts` 遗漏 `lockfileSpec` 字段，以及授权撤销时 `inspect` 未持久化 `STALE` 且 `adopt` 在 `inspect` 前提前抛出 409。修复两处问题后定向复验 5/5 通过。最终版本 `0.2.0-alpha.83` 通过 `verify:version`、Web 生产构建（主 JS 805.61 kB 超过 500 kB 告警）、Web 队列 Playwright 63/63（首轮 61/63，修正新增用例短哈希 10 位断言后 2/2 复验通过，1440px 与 430px 截图已人工检查）、核心打包定向回归 184/184、`RepositoryIntegrationRuntimeTest` 28 通过与 2 项 POSIX 专属跳过、冻结生产 JAR 真实浏览器与独立 Worker 仓库整合烟测 9/9 及确定性协议烟测 41/41。上版 alpha.82 提交 `9d601a6` 的 GitHub Actions Run `49699174342` 在本次发布时仍处于进行中状态（匿名 REST API 受 403 限流），待完成后核查归档。本机未在 Windows 上重跑全量 Linux 离线套件及修复后的整套 37 项 `RepositoryIntegrationQueueTest`，交由推送后的三平台 CI 覆盖。[alpha.83 验收回执](qa/alpha83-repository-integration.json)

## alpha.82 圆桌逐项质疑、同源归并与一次只读补证

新建固定 API 圆桌默认启用 `roundtableHandoffVersion=3`（原生 CLI 保持 2，旧任务兼容）。`RoundtableHandoff`、`RoundtableAnswer` 与 `RoundtableCompletion` 将质疑阶段按 `P1/P2/P3` 原文短引与 `evidenceId` 绑定，汇总阶段按 `C1/C2/C3` 记录决策理由及 `recommendation`、`counterexample`、`unknowns`，并按任务、版本、规范路径与内容摘要去重生成同源 `S` 编号。结构缺项时触发最多一次只读补证，二次仍缺项保留 `INCOMPLETE` 与 `unresolvedDraft`，实施阶段精简重复引文。[圆桌阶段交接](task-dispatch-contract.md#圆桌阶段交接) [OpenReview 逐篇回应](https://github.com/openreview/openreview-py/blob/bd7f7f3c94615df1e7003843a60aad6538f6cefb/openreview/venue/invitation.py#L1187-L1212) [STORM 同源归并](https://github.com/stanford-oval/storm/blob/fb951af7744dab086e34962e9bc6fe878e145f83/knowledge_storm/storm_wiki/modules/storm_dataclass.py#L188-L207) [Haystack 字段定位](https://github.com/deepset-ai/haystack/blob/7d51ac80d8248fcb15b51059d76a3672c602059f/haystack/components/validators/json_schema.py#L194-L207) [PydanticAI 追问上限](https://github.com/pydantic/pydantic-ai/blob/cf91345c84a7e9b6baf5d9d10f975508f83e5de8/tests/test_agent.py#L505-L571)

独立审查复现两项问题并已修复。恢复交接时通过 `RoundtableFileReads.originalsMatch` 定点复核原文件操作回执、模型请求与当前快照，并核对 `initialRequestId` 与 `finalRequestId`。非团队 API 圆桌讨论经 `DiscussionTools` 传入当前运行权限，角色能力收窄为只读时首答与补证均不暴露多余内置工具。候选 `checked-04` 修改实施提示词导致 Windows 与 Linux 上 `WorkbenchEngineTest.writingGuidanceRespectsTheTaskAndScope` 各两条断言失败，恢复“授权读取范围”精确措辞并保留原断言后在最终候选 `checked-05` 全部通过。

最终候选 `checked-05` 的 363 份核心输入与主仓逐项一致。Windows 定向构建 236/236 通过，产出 461 个已编译类，同一 JAR 完成确定性协议烟测 41/41（71 次请求，核心退出码 0）。隔离探针回归 4/4 通过（覆盖旧版 v2 兼容、正文 `[P1]/[P2]` 脱敏保留、初稿异议保留且 `INCOMPLETE`、独立 Worker 移走首份读取回执后首次与续跑均进入 `WAITING_INPUT` 且续跑 0 新增请求）。Linux 离线完整构建 `final-02` 覆盖 158 类 2,347 项，2,318 项通过、29 项 Windows 专属跳过、0 失败与错误，含必需沙箱 25/25，461 个已编译类与 Windows 一致。因最终收尾核验时 Docker Desktop 守护进程未运行，未再次进入容器执行 `--inside` 复查，已完整核验宿主机回收的 `evidence/` 清单、回执、日志与 158 份 Surefire XML。生产 Web 在 Edge 和模拟 API 下定向验证 92/92（含圆桌 10 项，426 次静态请求，46 张历史截图不变，Vite 主 JS 804.26 kB 超过 500 kB 告警），两份真实 Java 归档脱敏回放 4/4（28 次展开检查中重复初稿由 20 降至 0、末稿缺失由 16 降至 0）。[构建与场景回执](qa/alpha82-roundtable-handoff.json)

前三轮候选（`checked-01` 至 `checked-03`）在本地 Qwen3 4B 执行单模式圆桌共 83 次请求，其中第三轮 `run-82-ria06l_u` 绑定 21 项文件读取与 9 条逐字引文，v7 严格验收 0/1、语义复核 2/24 通过。最终候选 `checked-05` 使用同一模型执行完整三模式 `run-82-driky3f_`（仅调整本地脚本 `model_service()` 按时间倒序发现就绪 `serve-04`，未改提示词与评分规则），共 46 次请求、17 次 Agent 运行与 49 份物理文件工具日志均与 SQLite 逐项一致。三模式均通过平台验证、独立审查与补丁重放（3/3，各通过 14 项检查），均停在待验收。v7 严格自动验收 0/3，人工语义复核 2/27 通过。

| 最终候选（`run-82-driky3f_`） | 请求 | 修复轮 | 语义通过 | 核对结果 |
| --- | ---: | ---: | ---: | --- |
| 流水线 | 10 | 0 | 0/2 | 实施阶段多读 `verify.mjs` 触发 `WRITE_SEQUENCE`。分析未给出修改建议，实施者在 01:54:39 UTC 提前宣称已通过同版本验证，早于 01:54:41 UTC 平台回执。 |
| 圆桌 | 25 | 1 | 2/23 | 绑定 21 项文件读取、15 项目标引用、5 条逐字短引并触发 3 次有界只读补证。`proposal-architect` 与 `repair-1` 通过语义复核，其余质疑与汇总存在信封尾部附加文本、错误恒定 12 建议、算术错误与非法小数反例。 |
| 主副 | 11 | 0 | 0/2 | 委派与等待链路完整，主调查准确引用证据标识、计价单编号与完整规则。子任务额外调用 `list_files` 触发 `DELEGATED_READ_ONLY`，实施者在 02:00:50 UTC 提前宣称 14 项断言通过，早于 02:00:56 UTC 平台回执。 |

alpha.81 提交 `176dd18` 的三平台 CI（Actions #142）全部通过，Ubuntu、Windows 与 macOS 三个作业自然完成，共 167 步成功、13 步平台跳过。[alpha.81 三平台 CI](qa/alpha81-ci-176dd18.json) [原始作业](https://github.com/lihe-he/multi-agent/actions/runs/49488530973)

## alpha.81 圆桌阶段隔离与同版恢复

新建固定圆桌按角色、版本和原始运行核对每份答复。三位质疑者各自收到同一组三份提案，团队收件箱只收用户发来的资料。汇总阶段收到六份答复，实施阶段再加汇总结果。等待容量时工作区发生变化，平台在本阶段首个请求扣费前停止派发。已完成实施的任务可直接复验，实施中断后选择重新验证会从当前文件重新讨论。[圆桌阶段交接](task-dispatch-contract.md#圆桌阶段交接) [AutoGen 分层输入](https://github.com/microsoft/autogen/blob/8390985108cb1e3881f5f7297765758d8ad2540c/python/docs/src/user-guide/core-user-guide/design-patterns/mixture-of-agents.ipynb?plain=1#L154-L170) [LangGraph 前驱身份核对](https://github.com/langchain-ai/langgraph/blob/5bb7f06ed48dbf032e1d072de27cbcf4f2c6d5a1/libs/langgraph/langgraph/channels/named_barrier_value.py#L54-L79)

首轮 Linux 构建暴露 SOURCE 授权字段缺失，Worker 在模型请求前停止。根派发与 SOURCE 改用同一份授权快照。随后 Windows 和 Linux 均复现关闭动态协作的草稿切换 Workflow 后缺少团队的错误。首次分配团队编号时，核心在同一事务中保存任务、团队及事件。启动迁移为已有流程和编号的历史任务补建缺失记录，消息序号接续原最大值。[团队恢复](team-contract.md#工作流团队恢复)

独立复查在第四个候选上复现两项问题。恢复旧检查点后，已撤销的新记录遮住了原提案。另一次修复收到了副本变化或执行失败的审查。最终候选按最近的未撤销原件选择讨论成果，并核对检查回执的结果版本、原操作、租约及独立审查运行。正常验证失败、独立审查否决及其阻断问题仍交给修复者。两项原测试在最终候选通过。

最终候选的 354 份核心输入逐项匹配。Windows 定向 8 类 184 项通过，同一 JAR 在本地确定性 HTTP 服务及独立 Worker 上完成 41 项协议验证。三位提案者共发起 6 次请求，均未携带前序交接材料。Linux 完整构建覆盖 154 类 2,310 项，2,281 项通过、29 项跳过，含必需沙箱 25/25。两个平台 JAR 的 469 个应用文件逐字节相同。生产 Web 在 Edge 和模拟 API 下定向验证 10 个文件，183 项通过，808 次静态请求成功。Vite 报告部分分块超过 500 kB。[构建与场景回执](qa/alpha81-roundtable-handoff.json)

使用同一 Qwen3 4B 和 v7 公交计价任务，第四、第五个候选各执行三种模式。第四个候选使用 44 次请求，流水线首轮声称已改动但只有读取，修复轮才写入。三个补丁重放各通过 14 项。严格验收 0/3，语义复核 4 项通过、23 项失败。最终候选在首轮完成三次写入，45 次请求及租约、16 次 Agent 运行与 SQLite 逐项相符。51 次工具调用来源均已核对，其中 42 次读取、3 次写入、4 次列目录、委派和等待各一次。三个任务独立审查均批准，补丁重放各通过 14 项，均停在待验收。严格验收 0/3，语义复核 6 项通过、20 项失败。

| 最终候选 | 请求 | 语义通过 | 核对结果 |
| --- | ---: | ---: | --- |
| 流水线 | 7 | 0/2 | 实施额外读取验证脚本。实施者在 06:37:30 UTC 报告验证成功，平台在 06:37:32 UTC 取得回执。 |
| 圆桌 | 22 | 5/22 | 七份分析均超过 150 字，九项逐提案质疑均缺少对应依据。测试质疑正确指出 5 公里旧实现收 16 元、应收 14 元。汇总遗漏异议和未知，实施额外读取验证脚本。 |
| 主副 | 16 | 1/2 | 子任务和实施各额外列目录，子任务与主调查都遗漏计价单编号。 |

下一轮将以原提案编号检查质疑覆盖，按原始文件和基线归并引用，保留异议、处理理由与待核验项。字数、计价字段和具体工具顺序来自本次场景。业务结论继续逐项复核。[LLM Council 标签映射](https://github.com/karpathy/llm-council/blob/92e1fccb1bdcf1bab7221aa9ed90f9dc72529131/backend/council.py#L49-L74) [Polis 异议来源](https://github.com/compdemocracy/polis/blob/f17bfdf47b47c30f901528367eb970cc420503bf/math/src/polismath/math/repness.clj#L293-L323)

alpha.80 提交 `ea51552` 的 Ubuntu 与 macOS 作业成功。Windows 核心 2,269 项中 2,234 项通过、34 项跳过、1 项失败。`AgentDefinitionMcpTrialsTest` 准备样例时基线命令退出码为 0，标准流未完整处理，预期 `FAILED`、实际 `UNKNOWN`。模型与 MCP 请求均为零。该归档无法定位具体管道或原因。alpha.81 增加各流的 I/O 和日志状态，Worker 内三条流共用三秒收尾窗口。跨进程日志回执仍可能继续等待。原失败用例在本机定向复验通过。[三平台回执](qa/alpha80-ci-ea51552.json) [原始作业](https://github.com/lihe-he/multi-agent/actions/runs/49275642523)

## alpha.80 同版基线与逐轮团队工具

固定模式的根模型阶段按实际输入版本与授权接收必要检查基线。原生阶段重建提示时复核同一份输入。独立审查读取自己的副本，修复阶段只从同版摘要取得基线。首次独立复查发现 8 种错配或缺失租约仍可交接，补齐关联核对后，隔离回归 115/115、原生输入夹具 4/4 通过。[根阶段输入](task-dispatch-contract.md#根阶段的基线与团队工具)

工具列表按每轮实际上下文重算，剩余次数依据累计消耗。执行端核对根任务、父运行、深度、权限和实际副任务状态。独立 Worker 在三次调用扣费后开发余额分别为 2、1、0，委派工具从三次均可见变为仅前两次可见。首轮修订遇到旧 Git 测试目录清理失败，保留现场后同输入回归 18/18 通过。[OpenAI Agents 逐轮工具](https://github.com/openai/openai-agents-python/blob/bad1b666776cb63989639ea02151fdad612818fb/src/agents/run_internal/run_loop.py#L2611-L2628) [交接过滤](https://github.com/openai/openai-agents-python/blob/bad1b666776cb63989639ea02151fdad612818fb/src/agents/handoffs/__init__.py#L159-L173) [LangGraph 剩余额度](https://github.com/langchain-ai/langgraph/blob/5bb7f06ed48dbf032e1d072de27cbcf4f2c6d5a1/libs/langgraph/langgraph/managed/is_last_step.py#L18-L24) [Codex 深度限制](https://github.com/openai/codex/blob/8b7448bd1489ccff187abb4d59a35809f9fd020d/codex-rs/core/src/tools/handlers/multi_agents/spawn.rs#L76-L85)

Windows 源码分析首轮 43/44，团队场景第三轮的委派断言仍按是否开启协作判断。实际已消耗开发额度 3 次，剩余 1 次为审查预留。修正这项测试后，真实 TypeScript 5.7.2、独立 Worker 和模型工具往返 44/44 通过。场景候选和提交候选的 353 项核心输入仅这份测试文件不同，两个 Windows JAR 的 467 个应用文件逐字节相同。两个候选各自完成 Windows 定向构建 191/191、确定性协议 41/41 和 Linux 完整构建。Linux 每次 153 类共 2,276 项，2,247 通过、29 跳过，零失败和错误，含必需沙箱 25/25。归档均核对 163 项文件。[构建与任务回执](qa/alpha80-baseline-team.json)

真实模型使用场景候选，与 alpha.79 第三批使用同一 Qwen3 模型和 v6 脚本，分三份隔离项目执行。自动断言核对写前读取、独立审查、补丁重放和任务验收。共 74 次请求，29 份 Worker 租约、64 份物理工具日志及 9 份审查必读原件核对一致。三个模式都在首轮写入完成修复，补丁逐字节相同，在干净项目中重放各通过 14 项检查。[SWE-bench 断言分组](https://github.com/SWE-bench/SWE-bench/blob/02e7a74ffd0b707aab73d203fe87bdc7c76afc8e/swebench/harness/grading.py#L378-L391)

| 模式 | 请求 | v6 场景结果 | 额外复核 |
| --- | ---: | --- | --- |
| 流水线 | 18 | 已验收，生成一个整合候选 | 实施者在平台发起本轮验证前宣称全部 14 项通过，稍后平台取得成功回执。 |
| 圆桌 | 42 | 待验收，七段分析均超过 150 字 | 六个结构化字段均正确。各质疑者收到三份完整提案，后两位还能看到先前质疑。输出集中复述原始缺陷，缺少逐项反例和同源辨识，汇总遗漏异议与未知。 |
| 主副 | 14 | 已验收，生成一个整合候选 | 委派和等待各一次，主调查所引证据编号和子任务原文一致。副任务额外查看一次团队成员。 |

三个实施阶段均有约定三步以外的工具调用。v6 允许写入前后额外调用。v7 保留 188 项原断言，加查实际调用顺序、提前宣称验证成功和副任务额外操作。对上表同一批归档离线重算，三种模式均有缺项，严格口径 0/3。原场景验收事件和后续复核结果分别保留。下一轮核对每位质疑者的提案来源、反证及汇总中的分歧处置。

alpha.79 早期 `reviewFiles` 快照的本机 Windows 全量构建共 153 类 2,241 项，2,202 通过、37 跳过、1 失败、1 错误。STDIO 等待调用超时，定向复验 2/2 通过，超时原因待查。根派发测试夹具缺少原 Worker 租约，alpha.79 提交版已补齐。[首次与定向复验](qa/alpha79-review-evidence.json) [全量结束记录](qa/alpha80-baseline-team.json)

alpha.79 提交 `4f343ff` 的 Ubuntu 作业在第 7 步启动 6 秒后退出 1。公开归档 73 项中，72 项与该提交的文件相同，新增一份系统路径报告。缺少 Maven 输出和 Surefire 原件，失败原因待确定。macOS 作业成功，55 步通过、5 步按条件跳过，包含上次出错的第 27 步。alpha.80 为两项 Maven 检查显式选用带 `pipefail` 的 Bash，并通过 `tee` 同步保留控制台和文件日志。Windows Git Bash 和 Linux 实测 16/16，覆盖模拟退出 0、37 和 Maven 实际退出 0、1。首轮日志断言把 `Non-readable` 预期为 `Non-parseable`，已按原文修正。[Ubuntu 归档](qa/alpha79-ubuntu-step7-verified.json) [GitHub Actions](https://github.com/lihe-he/multi-agent/actions/runs/49263838693) [Runner Shell 参数](https://github.com/actions/runner/blob/75697f7df6b1104a47f8109b276e38f700fd921f/src/Runner.Worker/Handlers/ScriptHandlerHelpers.cs#L13-L20)

## alpha.79 独立审查必读文件与提案来源核对

API 根任务和定时计划可指定最多 12 个必读文件。独立审查在只读副本中获取每个文件的完整文本。缺项时允许补读一次，仍缺项则保留修复次数并等待输入。交付与人工确认均核对必需命令的顺序和次数、最新独立批准、原操作、Worker 租约及代次。缺失双向关联的历史回执可经重新验证补齐。历史记录留存。[任务协议](task-dispatch-contract.md#独立审查必读文件)

逐项材料核对参考 in-toto，当前版本检查参考 Prow，原 Worker 关联参考 client-go 和 Temporal 的租约与执行身份。独立提案按声明输入和实际写入追溯来源，排序依赖只控制执行顺序。Workflow 的直接输入、改名中继、只读中继及合并文件均覆盖到恢复路径。[in-toto](https://github.com/in-toto/in-toto/blob/e352b43ad7cb8915d84c36d791aa61346152a0a3/in_toto/verifylib.py#L1190) [Prow](https://github.com/kubernetes-sigs/prow/blob/6e8f2cf1a5987fa09416b26b560c55a5d86408a4/pkg/tide/tide.go#L1041) [client-go](https://github.com/kubernetes/client-go/blob/494d62c5edeff3b84f2e6b3e757554c13bc3648f/tools/leaderelection/leaderelection.go#L621-L643) [Temporal](https://github.com/temporalio/sdk-java/blob/112769ca18aa413758afd6b002aee2390430d435/temporal-sdk/src/main/java/io/temporal/internal/activity/HeartbeatContextImpl.java#L493-L496) [LangGraph](https://github.com/langchain-ai/langgraph/blob/84ced603d3a201ab0f9379936bb35868e243f3f3/libs/langgraph/langgraph/graph/state.py#L1520-L1578)

Windows 原实现中 10 组 Worker 身份错配均能错误完成验收并生成整合候选。修正身份检查并让根测试夹具通过实际派发建立租约后，定向 14/14、扩展 48/48 通过。旧候选完整测试中，STDIO 试运行等待超时，根派发夹具缺少租约。身份修正后 STDIO 定向复验 2/2 通过，首败原因待核对。旧候选与生产 Web 联调的预约详情及重启 10/10 通过。生产 Web 在 Edge 上定向 25/25、完整 756/756 通过，Vite 提示主分块偏大。[预约详情](qa/alpha79-model-request-leases-win32.json) [批次记录](qa/alpha79-review-evidence.json)

Linux 文件交接原先有 3 个用例漏判，修复后 5/5、Workflow 回归 153/153 通过。第一次完整构建因容器退出中止。第二次的 153 份 Surefire 报告共 2,260 项，2,231 通过、29 跳过、零失败和错误，含必需沙箱 25/25。随后 Spring Boot 重新打包因离线仓库缺少 5 项依赖退出 1。补齐独立仓库后单独打包成功，353 项输入、450 个应用类、539 个测试类与原件一致。

在 Linux 完整测试和第三批模型任务结束后，独立复核又发现 8 个租约错配用例可错误完成验收。提交版补充核对工作目录、操作类别、操作类型和运行编号。Windows 定向 160/160、本地确定性协议 41/41 通过。JAR 的 467 个应用文件与编译输出逐一一致。Linux 以相同的 353 项源码输入完成六类定向构建，197/197 通过，JAR 的 450 个类与编译输出一致。

三批真实任务由本地 Ollama Qwen3 执行，样例基线在 4 公里实收 14 元，规则要求 12 元。每批使用独立项目副本，分别保留模型请求、命令、读取、写入和验收记录。各批的 JAR 和场景脚本均有变化，批次间的差异无法单独归因给某项产品改动。[批次摘要](qa/alpha79-review-evidence.json)

| 候选 | 请求 | 协作验收 | 核对结果 |
| --- | ---: | ---: | --- |
| 早期 | 87 | 0/3 | 最终实现各通过 14 项业务检查，三次独立审查均缺读取原件。主副另有越域读取被拒、重复委派和 Windows 保存回执失败，32 次请求从 SQLite 核对。 |
| 加入必读清单后，场景 v5 | 94 | 1/3 | 流水线完成验收。三模式共 9 份必读原件有效。圆桌提案及质疑误判计价。主副首次只加注释，修复一没有写入，修复二漏读规则。 |
| 核对 Worker 编号和代次后，场景 v6 | 83 | 0/3 | 三份补丁在干净仓库重放，各通过 14 项检查，9 份必读原件有效。流水线误判原始实收金额，圆桌字段缺失、判断有误且部分输出超长。主副调查漏引等待回执，实施阶段重复委派且没有写入，修复后通过业务检查。三个任务都停在待验收。 |

alpha.78 提交 `a3de73a` 的 Ubuntu、Windows 作业通过。macOS 在第 27 步核对预约详情时，本地进程授予编号仍隐藏。alpha.79 的浏览器脚本逐项展开并刷新三组原件后再比对编号。[三平台 CI](qa/alpha78-ci-a3de73a.json) [macOS 记录](qa/alpha78-macos-step27-verified.json)

## alpha.78 恢复待发修复与核对预算

验证或独立审查退回时，核心在同一事务保存原结论、修复轮次、版本和交接范围。首个修复请求计费前暂停或耗尽预算，可在重启后继续原轮次。请求已领取且取消结果不明时先核对原操作。重新验证清除待发项，保留历史及两轮上限。详情页在「恢复与继续」展示触发原因和轮次。[派发协议](task-dispatch-contract.md#待发修复与预算) [设计依据](research/pending-repair-and-native-config-2026-12-13.md)

Edge 与主仓 JAR 在中文空格路径的 Git 项目中完成联调。主副任务关闭委派，首次独立审查退回时用完 3 次调用，其中预留用量 1 次。核心在原目录重启后，总额从 3 调到 9，预留从 1 调到 3。接口、摘要和详情同步显示剩余 6 次、开发可用 4 次。修复使用原问题和文件读取版本，验证、复审和验收绑定同一新版本。最终 7 次调用包含原 3 次。另一任务重新验证后暂停并保留修复历史。两次旧版对照均复现余额为零，分别因验收确认框和重复目标中止，修正夹具后完整通过。

Windows 官方 Codex 0.177.1 和 Claude Code 2.1.319 通过本地确定性服务完成两款普通根和混合流程，3/3 通过。两个根各 7 次本地请求、3 次阶段输入消费，额外 MCP 服务收到零次请求。Codex 关闭插件、应用和钩子。Claude 两次路由探测可见注入的插件目录，3 个实际会话均已清除。源码分析 44/44 通过，含两款确定性 CLI 在预算耗尽及等待容量时暂停、更换 Worker 后继续原轮次的 4 项检查。[SOURCE 契约](source-analysis-contract.md)

主仓与隔离构建分别通过 273 项定向测试，两个 JAR 的 605 个文件条目逐字节一致。首次隔离协议驱动在启动前缺少目录，补齐后隔离与主仓各通过 41 项。Windows 完整核心 152 类共 2,176 项，2,139 通过、37 跳过，零失败和错误，执行前后 351 份输入一致。生产 Web 在 Edge 上首次通过 752 项，含待发修复 13 项。静态服务收到 14 次模拟接口未覆盖的请求，返回 404。Vite 提示主分块偏大。[Windows QA](qa/alpha78-pending-repair-win32.json)

工作区写入验收先确认最新根执行成功，再读取原写入租约与释放回执。首轮 21 项业务检查通过，进程检查有 1 项缺少启动时间，失败清理另有 3 项。按原身份只读复查确认 1,294 个原进程均已停止。脚本保存首次未知记录，仅对缺少启动时间的身份追加一次只读核对。复验 22/22 通过，6 个任务、32 次本地请求，覆盖 CLONE 和 WORKTREE 的重新验证、授权及释放故障、未知结果重启与显式核对。两次进程检查各复读 1 项，均确认 1,288 个已观测原身份全部停止。复验使用与主仓一致的 84 份输入。

Linux 最终定向回归去重后 51 类共 1,038 项，1,023 通过、15 项 Windows 专属跳过，含必需沙箱 25/25。最初的 1,029 项全部保留，新增预算 5 项、重启 4 项。开发对照中发现的核对清单缺失和已计费取消恢复问题均保留失败记录。真实供应商、受管环境和官方 CLI 的严格操作系统沙箱仍待核验。[Linux QA](qa/alpha78-pending-repair-linux.json)

## alpha.77 普通原生根任务的源码快照与覆盖范围

当前策略批准的普通 Codex 和 Claude Code 根任务通过 `stage_input.source` 领取原操作的 TypeScript 快照与覆盖摘要。输入经原领取、权限和登记视图核对，完整对象纳入阶段证据摘要。只给读取或只给搜索权限时跳过捕获。沿用 alpha.76 策略的草稿通过批准、执行和验收，任务、根执行、派发授权三处版本一致。旧版 API 根路径仍要求当前 SOURCE 策略。[SOURCE 契约](source-analysis-contract.md) [开源依据](research/native-root-source-input-2026-12-13.md)

Windows 的 `npm run test:source` 通过 40 项，包含 9 项普通原生根、2 项原生流水线修复、5 项 API 模型工具往返和 24 项快照捕获。用独立 Worker 与确定性 CLI 核对设计和实现读取的原始 `.ts`，修复读取实现后版本和新增 `.tsx`，每次写入后的阶段输入与原始对象相等。早期两条五阶段流程达到 150 秒等待上限，修复夹具单设 360 秒后两项通过。此处仅覆盖同次根尝试内的修复。

Windows 官方 Codex 0.177.1 和 Claude Code 2.1.319 连接本地确定性模型。Claude 两次在创建任务前等待路由探测 10 秒超时。探测依次执行版本与帮助命令，各允许 15 秒。两款测试将探测请求与 Web 的 30 秒期限对齐后，普通根与混合 Workflow 三项通过。每款根 CLI 各 7 次模型请求、3 次阶段消费，调查与实现登记两个不同视图，各计入一份项目源码。独立审查输入仅有身份与提示。两套构建的 351 项核心输入只在这两份官方测试中有差异。[Windows QA](qa/alpha77-native-root-source-win32.json)

Linux 通过的三批回归按用例去重后共 39 类 726 项，713 通过、13 项 Windows 专属跳过。25 项必需沙箱检查全部通过。保留首批补充回归归档纠正记录、第二批 Worker 启动或身份核验异常，以及第三批完整结果。[Linux QA](qa/alpha77-native-root-source-linux.json)

主仓和隔离构建分别通过 352 项定向测试，两个 JAR 的 605 个文件条目逐字节一致。隔离 JAR 首轮协议验收第 17 项遇到 `EOFException`，请求账本 4 次成功、1 次 `UNKNOWN`。本地模型夹具改为每轮回复后关闭连接，同一 JAR 复验及主仓 JAR 各 41/41 通过，核心自然退出 0。生产 Web 构建成功，Vite 提示大分块。Windows 按打包输入完成 152 类共 2,144 项，2,107 通过、37 跳过。

提交 `7bd68a1` 的第 138 次 CI 在 Ubuntu 和 macOS 成功。Windows 核心 2,110 通过、34 跳过，作业在第 44 步工作区写入验收失败。归档中 WORKTREE 重新验证的根执行已记录成功和释放保护，同批并行查询却读到 `HELD`。失败清理前，同一次执行的同一租约已为 `RELEASED`，请求数仍为 6。alpha.78 调整了读取顺序并在本机复验。[三平台 CI](qa/alpha77-ci-7bd68a1.json) [原始回执核对](qa/alpha77-native-root-source-win32.json)

完整核心验证按上述打包输入启动。随后只调整 `WorkflowExecutionTest` 的并行 MCP 夹具，让先收到请求的节点先返回工具调用，并逐个检查两个节点的原调用来源。Windows 通过正常和断连两项。Linux 在模型预约前控制两个节点的先后顺序，两种顺序各通过两项。正常时首个回执完成后才登记第二个操作，断连时只登记一个 `UNKNOWN` 操作。提交与打包的两份输入摘要均已保留。[并行 MCP 验证](qa/alpha77-native-root-source-win32.json)

## alpha.76 API 根任务按实现节点选择 Codex 和 Claude Code

新建任务、流程换版和重新开始共用节点选择器。仅职责路由为空、实际权限包含整个项目的读取、搜索和写入的实现节点可选原生引擎。提交复核根路由版本、额外路由版本和节点接收者摘要。已选任务使用固定职责版本，运行中复核职责启用状态和项目归属。[流程协议](workflow-contract.md) [开源依据](research/native-workflow-stage-handoffs-2026-12-13.md)

Windows 官方 Codex 0.177.1 和 Claude Code 2.1.319 通过转发启动器连接本地确定性服务。Codex 写入 `source.txt`，Claude 核对命名交接和实际文件后追加一行，API 节点检查两份成果。根任务完成整合、验证、独立审查和验收接口调用。另以确定性 CLI 覆盖仅握手、等待补证据、复用上游后新建下游尝试、取消及十项来源字段篡改。共享 Worker 并发测试覆盖未消费、仅有线程启动事件和残缺 JSON。

同一批 349 项核心输入用于 Windows 定向打包 129/129、原生根与混合工作流及取消 24/24、Linux 定向 232 项中 229 通过和 3 项 Windows 专属跳过。Linux 必需沙箱 25/25 通过。首批协议验收的只读预检断言漏列 `nativeRouteSelectable=false`，更新断言后同一隔离 JAR 41/41 通过。官方 CLI 的真实供应商计费、用户有效配置及严格 OS 沙箱仍待核验。

生产 Web 在 Edge 上 739/739 首次通过，其中流程测试 32 项。静态服务器收到了 14 个未由夹具处理的 API 请求，均返回 404。独立重建的 20 个产物字节一致，Vite 给出大分块提示。Edge 与实际 JAR 完成 12 步草稿配置操作，三种内置模板和双实现节点流程均可保存。路由互换后旧摘要和旧快照各返回 409。核心重启后保留 4 份草稿、1 份历史，数据库完整性检查通过。该浏览器样本的模型请求和流程运行数均为零。[alpha.76 QA](qa/alpha76-native-workflow-stage-input-win32.json)

主仓重新打包通过 129 项定向测试。JAR 的 605 个文件条目与隔离打包逐项一致，含 465 个应用文件。主仓 JAR 的 41 项协议检查全部通过，运行前后摘要一致，核心和验收进程均自然退出 0。

本机完整核心验证退出 1，152 类共 2,130 项，2,090 通过、3 失败、37 跳过。3 项失败均在 `CheckpointEngineTest` 注入故障前等待基线根执行收尾超过 90 秒。两份现场的审查快照缺少回执，任务、根执行和写租约处于 `UNKNOWN`，另一份任务暂停且写租约已释放。超时清理可能影响现场，根因待查。349 项输入和原时限一致的定向复验通过全部 21 项。[本机验收](qa/alpha76-native-workflow-stage-input-win32.json)

提交 `5ab5438` 的 Ubuntu 和 Windows CI 通过。macOS 核心共 2,130 项，2,083 通过、1 失败、46 跳过。并行 MCP 夹具固定要求 `second` 先等 `first` 调用工具。现场显示 `second` 先占用容量为 1 的模型路由，`first` 的调用数为零，两个节点相互等待。首个 MCP 请求等待 75 秒超时。归档 ZIP 校验通过，复制时 SQLite WAL 有变化，数据库只读检查通过但现场副本存在缺口。[三平台 CI](qa/alpha76-ci-5ab5438.json) [归档复核](qa/alpha76-native-workflow-stage-input-win32.json)

## alpha.75 普通原生根任务与取消收尾

普通原生根任务在实际 Worker 调用中提供 `stage_input`。标准输入固定为取资料指令。每次读取都核对已确认的任务、原执行和写入租约、阶段身份、Worker 领取和有效期、工作区、路由和权限。按发送前的原文核对输入，返回时对 JSON 文本值递归脱敏。圆桌提案按独立输入执行，修复与审查使用派发时固定的问题、差异和验证资料。撤销、过期、任务或输入变化会终止本次读取。工具发现与输入消费分别记录。[阶段输入研究](research/hybrid-cli-stage-input-followup-2026-12-11.md)

并发取消与命令自然结束共享停止结果。进程账本区分可核验的空后代集合与无法核验的结果。等待结束前再次同步停止状态和已登记后代。回归先复现末次核查中收到取消却返回 `SUCCEEDED`，修复后 Windows 和 Linux 的 8 项取消回归均通过。Linux 还核对 Worker 原领取、进程、预算和延迟文件效果。[进程身份研究](research/process-identities-2026-11-18.md)

Windows 定向 20/20 通过，含协议协商 10 项、取消 8 项和官方 Codex 0.177.1、Claude Code 2.1.319 各 1 项。每款经测试启动器向本地确定性服务发出 7 个请求，3 个会话分别领取调查、实现和审查资料，文件交付后通过根验证与独立审查并完成验收。授权撤销后的探测均返回 401。Linux 独立环境 59 项中 56 通过、3 项 Windows 专属跳过，必需沙箱 25 项全过。沙箱测试使用 Docker/WSL2 环境，官方 CLI 测试的严格 OS 沙箱和真实供应商仍待验收。

主仓全量验证、Windows 定向、Linux 定向与隔离打包的 345 项输入逐项匹配。隔离打包的 JAR 为 45,433,120 字节，SHA-256 为 `c5809d92b56de700aac802cb1b714b6e5b18d08002ae27adec7e175f1c7ad70e`，本地 HTTP、实际 Worker 与 API Workflow 协议 41/41 通过，运行前后摘要相同，核心与烟测均自然退出 0。生产 Web 构建、版本核对通过。[alpha.75 QA](qa/alpha75-native-root-stage-input-win32.json)

前两批本机全量验证缺少自然结束回执，第 03 批于 18:05 自然退出 1，150 套共 2,114 项，2,067 通过、11 失败、36 跳过。团队任务等待超时 7 项、终端基线收尾超时 2 项、菱形工作流的双请求会合失败 1 项、工作区写锁恢复后新根收尾超时 1 项。原时限同源复验中团队与流程各 14 项通过，工作区写锁 8 项通过，终端两次分别 9/10、8/10，超时均在启动终端之前。[本机复验](qa/alpha75-native-root-stage-input-win32.json)

提交 `55ae1ec` 的 GitHub Actions 第 136 次运行在 Ubuntu、Windows、macOS 均成功，含三个核心验证步骤和 Ubuntu 必需沙箱。结论来自公开作业与步骤状态，CI 测试项数另计。[作业记录](qa/alpha75-ci-55ae1ec.json) [GitHub Actions](https://github.com/lihe-he/multi-agent/actions/runs/49083505404)

## alpha.74 原生阶段输入桥接入 Worker

阶段输入桥接入原生 Codex/Claude 适配器和实际 Worker 协议，核心实际 loopback 地址、短期令牌及输入摘要绑定原任务和调用。Codex 通过命令行配置固定 `stage_input` MCP 服务，以 `shell_environment_policy.exclude` 排除 shell 子进程直接继承桥令牌。Claude 通过内联 JSON 引用令牌环境变量，配合严格 MCP 配置、restricted 模式及工具白名单。启动前核验必要 CLI 选项。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

核心完成合法工具请求校验及结果构造后登记消费回执，HTTP 响应随后写出。客户端读取响应及实际使用输入须有对应运行证据。缺少消费回执的原生成功结果、原生回执和执行证据保留 `UNKNOWN`，输出被清空。API 保留原授权及回调生命周期。Worker 取消后的 `STAGE_INPUT_STATUS`、`LOG` 收尾和原进程快速退出竞态已修正。解析器兼容有效 thread 后、首 turn 前的合法 completed error 启动诊断，实际 `nativePrompt` 的字节数、SHA-256 和预览与 stdin 一致。

第 08 批定向 **71/71** 通过，含官方 Codex 1 项、实际 Worker 取消 2 项、回执 64 项及原生桥 4 项。官方 Windows Codex 0.177.1 测试用时 3.423 秒，经转发 launcher 连接本地确定性 Responses provider，3 次请求完成 MCP、shell 和最终回复。目标文件内容等于 MCP 返回的随机标记，shell 桥令牌继承检查通过。诊断记录两次 `unelevated` 选择及 `START`、`SUCCESS`，运行器和原生回执为 `SUCCEEDED`，流和输出完整，CLI 模式为 `workspace-write`。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

官方 fixture 将 `TEMP/TMP/TMPDIR` 设为 `workspace/cli-temp`，Windows 明确设置 `sandbox_workspace_write.exclude_tmpdir_env_var=true` 和 `sandbox_workspace_write.exclude_slash_tmp=true`，配置绑定测试源码摘要 `637266a5123582d537b812796fc6de22652a9f5a5a4489370729fd492945019a`。第 08 批还逐项核对实际 stdin 与输入记录，并以原 PID/出生时间、原后代、流、租约、`CANCELLED` 回执及输入摘要核验实际 Worker 取消收尾。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

产品 Workflow 仍只接受 API 路由。`WorkflowCoordinator` 提供的节点工具会话在原生引擎中被拒绝，`WorkbenchEngine.prepareSource` 只为 API 准备根 SOURCE 输入。原生 Workflow 选择和执行、真实供应商、官方 Claude、跨引擎交接仍待接入或验收。严格 OS 路由由有效外层包装实施权限，官方 fixture 的 `strictOsSandboxValidated` 为 false，最终有效 MCP/环境配置及同 UID 子进程读取父 CLI 环境的边界仍待核验。[沙箱协议](native-sandbox-contract.md)

完整核心 `verify-02` 使用 09:59:26（UTC+08:00）冻结的 336 项输入，于 2026-12-13 11:43:05 自然结束，退出码 1。143 个测试套件共 **2,058 项，2,021 通过、2 失败、1 错误、34 跳过**，输入无变化或新增。归档保留原日志、进程回执、Surefire 报告、编译产物与资源清单，历史 dump 另按写入时间标识。原失败是 `WorkerCallbackCancellationTest` 两项取消预期，原错误是 `RuntimeIntegrationTest` 的 Claude help 预检。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

此后仅修改两个测试源文件。Windows 测试包装器通过 Java `ProcessBuilder` 按原参数启动命令并继承会话管道，独立诊断显示原嵌套 PowerShell 包装器超时且没有 help 输出，原命令及 Java 转发均返回完整 help。取消回调测试以 `CHECK_CURRENT` 核对取消后的新增动作拒绝，并核对允许收尾的 `LOG`、原 `MODEL_END`、请求身份及回调顺序。两个测试类完整重跑于 11:47:18 至 11:48:54 自然退出码 0，**70 项中 69 通过、1 条件跳过、零失败和错误**。生产输入、原全量执行和后续重跑各自保存摘要。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

组合审计按原用例身份用后续两个完整测试类报告替换对应历史报告，其余 141 套沿用原全量归档，覆盖 **143 套、2,058 项，2,024 通过、34 跳过、零失败和错误**。该结论来自两批执行，审计字段明确为 `fullVerifyPassed=false`、`singleCompletePassingRun=false`、`cleanBuild=false`。最终 `mvn -DskipTests package` 于 11:49:55 至 11:49:59 自然成功，JAR 为 **45,419,675 字节**，SHA-256 为 `d8d41d8924d1bc8bf550d9137327183f39cbe63a60c29bc2858ecec3c8a8020d`，461 个应用条目与原全量归档的生产编译产物及当前 classes 逐字节一致。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

同一最终 JAR 的本地 HTTP/实际 Worker/API Workflow 验收 **41/41** 通过，烟测于 11:50:36 至 11:53:17 自然退出码 0，核心亦自然退出码 0，JAR 运行前后摘要及字节数保持。核心生命周期回执只确认观测到的核心退出，完整原进程树恢复由其他专项证据核验。生产 Web 的 TypeScript/Vite 构建、版本一致性与差异检查通过，Vite 保留常规 chunk size warning。11:53:56 的九个生产文件只读审查结论为范围内无代码阻断，审查 JSON SHA-256 为 `c59bf4b2ba55f504c33b00b31d556e5a7373e14e91abf463e50afcf9abcee6a8`。原修正前报告、定向失败、fixture 误用及主动中断的 `verify-01` 均保留，M0–M3 完整退出为 **0/4**。[alpha.74 QA](qa/alpha74-stage-input-bridge-win32.json)

alpha.74 提交 `c68cb259d8a6d3e780cae9e8a535991e63ea3ee2` 的 GitHub Actions Run `49065076073` 失败。Ubuntu 必需沙箱测试 24 项通过、1 项失败，取消用例未抛出预期的 `ExecutionException`，后续核心验证跳过。Windows 核心 2,058 项中 2,026 通过、1 失败、31 跳过，Claude 取消用例预期 `CANCELLED`，实际为 `UNKNOWN`。macOS 作业成功，核心 2,015 项通过、43 项跳过。已核对 Ubuntu 和 Windows 的归档摘要与原始日志。macOS 已核对任务日志及归档元数据，归档字节待核验。[alpha.74 CI 回执](qa/alpha74-ci-c68cb25.json) [GitHub Actions](https://github.com/lihe-he/multi-agent/actions/runs/49065076073)

## alpha.73 阶段输入桥配置前置校验

新增 `StageInputBridgeConfiguration`，供后续原生 Worker 适配器复用。解析器只接受 `endpoint` 与 `token` 两个字段，endpoint 必须是带端口的 loopback HTTP 地址，路径必须严格匹配 `/api/mcp/stage-input/{id}`，令牌必须符合 Registry 生成的 `stage_` 格式。`toString()` 和诊断摘要不包含令牌。Java 21 下定向测试 **6/6** 通过，未修改现有 Worker、`WorkspaceRuntime` 或公开 API，因此不能据此宣称 Codex/Claude 混合阶段或 M2 完成。准确范围见[alpha.73 QA](qa/alpha73-stage-input-bridge-configuration-win32.json)。

公共 GitHub run 及各 job 页面已确认 alpha.73 提交 `c065d753f44246b29bb16f426b5f69d1318922a3` 的 Run `48924902942` 总体为 Success，Ubuntu job `150473145212`、macOS job `150473145472`、Windows job `150473145553` 均成功。步骤级测试数量、原始 job 日志和 artifact 内容仍待核验。[alpha.73 CI Run](https://github.com/lihe-he/multi-agent/actions/runs/48924902942)

## alpha.72 独立客户端验收契约修正

职责候选使用 v4 时，独立客户端样例将 `mcpActionKeys: []` 纳入候选选择，使未申请 MCP 的 read/search 预览和启动请求符合当前服务端字段契约。烟测失败时保留 HTTP 响应正文，试运行详情读取使用独立 20 秒时限。原样例异步结束等待设为 180 秒，超时回执保存任务状态、当前尝试和派发状态。

alpha.71 准确提交 `e0cd7feac015b712241522614433ebfef9e7b168` 的原 CI Run `48812776828` 在 Windows、Ubuntu 和 macOS 的 standalone 步骤均失败。原日志没有保存 HTTP 400 响应体；固定服务端源码要求 v4 选择包含 `mcpActionKeys`，故障请求缺少该字段，本地复现相同契约错误后通过修正重验。alpha.72 最终 JAR `c4cb71d5a302c4abde213214beddd1309bee7c4b1de9d5001e3676d598d3315c` 的生产 Web standalone 完整场景通过，独立核心自然退出码为 0，单一在途副请求在客户端断连重连后保持原编号，团队依赖采纳与实际 MCP 调用完成。回执见[alpha.72 standalone QA](qa/standalone-win32.json)和[CI 后续 QA](qa/alpha72-standalone-ci-followup-win32.json)。本地 Maven 打包跳过测试，完整核心测试和 alpha.72 准确提交的三平台 CI 继续待验。

## alpha.71 固定 MCP 职责候选试运行

沿 T32 实现 v4 候选的固定 MCP 选择、冻结预览、真实父试运行和明确发布。任务详情先通过现有授权端点确认完整动作清单与根工具预算，候选再选择本次实际执行的动作。模型以空对象调用选定 alias，宿主使用已确认参数。候选摘要、原成功模型请求、根执行、派发、写入归属与 Worker 租约在实际动作边界重新核对。全部选定操作的合法非业务失败结果、确认停止和来源共同决定 mcp 覆盖，发布再次核对 sourceDigest 与正式版本。具体接口与历史兼容见[职责协议](team-contract.md)。

原根动作身份和工具累计消耗限制重复执行。等待取消无该动作的新派发和工具承诺，已登记失败和 UNKNOWN 保留原消耗。STDIO 的实际 PID、出生时间、进程会话与外部等待记录保存原试运行和候选来源。独立副本用于本地文件现场，外部动作使用明确确认的真实服务参数。

Worker 取消路径补充已发送回调的顺序收束，原回执完成后才结束原观察。试运行轻量停止轮询保留完整实际动作检查，Windows 快照缓存原父身份后继续逐快照验证。开源依据包括固定提交的 OpenMausBot、orca 和 AutoGen 源码，采用范围与摘要见[初始设计](research/agent-definition-mcp-trial-design-2026-12-10.md)、[来源清单](research/agent-definition-mcp-trial-sources-2026-12-10.json)及[后续研究](research/agent-definition-mcp-trial-followup-2026-12-11.md)。

最终源码生产 Web 完整回归 **729/729** 通过，零失败、跳过、flaky 和重试。156 项 Web 输入、111 项构建输入、20 项生产产物保持，46 张历史截图恢复。首轮为 728 通过、1 失败，原因是损坏发布回执用例的宽泛 alert 选择器同时匹配两项合法提示。修正定位后定向 **4/4** 与完整重跑分别通过。后续复查真实 HTTP 回执发现成功子任务证据的 taskId 可缺省，前端额外强制该字段会误拒绝合法来源。已兼容原结构并保留显式错误任务编号拒绝，使用 alpha.67 与本版的 26 条原试运行和 12 条来源变体核对，最终生产构建再次完整 **729/729** 通过。原失败、截图和 trace 保留。[生产 Web QA](qa/alpha71-web-win32.json)

核心 HTTP 正向定向 **1/1**，六类进程与等待定向 **56 项**（55 通过、1 条件跳过、零失败和错误）。HTTP 夹具首次编译错误、基线指纹误断言及首次 clean 无法删除旧 Git 对象均保留原日志，旧 target 已整体移入独立目录。随后 clean verify 在九类报告完成后中断，已完成 **94 项**（91 通过、2 失败、1 错误），父执行未保存自然退出回执，余下核心测试未完成。响应丢失状态误断言、历史夹具能力声明和新增预算门禁影响后续合法委派的问题已分别修正，定向兼容 **7/7** 与 Maven verify 打包通过，339 项输入保持。最终 JAR 为 45,409,082 字节，SHA-256 `b2ae06763c3470e14d50da75d2a6a58c3aedd0ae37e64dbab7273d930f4584c5`，459 个应用条目逐项等于编译输出。[核心定向 QA](qa/alpha71-core-directed-win32.json)

同一最终 JAR 的 Markdown HTTP 兼容 **24/24**，包含真实读写、验证命令、单层读写委派、发布及重启。最终生产 Web 的 MCP 浏览器验收 **19/19**，HTTP 两项动作和 STDIO 一项动作分别明确发布正式 v1，同 SQLite 重启保持原预算、来源、正式职责和历史回执，模型和工具均无重放。两批驱动各两次核心自然退出。完整原协议集成 **41/41** 通过，覆盖三种模式、复杂团队、根验证/审查、导出及在途取消。原圆桌和复杂团队场景分别在 120 秒总期限时仍持续成功推进，已保留失败并仅将这两个复杂场景总等待改为 240 秒，最终集成自然退出。准确提交的三平台 CI Run `48812776828` 已终态失败，三个作业均在 `npm run test:standalone` 因职责候选预览缺少 v4 必需的 `mcpActionKeys` 而收到 HTTP 400。alpha.72 已补齐烟测请求并在最终新版本 JAR 完成 standalone 重验。[原发布 QA](qa/alpha71-release-win32.json) [故障与后续 QA](qa/alpha72-standalone-ci-followup-win32.json)

alpha.70 准确提交 `0232ae70bff5cc8ac4ead32500a4058ee3a063e8` 的原 CI Run `48506554085` 已终态，Ubuntu 与 macOS 成功。Windows 原始日志表明核心与完整 UI 已通过，终端 UI 启动约 28 秒后到达整个作业的 110 分钟上限，后续桌面与发行步骤跳过。alpha.71 仅将 Windows 总预算改为 180 分钟，工具及夹具期限保持原值。终端独立行为和新预算是否充足仍待新提交的实际终态。[原 CI 回执](qa/alpha70-ci-0232ae7.json)

## alpha.70 alpha.69 CI 后续排查（本机定向通过，准确提交 CI 待验）

alpha.69 准确提交的三平台 CI 原失败继续保留。Ubuntu 的真实取消测试在要求 `CancellationException` 时收到 `ApiException`；已把实际异常消息加入失败断言，当前本机 Windows 不运行 Linux 原生沙箱用例，因此产品原因须由下一次 Linux CI 诊断。macOS trace 记录 `workbench-config.json` 返回 HTTP 200、网络耗时约 16ms，但响应体处理耗时约 6.67 秒，超过既有 5 秒期限，导致页面未连接、职责列表不可用。职责历史 UI 测试原先直接点击依赖已加载状态的按钮；现改为等待连接成功或可见且启用的重试按钮，明确失败时只调用既有手动重试，再继续业务断言。配置读取次数单独核对，历史仍严格限定一次第一页和一次续页；新增首次配置 HTTP 503 后显式重试成功的确定性回归。Windows trace 显示功能断言和 afterEach 通过，错误发生于 Playwright context 自动清理，尚不能区分浏览器提前断开与测试运行器生命周期问题；候选用例现记录 page close 与 browser disconnected 时间，不改变清理行为。

alpha.70 候选验证命令生命周期定向 **2/2**、版本一致性和生产 Web 构建通过（本机 Chrome 158，不等同 CI Chromium 156）。首轮全量命令误用了 Vite 开发服务器，结果为 **645 通过、6 失败**；六条 trace 均保留 React.StrictMode 开发探针的首次取消及重复读取，相关产品文件和原断言未改动。原日志、trace 和 23 张生成截图已归档，历史截图恢复。首次冻结生产构建回归 **651/651** 通过；独立审查随后指出等待禁用按钮的竞态及错误的配置/分页次数关联，已修正并通过最终生产定向 **21/21**（13 项历史、8 项配置恢复）。最终源码完整生产回归 **652/652** 通过，零失败、跳过和 flaky；源码与产物摘要保持，46 张历史截图恢复。回归使用冻结生产产物，没有独立构建输入回执。此前开发模式的 20 项通过不用于证明错误的次数关联。核心 `package` 仍在执行，已产出的职责试运行类有 **24 通过、2 项 Awaitility 超时错误**；原失败已归档，相同相关源码在 alpha.69 曾通过，本次原因未证实，不能记为核心通过。完整 Java `clean verify` 和准确提交三平台 CI 继续待验。根因、原始结果和本轮限制见[后续排查 QA](qa/alpha70-ci-followup-win32.json)。

## alpha.69 同机共享 API 模型容量（本机验收完成）

alpha.69 沿有序任务 5 为使用同一物理共享目录的同机核心建立独立 SQLite API 容量账本。生产缺省目录为当前操作系统用户的 `~/.agent-workbench/shared-capacity`，可用绝对路径 `WORKBENCH_SHARED_CAPACITY_DIR` 指定。共享域总模型并发为 **2**，按实际规范化 endpoint/model 合并的服务桶并发为 **1**；路由编号、供应商显示名和凭据不参与服务分桶。PREPARED、本地请求及预算提交、共享 HELD 绑定依次完成后才允许 HTTP；等待取消不发请求、不花预算、不持续占用本地进程。UNKNOWN 不因超时或核心退出释放，只允许原物理 DATA_DIR 恢复并逐请求核对。接口、schema 20 升级及身份锚限制见[共享容量契约](shared-model-capacity-contract.md)，开源来源见[设计研究](research/shared-model-capacity-2026-12-09.md)。

最终源码完整 Java `clean verify` 为 **1,993 项：1,960 通过、33 条件跳过、零失败和错误**，330 项构建输入保持；生产 JAR 为 45,390,258 字节，SHA-256 `6c51444a6a53fc6622c016a91d8c6b72525221c2e79e66b38ac23255916c3445`，456 个应用条目与编译输出逐项一致。生产 Web 构建成功，完整回归 **651/651**，零跳过、重试或 flaky；定向 **175/175** 是其中子集，不重复相加。两批 Web 的 153 项源码及 20 项产物保持；没有独立构建回执，不能将 runner 的 `buildSourcesUnchanged` 扩大为独立构建来源证明。正式证据见[核心 QA](qa/alpha69-core-win32.json)与[生产 Web QA](qa/alpha69-web-win32.json)。

同一最终 JAR 的原协议 **41/41**、三个独立 DATA_DIR/三个同时运行核心的共享容量 **8/8**、原模型请求预约 **10/10**、Workflow 节点资源 **10/10** 通过。独立浏览器与附加桌面生命周期场景通过，验证团队等待、两名副任务、13 条 Worker 回执、一次 MCP 调用、断连不重放及核心自然退出；生产浏览器实际收到 `/theme-init.js` 的 200、正确 MIME 和原内容摘要。详细输入、生命周期和限制见[本轮发布 QA](qa/alpha69-shared-model-capacity-release-win32.json)。最初 clean 在测试前无法删除旧 Git 对象、定向测试的非规范路径错误均保留原日志；后续成功不改写原失败。提交、推送及准确提交的 CI 单独记录，不以本机通过替代三平台结果。

本轮完成同机共享目录范围内的容量协调与原 UNKNOWN 恢复切片。完整自然反向资源环、外部等待图、供应商执行/计费、跨主机协调、完整 T25/T26 和 M0–M3 退出仍未完成；M0–M3 完整退出仍为 **0/4**。

## alpha.68 仓库整合队列与部分采纳（本机验收完成，准确提交 CI 保留失败与取消）

alpha.68 沿 T17 为任务人工验收建立持久仓库整合候选。候选引用最早 `WORKSPACE_READY` 与最新 `EXECUTION_END` 检查点中的文件及暂存对象，不在验收时写原项目。队列以执行节点和 Git 公共目录物理身份分组；不同物理仓库即使替换在同一路径，也使用独立队列。旧未决候选通过跨队列路径阻塞继续保护该路径；恢复绑定必须属于原项目/执行节点并复核绑定版本、授权和物理目录身份。

生产界面支持候选分页、前后文件预览、冲突诊断、跨队列阻塞导航、逐文件部分采纳及未知采纳的人工核对。核心在写前检查目标完整快照及文件前态，先持久记录写入意图；写入或收尾中断转成 `ADOPTION_UNKNOWN`，保留尝试路径并阻止自动重放。原 index、HEAD、分支、Git 配置、未选择文件和未跟踪文件在采纳中保留。任务 ZIP 新增 `repository-integrations.json`，并校验相关检查点及对象。

本机验收：Java 受影响类 **66 项**（64 通过、2 条件跳过、零失败/错误）；生产 Web 构建成功，生产浏览器定向回归 **140/140**；最终 alpha.68 JAR 的真实 Git/Worker/浏览器端到端检查 **9/9**，覆盖 CLONE 与 WORKTREE、独立验证和审查、队列阻塞、部分及余项采纳、重启不重放、ZIP 检查和核心/Worker 自然退出。初始仓库替换失败、三项宽泛 UI alert 选择器失败及 smoke 响应字段假设已原样保留并分别修复、重验。准确日志、摘要与范围见 [alpha.68 QA](qa/alpha68-repository-integration-win32.json)。开源设计来源及采用边界见[仓库整合研究](research/repository-integration-2026-12-09.md)，接口约束见[仓库整合契约](repository-integration-contract.md)。

本版只交付 T17 的文件级部分采纳切片。语义冲突分析、代码块采纳、跨任务联合版本与组合版本上的必要验证/独立复审绑定仍未实现；完整 T17、M3、M0–M3 均未退出。

准确提交 `b6175ebf97ed44ff76394785197df0fc7a3e1aff` 的原 [CI Run 48233716460](https://github.com/lihe-he/multi-agent/actions/runs/48233716460) attempt 1 已终态：macOS 成功；Ubuntu 第 **45** 步 `Standalone lifecycle with virtual display` 失败，退出码 1；Windows 第 **31** 步 `Actual final Jar native terminal and forced core crash recovery` 取消，其后正式步骤跳过。原始步骤日志在未认证访问中不可用，Ubuntu 失败根因和 Windows 取消原因均未证实。准确步骤、原始证据位置与限制见 [alpha.68 原 CI 回执](qa/alpha68-ci-b6175eb.json)。结果仅归于该提交，alpha.69 本机验证不替代这些原始结论。

## alpha.67 单层受控委派试运行（准确提交三平台 CI 通过）

alpha.67 已提交并推送至 `main`，准确提交为 `458d7452fdd861a58b3fb1732fabacf62f7c847c`；[GitHub Actions Run 48048731568](https://github.com/lihe-he/multi-agent/actions/runs/48048731568) attempt 1 的 Windows、macOS、Ubuntu 均已成功。完整的本机、CI 与升级记录见 [alpha.67 QA](qa/alpha67-agent-definition-delegate-win32.json)。

沿 T32 为新职责候选增加 v3 协议。已有协作授权的样例允许父候选单层委派固定 API 副定义，显式等待原子任务，并在已有写入权限时采纳到父试运行副本。子运行再次收窄权限并移除 delegate/mcp，共享消息和收件箱保持隔离；原完成约定、固定快照、原根现场、累计预算及验证预留保持。delegate 覆盖要求成功直接子任务与父成功模型请求的原等待回执，write 还须有实际写入账本和已确认采纳。

发布核对父子请求、操作、证据和 Worker 来源、固定定义/路由当前性，以及单独记录的累计委派变化；后续合法委派不因 spawned 增长废止旧成功试运行。v1/v2 历史候选保持原摘要和覆盖语义，mcp 仍未覆盖。详细接口见[职责协议](team-contract.md)与[设计记录](research/agent-definition-trial-design-2026-12-04.md)。

原生命令 stdout/stderr 使用独立命名守护平台线程读取，避免阻塞管道读占用虚拟线程载体。

候选生产 Web 定向 **63/63** 和完整 **556/556** 均通过，零失败、跳过、重试或 flaky，源码、构建输入和产物摘要保持一致；完整回归及定向回归分别见 QA 回执。完整回归首轮的一项断言错误已定位为测试把成功子任务当作失败子任务检查，修正测试索引后全量通过，首轮报告保留。后端职责集成类最新全类 **26/26** 通过，日志位于 `.runtime/alpha67-agent-trials-class-01.log`；版本校验和 `git diff --check` 通过。完整核心 `clean verify` 已完成：**1,889** 项测试，**1,858** 通过、**31** 条件跳过、零失败和错误，Maven `BUILD SUCCESS`；日志位于 `.runtime/alpha67-verify-core-01.log`。同一 JAR 的职责 Markdown HTTP **24/24**、原协议 **41/41** 和核心自然退出 **0** 通过，JAR SHA-256 为 `83e93af51923cdcb4180039980179144089fd2711b0791560c74a987139fd65a`（45,326,032 字节）。此前后端间歇失败及跨类回归的 1 项超时仍保留在原日志，具体触发原因尚未证实。

精确 alpha.66 提交 `2e54e049d9672afbb427f7d08211714ed81d5386` 的生产 JAR 在隔离 `DATA_DIR` 创建项目、会话、消息和知识记录后自然退出；alpha.67 使用同一目录读回原记录、写入新消息和知识，再重启读回两版记录。三次核心启动均自然退出码 0，SQLite `user_version` 全程为 19；数据库摘要、记录编号、JAR 摘要、HTTP 实体与生命周期见 [升级 QA](qa/alpha67-agent-definition-delegate-win32.json) 和 `.runtime/alpha66-to-alpha67-upgrade-20261208-r4/`。本机 alpha.66 完整 `package` 首次等待 `AgentDefinitionTrialsTest` 超过 15 分钟后中断；随后从精确提交清洁编译并以 `-DskipTests` 成功打包用于升级运行。完整 alpha.66 测试证据仍以其准确提交的[三平台成功 CI](qa/alpha66-ci-2e54e04.json)为准。此次升级验证仅覆盖实际创建的 alpha.66 记录，不能代表所有旧 schema、损坏库或历史用户库。

alpha.67 准确提交的三平台 CI 已通过；单层受控 delegate 已随本版交付。MCP 职责试运行、完整 T32、外部业务质量仍待验收；M0–M3 完整退出仍为 **0/4**。

随后用 alpha.67 生产 JAR（SHA-256 `83e93af51923cdcb4180039980179144089fd2711b0791560c74a987139fd65a`）重跑模型请求租约专项验收，**10/10** 项通过。覆盖整组容量等待与取消、UNKNOWN 占用、同 `DATA_DIR` 重启恢复原租约、逐请求原身份核对，以及两个核心自然退出；两个核心均 exit/close 0，未强制停止。产品代码绑定于 `458d7452fdd861a58b3fb1732fabacf62f7c847c`；烟测记录中的 `sourceBefore.head` 是临时样例项目提交，不是产品提交。准确范围及原始回执摘要见[alpha.67 模型租约 QA](qa/alpha67-model-request-leases-win32.json)。本次仅证明一个 `DATA_DIR` 与本地 HTTP 模型夹具；不证明外部供应商状态、跨核心容量协调、完整自然等待环、T25/T26 或里程碑退出。

alpha.66 准确提交 `2e54e049d9672afbb427f7d08211714ed81d5386` 的原 [CI Run 47833282388](https://github.com/lihe-he/multi-agent/actions/runs/47833282388) attempt 1 已自然三平台成功，详见 [alpha.66 原 CI 回执](qa/alpha66-ci-2e54e04.json)。结果仅归于该提交。完整 T32、T25/T26、真实混合 CLI、外部业务质量、长期运行与三端实际发行仍待完成；M0–M3 完整退出仍为 **0/4**。

## alpha.66 Workflow MCP 依赖降级与受控恢复

沿 T33 为 Workflow 节点补齐固定 MCP 动作的分支降级、阻塞传播与受控恢复：

- 确认未派发且本地传输已确认停止的服务离线（`state=RECONCILED`、`dispatchState=NOT_SENT`、`stopState=CONFIRMED`、`failureCode=SERVICE_UNAVAILABLE`）与已确认业务失败（`ACKNOWLEDGED` 且 `result.isError=true`）将当前节点置为 `WAITING_INPUT`，把下游依赖节点标记为 `BLOCKED`（不创建无效尝试），无关并行分支继续执行并保留证据，根整合与必要质量门禁保持等待。
- 存储失效或任务 MCP 授权/定义失配时立即关闭协调门禁，停止新增派发；已派发中断、停止未确认或返回结构非法的动作进入 `UNKNOWN`，`resume`、`mcp-authorization`、`workflow-restart` 均返回 409 拒绝重放，人工 `reconcile` 后亦不自动重放已发出动作。
- `WorkflowStageInputs` 保留 `workflowRun` 原始创建来源，同时对活动租约、`agentRun`、`workflowNodeAttempt` 和 `operation` 严格核验当前根执行，支持同代 `resume` 创建新节点尝试。确认未派发的离线动作可在服务恢复且版本一致时同代 `resume` 重试，也可在更新 `mcp-authorization` 并 `workflow-restart` 后的新代次（`approve` 或 `resume`）按 `previousOperationId` 链式重试；同代 `resume` 若跳过未解决的业务错误仍保持阻塞，修正参数或移除可选绑定并重开流程后按新授权执行且保留原操作历史。
- 任务详情固定动作卡片区分展示“业务失败”“服务离线未发送”“未发送”和“已人工核对”状态徽章及原请求来源；文件冲突提示与 `mcpBusinessError` 同时发生时合并保留两类事实。接口约定见 [MCP 任务固定动作接口](mcp-task-contract.md)。

Windows Java 21 七类受影响回归共 **78/78** 通过，零失败、错误和跳过；最终打包 JAR SHA-256 为 `4e9f9f8648eddb32a39a664b34d396e57d7ccf7f7cb66c0281b65f5f6312d36c`（45,308,666 字节）。同一最终 JAR 的进程恢复冒烟 **11/11**、原协议冒烟 **41/41**、生产 Web 定向（`workspace-writes.spec.ts`、`workflows.spec.ts`）**30/30** 通过。开发过程中首次同代 `resume` 输入投影失败及新增测试参数键名失败均原样保留在 [alpha.66 QA](qa/alpha66-mcp-workflow-recovery-win32.json)。

alpha.65 准确提交 `cb0a56f2412c0cb4189a57c6d1859f210cdfab42` 的原 [CI Run 47780756020](https://github.com/lihe-he/multi-agent/actions/runs/47780756020) attempt 1 已三平台全部自然通过，详见 [alpha.65 原 CI 回执](qa/alpha65-ci-cb0a56f.json)。本轮增量不代表完整核心全量回归、alpha.66 三平台 CI、M2 或首发 M0–M3 全部退出；M0–M3 完整退出仍为 **0/4**。

## alpha.65 职责验证能力受控试运行

新建职责候选采用 v2 试运行协议，增加 `verify` 能力。命令调用受原样例已确认完成约定中的命令白名单约束，并要求同时申请 `write` 和完整读取/写入范围。能力覆盖还须核对原模型成功请求里的工具名、调用编号和命令参数摘要，并验证原命令回执的成功状态、退出码 0 与完整输出；未授权、失败、参数不匹配或不完整回执不覆盖验证能力，无法因此发布。试运行仍在独立副本中，既有预算、固定输入和明确发布流程不变。

v2 候选摘要包含协议版本，候选行为与完整性记录绑定。缺省版本的历史 v1 候选继续按原摘要算法验证，预览及能力覆盖保持旧语义；非法及变更后的版本被拒绝。界面展示验证命令与读写范围要求，职责历史浏览器 fixture 明确响应 `workbench-config.json`，避免测试依赖无关静态配置响应时序。

模型收到的命令回执超限时，核心将状态、退出码、进程输出截断标志和有界文本预览重新序列化为完整 JSON。投递预览有单独的截断标志。发布继续以 Worker 保存的原进程回执为准，任一进程输出截断标志缺失或为真都无法计入 `verify` 覆盖。

alpha.65 的本机验收及原始失败见 [alpha.65 QA](qa/alpha65-agent-definition-verify-win32.json)。alpha.64 准确提交 `21b9a12` 的原 CI 已三平台终态。Windows 与 Ubuntu 成功，macOS 职责历史 UI 一项失败。失败时读取 `workbench-config.json` 的响应正文超过原五秒期限，导致界面初始化失败。alpha.65 的 fixture 现固定该配置响应，原失败中正文处理延迟的根因仍未确认。[alpha.64 CI Run 47752200842](https://github.com/lihe-he/multi-agent/actions/runs/47752200842)

本版是 T32 的一个新能力切片，不表示完整 T32、T25/T26、M2 或 M0–M3 已通过；委派与 MCP 能力、自然反向资源环、完整外部等待图、真实混合 CLI 阶段、长期负载和三端发行仍待验收。

## alpha.64 真实 MCP stdio 停止确认链路

新增真实 stdio helper 集成验收，固定并逐项核对操作、原 process-session、PID/出生时间、服务身份与任务来源。测试专用 stop adapter 在保留原容量和传输诊断期间延迟对真实进程发出停止请求；窗口内 probe/call 与任务/进程核对均被原门禁拒绝。释放门闩后以同一 PID/出生时间确认原进程退出，容量和诊断才清除；分别核对进程与原任务，随后新任务成功且只增加一条新副作用。adapter 延迟真实停止请求，不代表操作系统拒绝终止。

Windows Java 21 定向集成测试中，新场景 **1/1**、完整 `McpIntegrationTest` **29/29** 通过，零失败、错误和跳过。当前源码清洁 Maven 回归 **1,871 项：1,840 通过、31 条件跳过、零失败和错误**，生产 JAR SHA-256 为 `bfe94443dd752cc4985efc0f6b3336dcf932f7ea99383d7e1e041be15221de83`；同一 JAR 的 stdio 崩溃/重启/核对验收 **11/11**、生产 Web **526/526** 通过，零跳过、失败、重试和 flaky。范围、产物和限制见 [alpha.64 QA](qa/alpha64-mcp-stdio-win32.json)。三平台发布仍待验证；本版增量不证明自然反向资源等待环或 T25/T26 完整闭合。测试 adapter 延迟真实停止请求，不代表操作系统拒绝终止。

## alpha.63 API 模型与路由全局预约

每个实际 API 请求持久化其原模型/路由容量预约，把远端请求授予与本地进程授予分别收尾。同一 `DATA_DIR` 的新核心仅恢复原远端身份；显式核对要求原任务、请求、租约、路由版本和人工依据一致，不修改 UNKNOWN 请求、根预算或用量事实。设置页只读显示全局预约，任务核对入口完整分页并逐请求确认；资源与核对边界见[模型请求预约协议](model-request-leases-contract.md)。

当前 alpha.63 源码的完整核心回归为 **1,870 项：1,839 通过、31 条件跳过、零失败和错误**，Java 21 `mvn clean verify` 自然生成生产 JAR。320 个构建输入与运行前 SHA-256 清单逐项一致；最终 JAR SHA-256 为 `1202e2cd1e1894175fd6aeeed2e5b1af4a398463d8cfbee7a2a4c47173c9eb4b`，大小 45,294,093 字节。准确输入清单、Maven 结果及 JAR 指纹见[alpha.63 当前核心回执](qa/alpha63-core-win32.json)。

最终 JAR 定向验收为 **10/10**，使用 254 个源码输入和 20 个生产 Web 文件；两次核心均自然 exit/close 0，原进程身份均完成停止核验。完整生产 UI 回归为 **526/526**，零跳过、重试和 flaky。回执分别见[模型预约生产验收](qa/model-request-leases-win32.json)和本地完整 UI 运行目录中的 `receipt.json`；该验收不涵盖供应商执行/计费终态、跨核心协调、完整外部等待图或原生 stdio 未确认停止。

完整运行矩阵使用冻结旧 JAR SHA-256 `0e5b728691833fe90d9b8fcaf80abd5329f5abf03cfd9bb9592b6b4e83ef031d`，包含 checkpoint 的 WORKTREE 撤销确认未出现及 terminal HTTP 的任务准备超过 45 秒两项失败；dispatch-queue、workspace-selection、workspace-write 首轮失败和后续重跑均分别保留。[冻结矩阵索引](qa/alpha63-frozen-matrix-win32.json)逐项列出 14 个场景并链接详细回执，矩阵结果不归于当前 alpha.63 JAR。先前使用不同工作区的 1,869 项完整核心报告仍不用于本版结论；当前结论只引用绑定 320 个当前构建输入和 JAR 的新完整核心回归。

完整核心和最终 JAR 验收已绑定到当前源码并完成；冻结矩阵中的失败保持原样。当前证据不宣布 T25/T26、M2 或 M0–M3 完成；下一项沿计划以真实 stdio helper 建立 OS 进程身份，使用可控 stop adapter 稳定检验原进程/租约保留与重派门禁，并明确测试注入不能证明操作系统拒绝终止。

## alpha.62 实际 MCP 服务等待与原持久保护诊断

新增只读 `GET /api/resources/external-waits?limit=50`，沿用 Desktop Bearer、回环来源、Origin 和禁止缓存，limit 为 1–200。六段分别返回实际服务持有、真实 timed tryLock 未取得后的等待、保留传输、原 MCP 门禁、持久进程恢复候选及未释放写入保护。每段独立有界并保存采样时间；服务登记过渡单列计数，不补造等待者。GET 不探测 OS 或锁、不扫尾、不写账本、不停止或释放。完整范围见[外部等待与保护协议](external-waits-contract.md)。

每次 MCP 调用有唯一 invocation，资源主体使用该原编号；可信来源保留任务、根尝试、AgentRun、成功模型请求、工具指令、Worker、操作与写保护身份。原数值版本不改成字符串，服务原配置版本缺失的历史记录返回 null。固定任务等待服务锁时尚未建立该 MCP 操作或承诺 MCP 预算；此前取得工具指令的模型请求及其预算继续保留。交互入口授予容量早于操作持久化，其原租约 owner.operationId 为空而后来 invocation 有原操作编号合法，不重建授予。

生产设置页保留“资源持有与等待”和原刷新入口，并独立并发读取容量与外部两种诊断，分别校验时间、数量、覆盖、来源及身份。一方失败不清除另一方有效事实；断连、切换连接和页面暂停清除旧数据，取消原请求，拒绝迟到结果，恢复后手动刷新。六段原编号在“执行来源”展开，保留截断、历史范围、未决停止与 UNKNOWN 说明，无强制释放入口。

Windows Java 21 九类受影响回归共 **109 项：108 通过、1 条件跳过，零失败和错误**，Maven 自然 exit/close 0 并打包；319 项输入保持。最终 JAR SHA-256 为 `b6371dda0664fb8dae430a0bb0b347ce8ae30812313936af5d18c98f91058428`，438 个应用条目与编译输出逐项一致。相同 JAR 的原协议 **41/41** 通过，wrapper 自然 exit/close 0。此为受影响定向结果，没有据此把完整核心标为通过；alpha.61 原完整核心失败及后续单独修正仍保留原批次结论。

生产 Web 构建通过，139 项输入及 20 项产物保持。首次完整 UI **451 项中 449 通过、2 失败**，均为 strict locator 匹配两项：长 Agent 来源同时出现在可见摘要与闭合详情中，暂停文案同时存在于原 RM 与新增外部段。只将两处断言精确限定到原可见摘要及原 RM 完整暂停清除状态，保留字面文本、脚本为零、430px 布局及迟到清理断言，未增加等待期限或重试。重新构建的 20 个生产文件与原包逐字节相同；最终完整浏览器协议回归 **451/451**，每项仅一次 attempt，零跳过、重试或 flaky，46 张历史图已恢复。原失败不被覆盖。

实际最终 JAR、独立 Worker、本地模型及 MCP HTTP 和生产浏览器 **9/9 项检查**通过：取消真实等待者不发该 MCP 业务请求、不承诺 MCP 预算，原 holder、租约和 session 保持；放行后同 invocation 取得服务并只执行一次。服务端收全原业务请求后故意断开响应，原任务、MCP 操作和写保护保留 UNKNOWN，后继任务被拒为 WAITING_INPUT，其既有模型请求及预算不回退。旧核心自然退出，新核心使用同 DATA_DIR 后保存原请求、预算和持久门禁，旧易失等待与 MCP 容量不伪造恢复；正式核对原任务后释放原门禁和写保护，新的动作一次执行，旧动作不重放、不退款，ZIP 保留原来源。

1440px/430px 的实际持有/等待与重启后原 UNKNOWN/写保护共四张生产截图已检查，原编号折行且无横向溢出；固定导航和连接提示遮挡部分长页面片段的截图局限另记。两核心自然 exit/close 0，原两核心和两 Worker 的 PID/出生均独立确认停止。原进程会话已自然关闭，本次没有待核验会话，不覆盖该分支的 stop/reconcile，也不证明完整历史后代树。130 项保存输出含完整 API 实体与 MCP 请求字节摘要；保存文本中的本地令牌已脱敏，Authorization 不写入。HTTP 夹具不覆盖原生 stdio 未确认停止分支，不证明远端副作用或费用已经停止。原始证据及准确限制见 [alpha.62 QA](qa/alpha62-external-waits-win32.json)。

本版保留 SQLite schema 18、Worker 帧协议 1、非空节点 resources 与 delegate/mcp 的拒绝，外部投影不参与 RM 判环。下一项继续自然反向资源链及远端 UNKNOWN 全局模型/路由预约与原身份恢复；完整外部等待图、T25/T26、M2 和首发 M0–M3 退出仍未完成，完整退出为 **0/4**。

alpha.61 准确提交 `3eb6c001f7a8bd064fe656a2b6caa5f7a32b616e` 的原 [CI Run 47508837731](https://github.com/lihe-he/multi-agent/actions/runs/47508837731) attempt 1 已自然终态，未重跑或取消。Ubuntu 完整核心 1821 项、22 条件跳过；Windows 1814 项、28 条件跳过；macOS 1814 项、40 条件跳过，均零失败和错误。三端原协议各 **41/41**；生产 Web 分别为 **431/431、431/431、430 通过与 1 失败**。Windows/Ubuntu 后续步骤成功；macOS 在 UI 失败后跳过后续生命周期和发行检查，上传原证据成功。准确步骤及原日志见[原 CI 回执](qa/alpha61-ci-3eb6c00.json)，不将这份旧提交结果归给 alpha.62。

原 macOS 证据 ZIP 的 109313534 字节及 SHA-256 `0be2d7d28ee816c2da546c11e4dab2e588a2d19427d87ad3fb1f781c04a4dcf9` 与上传记录一致。原截图、错误上下文和 trace 确认：`workbench-config.json` 在正文读取阶段发生 `TimeoutError`，HTTP 200，应用记录已用 6208 毫秒、原期限 5000 毫秒；初始化因此返回失败，轮询停止，原 `/api/state` 请求数为零。页面使用初始空职责列表，历史按钮未出现，原用例随后达到 30 秒总期限。网络 trace 中有效配置 23 字节、50.043 毫秒完成，摘要与原 dist、静态服务及回执一致；它不能证明 JavaScript 正文承诺何时完成。缺少 renderer CPU、事件循环及 abort 调度证据，不能将底层原因定性为 macOS 拥塞、服务超时或确定的解析缺陷。本版保留生产与测试期限、零重试和原失败，不宣称初始化根因已修复。

## alpha.61 Workflow 节点资源声明与原预约恢复

资源设置可用稳定 UUID 登记本核心的逻辑容量及明确项目范围。名称、说明、容量和项目范围固定，启停采用版本 CAS，任何未结预约引用时禁止停用。Workflow 的可选 `resources` 在保存、readiness 和任务创建时核对登记、启用及项目范围，任务固定资源版本与摘要；旧无资源流程不增加空字段，原摘要保持。非空声明与 delegate/mcp 能力的组合明确拒绝，资源登记不扩大工具授权。[节点资源预约协议](stage-resource-contract.md)记录完整约束。

实际节点在首次 Worker 动作前持久化 WAITING，再整组取得预约并保存原 RM 身份和 HELD。预约覆盖节点模型、工具、核查、Worker 收尾与节点终态保存；已知收尾先保存 RELEASED 再归还原句柄。等待取消保留 neverGranted，不发该节点的新请求或扣预算。UNKNOWN 与存储失败继续保留预约，启动派发前以原 leaseId、requestId、owner、sequence 和 grant 时间恢复；损坏的整组恢复封闭新 RM 准入。未知预约沿原任务核对实际进程、Worker 及外部效果后显式释放，不自动重放。SQLite schema 升为 18，导出包含固定资源与原预约记录。

生产 Web 最终构建通过，135 项输入与 20 项产物保持。完整生产浏览器协议回归 **431/431**，零失败、跳过、重试和 flaky，46 张历史图已恢复；先前资源、连接及候选专项 **71/71** 分别留证。新增界面夹具首批为 **20 通过、9 失败**，九项均在错误的任务按钮名称处超时；只修正任务导航和缺失的 Workflow 协议标识后通过，未放宽产品或测试期限。首次 TypeScript 构建的可选 task.workflow 访问错误单独保留。

实际生产 JAR、独立 Worker、本地 HTTP 和生产浏览器 **10/10 项检查**通过：真实节点持有、竞争节点首动作前等待、等待取消零新请求/预算及原持有保持；正常收尾释放；原 HTTP 完整接收后断开响应形成 UNKNOWN；核心自然退出，新核心按原租约身份恢复并阻塞另一任务；原 Worker 独立 PID/出生探针确认停止，旧进程会话已自然关闭，再沿原任务显式 reconcile 释放；竞争节点和后继节点继续，原未知请求、预算、源 HEAD/index/文件及 ZIP 保持。1440px/430px 截图已检查，两次核心自然 exit/close 0。旧会话观察过 280 个进程，接口返回 50 条且标记截断；本批未逐项独立探测全部后代，也未进入待核验进程会话的停止/核对分支。该链路验证本核心逻辑预约，不证明远端模型/路由全局 UNKNOWN 占用恢复或供应商停止计费。

原完整核心覆盖 130 个测试类，共 **1813 项：1773 通过、8 失败、1 错误、31 条件跳过**，Maven 自然 exit/close 1，316 项输入前后保持。五个失败类分别涉及 schema 18 的旧成功期望及索引集合、测试 PID 文件的发布窗口、预算夹具准备与调度，以及 99 轮反思用例的整体等待边界；原 XML、日志和可取得的失败现场独立保留，失败批次没有生成新包。先前受影响回归的 30 秒 thirdQueueChecked 失败与两项诊断未复现结果也分别保存，未把再次通过解释为原运行根因已证实。

测试修正保留生产行为与原业务断言：schema 成功路径使用当前版本，并增加真实 v17 迁移、原实体与五张检索表保留、两资源部分索引及重开幂等；PID 文件完整写入同目录临时文件后原子发布。预算夹具单列 90 秒准备等待，再进入原三个 30 秒竞争与排空检查；第二节点在取得模型路由前等待第一节点实际输出核查入口，原两节点并发、60 秒节点时限、根预算、第三请求拒绝和结果断言保持。99 轮用例先按已有 180 秒节点上限等待原 Workflow 及唯一节点尝试成功，再进入原 120 秒根终态与收尾检查。两个用例的理论总等待分别从 180 增至 270 秒、120 增至 300 秒，属于明确的测试等待策略调整。旧预算运行的反向调度原因及原反思超时后的自然终态均缺完整原现场，仍不作动态因果结论。各批次、最终 JAR 绑定及后续定向结果见 [alpha.61 QA](qa/alpha61-stage-resources-win32.json)，不把不同批次相加称为完整核心通过。

最终五个受影响测试类共 **86 项：85 通过、1 条件跳过、零失败或错误**，Maven 自然 exit/close 0 并成功打包，316 项构建输入前后保持。最终 JAR 的 SHA-256 为 `5555608148fb323aa671b41329c55e68f685ec0c352b55f9a8f1d476a80e9543`，与上述真实资源验收及原协议 **41/41** 使用的完整文件一致；435 项应用条目与当前编译产物一致。预算两例的原 XML 另核对真实输出、第二响应存储、第三请求拒绝、排空及原响应返回顺序，结果与请求来源及预算一致；该日志不替代完整操作表、进程清理或独立 HTTP 原始线报文核验。最终定向批次不改写原完整核心失败结论。

alpha.60 原提交 `12ef3cd5bb4b0eb7f25db14794c4e4fb0372d369` 的原 attempt 1 已自然终态：Windows/Ubuntu 全步骤成功，macOS 核心零失败/错误但 Web **401 通过、1 失败**。原 trace 的配置路由命中，HTTP 200、17 字节、约 300 毫秒完成，未出现 `/api/state`；截图为配置 signal 超时，具体解析/调度原因仍未证实。本版只增加请求、响应、正文及校验阶段诊断，同一五秒期限继续覆盖请求与正文，原重试和失效连接保护保持。[原 CI 回执](qa/alpha60-ci-12ef3cd.json)保留 failure，不以本机通过改写原结论。

下一项继续自然反向资源链、外部 MCP/进程/持久写保护的等待关系，以及远端 UNKNOWN 的全局模型与路由占用。完整 T25/T26、M2 和首发 M0–M3 完整退出仍未完成，退出数保持 **0/4**。

## alpha.60 真实资源来源、等待关系与只读诊断

ResourceManager 为每次全量申请和实际租约保存唯一编号，生产 Engine、Workflow 和 Worker 入口登记原任务、根执行尝试、AgentRun 与操作来源；取得容量后才建立操作的旧入口如实保留空 operationId。Team 的 `wait_agent` 与 `dependsOn` 按真实等待区间登记并关闭唯一句柄。取消检查移到资源锁外，避免与持久存储形成锁顺序循环；归零动态键及时清除。

循环判断先消减可推进主体及其持有量，保留容量二下可以正常归还的情况，仅拒绝闭环中新进入且尚未派发的申请或依赖。检测不会关闭其他租约、停止已有工具、释放根写入保护或自动重发请求。实际 Worker 的模型与文件工具在派发前取得资源；该边界的明确 4xx 准入拒绝进入 WAITING_INPUT，文件记录保留 REJECTED 或 CANCELLED，5xx、传输不确定及已执行后的收尾仍保持 UNKNOWN。

`GET /api/resources` 和设置页展示有界只读快照，分别包含持有、待申请、Team 依赖、资源不足及最近循环拒绝。来源按原编号核对，长文本可折行；刷新前清除旧数据，断连、页面暂停和连接切换取消读取，迟到响应不覆盖新连接。界面只提供手动刷新。协议、认证与范围见[资源诊断约定](resource-diagnostics-contract.md)。

Windows Java 21 首批十四类受影响回归 **176 项、174 通过、2 失败、0 错误和跳过**，Maven 自然 exit/close 1，没有生成发布包。两处新增 503 测试错误期待 RELEASED，实际生产正确保留 Worker 租约 state、stopState、receiptState 和操作的 UNKNOWN。只修正测试期望后，真实循环与五个 Worker 准入边界用例 **6/6**，Maven 正常 exit/close 0 并打包。两批 310 项输入各自保持不变，跨批仅该测试文件变化，全部生产源码相同；首批失败保留，两批不相加称为完整核心回归。

首批已通过 ResourceManager **18 项**、真实控制器 **4 项**、Team **14 项**、Engine **42 项**、Workflow **8 项**、持久写入保护 **8 项**和 MCP **26 项**等受影响范围。双父测试先确认两个父运行都真实等待副任务，再放行子模型申请；父模型、路由与工具槽释放，原持久写保护仍 HELD，另一 JVM 无法取得 writer.lock。完整圆桌核对三份提案、三份质疑和汇总顺序、原请求及预算。真实 Worker 循环反例使用受控资源注入，证明拒绝与原租约保留，尚不代表用户阶段声明的自然完整链路。

最终 JAR SHA-256 为 `0ab95b786264746e2ce02adf4436e6ec75f9a51a4d6008b53afa09b06c911ad8`，432 个应用条目与编译输出逐字节一致。相同 JAR 的原协议 **41/41** 及真实资源 HTTP/浏览器 **6/6 项检查**通过：首根原请求在本地 HTTP 服务端持有，同路由第二根实际排队；取消第二根后无请求与预算，首根原 HTTP、Worker 与资源租约保持；放行后原调查、实现、审查三次请求成功，原根与派发收尾、资源及动态键清空，核心自然 exit/close 0，按原 PID/出生核对 Worker 和核心均已停止。1440px/430px 生产浏览器读取实际 API，截图已检查；该链路不生成资源环，也不证明外部供应商质量。

最终生产 Web 构建通过，130 项构建输入与 20 项产物保持；完整生产浏览器协议回归 **402/402**，零失败、跳过、重试和 flaky，46 张历史图已恢复。先前资源专项 **15/15** 单独留存，未与完整回归重复计数。版本守卫 **4/4**。完整范围、原失败、原始回执与摘要见 [alpha.60 QA](qa/alpha60-resource-diagnostics-win32.json)。新真实资源验证已接入三平台 CI，但新提交的原 attempt 仍须单独核对。

alpha.59 原提交 `c905aec96df0b56816d6c59a10800a8428dce61e` 的原 attempt 1 已自然结束：Windows、Ubuntu 全步骤成功；macOS 完整核心零失败/错误，但生产 Web **386 通过、1 失败**，后续生命周期和打包跳过。原截图显示配置超时与未连接，trace 没有 `/api/state`，公开配置传输完成不证明浏览器解析和调度完成；具体调度机制未证实。本版仅为候选协议夹具明确绑定默认公开配置，专门延迟配置覆盖仍保留；没有放宽产品超时、断言或重试策略。[准确原 CI 回执](qa/alpha59-ci-c905aec.json)保持 failure。

下一项继续阶段资源声明至生产申请的纵向入口，再覆盖外部 MCP、停止未确认进程和持久写入保护等待关系，以及远端 UNKNOWN 的全局模型/路由占用与重启恢复。目前 model=2 只表示登记的本地容量，不认证最多两个远端实际在途请求。完整 T25/T26、M2 与首发 M0–M3 仍未完成，完整退出保持 **0/4**。

## alpha.59 不可变职责候选、真实试运行与发布门禁

职责普通编辑、Markdown 导入、历史恢复和重新启用均先创建候选，正式职责的下一版本只在明确发布时产生。三个界面入口共用候选、预览、试运行与发布流程；旧直接保存入口返回 409，内容与绑定不变的纯停用仍可即时撤权。历史恢复继续保留当前项目、路由和启停状态。

样例必须已确认完成约定、具有有效准备现场，且原操作、根执行和 Worker 完整收尾。预览返回并绑定实际目标、完成约定、规则上下文及现场版本；界面先展示这些内容，再要求确认权限、范围、固定路由和调用上限。试运行在独立 Git 副本实际执行，原计划、团队与 Workflow 快照、样例成果、验证和审查结论保持原事实。每次普通及压缩请求使用原根累计开发预算，不借验证预留，不自动创建新样例刷新额度。

实际能力覆盖依据原 Worker 文件账本，并核对成功模型请求、工具身份、输入与结果。首版支持 read/search/write；verify、delegate、mcp 尚未覆盖，不能用只读结果发布这些能力。试运行不接入共享团队收件箱、委派或采纳工具。发布重新核对候选、正式基准、输入、授权、当前路由与工作区归属，以及原根成功、派发 SETTLED 和 Worker 停止来源。正式 CAS、历史归档、候选 PUBLISHED 与原发布回执同事务保存；后续正式版本不覆盖原回执。

Windows Java 21 首批受影响回归 **294/294**。补充固定 inputs 预览和试运行事件文案后，最终七类回归 **98/98**，零失败、错误和跳过，Maven 正常 exit/close 0。两个批次分别留证，不将其合计为完整核心。最终 JAR 摘要为 `4d13e5b33511831e0fbfad612549535142e14bd80eaf46812a2d9befd65bece7`；422 个应用条目逐项等于编译产物。与首批包相比，九个 class 字节变化，其中两个顶层类代码变化，七个内部类仅调试行号变化。相同 JAR 的候选与 Markdown HTTP **20/20**、原协议 **41/41** 通过。

生产 Web 构建与完整浏览器协议回归 **387/387** 通过，零失败、跳过、重试和 flaky，126 项构建源输入与 20 项产物摘要保持。1440px 新建及 430px 编辑的真实浏览器均使用相同最终 JAR，分别完成完整输入确认、独立试运行、证据读取和发布 v1/v2；每次试运行三条实际模型 HTTP 请求，原样例 13 项字段保持，累计开发预算增长，验证预留及已用预留不变。

相同 JAR 的独立核心、生产 Web 代理与桌面复用通过，关闭及重开客户端保持原第四条在途子请求、Worker 和租约；核心自然 exit/close 0。前两次夹具分别因首请求占据同根路由、依赖复制耗时超出门闩而失败，原回执保留。最终夹具等待真实 MCP 与父 `wait_agent`，再仅挂起已完成读写和 MCP 的第四条响应；专用门闩 14 秒、绑定 15 秒和 MCP 时间预算 20 秒明确记录，共享默认绑定仍为 5 秒。原两张历史图已恢复，最终浏览器八张图独立保存。详见 [alpha.59 QA](qa/alpha59-agent-definition-trials-win32.json)。准确提交的三平台 CI 结论见[原回执](qa/alpha59-ci-c905aec.json)：Windows/Ubuntu 成功，macOS 一项界面初始化失败；完整 T32 的其他能力、外部供应商质量和首发 M0–M3 完整退出仍未完成，退出数保持 **0/4**。

## alpha.58 职责历史浏览、完整预览与回退

职责定义可以按真实保存的版本倒序分页，读取完整历史快照，并在核对当前版本后将历史职责内容保存为新修订。回退保留当前项目、模型路由、启停状态及已有创建/内置元数据，宿主记录历史来源。旧任务和 Workflow 的固定快照不改写；当前停用检查继续限制新增执行。

读取和保存共用真实修订的归属、版本和类型检查，目标历史损坏、重复或冲突时拒绝使用；缺失版本返回 404，不从任务重建。无关定义的坏归档不影响健康定义。内容和绑定不变的纯停用继续可用，能力排序、旧斜杠或重复范围的等价表示不阻断撤权；该例外不能夹带能力、范围或职责修改。

界面在版本切换、父页面发现更新、409 和未确认回执后清除原确认；查询丢弃过期响应，提交阻止重复。列表、详情和回退响应安装前核对必要类型、版本与定义身份，残缺绑定不会被显示成全局或继承路由。

原 alpha.57 Ubuntu CI 的开发预算场景为 **1703 项、1 失败、0 错误、22 跳过**：两个实际模型请求已成功，预算耗尽停止新派发时却取消了另一个节点的输出收尾。相同字节的两项确定性反例分别复现成功响应被取消、真实失败被预算覆盖；修复后通过。现在预算排空保留原节点时限与回执检查，用户停止、实际失败和 UNKNOWN 仍走原停止边界。[准确提交原证据](qa/alpha57-ci-84dd76a.json)不因本机修复而改写。

Windows Java 21 功能定向回归 **107/107**，SQL 表别名规范调整后相关定向 **54/54**，零失败、错误和跳过，Maven 自然 exit/close 0。同一 JAR 的职责 HTTP **17/17**、原协议 **41/41** 通过；JAR 摘要为 `11d9139e8acac7537b094fdd98a5e2864905f512f4c1511b4f031eb882c6673f`，421 个应用条目与编译产物逐项相同；与 107 项通过包相比，仅 `ExecutionStore.class` 的新增 SQL 表别名变化。两次 Java 验证不合并为一次完整核心通过。生产 Web **353/353**、零失败/跳过/重试/flaky，输入与产物摘要保持；1440px/430px 历史预览均已检查。[alpha.58 QA](qa/alpha58-agent-definition-versions-win32.json)保留原候选、预算红绿、最终包及准确验证范围，不将定向测试称为完整核心回归。

发布前试运行的[后续设计](research/agent-definition-trial-design-2026-12-04.md)已准备，尚未随本版实现；首发 M0–M3 完整退出为 **0/4**。

准确提交 `9c67d95c8d2c546c397c53d367c7da60ad99becb` 的原 CI attempt 1 已三平台自然成功，无重跑或取消。Ubuntu 完整核心 1729 项、22 跳过；macOS 1722 项、40 跳过；Windows 1722 项、28 跳过，均零失败和错误，生产 Web 各 **353/353**，其后配置的生命周期及发行打包步骤均成功。[原 CI 回执](qa/alpha58-ci-9c67d95.json)保存准确日志和 artifact 元数据；未下载或核验 artifact 文件字节，不以该结果认证后续 alpha.59 源码。

## alpha.57 M2 状态迁移、证据自检与 Markdown 职责交换

按选定的第 3 种渐进方案推进 M2，主计划更新为 1.2 并增加[后续任务清单](m2-iteration-plan-2026-12-04.md)。保留十九章、T01—T36 和原退出标准；网页阅读版与 Markdown 的正文、目录和场景表一致，桌面与 430px 无横向溢出。OpenMausBot 与 orca 的固定源码观察、许可证及本项目采用范围见[研究记录](research/m2-state-reflection-markdown-2026-12-04.md)，没有将尚未核实的 orca“反思循环”归为上游事实。

Workflow 节点采用受控内存迁移、拓扑就绪和有界事件唤醒，收尾保存 `CURRENT_COORDINATOR_EXECUTION` 范围的状态轨迹。持久账本、原节点尝试与 Worker 停止事实仍为恢复依据。新增 `REFLECT` 只读节点；明确证据缺口或显式提案输入的重复文本可触发一次只读核查，原消息、响应轮、调用序号与用量在同一个 API 循环继续，保持每 99 响应轮的压缩规则。未决标记、核查额度不足和现场变化分别保留等待、预算耗尽或 UNKNOWN，不发布通过证据。不同提案文字不证明原始证据独立。[Workflow 协议](workflow-contract.md)

职责定义新增 Markdown 导出、只读预览及按版本导入。YAML 安全构造器继续检查实际字段类型、集合别名、未知宿主字段、范围、Unicode 和 64 KiB UTF-8 限额；导出省略路由、项目和凭据。界面先预览后确认，无编号模板在同一内容下持有稳定编号，回执丢失后重新核对已有版本，避免重复创建。进行中任务沿用原快照，实际权限仍与根授权相交。[职责协议](team-contract.md)

最终 Windows Java 21 的两次定向回归分别为 **30/30** 与 **61/61**，共 **91 项**，均零失败、错误和跳过；两次 Maven 自然退出码均为 0，构建包 SHA-256 同为 `c13cdc0321ba6059143ef3282fd1c5f91f8604acb5f1045d1662dca3432f4f93`。这两次定向回归覆盖本版输出核查、流程执行、Markdown、状态机及上下文压缩等范围，不代表完整核心回归通过。同一最终 JAR 的 Markdown 实际 HTTP **9/9**、原协议集成 **41/41** 和公共符号 HTTP **13/13** 通过；Markdown 驱动两次核心启动均正常 exit/close 0，重启后职责记录保留。

生产 Web 完成 **341/341** 个浏览器协议用例，零失败、跳过、重试和 flaky；冻结源码与资源摘要保持，含新增九项模板导入导出以及原团队、流程、知识、终端等界面。准确批次、产物、原编译错误、首次核心 **199 项/15 失败** 与摘要反例 **11 项/7 失败** 分别保存在 [alpha.57 QA](qa/alpha57-m2-workflow-markdown-win32.json)；先前失败不因修复后的通过而改写。正文摘要错误由反例确定性定位，修复改用严格 Unicode 的 UTF-8 SHA-256，完整正文身份不受截断预览或 SOURCE 元数据对象限额影响。

提交前的独立审查发现核查续行仍可通过旧阶段输入桥读取原资料。新增反例在旧产物上确认首个请求可读、续行后旧令牌仍有效；修复同步撤销令牌，并在原读取器拒绝核查模式。相同测试在最终回归通过，保留调用数与开发预算不变。早先 33/33 与 65/65 的通过属于旧包，和最终两批分别留存。

首发 M0–M3 的完整退出仍为 **0/4**。本版仅推进 M2 的状态控制、证据自检与模板交换；完整原始来源链、运行期资源等待环、职责试运行和回退、MCP 依赖治理、真实 CLI 混合阶段与三端发行继续按任务清单实施。

## alpha.56 公共符号定义与引用续查

提交 `369dc000781ebf943f5508e3d3481829c39ab32f` 已包含同视图定义/引用续查、原捕获输入身份核验与异步重试。它沿用公共查询账本，不创建模型调用或根运行；查询链保留原分析视图与不可变输入。该版未同步更新本文件的事实在此补记。先前本机日志保留公共 HTTP **11/11** 与实际 PROJECT/TASK 往返通过的回执，当前不据这些局部结果补造整次完整核心或三端发行结论。

## alpha.55 异步符号读取竞争修复

alpha.54 准确提交的原 CI attempt 1 已三端自然结束：Windows 成功，Ubuntu/macOS 均在公共 HTTP 异步终态轮询收到 `409 PUBLIC_SYMBOL_SOURCE_UNAVAILABLE`。两份原失败 artifact 已下载并与 API 摘要逐一匹配，实际 HTTP 响应、job 日志及第一次 macOS artifact 下载超时分别保留。[原始 CI 回执](qa/alpha54-ci-4a7f0eb.json)不因后续成功而改写。

可控账本测试在物理预检和最终事实锁之间插入正常证明登记或候选发布，修复前五项均复现误拒绝。现在仅在 query/proof 版本变化时重新做完整锁外检查，最后仍于返回数据的同一授权事实锁内核对；持续八次竞争返回明确忙碌错误。新版本证明损坏、物理目录替换、存储封闭和授权失效继续按原边界拒绝。原六项反例保留，新增持续变化测试验证有界终止。开源设计依据及可证伪证据见 [OpenJDK 研究](research/public-symbol-read-retry-2026-12-03.md)。

Windows 最终受影响十一套核心回归 **95/95**、真实固定 TypeScript PROJECT/TASK 往返 **4/4** 均零失败、错误和跳过，Maven 自然 exit/close 0。同一 alpha.55 JAR 的公共 HTTP **10/10**，新增同一异步查询并发读取/分页/两种幂等重放，均成功并只产生一次分析；四个核心自然 exit/close 0。原协议集成 **41/41**、生产 Web 构建与版本校验通过。最终包应用资源与编译输出逐项一致，原六条 Java 注释全部保留，仅新增一条标准多行文档注释。[alpha.55 QA](qa/alpha55-public-symbol-read-retry-win32.json)记录准确范围；本版不宣称重新完成完整核心或完整 UI 回归。

**后续实施**：同视图定义/引用续查的固定 TypeScript 研究、双快照身份和封闭条件方案已准备，下一版继续实现。首发 M0 至 M3 完整退出仍为 **0/4**，完整任务质量、混合检索、多语言与三平台发行验收继续按原计划推进。

## alpha.54 公共 TypeScript 符号名称查询

`TYPESCRIPT_SYMBOL_V1` 接入原项目和任务查询路由，同步、异步、持久结果、分页、幂等重放及 revision 取消共用原查询账本。PROJECT_USER 只允许 PROJECT_FILES，TASK_USER 只允许当前 confirmed contract 与 READY 工作区的 TASK_WORKSPACE；MCP grant 符号入口拒绝。公共查询绑定 queryId、当前主体、物理目录、不可变对象、原查询摘要及完整 analysisViewId，采用独立私有 proof 和 supervisor owner；没有伪造 task、ROOT operation、成功 MODEL_RESPONSE 或模型额度。[公共符号查询约定](public-symbol-query-contract.md) · [固定 TypeScript 研究](research/public-symbol-query-2026-12-03.md)

知识页切换方式时终止旧读取、清除选材与反馈目标。符号结果保存声明身份和精确定位、固定引擎、原 capture/analyzer/合并覆盖和真实进程回执；缺配置、超限、失败、取消与停止未知不被解释为完整零匹配。达到返回上限不证明还有未列出的命中。原关键词文件/记忆/会话和 ROOT SOURCE 协议保持。

项目符号可沿原编号引用选入新任务，冻结 metadata 保留 view、queryDigest、generation、containerName 和 symbolId。选材重算声明身份，原项目与 READY 副本核验整个已捕获 Program 的源码和 package 元数据，必要输入超出草稿或阶段 read/search 时在读取前拒绝。原项目物理目录被同路径替换，即使所有文件字节一致也拒绝旧视图。已捕获输入未变仍保留原 PARTIAL，不推断完整依赖闭包。

独立评审发现五个具体问题并修正：UNKNOWN 被授权失败或取消收尾降级；同名引用位置复用声明身份；已完成异步查询的取消响应绕过原物理目录检查；任务诊断与新反馈借用旧 queryHeader 暴露已拒读的符号事实；待处理查询在历史检查与最终读取之间发布结果，导致实际返回版本未经同次复核。共享历史可见性检查把物理读取放在锁外，再在实际读取的 catalog→store 事实边界内比较原 query/proof；失效选材仅保留不透明编号和状态，隐藏 query、定位、覆盖和消费正文。原意见更正/撤回不重读旧资料，读取时也不恢复旧 targetVersion。

本轮实际浏览器通过生产 Web 和 alpha.54 JAR 查询到同名的两个声明，包含 emoji 文件路径，选择其中一项生成真实任务草稿；诊断页保留符号查询、版本与捕获观察，任务调用计数为 0。该次浏览器使用末轮读取修正前的 JAR，作为实际操作证据保留；最终发布包的新增读取边界另以定向与 HTTP 驱动验收。真实固定引擎的 PROJECT 选材→独立 Worker→确定性本地模型 HTTP 验证，依赖变化后 READY 工作区准备完成但资料校验拒绝，0 HTTP/模型记录/预算；TASK 往返核对真实 READY、授权范围、IDOR、重开读取与 STOP_UNKNOWN 持久门禁。完整最终计数、产物与准确提交 CI 记录见本版 QA，不把局部链路等同整任务验收。

Windows 最终冻结源码的受影响核心定向 **89/89**，原 SOURCE 引擎与捕获往返 **29/29**、公共 PROJECT/TASK 实际往返 **4/4** 均零失败、错误、跳过，Maven 实际 exit/close 均为 0。最终同一 JAR 的公共符号 HTTP **9/9**、原集成流程 **41/41**、三轮关键词质量查询 **18/18** 和控制 **18/18** 完成；质量仍为关键召回 **36/39**、来源 **42/42**、过期命中 **6** 和缺口 **9**。生产 Web **326/326**，零跳过、重试或 flaky。包内 398 项应用资源与最终编译输出逐项一致；详见 [alpha.54 QA](qa/alpha54-public-symbol-query-win32.json)。

早先完整核心执行在用户暂停时中断，已完成 106 套、1,586 项的 XML 为零失败和错误、31 条件跳过，没有自然退出或完整 Maven 成功回执；当时未完成的工作区写入两套在后续 106 项定向集合中独立完成，再以最终 89 项覆盖末轮读取修复。各次原始范围分别留存，不能合并称为一次完整核心通过。末轮同包集成驱动只记录核心 exit；公共 HTTP、质量与显式 Maven 驱动另有 exit/close，二者证据等级分别保留。

alpha.53 原提交 `e626e7fe74d39438c5ccbdb5aadf8b330cd7e80d` 的 attempt 1 已在 Windows、macOS、Ubuntu 全部自然成功，未重跑或取消，51 项各平台步骤及六项 artifact 元数据见[准确提交回执](qa/alpha53-ci-e626e7f.json)。Windows 原 job 为 74 分 41 秒，接近旧 75 分钟总额；本版新增完整公共往返后把 job 总额改为 90 分钟，原测试、进程期限和跳过规则未放宽。alpha.52 原 Windows sharing violation 的原因仍为未诊断，后续成功不替代原错误证据。

**计划进度**：首发 M0 至 M3 完整退出仍为 **0/4**。本版推进 M1/T31 的公共符号名称检索及来源引用；公共定义/引用在同视图中的续查、语义与混合检索、完整任务质量与冷热效率评测、多语言、长期运行和三平台发行验收继续实施。固定关键词基线的质量缺口保留，不用新增测试数量换算整体完成率。

## alpha.53 固定项目检索质量基线

新增 `npm run test:retrieval-quality`，以当前最终 JAR 的生产 HTTP 路由建立固定项目、记忆和会话并完成候选分页。六类人工预置用例各重建三次数据，按独立逻辑来源与行位置去重评分；代码、需求、知识、金标准、驱动及产物分别留存摘要。来源正确性独立核对归属、正文摘要、快照与 UTF-8 位置，不由“命中预期”反推。业务词漏召回代码、过期资料仍被关键词返回各自保留为质量缺口。[质量基线约定](retrieval-quality-baseline.md)与[固定 LlamaIndex/BEIR 研究](research/retrieval-quality-baseline-2026-12-03.md)

每轮启动新核心与数据库，使用 `REBUILT_DATASET` 口径；没有清空系统页缓存，不推断冷热效率。105 条候选分页、停用记忆与会话修订后的历史投影、非法查询和部分捕获作为独立控制，不混入质量分母。SOURCE、语义、模型推理、完整配对任务评测均为未评。评分回归和实际基线已接入三平台 CI；最终本机证据与准确提交状态分别记录，不将预期结果当作验收。

Windows 最终同一 JAR 的三轮正式基线完成 **18/18 个质量查询、18/18 项控制检查（21 次控制查询）**；关键资料召回 **36/39**，来源核验 **42/42**，过期资料命中 **6**、质量缺口 **9**，其中 12 个查询保留覆盖限制。三轮使用相同 Git 提交与新数据库，零任务、零活动模型，核心实际 exit/close 均为 0，无强制终止；输入与产物摘要前后相同。评分及环境隔离回归 **10/10**，版本声明 **4/4**、核心运行时版本测试 **1/1** 及 Web 构建通过。应用 JAR 的 380 个资源与 alpha.52 相比，仅版本资源内容改变；本版未将这一项测试称为完整核心或 UI 回归。独审结论及原失败见 [alpha.53 QA](qa/alpha53-retrieval-quality-win32.json)。

独审还实测确认空全局 Git 配置不能隔离 XDG attributes：强制 UTF-16 的用户属性会令原夹具 `git add` 返回 128。现在夹具和核心导入进程共用本轮空 attributes、excludes 和 hooks 配置，每轮核对 Git 跟踪路径恰好等于六份固定语料。最终三轮外层实际注入 UTF-16 属性、全忽略规则及 Spring 数据目录/端口覆盖，所有查询仍完成，未创建外层指定的数据目录；外层脚本、配置原字节、退出与检查回执独立保存。早先正式三轮与原失败回执保留，不混作最终驱动结果。

准确 alpha.52 提交 `4e0b62d1b95924af3cbf646976a6c6c9b177aa20` 的原 CI 暴露 SOURCE 验证驱动旧名单。Ubuntu/macOS 的原始 XML 均为五项 SOURCE Engine 全过，捕获二十四项零失败、仅 Windows 专用 junction 条件跳过；驱动仍预期三项，因计数拒绝。Windows 本机用原驱动确定性复现：二十九项 Java 全过、Maven exit/close 0，随后 wrapper 记录 `5 != 3` 失败。补齐定义与引用的两个准确名称后，相同两套真实驱动二十九项通过。CI 现在保留驱动 JSON、日志、XML 与原驱动源码，便于直接读取失败原因；各端原始终态另见本轮 QA。

该原 CI 已三端自然失败。Windows 完整核心为 1,555 项、0 失败、1 错误、28 跳过：`observedChildOutlivingRootCannotDeliverAnEarlyResponse` 测试体没有断言失败，但 JUnit 随后删除临时 analysis 目录遇到进程占用。原日志没有 PID 或句柄持有人，尚不能确定原因；未改原用例的一次本机定向成功不代表修复。Ubuntu 完整核心 1,562 项、macOS 1,555 项均零失败和错误，各自 SOURCE 驱动名单失败及原范围证据保留在[准确提交回执](qa/alpha52-ci-4e0b62d.json)。

随后仅为该 Windows 用例增加五阶段只读留证，在 `target/analysis-supervisor-evidence-*` 保存原 root、ready 子进程身份、零等待读取的原生信号、结果、资源及目录状态。原工作目录、期限、全部断言和 JUnit 清理规则保留，留证错误不能吞掉原失败；新增留证版本定向 **1/1** 通过且五份记录完整。另有 24 次最小进程与目录重命名探针未复现原占用；被 `hsperfdata` 非空干扰的删除探针不作为复现。CI 纳入该证据目录，原 Windows 错误继续保留未诊断状态。

本版推进计划第 5.5、12.4 节的基础观测；首发 M0 至 M3 完整退出仍为 **0/4**，未据小样本指标宣布质量改善或完整 T31 退出。99 轮与评测运行量继续按当前计划书口径，不增加跨请求聊天功能要求。

## alpha.52 任务检索诊断与人工意见

任务详情新增检索诊断，按原 queryId 分组展示关键词选材，并按真实 producer/tool 身份记录根 API 的 SOURCE 符号、定义、引用调用。原能力、固定引擎与快照版本、capture/analyzer/合并覆盖、耗时、监管状态和定位分别保留；未配置语义检索仍明确不可用。公共关键词入口的能力不被内部 SOURCE 成功改写。[诊断契约](retrieval-diagnostics-contract.md)

每次实际普通或压缩请求在承诺预算前，用完整成功 assistant 消息、原参数、当前 authority 和最终工具 content String 核对来源，保存原 producer、消息索引、UTF-8 摘要及是否省略，与完整请求和预算同事务提交。仅本地返回、没有后续请求、DISPATCHING、UNKNOWN、仅省略回执都有区别；消息绑定不证明模型采用。历史 SOURCE 不借用已停止的 operation claim，也不把 ROOT 写入范围解释成读取范围；当前 ROOT read/search 或仓库、节点绑定失效后隐藏来源字段与计数。[固定开源依据](research/retrieval-diagnostics-2026-12-03.md)

本地用户可以标记候选无关、报告查询缺失参考，以追加记录更正或撤回；客户端不能提交原文、版本、作者或证据等级。反馈不改变原检索、记忆、选材、授权和根预算。来源失效后仍允许原意见重放、更正及撤回，沿原捕获版本保存，不恢复旧资料；输出按当前可见范围隐藏 SOURCE 版本。导出包含独立诊断与意见元数据，所有分页共用一次当前授权。新增实体及索引复用 schema 17，不推测重建旧版本内部调用。

最终 Windows Java 21 的 14 套定向 package **211/211**、零失败/错误/跳过，版本声明回归 **4/4**，生产 Web 构建通过。同一最终 JAR 的真实 HTTP **41/41**、完整生产 UI **319/319** 通过；UI 零跳过、零重试、零 flaky，原源码与产物摘要不变。隔离 SOURCE 原生进程五条链路通过，覆盖普通根、团队根、符号、定义、引用与缺配置组合；HTTP 接收端核对实际正文与消费次数，结果保留 PARTIAL。源码审查确定性发现不可变 JSON 中 Long/Integer 对象比较导致正常终态误拒；原失败为 13 过/16 失败，按规范 JSON 比较后 29/29 通过。另修正多页导出可能混用撤权前后投影。实际浏览器业务场景、原失败与准确 CI 在 [alpha.52 QA](qa/alpha52-retrieval-diagnostics-win32.json)分别记载。

最终同 hash JAR 与冻结生产 Web 的实际浏览器联调通过“退订”业务词→项目架构备注→`deactivateSubscription`→符号、定义、引用的确定性流程。三条 SOURCE 观察对应六次真实工具消息绑定，接收端按含 emoji 路径的最终 UTF-8 正文重算摘要一致；五条人工意见含无关、更正、撤回和缺失参考，原诊断、选材、请求数及预算不变。重启后完整诊断和意见页一致，没有重放 SOURCE 或新增模型调用。1440/430 页面已查看，两个核心正常 exit0，网页、浏览器及本机协议提供端关闭。前三次联调脚本分别因默认 WARN 无动态端口日志、HEAD 定位过宽、about:blank 上测试注入 sessionStorage 被拒而失败；原回执保留，最终只修正驱动，产品源码与 JAR 不变。

alpha.51 的准确提交 `f7384d4` [CI](https://github.com/lihe-he/multi-agent/actions/runs/47022012514)原 attempt 1 整体失败：Ubuntu、Windows 成功，macOS 核心和 41 项 HTTP 通过但 UI 为 306 过/1 失败；Windows/Ubuntu 各 307 项 UI 通过。macOS 原截图和 trace 确认配置网络 200 后应用触发连接超期，尚未进入检查点业务断言；未确定解析、调度或应用代码根因。新增两个明确时序回归保留原五秒产品期限及人工重试，不将其通过视为原失败原因已确认。三份原 job 日志和 76 份状态快照保留，没有重跑原 CI。[alpha.51 原提交回执](qa/alpha51-task-retrieval-selection-win32.json)

**计划进度**：首发 M0 至 M3 完整退出条件仍为 **0/4**。本版推进 M1/T31 基础关键词与符号诊断、资料追踪和人工反馈；公共符号入口、语义混合检索、完整检索质量指标、配对评测、长期运行和三端安装发行继续实施。计划书第 6.2、12.1 节规定的压缩单位是单次 API AgentRun 中通过协议校验的 assistant 响应轮，99 轮压缩已实现；跨请求累计工作台聊天轮数不属于这项要求。第 12.4 节的 144 次是十二任务、四配置、每配置三次的运行量示例，实际评测按配置和冷热缓存组合计算。历史版本记录保留当时口径，以本段和当前计划书校准剩余范围。计划没有给各项分配验收权重，不用测试通过数量换算整体百分比。

## alpha.51 任务选材与实际模型请求绑定

知识页可以跨页勾选 1 至 8 条结果，为同项目的标准 API 任务创建草稿。客户端只提交有序的查询、候选编号；宿主从账本核对归属、绑定和版本后，在任务中保存来源与摘要，不复制摘录。显式选材时仅自动附加项目规则，未使用这项功能的任务继续沿用原上下文。任务详情与模型请求页分别显示选材及实际请求回执。[检索契约](retrieval-ledger-contract.md#从项目查询选择任务资料)

选材仅用于主导模式的根 `INVESTIGATE` 或流水线的根 `DESIGN` 阶段，每次普通或压缩请求都重新核验任务现场与阶段权限。文件同时比对原项目及 READY 任务副本，数据库来源须仍为 `CURRENT`；来源或授权失效时不发送新请求，也不扣减该次额度。最终数据库核验、已知凭据检查和调用承诺使用 `catalog → store` 锁序。后续阶段不通过自动选材或分析回显交接收到这份资料；各阶段仍可按自身权限读取项目文件、规则和用户目标。[模型请求契约](model-request-contract.md#选中资料的请求回执)

本机最终 JAR 定向构建 **148/148**、同包真实核心 HTTP 协议 **41/41**、完整生产 Web 协议用例 **307/307** 通过。生产浏览器使用同一最终 JAR，验证 114 条结果按 100+14 分页、跨页选三种来源、草稿零调用，以及 3 次实际模型请求和账本对应；初始分析请求为 6,307 字节，消息及整条请求摘要一致，后续两阶段无自动选材消息。1440/430 页面已实际查看，无横向溢出，核心、网页、模型夹具和浏览器均关闭。独立终审核对请求字节、授权与预算边界、压缩来源摘要、阶段交接及恢复，结论为 `PASS_WITH_LIMITS`。复审修正了凭据检查与承诺间的竞争窗口、压缩来源未包含所选消息，以及补充平面字符在 UTF-8 字节计数中的偏差；999,999 与 1,000,000 字节边界和普通→压缩→普通的真实 HTTP 回归已通过。最终产物及准确提交的三端 CI 结果在 [alpha.51 QA](qa/alpha51-task-retrieval-selection-win32.json)单独记录；不能把定向回归当作完整核心验收。固定开源思路来自 [LlamaIndex 引用查询](research/task-retrieval-selection-2026-12-02.md)。

早期生产浏览器联调两次在首次发送前拒绝资料，请求和调用扣减均为 0；原文件与副本字节相同，原失败完整保留。追查中确定性发现节点心跳误拒绝：只在物理核验期间更新正常的 `lastSeenAt`，旧比较即返回 409，而更新前后的查询主体相同。现在仅从节点比较副本移除这个观测时间，其余节点、项目和绑定事实保持原比较。相同新增测试在原 class 上恰好两项失败，修正隔离验证 **44/44**，再以最终源码构建上述 148 项。原两次拒绝缺少异常栈，无法断言各自的精确原因；后续单次成功不覆盖它们。

**计划进度**：首发所需 M0 至 M3 完整通过退出条件仍为 **0/4**。本版推进 M1/T31 的资料选入与请求追踪；检索反馈、符号及语义混合检索、144 次固定评测、长期运行与三端安装验收继续实施。API AgentRun 内的 99 个成功响应轮压缩已实现；工作台聊天跨请求累计 99 轮尚未实现，不能混用这两种计数。

## alpha.50 项目知识页的三来源查询

桌面项目查询支持任意非空组合：项目文件、`ACTIVE` 项目记忆、当前项目所属会话的 `NOTE` 与 `TASK_GOAL`。知识页默认只勾选项目文件；HTTP 查询条件要求显式传入非空 `sourceKinds`。数据库两类来源共用一次 SQLite 读事务，各有独立快照、覆盖与遗漏信息；文件捕获在该事务外进行。结果按固定来源顺序轮流分配同一个上限，使用全局序号分页。同步、异步、分页和幂等重放沿用原项目授权。项目 MCP grant 不能检索数据库，任务身份只能检索其获准的任务工作区。细节见[账本契约](retrieval-ledger-contract.md)和[固定 SQLite 源码研究](research/retrieval-ledger-2026-12-01.md#alpha50-wal)。

知识页显示匹配数、返回数、本页条数和各来源的截断情况。原查询保留捕获时的文件观察；记忆和会话候选在读取时重新核对归属与版本，失效后只显示定位编号。独立审查发现文件捕获失败仍标记稳定、长记忆来源被重复存入每个命中两处问题。现有回归分别核验失败来源为 `CAPTURE_NOT_ESTABLISHED`，以及来源只保存 256 个 Unicode 码点预览、完整来源的后缀变化仍使旧候选失效。

Windows 核心定向回归 **99/99** 和最终 JAR 的本机 HTTP 协议 **38/38** 通过；生产知识页用例 **9/9** 通过。真实浏览器通过同一份 JAR 查询到 112 条文件命中、一条记忆和一条会话消息，分页为 100 + 14；修改会话标题及停用记忆后，原查询的过期摘录隐藏，新查询不再命中停用的记忆。测试口径、版本校验与产物摘要见 [alpha.50 QA](qa/alpha50-project-query-win32.json)。

**计划进度**：第 17 章定义的首发范围是 M0 至 M3，目前完整通过退出条件的里程碑为 **0/4**。已有可运行的项目导入、任务隔离、执行与审查、三种协作模式的本机协议和本版统一检索。M1/T31 的下一项是把选中的候选及其版本绑定到真实模型请求；检索反馈、符号与语义混合检索、144 次固定评测及三端长期运行验收仍欠缺。计划书没有为这些工作分配权重，不公布推算的整体功能完成率。99 轮压缩已在单次本地 API AgentRun 内实现；工作台聊天会话尚不能跨请求累计 99 轮。

## alpha.49 TASK_USER 任务工作区检索

版本声明推进至 `0.2.0-alpha.49`。公共查询服务现从 task 记录重解算 `TASK_USER`，核验当前项目/仓库绑定/节点、执行授权版本、已确认完成约定、冻结的 `read/search` 策略，以及核心数据根下该 task 的 READY 独立 clone 或 locked detached worktree。HTTP 路由仅接受本地桌面主体，不接受客户端 project/path/scope 作为授权；项目 MCP grant 不能升级为任务主体。

`POST /api/tasks/{id}/queries`、异步创建、状态/候选分页与取消均绑定当前 task。捕获在目录祖先遍历、文件属性与正文读取前执行 scope；查询创建、异步领取、捕获后发布、结果读取和取消均重验 task 授权。队列恢复从持久 `TASK_USER` 主体重解析；核心重开仍按既有策略将未完成查询标为 `INTERRUPTED`，不重放。账本记录 `task_id`、`TASK_WORKSPACE` 来源和 task 隔离幂等键。SQLite schema 由 16 升至 17，迁移同时重建快照及候选/遗漏子表，保留行并检查外键。

Windows OpenJDK 21 的 `PublicQueryRouteTest` 7、`PublicQueryServiceTest` 15、`QueryAuthorityResolverTest` 17、`RetrievalLedgerSchemaTest` 14 和 `TaskQueryAuthorityIntegrationTest` 5 合计 **58/58**，零失败、错误、跳过。覆盖桌面路由、异步领取、跨任务 IDOR 拒绝、范围外文件不进入快照/候选、任务幂等隔离、合同或现场回执在捕获中变化时 `INTERRUPTED` 且不发布，以及 schema v16 成功迁移和失败回滚重试。版本核对与测试通过 **4/4**；Web 生产构建成功（1624 模块；主包 513.02 kB，Vite 的 500 kB 建议阈值警告）。Windows OpenJDK 21 完整核心回归 **1479 项、0 失败、0 错误、31 条件跳过**，Maven `BUILD SUCCESS`；最终 JAR 为 44,954,748 字节，SHA-256 `cd1348833ddf5b809a706c8dabb07888fb4784b01a1d254a23aa9dff648df64f`。第二次全量结果通过，先前一次的两个时序失败及各自单测复跑通过事实均保留。独立功能、安全和迁移审查未发现明确阻断缺陷；准确提交三平台 CI 仍待完成。证据见 [alpha.49 QA](qa/alpha49-task-query-win32.json)。

## alpha.48 查询取消来源校验

版本声明推进至 `0.2.0-alpha.48`。复审发现异步取消路由可把同步查询的 `CAPTURING` 状态改为 `CANCEL_REQUESTED`；同步执行随后因 revision CAS 冲突无法发布，也不会进入队列收尾。现在查询创建事件分别保存 `SYNCHRONOUS_QUERY_CREATED` 与 `ASYNC_QUERY_ENQUEUED`。取消在同一个存储事务内重读查询并核验持久异步来源，再按状态、revision 和 authority digest 执行 CAS；同步或来源不明的旧查询保持原状态并返回 409。异步排队取消、捕获期取消和队列关闭继续使用原路径，幂等重放保留首次来源事件。

Windows 固定 OpenJDK 21 的 `PublicQueryServiceTest`、`PublicQueryRouteTest` 与 `RetrievalQueryQueueTest` 为 **29/29**，零失败、错误、跳过，Maven `BUILD SUCCESS`。新增同步捕获期间取消被拒后正常完成、快照和候选成功发布的竞态回归；异步捕获取消继续验证不发布结果；排队取消验证不执行且不生成快照/候选。独立只读审查未发现阻断缺陷。alpha.48 完整核心验证仍在运行，准确提交三平台 CI 及生产打包待验。证据见 [alpha.48 QA](qa/alpha48-cancel-origin-win32.json)。

计划书定义的 99 轮上下文压缩已在本地 API AgentRun 中按成功 assistant 响应轮实现，并在完整工具调用组结束后、下一普通请求前触发。工作台 Session 当前记录用户备注和任务关联，不是 assistant 对话 transcript，因此用户聊天 Session 的 99 轮压缩仍未实现；不要把 API AgentRun 轮数当作用户对话轮数。

## alpha.47 公共异步查询与取消路由

版本声明推进至 `0.2.0-alpha.47`。在 alpha.46 的持久查询队列上新增公共异步 HTTP 创建与取消路由。控制器由 Spring 注入单例 `PublicQueryService`，其队列在服务销毁时关闭；创建在当前项目授权临界区内记录 `QUEUED` 查询后启动队列扫描。工作线程重新解析保存的主体、目录和绑定事实，复核查询所有权，并按当前账本 revision CAS 领取。捕获期间取消写入持久 `CANCEL_REQUESTED`；发布需要原领取 revision 与活动状态，因此取消胜出时不产生快照或候选。查询读取、创建和 MCP 工具未改动。初版取消路由未区分同步/异步查询 ID；后续发现并由 alpha.48 修复该跨路径取消边界。

Windows 固定 OpenJDK 21 的 `PublicQueryRouteTest`、`PublicQueryServiceTest` 与 `RetrievalQueryQueueTest` 合计 **28/28**，零失败、错误、跳过，Maven `BUILD SUCCESS`。新增路由测试覆盖桌面 Bearer 下异步创建和轮询、旧 revision 取消返回 409、正确 revision 在捕获期间取消、MCP 令牌拒绝路由以及响应不泄露绝对源目录。首次路由组运行 **27/28**，唯一失败是测试误读分页中不存在的 `total` 字段；改为断言候选列表为空后，同组 28 项通过。完整核心验证最终为 **1472 项、0 失败、0 错误、31 条件跳过，BUILD SUCCESS**；生产 Web 构建、版本一致性回归通过。准确提交 [GitHub Actions run 46811609343](https://github.com/lihe-he/multi-agent/actions/runs/46811609343) 总体失败，Windows `Core tests and package` job 退出码 1；Ubuntu 与 macOS 的可见 job 结论未能独立确认，不能记为成功。alpha.47 完整核心通过不覆盖本轮发现的同步/异步取消混淆缺陷，该缺陷已在 alpha.48 单独修复并回归。详见 [alpha.47 QA](qa/alpha47-async-query-win32.json)。

异步路由仅是检索交付的一步。真实 TASK_USER 查询、统一 memory/session、上下文选择与真实模型绑定、诊断 UI、反馈、语义检索、144 次固定评测及完整 M1/T31 仍未闭环。

## alpha.46 MCP 公共查询与可取消检索队列基础

版本声明推进至 `0.2.0-alpha.46`。在 alpha.45 同步项目文件查询账本上接入项目限定 MCP `project_query`：`tools/list` 固定申报 `requestId/query/limit`，`tools/call` 严格拒绝未知字段并以精确保留的十进制解析校验整数；MCP 过滤器只允许精确 `/api/mcp/rpc/{projectId}`，服务端使用 `PROJECT_GRANT` 账本主体与重新解析的 `PROJECT_USER` 捕获主体，创建、重放、发布、失败收口和读取均复核授权事实，响应移除绝对 `sourcePath`。只保存的捕获策略摘要同时绑定实际捕获目录与读取范围，避免绑定目录未递增版本时旧候选被重放。alpha.45 `PROJECT_USER` 查询仅在原目录和范围摘要均匹配时兼容读取及幂等重放；含额外 JSON 根值的请求被拒绝。旧 `project_search` 保留兼容，但不作为新账本证据。

新增 `RetrievalQueryQueue` 及持久 CAS 基础：扫描 `QUEUED`、单次领取、领取前取消、捕获/发布期间取消竞争、有限并发、关闭取消请求和存储故障保护。独立审查发现并修复授权拒绝可能让队首查询长期占用扫描窗口的问题；领取 CAS 竞败与授权拒绝采用不同结果，明确拒绝项由 revision/state/authority CAS 收口为 `INTERRUPTED`，临时领取异常不再被误判为授权拒绝，查询保持原持久状态，仍排队的查询可由后续扫描重试。队列尚未接入公共路由，不能视为异步 API 完成。当前源码 Windows OpenJDK 21 六套定向回归为 **66/66**、零失败/错误/跳过；完整核心验证 **1461 项、0 失败/错误、31 条件跳过** 的既有结果早于本次复审修复；修复后本机全量核心验证正在运行，准确提交三平台 CI 尚未执行。生产 Web 构建、版本一致性与最终 alpha.46 JAR 打包通过。固定开源源码摘要和逐项证据见 [alpha.46 QA](qa/alpha46-public-query-mcp-win32.json) 与 [MCP 研究](research/mcp-project-query-2026-12-01.md)。TASK_USER 查询、统一 memory/session、上下文选择与真实模型绑定、诊断 UI、反馈、语义检索、144 次评测和完整 M1/T31 仍未闭环。
## alpha.45 公共项目文件查询与检索账本业务闭环

版本声明推进至 `0.2.0-alpha.45`。本轮将 alpha.38—alpha.41 的捕获、关键词协调器、主体解析和账本 schema 接成受限同步服务。`PublicQueryService` 只接受本地桌面 `LOCAL_OWNER`，并只读取当前项目绑定的 `PROJECT_FILES`；条件固定为 `KEYWORD_V1`。新增创建、读取和候选分页三个 HTTP 路由。创建在项目作用域内以 `requestId` 幂等，重用时比较 canonical 条件、主体和授权摘要；不一致返回 409。响应移除绝对 `sourcePath`。

账本在同一 store 事务内保存查询头、状态修订、状态事件、来源快照、候选和遗漏。状态以 revision、expected state 与 authority digest 做 CAS；捕获完成后先进入 `RUNNING`，再在同事务内写入快照、候选、遗漏、覆盖/计时/终态摘要并发布 `COMPLETED`、`PARTIAL` 或 `FAILED`。候选发布后没有更新入口。查询候选使用 queryId 绑定的明文 `afterOrdinal` keyset 游标，每页限制 1—100；它不是不透明的跨查询 cursor。核心重新打开时将 `QUEUED`、`CAPTURING`、`RUNNING` 和 `CANCEL_REQUESTED` 标记为 `INTERRUPTED/CORE_REOPENED_NO_REPLAY`，不自动重放。

文件捕获在数据库锁外执行；开始、发布、读取和分页前在宿主事实锁内重新解析并核对授权。捕获后核验或发布前核验发现授权变化时，查询收口为 `INTERRUPTED/AUTHORITY_CHANGED_BEFORE_PUBLICATION`，不发布快照或候选。realpath/目录身份核验仍在锁外，无法锁住外部目录同时变化；结果只能表述为观察到的稳定捕获，不能宣称操作系统级原子快照。

Windows 固定 OpenJDK 21 的 alpha.45 定向集合为 **93/93**（9 套，零失败、错误、跳过，Maven `BUILD SUCCESS`）；最终审查后的公共查询与路由回归为 **15/15**，覆盖空 manifest 和捕获失败时授权漂移；完整核心 `verify` 为 **1453 项，0 失败、0 错误、31 条件跳过，BUILD SUCCESS**。完整核心运行发生在最后两项边界修复之前；随后以 `-DskipTests package` 重新编译并生成最终 alpha.45 JAR，QA 另保存修复后的 15 项焦点回归，不能把两次执行合并为一次全量结果。证据与首次 JSON 失败记录见 [alpha.45 QA](qa/alpha45-public-query-win32.json)，固定 Cassandra keyset 分页和 Temporal CAS/恢复的取舍见 [公共查询研究](research/public-query-2026-12-01.md)。

本轮不宣称 MCP/TASK_USER 查询、异步队列或取消 API、memory/session 来源、上下文选择、真实模型请求绑定、诊断 UI、反馈、语义检索、144 次固定评测或完整 M1/T31 已完成。准确提交的三端 CI、长期运行和发布验收仍需后续迭代。

## alpha.44 授权范围捕获 no-follow 边界

版本声明推进至 `0.2.0-alpha.44`。范围捕获在授权主体的稳定投影内遍历：范围外普通文件以及属性失败后无法安全分类的子项不会改变公开状态、枚举/来源覆盖、原因计数或 manifest。必要祖先仅由显式目录事实或 `SecureDirectoryStream.newDirectoryStream(..., NOFOLLOW_LINKS)` 的安全探针确认后产生匿名枚举缺口；不再使用会跟随符号链接的目录探测。精确授权文件属性失败仍发布 `FAILED/READ_ATTRIBUTES_FAILED`，通用 `scope == null` 路径保持原语义。

隔离交付包 `.runtime/alpha43-scoped-capture-revision03-fix` 的最终 `complete-04` 使用冻结 alpha.42 基线运行十套 Maven suite，共 **80/80**，零失败、错误、跳过，Maven exit/close 均为 0。主树使用仓库固定 OpenJDK 21.0.13 对同一十套 suite 再验 **80/80**；独立只读复核为 `PASS_WITH_LIMITS`，随后更新 HANDOFF 为 complete-04 并核对 manifest、patch 和源码摘要一致。边界包括范围外普通文件双重属性失败、`AccessDeniedException`、二次文件消失、必要目录失败、必要链接祖先、符号链接不跟随和精确授权文件失败。

本轮没有完整核心/UI/JAR 及准确提交三端 CI 终态，不能据此标记 M0–M3 或 T31 完成。公共 HTTP/MCP 查询、异步队列、查询账本业务 CAS、不可变结果发布/分页、统一 memory/session、上下文选择与真实模型请求绑定、诊断 UI、反馈、语义检索和完整三端长期验收继续开发。范围谓词现已具备捕获层基础，但尚未完成公共查询闭环。

## alpha.43 终端超限提示与迟到回执

版本声明推进至 `0.2.0-alpha.43`。终端控制提示由轻量 setter 更新；成功的 RESIZE/INPUT/STOP ACK 仅发布回执状态，不再无条件清空独立消息。新增长度超过 16 KiB 的 Unicode 粘贴和迟到 RESIZE ACK 交错回归；测试先观察 ACK 后动作历史刷新，再断言拒绝提示仍显示且没有 INPUT 请求。Web 生产构建通过，`terminals.spec.ts` 40/40 通过，相关终端/粘贴用例 19/19 通过。当前回执为浏览器协议 fixture UI 证据，不替代真实终端核心或三端 CI 验收。

## alpha.42 真实任务用户查询授权

版本声明推进至 `0.2.0-alpha.42`，SQLite schema 保持 16。`WorkbenchCatalog` 在完成 workflow 对合同权限的扩充后生成 `execution.queryPermissions`；执行重新授权时重建该策略，客户端同名字段不被采纳。固定策略使用 read/search 能力与合同范围，要求已确认的当前合同与保存策略一致；旧任务缺少策略或授权变化时拒绝，不默认全项目范围。

`QueryAuthorities.host` 连接真实 store/runtime。任务主体区分执行授权整数版本、合同 id/整数版本、任务记录的 workspace 字符串指纹与物理身份摘要，允许同项目非默认绑定。授权相关事实在原 store 锁内投影冻结，实际目录/准备回执/Git 元数据核验在锁外，完成后锁内重新读取并比较。所选现场须通过 READY selection 与 ownership/注册/锁检查；默认 legacy clone 须有 READY preparation、正确 task/source/baseline 与独立 `.git`。仅接受真实数据根下的原任务隔离 work 目录，不回退源根，不借用 AgentRun/ROOT_STAGE，也不读取全部项目正文来重新计算 fingerprint。

独立审查发现两个真实缺口并在修复前复现：`red-01` 真实 1 failure，项目解析重定向没有抛出预期拒绝（在首个 project 断言即失败，不代表 grant/task 旧实现分别完成动态复现）；`red-02` 的 resolver 与真实 Catalog/MCP 集成各 1 error，合法小数固定参数被全任务整数冻结误拒。修复现在要求实际解析目录仍为原绑定规范路径，并先投影 10 项授权字段再冻结，不放宽授权 JSON 或整数版本规则。新增回归覆盖修复后的 project/grant/task 重定向拒绝，以及合法 Double/BigDecimal 不相关参数、真实 MCP number schema/固定参数和错误授权版本。

2026-12-01 **09:13:45.442（UTC+8）**结束的 `formal-01` 实际 Maven exit/close 均为 0：十五套定向 **293/293，零失败、错误、跳过**，236 项源码/POM 的主树和隔离输入完整相符。任务查询四套为 Policy **5**、Resolver **16**、WorkspaceVerifier **5**、Catalog/Engine 集成 **3**，共 **29**；其余覆盖原条件/协调器/文本捕获、认证过滤器、Catalog、Workflow、完成约定、启动现场、SOURCE 主体 **158** 项、持久调度与账本 schema。全部生产/测试源码编译通过不代表其余套件已运行。修复后的独立静态复审为 `STATIC_PASS_WITH_LIMITS`；原草稿及失败尝试分别保留，见 [alpha.42 QA](qa/alpha42-task-query-authority-win32.json)。

范围谓词尚未接入来源捕获、可见计数或诊断过滤；项目 grant 投影仍不提供文件读取能力，公共 MCP 查询需单独接线。HTTP/MCP 查询、异步队列、持久 CAS/不可变发布/分页/取消恢复、统一 memory/session、上下文选择与模型请求绑定、诊断 UI、反馈和 144 次评测继续开发。本轮没有完整核心/UI/JAR 及准确提交三端 CI 通过结论，M1/T31 保持未闭环。接口边界和固定开源取舍见[任务查询授权契约](task-query-authority-contract.md)与[研究](research/task-query-authority-2026-12-01.md)。

## alpha.41 检索账本 schema 基础

版本声明推进至 `0.2.0-alpha.41`，SQLite schema 升至 16。`RetrievalLedgerSchema` 在原开库事务中创建查询头、来源快照、候选、遗漏和查询事件五张 `STRICT` 专表，不把旧实体或 SOURCE 记录转为历史检索。查询头保存可回解主体；任务主体必须携带 task，项目用户与项目 grant 不携带 task。快照不重复存项目/任务；候选与可选遗漏快照通过 `(query_id,snapshot_id)` 复合外键限定同查询，默认删除限制保留证据。

数据库校验合法对象 JSON、64 位小写十六进制摘要、正整数 ordinal/sequence、非负整数 revision、状态枚举、作用域内请求唯一性，以及 PREPARED/PARTIAL 快照的 manifest 和已建立一致性。文件来源不能使用 `TRANSACTIONAL_DB_CAPTURE`。这些形状检查不证明 canonical 字节、摘要语义、当前权限或合法状态转换；SQL keyset 测试只证明表布局可支持分页，不代表公共分页已经实现。

2026-12-01 **08:25:54.934（UTC+8）**结束的隔离验证 `verification-02` 实际 Maven exit/close 均为 0：`RetrievalLedgerSchemaTest` **12/12**、`SourceCaptureStoreTest` **22/22**、`ExecutionStoreTest` **6/6**、`SessionStoreTest` **13/13**、`PersistentScheduleServiceTest` **19/19**，合计 **72/72**，零失败、错误、跳过。229 项源码与 POM 的主树/冻结副本逐项摘要一致。独立只读复核原 XML、实际 testcase、输入集合与哈希及静态边界，结论为 `PASS_WITH_LIMITS`。故障用例在最后的检索事件索引注入冲突，确认此前新表/索引整体回滚、schema 15 和旧实体/SOURCE 保留、锁释放后可重开。

十份活跃 smoke 脚本的健康 schema 门禁及两份新终端回执字段同步为 16，历史输入与失败回执不改写；十份脚本仅完成语法核验。首次隔离启动 `verification-01` 因命令引号错误 exit/close 1，未运行测试且无 XML，原日志和回执保留。此前曾对主 `core/target` 执行 Maven clean，部分删除后因历史 terminal fixture 的 Git 对象无法删除而失败，因此不能声称该旧 target 完整保全；本轮 72 项证据仅使用全新隔离目录，未继续清理主 target。

当前仍在 M1/T31 的查询基础设施阶段：真实 TASK_USER workspace 授权、fresh resolve/grant 撤销、业务幂等比较、状态 CAS 与事件事务、不可变发布、取消/重启、HTTP/MCP/公共分页、ACTIVE memory/session、上下文选择和真实模型请求绑定、诊断 UI、反馈与 144 次评测均未由本轮交付。未运行完整核心/UI/JAR 回归，准确提交三平台 CI 尚待验收。证据见 [alpha.41 QA](qa/alpha41-retrieval-schema-win32.json)，设计和固定开源来源见[账本契约](retrieval-ledger-contract.md)及[研究](research/retrieval-ledger-2026-12-01.md)。

## alpha.40 查询主体与条件契约

版本声明已推进至 `0.2.0-alpha.40`。新增 `publicsearch.QueryCondition`，只接受固定 `KEYWORD_V1` 字面查询，严格检查未知字段、来源类型、控制字符、UTF-16 长度和 1—500 结果上限；正则、任意路径、快照身份和 digest 不属于公共条件。`QueryCapabilities` 将关键词标为 `AVAILABLE`，符号标为缺少可证明主体的 `ACTOR_UNSUPPORTED`，语义标为 `NOT_CONFIGURED`，不因查询文本或模型输入改变能力事实。

新增 `QuerySubject` 与 `QueryAuthorityResolver`。项目主体从当前 project→repositoryBinding→executionNode 重解算实际目录和版本；任务主体还要求当前 task.project、execution.binding/node 版本、实际目录和有界 scope digest 一致。跨项目绑定、停用对象、伪造 ROOT_STAGE、路径越界、任务授权版本变化和无效范围摘要均拒绝。`LocalAccessFilter` 把桌面令牌投影为 `LOCAL_OWNER`，MCP 项目令牌投影为 `PROJECT_GRANT`；MCP 令牌不能得到 `TASK_USER` 或 ROOT_STAGE 主体。

Windows Java 21 定向回归：`QueryConditionTest` 5/5、`QueryAuthorityResolverTest` 5/5、`LocalAccessFilterTest` 12/12，合计 **22/22**，零失败、错误、跳过。alpha.39 的固定快照查询仍由独立 QA 回执证明 22/22。此切片尚未接入公共查询 HTTP 路由、持久查询账本、候选分页、ACTIVE memory/session、上下文选择、真实模型请求、反馈或 144 次评测，仍不代表 M1/T31 闭环。

## alpha.39 查询基础设施：固定快照关键词协调

版本声明已推进至 `0.2.0-alpha.39`。新增 `publicsearch.QueryCoordinator`，输入仅为已完成的 `TextSnapshotCapture.Snapshot` 和关键词/结果上限，不接收根目录、主体或权限参数，也不自行读取文件系统。它只扫描 `CAPTURED` 条目，按记录的 `JAVA_SIMPLE_CODE_POINT_CASE_INSENSITIVE_V1` 策略执行字面匹配：逐码点执行一对一 uppercase/lowercase 映射以保持范围对应；该策略不是 Unicode full case folding，不把 `ß` 展开为 `SS`。每行最多生成一个候选，按快照路径与行序稳定排列，并绑定 manifest digest、文件摘要和行摘要。候选同时记录一基行号、零起始 UTF-16 字符范围与零起始 UTF-8 字节范围，长行预览有界且不切断 surrogate pair。查询 coverage 分开表示扫描/来源完整性与结果 top-K 截断；捕获已失败时不返回任何候选。

Windows Java 21 定向回归 `QueryCoordinatorTest` **10/10** 与 `TextSnapshotCaptureTest` **12/12**，合计 **22/22**，零失败、错误、跳过，Maven exit/close 0。独立审查修正希腊终 sigma 上下文大小写映射差异，并确认 simple code-point 策略的限制已写入查询记录和测试；最终独立复审结论为 **PASS，无新 finding**。证据见 [alpha.39 查询协调器 QA](qa/alpha39-query-coordinator-win32.json)。此阶段没有用户/任务主体解算、授权查询 API、专用 SQLite 账本、不可变对象发布、ACTIVE memory/session 索引、候选持久分页、上下文选择/真实请求绑定、UI、反馈或 144 次评测；状态仍为“查询基础设施阶段”，不代表 I1/T31/M1 闭环。

## alpha.38 统一检索切片：generic text capture 基础设施

版本声明已推进到 `0.2.0-alpha.38`。本轮先交付 I1 的来源基础：新增 `TextSnapshotCapture`，在调用方完成授权之前不读取任何模型或外部服务；它对真实目录进行稳定相对路径排序，保留 CAPTURED/OMITTED/FAILED 条目、逐项原因、UTF-8 内容摘要、文件身份和确定性 manifest 摘要，并对单文件、总字节、来源数、目录数、深度和时间设置上限。敏感、隐藏、构建、符号链接/重解析点、二进制、非法 UTF-8 和不支持类型均在读取或发布前明确记账；前后身份变化会终止捕获为 `FAILED/SOURCE_CHANGED_DURING_CAPTURE`。该实现是观察到的稳定读取，不冒称操作系统原子快照，也未接入 SQLite、授权主体、查询 API、候选选择、上下文注入或对象持久化。

Windows Java 21 定向回归 `TextSnapshotCaptureTest` **12/12 通过，零失败/错误/跳过，Maven exit/close 0**；首次测试暴露 `credentials.txt` 被误读，已修正为在读取前按 `credentials.<extension>` 排除。独立审查发现普通读取失败、超大文件以及已记录的符号链接/特殊文件遗漏会被错误标记为完整；现在任何 OMITTED/FAILED 都降低来源集完整性，不可读目录也降低枚举完整性，读取期间变化导致 FAILED。回归覆盖读拒绝、目录不可读、静态超限、读取期间增长，以及完整/不完整来源集断言。证据见 [alpha.38 文本快照回执](qa/alpha38-text-snapshot-win32.json)。这项切片不能替代设计要求的授权查询、真实 Engine/HTTP 往返或 144 次 scenario-run。

同轮修正了生产 UI 测试夹具的冷启动竞态：`openWorkspaceTask` 在进入研发任务页前等待“本地核心已连接”，再等待固定启动现场按钮可见；没有改全局超时、业务断言或产品逻辑。相关 1440/430px 测试 2/2 通过，1440px 并发重复 10/10 通过。准确候选 CI 的 macOS 原失败仍保留为历史事实，需以新提交的三端 CI 重新验证。

## alpha.37 SOURCE 捕获跨平台夹具复验

准确候选提交 `371b245c8215a853e757a268f619688a1ff797d4` 的三平台 CI [Run 46393814566 attempt 1](https://github.com/lihe-he/multi-agent/actions/runs/46393814566) 已取得终态但整体失败：Ubuntu 通过；Windows 在核心回归中报告 `LanguageAnalysisSupervisorTest.observedChildOutlivingRootCannotDeliverAnEarlyResponse` 的 JUnit 临时目录清理占用错误，以及 `TeamExecutionTest.actualDelegationSharesRootBudgetAndDependencySnapshotBeforeGuardedAdoption` 的依赖读取任务 `UNKNOWN` / `WORKER_REMOTE_ERROR_UNKNOWN_500`；macOS 核心 1341 项通过，但生产 UI 的 293 项中 `checkpoints.spec.ts:57` 等待“固定启动现场的任务”按钮超时（293 通过、1 失败）。这些日志尚不足以证明任一根因或修复。准确回执的 Windows 失败日志 SHA-256 为 `dd5479d0ed5c47f67369c03767279e8f496d60bae018a329444d59bf89563a57`，macOS 为 `1386c7405b7cc742a9d9eba79113948c349f15f05d5c17664a9cd416120966b7`。

候选提交的隔离全量核心回归没有终态：48 份 Surefire 报告共记录 916 项、零失败/错误、31 跳过，但缺少 `TeamExecutionTest` 报告，日志没有 Maven 成功或失败结论，检查时也没有活跃测试进程。因此它是不完整验证，不能记为通过。上述事实已写入 [alpha.37 QA 回执](qa/alpha37-capture-fixture-repair-win32.json)，不覆盖原有完整回归失败记录。

针对准确提交 `50e137e74c894a5b23a5de344abbc7c75fdde5d7` 的原 push CI [Run 46370538183 attempt 1](https://github.com/lihe-he/multi-agent/actions/runs/46370538183)，macOS 在 SOURCE 捕获/Engine 往返步骤失败，Windows 在核心回归步骤失败，Ubuntu 通过。macOS 报告指向 `SourceObjectStore` 目录身份检查，但没有记录实际 UUID fixture 路径，无法据此确认路径别名是根因。候选仅把捕获夹具新建的 `data` 目录改为其真实路径；对象库生产代码、断言和期限不变。独立静态审查为 `PASS_WITH_LIMITS`。Windows 隔离 Maven 实测 `SourceSnapshotCaptureRoundtrip` **24/24 通过，零失败/错误/跳过，exit/close 0**；候选源码摘要与当前改动相符，输入、主源码/POM、历史 `core/target` 和 `package.json` 均保持。此结果不是 macOS 实测，不证明原 macOS 失败根因或修复有效性，也不是完整回归。回执见 [alpha.37 SOURCE 夹具复验](qa/alpha37-capture-fixture-repair-win32.json)。

原本机隔离完整核心回归仍为 **1341 项、1 failure、4 errors、31 skipped**，实际失败且未生成 JAR。唯一失败为 `TerminalEngineTest` 的原生终态等待超过原有 45 秒期限；4 项 `WorkspaceLongPathTest` 错误报告 Git 因验证临时根过长无法读取 `.git/config`。随后基于未修改的 `50e137e` 源码/POM副本，在短 ASCII 临时根隔离重跑该长路径套件，**4/4 通过**。这支持验证根路径影响该四项错误的判断，不重写原全量失败，也不替代全量复跑。

Windows `LanguageAnalysisSupervisorTest.observedChildOutlivingRootCannotDeliverAnEarlyResponse` 的独立观测尝试在其原始 3 秒 `child-ready` 等待处失败，没有到达 JUnit 临时目录清理阶段；exit/close 1。该次未能复现 CI 清理错误，不能确认占用进程、修复该错误或将根因归于进程工作目录。该诊断回执见 `.runtime/alpha37-windows-supervisor-diagnostic-01/result.json`。当前生产源码的三平台 CI、macOS 根因及完整核心回归仍待验证；以上定向结果不能合并宣称整体通过。

## alpha.37 候选：API 根阶段 SOURCE 捕获与分析

当前主源码与版本声明已更新为 `0.2.0-alpha.37`。在 API 普通根与团队根的原 MODEL dispatch 后准备 SOURCE，使用原 operationId 解算 ROOT_STAGE authority，复核当前根尝试、派发动作、AgentRun、Worker 私有 claim/lease、节点、route、team、权限和实际 workspace。schema 14→15 新增持久 authority/envelope、capture 关联及 analysis view；对象 I/O 在 store 锁外，公布与最终接受前核对原宿主/登记事实。持久摘要不恢复过期授权，旧 schema 14 快照缺少原 authority 绑定时拒绝产品消费。

实际捕获支持 `.ts/.tsx/.d.ts` 与 `package.json` metadata，并登记固定 95 份 LIB。PROJECT 和 LIB 分开命名，metadata 仅用于固定标准解析器，不执行项目配置、脚本或插件。捕获排除敏感路径、node_modules 及构建目录，保留遗漏原因和 `DEPENDENCY_CLOSURE_UNPROVEN`；capture/analyzer/合并 coverage 分别保存，整体状态及 capture/合并 coverage 保持 PARTIAL，analyzerCoverage 没有 status 字段，空结果不代表完整范围无匹配。每次查询读取已登记并复验的对象，不从实时 workspace 补漏；真实 physical verifier 仍要求现场 fingerprint 等于原 run.inputVersion，IMPLEMENT 写入后旧 envelope 失效，不能拿 service 的显式 verifier 夹具推导真实 Engine 写后可读旧 snapshot。

工具 `source_symbols` 仅接受 query 内的 symbols/definition/references；模型不能提供 actor、scope、snapshot、options、runtime 或文件字节。原成功普通 MODEL_RESPONSE 的 requestId/toolCallId 须与同 task、AgentRun、Worker 租约关联。固定 ES2022/CommonJS/Node10/Preserve/strict 选项、原 captureCoverage、可信 library manifest 及排序文件身份组成持久 analysisViewId，launcher 和 worker 分别复算。SOURCE 工具输出超过原 512,000 字符上限时交付完整紧凑 REJECTED 及原监管引用，不截断 JSON。普通根在分析等待前释放原模型容量，下一模型请求重新取得，团队根保留原 session 行为；停止未知仍为 UNKNOWN。

运行时使用显式 `workbench.analysis.typescript.*` 系统属性或对应环境变量，须同时提供可信 Node、worker、compiler、libraryDirectory 及各自摘要；仅明确缺配置返回 `SOURCE_RUNTIME_NOT_CONFIGURED` 并允许原模型流程继续，其他授权、pin、资产和存储错误不伪装成缺配置。worker 固定为协议 2 源码 pin，compiler 及 95 库 pin 保持。Windows 长期目录守卫修正为实际申请 LIST_DIRECTORY 与 READ_ATTRIBUTES，并保留原核验点的 native reparse/type/fileId 检查；原不合格性能候选及 3 项原生守卫失败证据保留，不以其 1.515 秒计时宣传性能成功。路径检查仍含多次系统调用，不能排除全部敌意替换/ABA 或声称 OS 沙箱。接口与配置详见[SOURCE 分析契约](source-analysis-contract.md)，固定 SHA 文件比对与上游取舍见[研究记录](research/source-integration-2026-11-30.md)。

隔离集成 attempt4 于 **2026-11-30 13:32:49（UTC+8）** 实际 Maven exit/close 0，**559 项：556 通过、3 条件跳过、零失败和错误**，输入与受保护主树前后相同；证据为 `.runtime/alpha37-engine-integration/attempt4/result.json`。该次为显式选择的定向套件，不等于完整核心回归。此前 attempt3 的 536 项中 1 error、3 skip 及更早夹具/驱动失败继续保留，不被新结果覆盖。

原默认真实 TypeScript 监管驱动于 **13:33:43（UTC+8）** 完成，**1/1、零失败/错误/跳过**，实际命令 exit 0；证据为 `.runtime/alpha37-engine-integration/.runtime/ci-language-analysis-nH1CkK/result.json`。最终 SOURCE 驱动于 **13:46:25（UTC+8）** 完成，实际命令 exit 0、**27/27、零失败/错误/跳过**：普通根/团队根真实 SOURCE 工具往返与缺显式配置原模型流程 3 项，加实际捕获 24 项。证据为 `.runtime/alpha37-engine-integration/.runtime/ci-language-analysis-source-SZQWiY/result.json`，原始 XML 及 stdout/stderr 另存并带摘要。新增 `npm run test:source` 与 CI 必跑步骤严格核对全部方法：Windows 要求零跳过，Linux/macOS 仅允许原 Windows junction 方法跳过一项；尚未取得本候选准确提交三平台 CI 结果。

冻结 worker 原 v1 的 37 项与新增 v2 的 26 项实际 **63/63**，子进程 exit/close 0、stderr0 字节、101 项输入保持。外层 wrapper 因只认识 TAP `#` 汇总而未解析 Node 24 默认 spec 输出，原 `worker-fixtures-01/result.json` 仍是 FAILED、计数 null。随后仅对同次保存的原 spec 日志、逐项名称和摘要进行独立只读核验，`spec-verification.json` 记录 63 通过；没有改原回执、没有为消除该失败重跑，也没有放宽期限或断言。此为本机 Windows/Node 24 协议夹具证据，不替代 CI Node 22 或其他平台。

生产 Web 于 **13:56:16（UTC+8）** 构建成功，实际 exit/close 0；108 项输入前后相同，20 项新产物冻结，原 20 项 dist 和 46 张历史图另存且未改写。原配置完整 `clean verify` 因准确 CI 暴露的新缺陷被显式停止替代，实际 exit/close 1、仅完成 24 项、未产生 JAR，原日志、输入和 target 保留；不能计为完整回归通过。当前证据见 [alpha.37 QA](qa/alpha37-source-integration-win32.json)。Java 独审确认原 36 个改动文件的 157 条原注释原文和格式保留，72 条新增 JavaDoc 全部多行，主树、冻结副本和验证副本 214 项源码/POM 匹配。

原生产提交 `5dc06c322ec0d873252e0c876fe3503b0836b058` 的 [CI Run 46363546313](https://github.com/lihe-he/multi-agent/actions/runs/46363546313) attempt 1 已终态 failure，Windows 最后 job 于 **14:21:11（UTC+8）** 结束，原 observer 没有更换 run 或 attempt。Windows 为 1339 项/69 errors/28 skips，macOS 为 1339 项/69 errors/40 skips，均无 assertion failure；69 个主错误分别为 58 次 Engine 构造和 11 次 authority 夹具直接构造对象库。底层异常已净化，不能据日志单独认定准确别名路径。Ubuntu 核心 1346 项/22 skips、零失败和错误，默认 supervisor、新 SOURCE 27 方法、worker 63 项及 Web build 通过；随后原协议第 16 项因受限根工具中缺失白名单 `run_command` 而失败。三端后续步骤跳过不能视为通过，三份原始 job 日志带 SHA 保留，artifact 仅取 metadata，未核验 ZIP。

修复限定在宿主入口：Engine 对已创建并持锁的数据根调用 `toRealPath()` 后交给原对象库，authority 直接测试在 `BeforeEach` 规范化临时根；对象库源码和原路径守卫保持。SOURCE wrapper 仅在没有委派 session 时标记普通根内置工具，布尔值由宿主传给 Worker，委派默认 false 并透传；原只读、写入范围、命令白名单和 MCP 检查保留。两项新增回归分别使用实际目录别名、真实 Engine/HTTP/独立 Worker，原生产代码各失败一次，后者明确失败于缺少 `run_command` 声明。候选 9 文件经独审，114 条原 Java 注释原字节保留，4 条新增 JavaDoc 均为多行，原断言及 60 秒期限保持。

首次修复测试编译失败来自 Predicate 内调用 checked-exception 摘要方法，预计算摘要后重新冻结。第二轮实际 exit/close 1，294 项中 2 failures、1 error、1 skip，六套共 **237/237** 通过；三项失败都来自未改动的原生运行器夹具。独立实际探针证明本机 PowerShell 5.1/CP936 会误读无 BOM UTF-8 脚本中的中文临时路径，写入失败后仍可能输出成功协议并退出 0；相同正文仅加 BOM、或使用规范化 ASCII TEMP 均生成预期文件。第三轮只调整父验证环境，原运行器套件于 **14:52:53（UTC+8）** 实际 exit/close 0，**57 项、56 通过、1 既有条件跳过**。第二轮失败保持，分次结果不表述为单次完整回归。新默认全量从主树冻结到独立 target，显式真实 SOURCE 另以严格 27 方法驱动复验，最终 JAR/36 项协议和准确修复提交 CI 各自验收，详见[修复回执](qa/alpha37-ci-repair-win32.json)。

实际配置 SOURCE 的 Engine 往返使用本机确定性 HTTP 模型夹具和原 Worker，验收范围仅为 workspace 不变的首个 INVESTIGATE 阶段，不能称为真实外部供应商或完整任务验收；新的根工具回归在显式缺 SOURCE runtime 时完成实现、验证和独审，不能据此扩大已配置 SOURCE 的验收范围。尚无 Java 分析 worker、跨并发 Prepared 的数据库唯一预留/exactly-once、overlay/代次发布、统一检索 API/MCP/UI 及完整 M1/T31；整体项目继续实施。alpha.36 证据和失败历史完整保留在下文。

## alpha.36 候选：SOURCE 快照元数据存储

schema 13→14 新增专用 capture/snapshot 表、唯一预留 UUID 和复合外键。capture CAS、snapshot 登记和准备事件同事务，失效/损坏/删除为不可恢复终态。manifest/coverage 使用独立 mapper，严格验证封闭结构、canonical 确切字节、摘要、路径、文件引用与覆盖计数。非作者审查发现的 lookup/文件状态矛盾、OMITTED 缺少具体原因两项已修复，并用有效摘要下的反例覆盖；store 事务、真实 trigger 失败注入和迁移回滚复审未发现新阻断。

修复后冻结副本三套定向 **44/44**，177 项源码/POM 在主目录与副本前后相同；此前 41 项结果属于修复前字节，不替代新结果。首次副本启动器有 PowerShell 解析错误，Maven 未启动，原失败保留。既有 TypeScript worker 与 Java runtime 夹具合计 **48/48**，实际 exit/close 0、源输入前后相同。

修复前全量于 2026-11-30 10:20:13（UTC+8）因源码被修复替换而显式停止，exit/close 1、sourceInputsUnchanged=false，不记为已完成回归；原日志、部分报告及整个 target 已归档并核对字节。随后候选的完整 `clean verify` 于 10:22:09（UTC+8）启动，并显式要求真实 TypeScript 方法执行，于 11:28:40（UTC+8）实际 exit/close 1。72 套、1009 项中 980 通过、1 失败、0 错误、28 条件跳过，唯一失败为旧调度迁移断言 expected 13/actual 14；sourceInputsUnchanged=false，不称为最终源码通过。修正后的 JAR 协议与准确提交三平台 CI 另见下文；本机旧全量失败保留，见[alpha.36 QA 回执](qa/alpha36-source-store-win32.json)。

原候选 `c3807dfd7e12259b7e5174b899ce3abdc5f97078` 已推送并绑定 CI Run `46342625939`，原 attempt 1 已终态失败：Ubuntu 1016 项/13 跳过、Windows 1009 项/27 跳过、macOS 1009 项/31 跳过，各有同一旧 schema 断言失败且零错误，后续 JAR/UI 步骤未执行；原日志及 artifact metadata 保留，ZIP 未下载核验。调度测试现删除 schema 13 的 recovery index 和 schema 14 两张 SOURCE 表后设为 12，检查升级到当前版本、原索引恢复、SOURCE 表创建与旧项目保留；新 SOURCE 测试仍明确约束 literal 14，未撤销任何原断言。修正后的四套冻结回归于 10:47:26（UTC+8）实际 exit 0、**63/63**、零失败/错误/跳过，177 项输入前后相同，独立复审接受。原回执的描述命令误写 frozen-core 路径，另存更正文件指出实际为 core/pom.xml，原回执未覆盖。

全仓检查还发现十份 JAR 验收脚本沿用 schema 13 健康检查，以及两处终端回执版本；仅将其预期/报告同步为 14，十份脚本语法检查通过。此后测试与验收脚本变化会使旧全量的完整输入清单产生漂移；保全的原输入与编译产物不改，不用后续结果改写原全量失败。

schema 修正提交 `b2975c9d8cc1c503bf1b98c2772f40ef811d085e` 的原 push CI Run `46348679274` attempt 1 已三平台成功，Windows 最后一个 job 于 2026-11-30 12:48:34（UTC+8）结束。Ubuntu 核心 1016 项/13 跳过、Windows 1009 项/27 跳过、macOS 1009 项/31 跳过，均零失败和错误。三端固定 TypeScript 真实往返步骤、37 项私有 worker 夹具、36 项本机协议、294 项完整 UI 及各自适用的实际桌面和打包步骤通过；平台条件跳过保持。原 observer 未重启或更换 run/attempt，三份原始 job 日志另由 GET 采集并保存 SHA-256，artifact 仅取 metadata、未核验 ZIP。详见 QA 中的 `exactCommitCi`。

本机另以修正源码隔离执行 `mvn -o -B -ntp -DskipTests clean package`，实际 exit/close 0。新 JAR 为 44,648,391 字节、SHA-256 `31a4761c411e3ae7e1dd14bd9df1e1a1630fb5ebecf8c516a7f6582ae1c6e1ee`，251 项生产类与资源逐字节匹配隔离 target/classes，确认 schema 14 且无测试类或 alpha.37 准备候选。只独占新增主 target 原本不存在的 JAR，原 1870 项文件保持。冻结原协议实际 **36/36**、Node exit/close 0；核心 exit 0，Worker 与 154 个被观察原进程身份最终不在运行，不外推完整历史后代树。证据为 `.runtime/alpha36-jar-schema-fix-01/evidence-receipt.json`；该打包跳过测试，不改写旧本机全量失败。

上一准确提交 `d885b90ec20378d7555a4b5d2b34a6994d2e4d2f` 的 CI Run `46260107919` 中 Ubuntu、Windows 成功，macOS 完整 UI 为 293 通过、1 失败；1440px checkpoint 用例等待任务按钮 30 秒超时，430px 通过。本机对应单例与 checkpoint 套件通过不解释原 macOS 根因；原失败及 artifact 下载权限缺口保留。

受控 Windows 生产 Web 对照确认：未隔离的静态配置响应延迟 5,600ms 会触发原五秒期限，`/api/state` 零读取、任务按钮缺席，明确重试才恢复；此证据不证明旧 macOS 当时实际发生配置超时。仅给 `workspaceFixture` 补充同源空 apiBaseUrl 的配置 mock 后，静态配置服务器零读取，先导航再释放 state 的原 helper 仍可打开任务。首次诊断脚本误用按钮完整名称匹配，随后包装器又遇到结果文件重名，原失败及脚本归档保留；修正后新目录三组对照通过，未重跑生产构建而是核对同一构建的源码/资产摘要。

相同 alpha.36 新构建的完整 UI 实际 exit/close 0，**294/294**，零失败、跳过、flaky 或重试；103 项 Web 源输入、20 项构建/实际服务资产保持，46 张历史图保全。测试保留 `timeout=30000/retries=0/workers=2/msedge`，生产五秒配置期限和原配置失败/重试专测保持。本机实际 Playwright 1.64.1、Node 24.18.0，不代替 CI Node 22/锁文件安装结果。证据为 `.runtime/alpha36-ui-final-20261130-retry01/` 与 `.runtime/ui-production-ZRdYpX/`。

本轮只登记并复验私有元数据，不证明实际授权、文件枚举完整、可信 LIB 或对象存在。尚未交付宿主 authority envelope、SOURCE 捕获与对象库、已登记 snapshot 的分析消费、统一查询入口或 M1/T31 完成。下一产品闭环的接入门禁见[存储契约](source-snapshot-store-contract.md#后续接入门禁)，固定开源依据见[SQLite 研究](research/source-snapshot-store-2026-11-30.md)。

## alpha.35 候选：私有语言分析父侧监管

新增由核心持有的单请求 supervisor 与显式配置的固定 TypeScript launcher，复用现有 store、共享 process 容量与 `ManagedProcessLedger`。输入发送前保存原启动意图和 PID/出生身份；排队有独立期限，启动准备、启动返回、管道、分析和退出观察共用父侧运行期限。迟到启动句柄继续保留，停止观察与协议结果分开。最终当前 owner 检查与接受 CAS 共用 store monitor；根来源替换、节点/绑定撤权或任务不再运行时拒绝接受。根暂停/取消、UNKNOWN、写入保护释放、检查点、终端与 shutdown 考虑分析未决事实，包括没有内存 Control 的持久会话。

首轮隔离源码定向测试实际退出 1：128 项中 4 失败、8 错误、1 既有条件跳过；四个 launcher/real 用例未通过，八个 Engine 错误源于测试任务同 goal 去重。首轮没有保留 launcher 原异常 reason；静态复核发现原测试的 Windows 短路径会先于资产校验被规范路径守卫拒绝，不能把推导记成原日志已记录的原因。仅规范化测试临时目录并为独立测试任务使用不同 goal，生产路径守卫、去重和原业务断言保持。第二轮实际退出 1：128 项中 126 通过、1 失败、0 错误、1 既有条件跳过；唯一失败是新真实 TypeScript 测试把引用定义显示签名错写为裸名称。固定 compiler 源码与非作者复核确认预期应为 `function original(): number`，同时增加手写声明/调用 UTF-16 半开范围和角色断言。

首次新 CI 驱动在冻结副本中实际运行修正后的真实方法，Maven exit/close 为 0，1 项、零失败/错误/跳过；外驱动因错误预期 Surefire 的 suite 后缀格式，exit/close 为 1，整次仍记 FAILED。原报告实际套件名为 `类名(后缀)`，文件名为 `TEST-类名-后缀.xml`，两者不能混用。首败、修正、新执行以及主/副本输入和原 `core/target` 字节清单分别保留；后续完整核心和最终 JAR/协议的独立结果见下文。

修正后的第二次驱动绑定 alpha.35 POM，外驱动与内 Maven 均实际 exit/close 0，真实方法 **1/1、零跳过**；272 项主/副本输入及 428 项原 target 保持，完整源码回归仍另验。worker 的独立冻结回归也实际退出 0，**37/37、零跳过**，99 项主/副本输入一致，并经非作者逐项复核 TAP 名称、顺序与字节；这是本机 Windows/Node 24.18.0 结果，不替代修正后的 macOS 或 CI Node 22。第一、第二轮定向失败和第一次驱动失败继续保留。详见[alpha.35 QA 回执](qa/alpha35-language-supervision-win32.json)。

完整核心在冻结副本执行一次 `mvn -o -B -ntp -Dworkbench.analysis.typescript.real.required=true clean verify`，Maven 与 XML 解析器均实际 exit/close 0：**70 套、971 项，943 通过、28 条件跳过、零失败和错误**，真实 TypeScript 方法一次且零跳过。原外层门禁因预期 `969` 而失败，不能将原结果改成通过；`969` 的历史推导尚未找到。随后新建只读门禁，逐项复核同次原始 XML、760 个方法及参数序号、178 项当前/副本输入、原 target、隔离构建与可信资产，经非作者独立接受；没有重跑 Maven 或测试。28 项跳过分别为 21 项 OS disabled、4 项平台 assumption 和 3 项动态环境条件，不能全部称为 OS disabled。

新 JAR 为 **44,631,689 字节**，SHA-256 `95176b5265897f42c3317210de8e8aec3b560908d002e08cbe530540e49d0669`，247 项类与资源匹配隔离构建。原 428 项 target 不变，只独占新增该 JAR。随后一次原本机 HTTP/JAR 协议 **36/36 通过**，JAR 检查与协议包装器均实际 exit/close 0，输入、报告副本和原检查名称/顺序均经独立审查接受。直接核心仅有原启动器的 exit 0 证据，不声称独立 close 或完整历史进程树停止。

全新生产 Web 构建和完整浏览器协议夹具实际 exit/close 0，**294/294 通过，零失败、跳过、flaky 或重试**，已获非作者独立接受。113 项源输入、13 个实际安装包完整清单、14 个精确工具输入及 5 个启动器已记录；20 项新构建、冻结与实际服务资产前后相同，46 张历史截图、全部既有 `web/qa` 文件和原 QA 文档保全。原 `timeout=30000/retries=0/workers=2/msedge` 保持，无 selection、安装、下载或失败重跑。实际使用 Playwright 1.64.1、Vite 8.3.6、TypeScript 5.7.2；不能把本机 Node 24 与实际依赖清单当成 CI Node 22 或锁文件安装证明，准确提交三端 CI 仍待核验。

root/web package 与 lock、core/POM 已同步为 `0.2.0-alpha.35`，实际版本校验通过；版本声明和本机结果不等于准确提交的三端 CI、发布或完整产品验收。本轮的固定 OpenJDK 来源、精确实现边界和配置见[监管研究](research/language-analysis-supervision-2026-11-29.md)与[私有契约](language-analysis-worker-contract.md)。

进程覆盖始终为 `OBSERVED_ONLY`，空列表、根退出或已发送 kill 不证明完整历史后代停止。持久化抛异常时不交付候选响应；**最终 CAS 接受后若存储永久阻塞，Future 仍可能无法按父期限完成**。本轮没有统一 Catalog/API/MCP/UI 检索入口、独立 SOURCE 授权、持久快照/overlay/并发代次发布、Java 分析 worker、严格 CPU/RSS 或 OS 沙箱，不签署完整 M1/T31。Java compiler SPI isolation-03 仍为未执行，不能用本轮 supervisor 夹具替代。

## alpha.34：私有语言分析与 Java compiler runtime 准备

新增固定 TypeScript 5.7.2 引擎及独立标准库身份的单请求私有 worker，支持捕获文本中的符号、定义、引用与 UTF-16 精确范围。导航先按捕获 SOURCE 投影再计结果预算，同一 Program 的 AST 与 checker 身份区分同名词法绑定、merged/overload 声明和 shorthand 属性。最新冻结字节回归 **37/37 通过**，非作者独审结论为 `NO_CONFIRMED_BLOCKER_FOR_REVIEWED_PRIVATE_WORKER_FIXES`；首次名称跨度失败、随后范围/声明及 shorthand 回归失败均保留。调用者自报来源不等于宿主授权，完整特殊声明矩阵、最坏性能和峰值内存尚未验证。

桌面打包改用 Java 21 compiler runtime 准备流程，显式包含 `jdk.compiler`、`jdk.zipfs`，以源 JDK 内容与 image 清单标识缓存；候选或缓存 image 均实际运行 compiler/JAR 精确绑定 probe，验证后才继续打包。11 项模拟生命周期测试通过；真实 Windows 初建、无 jlink 缓存重探测、普通文件引起的内容漂移重建三操作及 8 个子命令均成功，完整旧 image 字节保全。非作者终态审查核对原命令、来源及新旧 image 链，未发现已证实阻断。两次 rename 存在固定路径空窗，恢复失败可能需要人工依据回执处理，不声明整体原子切换、敌意工作区隔离或完整供应链证明。

root/web package 与 lock、core/POM 已同步为 `0.2.0-alpha.34`，版本校验通过；新增本地 `test:symbols`、`test:java-runtime` 入口与三平台 CI 对应步骤。新版本离线 fresh Maven **仅执行 `-DskipTests package`** 并成功，整个旧 target 已先改名保全，当前 JAR 为 **44,577,295 字节**、SHA-256 `2b26adc9807ef1f60812356a050eb657c81e6f6f5c64f3aebad6e3d0d44b3937`，包内 worker 与当前源码逐字节一致，构建 properties 与 manifest 版本均正确。该打包不等于核心测试通过。

新版本生产 Web 构建及完整 UI 已实际退出 0，**294/294 通过**，0 失败、跳过或重试；113 项源输入、13 包清单及 20 项构建/冻结/实际服务资产前后相同，46 张历史图原字节保全。保留原 `timeout=30000/retries=0/workers=2/msedge`，没有 selection；原 alpha.33 的 Web 验证仍单独保留。相同 alpha.34 JAR 的原本机协议夹具于 **2026-11-29 15:52:43（UTC+8）实际退出 0、36/36 通过**，六项脚本/JAR 输入前后不变，核心退出已观察；这不是外部供应商或完整历史后代树终止证明。准确提交 `05c7238f6c2d2fdef199b56f87fd8884071cc4ee` 的原 attempt 1、CI Run `46240877982` 已终态 **failure**：Ubuntu、Windows 成功，macOS 在第 11 步 worker 夹具第 18 项中预期 `ENGINE_VERSION_MISMATCH`、实际 `ENGINE_LINK_NOT_ALLOWED`。原失败日志和完整终态记录保留；5 份 artifact 只取得 metadata，ZIP 字节未核验。alpha.35 的临时路径夹具修正不改写该失败，仍需新准确提交验证。详见[alpha.34 回执](qa/alpha34-language-foundation-win32.json)。

此轮是内部基础，不包含统一 Catalog/API/MCP/UI 检索入口、Java 分析 worker、权限快照/overlay、代次 publication、硬超时 supervisor、取消与完整进程回收，也不签署 M1 或 M0–M3 完成。Java 公共 compiler SPI 的 isolation-03 已获非作者独立静态结论 `STATIC_REVIEW_NO_CONFIRMED_EXECUTION_BLOCKER`；随后父启动器因观察到其他项目 Java/Maven 负载，在独占窗口预检处退出 1，未创建执行授权或 `run-01`，实验调用为 0 次。原预检证据保留，待新执行窗口另验，不从静态封存外推运行或操作系统隔离通过。接口及固定开源依据见[私有契约](language-analysis-worker-contract.md)与[研究记录](research/language-analysis-foundation-2026-11-29.md)。

## alpha.33 候选：API 运行内上下文压缩

准确提交 `61bccce0407b16b1a21a32a4a1f1d6d0f612bb13` 的 CI Run `46234522670` 中，macOS job `141257499316` 在完整 UI 中为 293 通过、1 失败；原超时文字已显示，失败源于会话断言同时匹配会话与嵌套 Agent 记录的两个 alert。仅将该断言定位到具名会话 tabpanel 的直属 alert，原期限、重试、并发数和恢复断言保持。当前 Windows 工作区的新生产构建及完整 UI **294/294 通过**，0 失败、跳过或重试，46 张历史截图原字节保全。本地实际 Playwright 为 1.64.1，仓库声明为 1.56.1；该工作区结果不替代修复提交在锁定依赖及三平台 CI 中的验证，原 macOS 失败继续保留。详见[定位修复回执](qa/alpha33-session-timeout-locator-win32.json)。

API AgentRun 每累计 99 个通过协议校验的成功 assistant 响应轮，在完整工具调用组及回执结束、纳入团队收件箱后、下一普通请求前建立上下文检查点。序列化消息达到 1,000,000 个 UTF-8 字节时提前触发，1,500,000 字节为硬上限；最终回答不增加摘要请求。投影保留原系统规则、完整初始目标、固定 JSON 摘要及最多 8 个近期完整轮；尚未得到响应的团队消息原样保留，不计完整轮，也不被裁掉。检查点使用宿主对象身份识别，模型回显相同文字不会被误删。

每项摘要事实引用当前运行中此前成功普通 `MODEL_RESPONSE` 的持久身份，来源集合在后续压缩时累计。摘要请求承诺原根预算、运行调用数及可观测用量，不增加响应轮数；不自动重试或借用额外预留。摘要状态与传输状态分开持久化，只有成功校验、投影及保存 `APPLIED` 后才能派发下一普通请求。实际 Worker 桥复核原任务、运行、领取、调用顺序和当前成功请求；摘要来源不能用于普通工具或文件检查点。取消、预算拒绝、超限、摘要无效、应用回调失败和传输 UNKNOWN 均停止后续派发，运行结束及重启不覆盖既有请求事实。

新增任务的默认根预算为 128、验证与独立审查预留为 6；Agent 定义、委派和 Workflow 节点单次调用范围为 1–1000、默认仍为 8，Team 默认 `maxTotal=24` 不变。旧任务预算快照不改写。数据库沿用 schema 13，无新增迁移。请求 UI 分别展示传输与压缩应用状态、轮次、来源和脱敏摘要。

已知路由凭据在摘要 JSON 字符串解码后脱敏；API 请求预览对嵌套 JSON 的文本值与字段名脱敏，解析、深度或重名异常时省略内容，截断发生在脱敏之后。原始压缩输出预览不保存，只有校验后的安全摘要单独落库。此规则不等于识别全部敏感信息，也不删除项目原文件或供应商记录。

本机首轮核心全量于 2026-11-28 16:21:44（UTC+8）结束，841 项中 1 失败、0 错误、28 条件跳过。唯一失败是实际团队采纳后父运行进入 UNKNOWN；保全请求均为 HTTP 200，不能将其归因为模型接口 500。已定位并最小修复 WorkerLedger 的嵌套 teamOperation 来源回写：采纳使用自己的租约，不替换仍在运行的父 MODEL 来源，严格回调门禁保持。隔离副本租约回归修复前失败、修复后 10/10 通过；加强的真实 Worker 单例 1/1 通过。三个文件已移植主仓库，修复后六套定向回归 **61/61** 通过，0 失败、错误或跳过，包含实际 Worker 18 项和原团队失败用例；165 项源码清单和哈希保持一致。

租约修复后的完整 clean verify 于 **2026-11-28 18:16:20（UTC+8）退出 1**：66 套、842 项中 808 通过、6 失败、0 错误、28 条件跳过。六项均在 TeamExecutionTest 等待期限耗尽处失败：五项为 60 秒任务等待，一项为 40 秒 REJECTED 操作等待；后续业务断言未运行，根因尚未确定。原 actualDelegation 来源回归本轮通过；Terminal 10 项、WorkflowExecution 8 项及阶段 MCP 4 项也通过，不能把它们标为挂起。两次全量失败的日志、全部报告及各自 165 项源码均已独立归档。六份失败夹具收据列出的 1104 个文件已逐项核验，原 13 个锁文件缺口仍在；SQLite 只在另建分析副本中读取，分析前后保全源 1111 项文件的清单与哈希一致。这不是原子 SQLite 快照，也不把原失败改记通过。最终 JAR 协议验收和准确提交三平台 CI 尚未完成。

发布前追加的独立 JVM 探针确认，摘要在 APPLIED 回调中二次脱敏可能改变内容，却沿用原 digest 与内存投影；4000 字符的合法字段还可在二次替换后超限。修复缓存同一准备回执的首次核心规范摘要，复核凭据集合代次、完整结构、来源与 Jackson Map 字节 digest，APPLIED 直接保存已校验值；原始、解码及脱敏后的孤立 UTF-16 代理项均拒绝。首次隔离定向 JUnit 已于 **2026-11-28 18:20:43（UTC+8）退出 0，65/65 通过**，新增 26 项核心与 4 项实际 Worker 场景，166 项源码前后相同；其中 Store 重开验证不代表 Worker 重启恢复。已从该次归档源码精确移植五个文件到主仓库，并核对全部 166 项结果一致。主仓库全新 target 的七套定向回归于 **18:32:58（UTC+8）实际退出 0，91/91 通过**，0 失败、错误或跳过，全部 166 项源码前后相同。旧全量失败仍保留，Team 超时尚待诊断，仍需新源码完整验证通过、最终 JAR 协议验收及准确提交三平台 CI，发布继续阻断。

针对原 40 秒 REJECTED 等待失败用例，第一次核心 JFR 观察器因非 ASCII 绝对路径乱码在 JVM 初始化阶段失败，未运行任何测试；该次证据独立保留。仅在新隔离目录把观察器路径改为 ASCII 相对路径后，原 165 项失败全量源码中的目标用例于 **2026-11-28 20:20:40（UTC+8）实际退出 0，1/1 通过**，录制文件已保全并可离线解析，未观察到 DataLoss；其中条件轮询仍覆盖约 37.58 秒。核心录制不含独立 Worker 内部 capture/Git 完整栈，也不完整覆盖原生 SQLite I/O，该单项带观察器结果不解释或推翻六处全量超时。

摘要修复后的主仓库首次完整 `clean verify` 于 **2026-11-28 20:24:39（UTC+8）启动、21:38:06（UTC+8）实际退出 1**，已观察到进程 exit 与 close：67 套、872 项中 843 通过、1 失败、0 错误、28 条件跳过。166 项源码及入口前后一致，覆盖和调度校验成立，报告采集错误为空。唯一失败为 `TeamExecutionTest.conflictingParentEditCannotBeOverwrittenByChildAdoption:491` 的原 40 秒 REJECTED 等待耗尽，断言信息为 `[]`，后续业务断言未运行，根因仍未确定。启动前旧定向 target 的 436 项文件整体移存并核对哈希不变；启动前观测未发现 Maven、Surefire 或 Worker 残留负载，未更改原等待期限、断言或调度容量。

独立终态静态审计复核 166 项源码、481 项产物及实际 XML 测试计数，状态为 `AUDIT_NOT_PASSED`，仅记录完整测试结果未达到通过目标、完整进程或采集未通过两项问题；最终 JAR 未在该审计中验收。失败 `core/target` 已整体移存，1,977 项文件、61,462,263 字节的前后清单哈希一致，源码保持不变。该整体移存不修复原逐文件夹具复制缺口，也不证明历史完整后代树已停止。原夹具收据记录 141 项文件、3 处复制缺口：`.core.lock` 和一个 `writer.lock` 被锁定，`workbench.sqlite-wal` 在原复制期间变化。仅在新分析副本中连接 SQLite，使用只读、`query_only` 标量投影，schema 13，副本 `quick_check=OK`，分析前后保全源保持不变；原数据库未连接。原逐文件复制不是原子 SQLite/WAL 快照，收据时间不是断言截止快照，副本可读不解释根因，也不将原失败改记通过。166 项冻结来源的 case01 core/Worker 配对诊断尝试（session 96842）于 **2026-11-28 22:01:01（UTC+8）启动、22:02:46（UTC+8）实际退出 1**，已观察到 exit 与 close：仅目标方法 1 项、1 失败、0 错误、0 跳过，隔离副本与主仓库的 166 项源码及 POM 均不变。根对实际进程映射的复核确认，Windows Surefire 使用默认临时 booter 目录，而 helper 只匹配 case target 路径，未能识别 core；core 与 Worker 的 `JFR.start` 均为 0 次，未发生 attach，也没有新 JFR 或双 VM 覆盖结果。这是观察器发现条件不符，不解释测试失败根因。XML `user.dir` 后验匹配预期 core 目录，不是 attach 前实测；独立终态 OS 复核仅为当前可见进程与已知 PID/出生身份的有限比较，不证明完整历史后代树停止。失败隔离 target 已实际整体移存，560 项文件、8,993,540 字节的前后清单哈希均为 `d99fe7cce8e7cc2ff1b6585de3da2e55ef9ddcc5bc05584d140fbee091895898`，未删除或重试。case01 的失败与零 attach 历史继续保留。

此后对新 case02 单独完成发现、保全和离线入口审查，并实际执行一次配对诊断。session 78015 于 **2026-11-28 22:33:39（UTC+8）启动、22:35:22（UTC+8）实际退出 1**，exit 与 close 均已观察到：同一目标方法 1 项、1 失败、0 错误、0 跳过；冻结的 166 项源码/POM 前后不变，原 40 秒等待、断言、选择和调度未改。core 与 Worker 各一次 `JFR.start` 命令均退出 0；runner 当时未解析载荷，也未据此宣称测试或覆盖通过。随后整份 target 的 566 项文件、9,021,438 字节实际改名移存，前后清单 SHA-256 为 `f76c52e76748bfc9737b18b0e2ed8a84dbeeec16af4267dc3a7b187635166769`；保全收据 SHA-256 为 `686bbc5cde83a0ca2beeeb91f25a17704f73d7f4e2709c5b735ee04bf012529e`。两份原录制及关联证据共 24 项另行封存，来源/副本字节数和 SHA-256 稳定，缺口为空，封存收据 SHA-256 为 `38622c85e0cb40419469e9c1560bfaf3d83788d33be8d170aaffdab2f132d34c`；有限 PID/出生身份消失观测不证明完整历史后代树终止，文件保全也不是原子数据库快照。

已封存副本仅在审查后的离线入口执行一次 `javac → core jfr summary → Worker jfr summary → reader`，四项工具均记录真实 exit 0 与 close，8 份保存流的字节数及哈希均经独立复核。安全读取器输出 7,252 个事件（core 4,631、Worker 2,621）、488 条全部被引用且摘要可复算的栈字典、0 个 DataLoss，21 类安全事件的 42 项零值计数比较与保存的官方 summary 及实际 JSONL 一致；`countsCompleteOnStableInputs=true`、`projectionPartial=false`、`gaps=[]`，未耗尽事件、栈或 DataLoss 预算。独立审计 132 项检查全部通过，状态只允许有界安全投影分析，报告为 `.runtime/alpha33-context-20261128/paired-jfr-case02-independent-output-audit-01.md`，JSON SHA-256 为 `cd87c91591b22e2c8b037259d3e68cf267cbdcdd262d4f36c241605e971e42c9`。

原录制中 core 707、Worker 1 个事件的栈已被截断，共 53 条不同截栈；另有 756 个事件未录栈。它们与读取器投影截断为 0 是不同事实。510 个聚合键中摘要只列前 50 个，实际 7,252 行事件均保留；DataLoss 为 0 不排除采样、阈值、原生 I/O 或未启用事件盲区。安全事件包络交集为 **2026-11-28T14:34:42.630377300Z 至 14:35:19.530718800Z，共 36.900341500 秒**，不是连续录制、阶段或 40 秒期限覆盖证明；跨线程、跨 VM 的时长可重叠，不能换算为墙钟或 CPU 占比。原全量 872 项及 case01/case02 的失败不变，尚无共同根因或修复有效性结论。

Windows fresh-descendant 快照候选涉及 `WindowsProcessSnapshot.java` 的 `captureDetails/parseDetails`、新增纯选择器 `WindowsDescendantSnapshot.java` 及 `ManagedProcessLedger.originalDescendants` 接入：一次原生元数据查询，核对父进程查询前后身份和子进程身份，失败时保留旧回退。focused01 因 cmd 启动器引号错误、缺少 `windowsVerbatimArguments` 实际退出 1，0 项测试；focused02 编译后实际退出 1，41 项中 0 失败、3 错误、1 条件跳过，错误为继承 PATH 构建问题导致两个 Node 测试和一个 Team Git setup 无法启动程序。这两次失败均独立保留，不能记为产品通过；修正仅针对 runner 启动与环境。

focused03 于 **2026-11-29 09:32:10（UTC+8）启动、09:33:05（UTC+8）实际退出 0**，signal/spawnError 均为 null，exit 与 child-close 均已观察到：四套 41 项中 40 通过、0 失败、0 错误、1 既有条件跳过。ManagedProcessLedger 为 22 项/1 跳过，Windows parser 10/10、selector 8/8、原 Team 冲突方法 1/1；Team 套件耗时 20.962 秒，不是精确 REJECTED 延迟或与带 JFR case02 可直接对比的性能基准。唯一跳过为 `actualRestrictedWindowsPidReuseLeavesTheReplacementRunning` 的既有环境条件 `No restricted live PID`。168 项源码/POM 在主仓库和隔离目录前后清单相同，原 Team 源码、40 秒等待、业务断言与 scheduler 2/2 保持；summary SHA-256 为 `64bb7152a2e2045b419f519a6797044eaa764d093b3c1e38c13cf172ccfa9c49`。独立只读终态审查核对真实退出/关闭、四套 XML、双流及完整 168 项来源一致，结果 PASS，消息摘录保存在 `.runtime/alpha33-context-20261128/context-current-20261129-0940.md`。

主仓库完整 `npm run verify:core` 于 **2026-11-29 09:45:10（UTC+8）启动、10:36:10（UTC+8）实际退出 1**（原 session 45688 已结束，不再轮询）：68 套、889 项中 860 通过、0 失败、1 错误、28 条件跳过。真实 exit/close 均已观察到，168 项来源和构建入口前后一致，覆盖、全部 XML scheduler 2/2 与报告采集核验成立；summary SHA-256 为 `5efe9a3621bdbf44628f88dfdf85d6fee9910b665613dc5fd9b04fb425435c3f`。原 Team 全套 14/14 通过；唯一错误是 `WorkspaceWriteGuardTest.physicalAliasCompetesWithTheSameOriginalJvmLockAndCrashDoesNotAuthorizeTakeover:117` 在 release 时仍无法取得原生锁。独立终态审查确认完整证据与该错误，不把它升级为具体因果证明。

失败 target 的 1,837 个文件、56,817,219 字节已复制封存，复制前后与副本清单 SHA-256 均为 `b14356fba35a2b8c7e9eb9d781c72d6fb88dd6813546fc12afe128ad3e438490`；原目录随后同卷移存，未删除或改写只读属性。系统 Temp 下该失败测试的 fixture 不自动包含在 target 归档内，不能声称完整现场或历史后代均已封存/停止。生产 `WorkspaceWriteGuard` 未改，只修测试在子进程已停止后、原拒绝接管断言之前确认同一文件原生锁可得；沿用 10 秒/20 毫秒边界，锁及 channel 在继续断言前关闭，仅 null 锁继续等待，其他异常仍失败。原断言、5 秒停止确认及 scheduler 保留；唯一测试源码变化后的隔离完整守卫套件 **8/8、0 跳过，真实退出 0/close**，168 项主/隔离来源清单前后一致，summary SHA-256 为 `2fc2c6f6b22c5fe651d0cb55b43d1a991cbbc70067d9c6a8617ccc6cf5c00cba`。

上述同步符合原生锁 API 合同，不单独证明原失败原因。新的完整 full02 于 **2026-11-29 12:48:51.438 启动、13:43:08.209（UTC+8）实际退出 0**（原 session 91292 已结束）：68 套、889 项中 **861 通过、0 失败、0 错误、28 条件跳过**，168 项源码及构建入口前后一致，覆盖、全部 XML scheduler 2/2 与采集核验成立；summary SHA-256 为 `bb59ae61ea36e15aa82be67235deea55177a01ed5cca688999d1799eb87168de`。实际构建 JAR 为 44,566,406 字节，SHA-256 `ba0365e5b1c3177a5af1bcdf0b36d3665a665f92e0dcf0241e7c5dac8d30ac9c`，与 full 直接归档及当前文件一致。独立终审 **10/10** 通过；首轮审计器误要求可选 Failsafe 目录存在的 FAIL 另行保留，后续确认两端均缺省且清单为零项，137 份实际报告仍全部逐文件核验，没有放宽门槛。

generic03 只显式绑定上述成功 summary，原 36 项、入口、单次调用及预算合同保持不变；绑定代码 SHA-256 为 `bbd08bc1f38e0f856e0d7bcb5f63a68bbb229b69bf7db03a7e97b66a383043c7`，最小差分独审 **11/11** 通过。相同最终 JAR 的原通用协议于 **2026-11-29 14:00:17.587 启动、14:04:09.692（UTC+8）实际退出 0、36/36 通过**；summary SHA-256 为 `2d95a39bfcd5c6d1e1db1d9a248d6d42ddae64411e2774707337e672863db39a`。独立终审 **12/12** 核验 1,013 项 generic 归档、813 份原 CI 与副本、168 项来源、7 个入口、四份 ZIP 和 full/当前/generic 归档 JAR 字节链。99 轮压缩 JAR 的修正尝试及独立终审均已通过，准确新提交三平台 CI 尚待完成；旧 V02 仍绑定失败 full01，不得运行。原全量 872 项失败、full01、case01/case02 及各自来源继续保留。本机通用协议通过不代表完整历史后代树停止、外部供应商或跨平台认证。

99 轮 blackbox03 于 **2026-11-29 14:17:10.418（UTC+8）整体退出 1**：原 12 项场景检查全部通过，但独立补采的 `/workflow-runs?limit=100` 超过既有 API 的 1–30 上限，返回 HTTP 400。独立审计确认为 `FAILED_CONFIRMED`；不修改产品上限、不吞采集错误、不补写缺失文件，原尝试及全部 240 项产物保持。新 blackbox04 仅更换固定证据目录、自身归档文件名和查询页大小为 30；三处差分独审通过，原 120 秒任务门槛、110 次节点预算、128/6 根预算及全部 12 项不变。新尝试于 **2026-11-29 14:24:15.957 启动、14:25:57.365（UTC+8）实际退出 0、12/12 通过**，核心 exit/close 均为 0，无强杀，采集错误为空；summary SHA-256 为 `4020f76e0da6dcea2bb2320691d84296f9565becf923d243dd90206d545dc5c0`。观察到同一运行 99 个成功普通来源、一次摘要先于普通第 100 轮应用、运行调用数 101 与根总数 103；Workflow 实际保留一页一条记录，`hasMore=false`。首次独立终审 **13/13** 核对全部 241 项产物、310 项运行时文件、443 条 API 快照、完整 HTTP 工具配对、来源、摘要、用量、Worker 和 Workflow 身份，并复核原 blackbox03 失败与独审链未变；审计回执 SHA-256 为 `ac4e2727bebb5bc8c394a8d2be0136c861c948a85d95b2e83fc705a8103d420a`。未知随机令牌未留存，离线不能重新证明其精确值零泄漏；原值先扫描后脱敏的阻断控制流与已知生成凭据格式扫描另经核对。这不证明 99 条持久化 `list_files` journal、全部压缩故障分支或完整历史后代树停止。

固定提交的 OpenCode、LangGraph 和 Aider 参考及本地取舍见[压缩研究](./research/context-compaction-2026-11-28.md)；验收记录见[alpha.33 QA 回执](./qa/alpha33-context-compaction-win32.json)。本轮只实现 API 运行内可观测的响应轮压缩，不代表用户与工作台完整对话 transcript、CLI 内部轮数或完整 F01–F21 / M0–M3 退出验收。

## alpha.32 候选：每日计划运维闭环

新增每日计划管理 UI：按固定 IANA 时区创建/编辑计划，持久启停未来触发，列出最近 100 次 occurrence 和关联任务；编辑时保留界面未提供的 workflow、MCP 等高级模板字段。暂停只停止未来日期的 occurrence，不取消已持久化触发。

`NEEDS_ATTENTION` 恢复 API 使用 occurrence `version`、标准 UUID 幂等键和可选原因，恢复请求与状态转换在同一 SQLite 事务落库。`RETRY_SNAPSHOT` 只在没有关联任务时重试已保存模板；`RETRY_CURRENT_VERSION` 用新版本模板替换旧快照，并在审计项保留原模板、原计划版本和新来源版本；二者均显式排入一次任务。`RECONCILE_EXISTING_TASK` 只把已存在的非草稿任务关联到 occurrence，不触碰任务状态或执行队列。已有关联任务的触发拒绝再次物化；草稿任务须先在任务详情由用户处理。恢复审计独立持久化并可从触发历史读取，SQLite schema 升至 13。

独立研究参考 Temporal 对暂停、手动触发和回填的区分；Prefect 对部署时保留暂停状态的规则；Airflow 对失败任务重跑的历史界面；以及本仓库已锁定的 db-scheduler 任务失败处置取舍。来源、版本与不直接复用的范围见[计划运维研究](./research/schedule-operations-2026-11-27.md)。

最终源码 Maven `verify` **813 项（0 失败、0 错误、28 项平台条件跳过）**通过；每日规则 **2/2**、持久调度 **19/19**、控制器 **3/3**。最终 alpha.32 JAR SHA-256 `8A0905C0197AB05EC6D18DEC1724FAE21B3EA92BE5ED3425DDA43956534CA5EF` 的本机协议验收 **36/36**；生产 Web 构建通过，完整 Playwright UI **294/294**。Vite 提示主 JavaScript chunk 为 510.94 kB，略超 500 kB 建议阈值。版本核验、diff whitespace 检查和独立差异审查通过；最终审查修复了幂等重放必须匹配审计中原 `expectedVersion` 的缺口。旧 alpha.32 恢复审计若尚无 `previousOccurrenceVersion`，同一 requestId 升级后会返回 409，不会重复执行副作用。详细范围、环境尝试和准确命令见[alpha.32 QA 回执](./qa/alpha32-schedule-operations-win32.json)。

准确提交 `eac28b77ff81745294ba0c5686b031d58da12f3c` 的 CI Run `46111132645` 已在 Ubuntu、Windows、macOS 三平台终态成功；平台专属步骤按条件跳过，未出现失败步骤。原结果与 2026-11-28 重新读取的 GitHub API 回执一致，详见本轮 QA；该结果只证明 alpha.32，不能替代 alpha.33 的准确提交 CI。本轮不包含跨核心/远程调度、多 owner 协调、完整备份恢复、长负载和计划书中的完整 F01–F21 / M0–M3 退出条件；alpha.32 的通过结果不替代这些验收。

## alpha.31 候选：持久每日调度

工作区新增本机每日计划 API、按配置版本区间回填 occurrence、SQLite 同日幂等约束和停用/重启后的 `PENDING` 恢复。使用固定 IANA 时区与本地 `HH:mm`，DST 春季缺口留审计记录、秋季重叠选择首次 offset；迟到超过 5 分钟标记 `MISSED` 且不补跑。每个触发创建独立 task/session；无法恢复的记录标记 `NEEDS_ATTENTION`。每轮日期扫描上限 100 并持久推进 revision 游标。计划使用项目默认执行节点和仓库绑定；流程与工作区引用的运行时可用性在触发时复核，失效时记录 `NEEDS_ATTENTION`。接口与限制见[调度契约](./schedule-contract.md)，开源取舍见[调度研究](./research/daily-schedules-2026-11-27.md)。

本机定向调度测试 **14/14**、HTTP 控制器回归 **3/3** 通过；新增模板嵌套字段类型门禁，避免错误配置保存后在触发时静默丢弃。最终源码完整 `npm run verify:core` **806 项（0 失败、0 错误、28 条件跳过）** 通过，用时 50.5 分钟。此前一次 805 项全量运行中，`TeamExecutionTest.twoParentsWaitingForChildrenMakeProgressAtCapacityTwo` 超过 60 秒等待期限；单项复跑 1/1 通过但耗时 60.10 秒。保留该次失败记录；后续 806 项清洁全量运行通过。调度 adversarial review 未发现已证实的阻断缺陷；审查发现 `NEEDS_ATTENTION` 目前没有修复/重试 API，已列为明确限制。最终 JAR `sha256=F0291B4D19146A49DC5DD1B10AC8ECE2F6F473E64B1AC34580CFB36B88DE2D1D` 的本机协议集成验收 **36/36** 通过；生产 Web 构建与完整 UI **286/286** 通过。推送后的准确三端 CI 仍待完成。详见[alpha.31 调度 QA 回执](./qa/alpha31-schedule.json)。UI、跨核心/远程调度、完整备份恢复、长期负载及 F01–F21 / M0–M3 完整退出条件均不由此实现替代。

## 0.2.0-alpha.30 持久模型请求用量趋势

新增项目级 `/api/projects/{id}/usage-trends`，只统计已持久化的 ModelRequest；支持 UTC 7/30/90 日桶和项目、会话、任务范围。API 请求、CLI 外层会话和未知单位分开；字段级已知子和、覆盖计数、明确零、未知、空桶与数值溢出保持不同语义。缓存与推理为输入/输出子集，不重复相加；价格和 CLI 内部请求维持未知。数据库在项目与原创建时间上建立局部索引，一次分组 SQL 生成桶与一致摘要。协议、限制及固定开源来源见[用量趋势契约](./usage-trends-contract.md)与[研究](./research/usage-trends-2026-11-26.md)。

本机控制器/存储定向 **26/26**，真实 alpha.30 Jar 协议生命周期 **36/36** 通过，包含趋势数据与原请求的逐项核对、空会话/非法范围/认证/不泄露、无额外模型请求及预算不变。生产 Web 候选独立构建及 **11/11** 用量趋势浏览器用例通过。当前源码在 Linux `clean verify` 已完成 **795 项通过、0 失败、0 错误、12 条件跳过**；此前两个既有 PTY 发布夹具在初始交互式 shell 提示符前输入，已只修正测试夹具的行边界，定向回归 **2/2**，200 行完整断言保持。Windows 本机复核受环境限制：旧 `core/target` 中的只读 Git 对象阻止 Maven 清理，系统 `javac` 为 17 而项目要求 21；不把这次本机失败计入源码失败。动态根委派在 alpha.30 准确 Windows CI 另有 `WORKER_REMOTE_ERROR_UNKNOWN_500`，其失联快照复制有锁文件缺失及 WAL 变化窗口；完整 ZIP 和所有可得文件已保存，根因仍未确认，不能依据该数据库副本作原子状态归因。

后续 Web 回归修复 React StrictMode 开发挂载造成的重复初始读取：页面轮询在微任务中启动，运行时配置读取由在途 Promise 共享，流程 readiness 只读请求按连接、组件实例、路径和请求体去重；同一组件 StrictMode effect 重放共享在途请求，用户取消并重开后则发起新请求，组件清理后的迟到结果不能覆盖新视图。用量趋势失败/重试夹具现在显式控制暂时失败状态，不依赖重复挂载次数。最终工作区生产 Web 构建通过，完整单 worker Playwright UI **286/286** 通过，包含取消后重开期间旧 readiness 响应迟到的回归，并保留此前连接切换回归。此前连接隔离与用量趋势定向回归 **32/32**（Workflow 21、用量趋势 11）通过；该结果在本次取消重开回归加入前完成。前一准确推送 `ffa2d492` 的 CI Run `45781853930` 仍失败：Ubuntu 在“Mandatory Linux native sandbox boundaries”，macOS 与 Windows 在“UI interaction tests”；当前会话无法读取受限日志或证据 artifact，Linux 具体失败项与跨平台 UI 的准确失败报告未确认。该运行对应去重修复提交前的源码，待本轮推送后的准确提交 CI 验收。

本增量覆盖 F21 的用量趋势子集，不等于完成 F21 的持久调度、时区、漏跑处理、并发去重与独立会话，更不代表完整计划或 M0–M3 验收。准确本机和三端 CI 失败范围保存在 [alpha.30 用量趋势回执](./qa/alpha30-usage-trends.json)。

## 0.2.0-alpha.29 Linux 原生 CLI 文件与网络沙箱

严格原生路由在 Linux 直接调用和独立 Worker 中采用相同的 `linux-bwrap-workspace-v1` 平台策略。实际帮助探测保持只读，模型进程按请求取得整个工作区只读或写入权限；两次启动分别使用新的 HOME/tmp、命名空间和显式环境。系统运行目录、最小设备、证书与必要 DNS 文件按允许清单挂载，根挂载只读。私有临时目录中的影子文件不触及宿主；测试分别核对沙箱读写结果与宿主原字节。

网络拒绝模式使用独立 network namespace 并封闭普通 socket；允许模式只开放 IPv4/IPv6，包含宿主 loopback，不提供域名或管理端口白名单。两种模式都只开放私有 Unix 流式 socketpair，拒绝数据报/顺序包 socketpair、宿主抽象 Unix socket、VSOCK/TIPC、io_uring 和 namespace 切换。审查中实际复现了数据报 pair 向宿主抽象监听器发送数据的旁路，过滤器因此同时检查 family 与 socket 类型。预置共享硬链接、特殊文件、核心/系统目录重叠、外部 `.git`/`commondir`/递归 alternates 依赖在提示交付与预算承诺前拒绝，实际预检不成立时保持 `UNAVAILABLE`。

本轮适用于可信单用户环境中由工作台创建的自包含独立 clone；尚无文件描述符固定挂载身份、任意 Git 布局兼容、资源配额、Windows/macOS 强制器或真实官方 CLI 认证与混合阶段验收。固定开源来源与审查修正见[研究](./research/linux-native-sandbox-2026-11-26.md)，执行语义见[运行协议](./native-sandbox-contract.md)。

最终 Linux 清洁必验 **25/25 通过**：直接策略 18 项、实际独立 Worker 7 项，0 失败、错误或跳过。容器内 152 份 `core/src` 文件与本地逐项一致。真实宿主抽象数据报监听器的控制消息可达，最终 ALLOW/DENY 沙箱均未发送宿主消息；流式 socketpair 的 NONBLOCK/CLOEXEC 与参数高位组合保持私有通信，数据报和顺序包被拒绝。旧过滤器负对照保留 **2 项预期失败**，其中 ALLOW 宿主实际收到四条沙箱消息。Worker 另覆盖帮助/执行两次环境隔离、四种文件/网络组合、缺终态 UNKNOWN、零预算拒绝与实际取消后的原后代停止。

Ubuntu 初始与诊断 CI 确认 `/etc/resolv.conf` 指向由专用 `systemd-resolve` 账号维护的标准 DNS 文件；root-only 检查因此拒绝全部 ALLOW 场景。根据固定 systemd 源码，只为 `/run/systemd/resolve/resolv.conf` 与 `stub-resolv.conf` 接受 root 或该专用账号所有权，路径链继续禁止 group/other 写入，其他祖先与系统文件仍要求 root，工作台与服务同账号时拒绝。未改变 runner 的 DNS 权限或 sysctl。服务所有权布局下，最终源码重新完成上述 **25/25** 清洁必验；独立真实权限夹具 **20/20** 通过，涵盖实际 DNS 字节挂载、错误 owner、可写目录、路径外逃、相邻文件和同账号拒绝。夹具仅在准备 resolver 布局时使用外层 SYS_ADMIN，每次 Java/Maven 启动前均移除该能力，实际沙箱 CapEff/CapPrm 为零。

生产 Web 构建及 **273/273** UI 用例通过，源码/资产摘要稳定，44 张历史截图保持原字节。Java 注释审计保留全部 70 条原注释，15 条新增 Javadoc 均为标准多行。Windows 完整本机运行启动时的源码快照早于最终 Linux 补充，结果与准确提交的三端 CI 分别保存，不相互替代。原始失败尝试、负对照、摘要和后续 CI 终态见[alpha.29 验收回执](./qa/alpha29-linux-native-sandbox.json)。

### Worker 派发前取消的原领取收尾

诊断提交 `3497b2a` 的 macOS 原现场显示，写入节点在首次模型请求前暂停、根预算仍为 1，却因 `WORKER_RELEASE_RECEIPT_MISSING` 封闭 Worker 并保留根写入归属 `UNKNOWN`。完整 artifact 摘要与 280 份夹具文件逐一核对，数据库仅从原 SQLite/WAL/SHM 的副本读取。resolver 修复提交 `c0346ed` 的 [CI Run 45742561840](https://github.com/lihe-he/multi-agent/actions/runs/45742561840) 中 Ubuntu/macOS 整条成功，Windows 核心 **770 项、1 失败、0 错误、26 条件跳过**，仍是同一暂停用例与释放缺失原因。

确定性红对照在旧生产实现复现两项失败：首次本地取消与输入准备异常均未发送 INVOKE，却多发一次 RELEASE；独立诊断实际记录同一 Worker 随后以原缺失释放原因失效。现将派发尝试保存为每个 Claim 的单调标记，输入准备成功后、派发前置位。序号继续单调递增；已尝试派发的领取即使后续本地取消，或远端在模型请求前拒绝，仍必须释放。真实丢回执、活动调用与失联继续保留既有保护。

最终共同源码在独立 Linux 目录分别清洁编译：Worker/Workflow/进程/RPC/租约 **44/44**，沙箱必验 **25/25**，全部零失败、错误和跳过；两轮的 152 份源码均与当前工作区逐字节一致。Windows Worker 四组 **36/36**，此前固定生产实现的原暂停单项 **1/1** 通过。首次扩展 Linux 运行因缺少 Node 出现的七项失败及旧生产两项红对照原报告保留，补齐官方 Node 后以新目录重新清洁验证。alpha.29 全部受改 Java 共保留 **79** 条原注释，**17** 条新增 Javadoc 均为多行。准确提交的三端完整 CI 另行记录；这些定向结果不替代该 CI。[研究与边界](./research/worker-pre-dispatch-cancellation-2026-11-26.md) · [完整回执](./qa/alpha29-linux-native-sandbox.json)。

## 0.2.0-alpha.28 Workflow 首次请求前暂停收尾

Workflow 节点等待模型资源期间收到根暂停后，原生 Worker 可能返回 `CANCELLED` 结果，而不是抛出取消异常。现于发布节点证据前识别该零请求边界：必须同时满足根已停止、AgentRun 调用数为零、没有该运行的模型请求记录且根无未知效果，才将原操作保存为 `CANCELLED` 并执行正常收尾。其余路径继续保留原有 `UNKNOWN` 保护。回归还核对节点操作、Worker 租约、根写入保护与任务执行的终态。

使用仓库内 JDK 21 实际运行目标测试 **1/1 通过**；共享取消收尾 helper 重构前，Workflow、Worker 进程/运行时、账本与租约五类测试 **43/43 通过**；重构后目标暂停用例再次 **1/1 通过**。准确提交 `e3a6b2832a06880185953520418fc8ba306035a9` 的 [CI Run 44920453954](https://github.com/lihe-he/multi-agent/actions/runs/44920453954) 第一次运行在 Windows、macOS、Ubuntu 全部成功，覆盖当前核心测试与打包、生产 Web/UI、Jar 生命周期、崩溃恢复、桌面发行包和打包应用验收。每端三个 skipped 步骤均为平台互斥分支，对应的适用分支成功；未从 artifact 提取 Surefire XML，不额外声明测试级跳过或具体核心总数。六个 artifact 的大小与 GitHub API 摘要已保存，完整 ZIP 未在本机重新下载核验。此次成功确认 alpha.28 通过当前三端检查，不能反推 alpha.27 两次 macOS 失败的原始根因；真实官方 CLI 与 OS 强制沙箱仍待完成。[alpha.28 验收回执](./qa/alpha28-workflow-pause-win32.json)。

## 0.2.0-alpha.27 原生 CLI 终态与持久回执

新增 `NativeCliReceipt`，只解析执行器独立收集的 stdout。Codex 完整轮次和 Claude result envelope 分别处理，缺失终态、中间输出、重复或冲突 JSON、截断、未确认管道与非零退出冲突保持 `UNKNOWN`。结果分别保存协议、原进程和最终执行状态；CLI 自报的中断不生成核心进程取消证明。

模型请求只保存固定键、有界标量和脱敏后的身份及摘要，不透传 stdout、错误原文或嵌套载荷。无有效终态和执行事实不能发布成功来源；重启后保留预算及不可覆盖的结束回执。短预览不再清除运行器已经声明的截断。原权限、沙箱、原领取、预算预留与 UNKNOWN 禁止重放门禁继续生效。

本机 Windows 最终清洁定向 **140 项（139 通过、1 条条件跳过）**，源码前后摘要保持；该结果取代本轮较早的 114 项定向快照。真实子进程验证 stdout/stderr、Unicode、明确失败和退出码冲突；持久化验证预算、重启、脱敏和结束状态不可覆盖。另一次重启后的事件存储检查确认日志只保留固定启动/终态标记，不保存原始 CLI 输出或会话 UUID。生产 Web UI **273/273** 通过。Java 注释审计保留 135 条既有注释，7 条新增 Javadoc 均为标准多行格式。最终清洁 `npm run verify:core` 为 **752 项（742 通过、0 失败、0 错误、10 条件跳过）**，57 个 Surefire 报告均已核对；实际打包 Jar 大小 44,487,216 字节，SHA-256 为 `16FA6B38D9B7D24F4995EB1D009443D59653188395477AEBEF87369D71D272C4`。最终 Jar 的本机协议生命周期 **34/34** 通过。较早的全量运行曾有一项截断标志断言失败，随后修正预期并由上述清洁全量运行重新验证，原始失败仍保留在日志。详细计数与回执见[alpha.27 本机验收](./qa/alpha27-native-cli-win32.json)。固定开源依据与规则见[终态研究](./research/native-cli-receipts-2026-11-21.md)。准确提交 CI Run `44903427895` 的首次 macOS 核心运行有一项 Workflow 暂停失败；仅重跑失败 job 后该用例再次失败，但表现为写入保护与根执行收尾未确认。两次失败日志、摘要、校验过的第二次 ZIP 和范围见 alpha.27 回执；Windows/Ubuntu 首次运行成功，macOS 根因未确认。真实官方 CLI 混合阶段和 OS 强制器继续实施。

上一版本准确提交 `b93542fd57338a373bde02ae0fab948ee8249f4d` 的 CI Run `44869301238` 在 macOS 原生终端 UI 步骤失败；clone 完成等待超过原 45 秒期限，原日志未记录短命后代在身份信息缺失时是否仍存活，根因未确认。Ubuntu 与 Windows 成功不能覆盖该 macOS 失败；alpha.27 的新提交仍需单独跟踪三端 CI。

## 0.2.0-alpha.26 原生 CLI 操作系统沙箱策略门禁

本轮为严格原生 CLI 路由增加 `NativeSandboxPolicy` fail-closed 接口。路由可保存 `requireOsSandbox` 与 `osSandboxNetwork`，严格请求会在帮助探测、提示交付和预算扣减前要求策略返回真正包装后的启动命令、策略编号及 `ENFORCED` 状态；默认策略为 `UNAVAILABLE`，因此当前环境不会无沙箱启动严格路由。CLI 自带的权限参数和执行结果中的 `osSandbox` 回执只记录启动器采用的策略，不证明已经完成操作系统级文件或网络隔离。

当前尚未接入 Windows Job Object/AppContainer、Linux Landlock/bubblewrap 或 macOS Seatbelt 等系统强制实现，也没有完成越界读写、网络拦截及完整后代进程树的真实平台验收。Web 路由编辑器已展示并持久化严格选项；切换 API 路由时明确关闭严格选项并重置网络请求。真实平台策略实现、三端验收和外部运行器消费仍属于后续工作。

本机 Windows 的沙箱、运行时和路由定向回归共 **65 项（64 通过、1 条件跳过）**，生产 Web **273/273**、实际最终 Jar 协议生命周期 **34/34** 通过；当前源码和 Web 资产与对应运行摘要一致。协议首轮因预期路由 DTO 缺少新增的两个沙箱字段失败，已保留原报告并补齐明确的默认值，完整 DTO 相等和原生命周期断言保持。Java 审计保留 83 条原注释，2 条新增 Javadoc 均为标准多行。

本机完整 `clean verify` 为 **685 项（674 通过、1 失败、10 条件跳过）**，唯一失败是递归委派用例在原 60 秒期限内没有取得根结束回执。原夹具保留 232 个文件，`.core.lock` 无法复制的缺口明确记录；单项在原期限下复跑通过，不能覆盖完整运行的失败。随后仅用 `-DskipTests package` 生成实际集成 Jar，SHA-256 为 `3ff33f2efbd0a7f718c9efe0424b825acc373bff2080ade6481e1841da1ec34c`，不称为本机完整核心验收通过。准确提交的三端 CI 单独跟进，详细范围见[alpha.26 本机回执](./qa/alpha26-native-sandbox-win32.json)。

## 0.2.0-alpha.25 原调用限定的阶段输入桥

本轮把 Workflow 的阶段输入投影收敛到实际原 Worker 调用。`StageInputMcpRegistry` 为每次 `RUN` 调用发放独立随机 `stage_` Bearer，并只保存摘要；`StageInputMcpController` 在 `/api/mcp/stage-input/{id}` 提供固定协议的只读 `stage_input`，管理令牌、项目 MCP 令牌、桌面令牌、错误路径和其他工具都不能使用它。`WorkflowStageInputs` 在每次读取时重验任务、流程代次、节点尝试、AgentRun、输入准备 ACK、原 Worker 领取、权限、工作区写入归属、授权版本和声明输入摘要，逐文本值脱敏后返回白名单身份、节点描述、声明输入和仓库规则。`ProcessWorkspaceRuntime` 只把桥参数放入当前私有 Worker 调用；结束、取消、fence、失联、过期、输入或权限变化以及首次观察到授权失效都会永久撤销。

MCP 固定 schema 将 `tools/call.params.arguments` 定义为可选，控制器因此接受省略字段和显式空对象，仍拒绝 `null`、数组、字符串、非空对象、额外字段和其他工具。既有窄 API 节点路径保持不变。alpha.25 没有宣称已经接入真实 Codex/Claude CLI：Worker 仍未消费原生 CLI 参数，桥地址仍须由后续真实运行器取得实际回环端口，配置继承、凭据边界、外部沙箱和原生 JSONL 终态仍按[原生混合阶段研究](./research/native-mixed-stages-2026-11-19.md)中的阻断处理。

本机 Windows 验收证据：`npm run verify:core` 清洁运行 **673 项（663 通过、0 失败、0 错误、10 条件跳过）**，最终 Jar `agent-workbench-core-0.2.0-alpha.25.jar` 为 44,461,821 字节、SHA-256 `4e75501991b345ce0073a29c447f843b514d5cb99e494481ba1cfb3cad635724`；生产 Web 构建成功，Edge 生产 UI **272/272** 通过，源码、构建输入、资产摘要稳定且 44 张历史截图保持；实际 Jar 确定性 HTTP 协议 **34/34** 通过，包含阶段输入未授权/无 mint 入口、现有 Workflow、取消和导出检查。首次集成夹具中无凭据管理路径返回通用 500，以及发布请求短暂遇到根收尾 409；两次失败原始目录均保留，最终夹具改为无凭据探针并对明确的根收尾 409 做有界等待，未放宽授权或业务门禁。完整汇总见[alpha.25 本机验收回执](./qa/alpha25-stage-input-win32.json)。

准确提交 `bc8ea20f973209e86a2ba9740742fe59bb3d9c24` 的 [CI Run 44725940690](https://github.com/lihe-he/multi-agent/actions/runs/44725940690) 已在 Windows、Ubuntu、macOS 三端终态成功。三份验证 job 的核心测试、生产 Web、Jar 协议、桌面生命周期、恢复、内置 Java/Web 终端和适用的发行步骤均成功；平台互斥的虚拟显示或非虚拟显示步骤按条件跳过且无失败。六个 artifact 的大小与 GitHub API digest 已记录，完整 ZIP 未下载到本机重验，不能把 artifact 元数据当作本地字节复核。准确 run、job、跳过步骤和 artifact 摘要见[alpha.25 验收回执](./qa/alpha25-stage-input-win32.json)。

## 0.2.0-alpha.24 Workflow 路由确认与声明输入

创建任务和替换已有任务流程前，可检查固定 Workflow 版本的实际根路由、额外接收路由、节点声明输入及阻塞原因。检查与最终快照共用解析器；已有任务继续使用原根路由快照，额外接收者必须按明确版本逐项确认。旧 ID 列表不再授予跨路由发送权限，同根旧选择仍兼容。最终提交重验版本与清单，探针结束也复核路由版本，拒绝用旧结果覆盖新配置。检查不运行模型或探针，也不证明凭据、协议兼容性或最终权限交集已经验证。

节点自动提示只提供声明交接，适用的固定仓库规则单独提供且不包含宿主绝对路径；普通 RULE 记忆仍须声明 `context`。输入准备、尝试及结果证据记录投影版本和规则来源，沿用既有完成证明。声明输入控制主动组装的提示，授权文件、团队及祖先输出仍可能带入相关资料，不能称为数据隔离沙箱。根文件权限、必要验证、独立审查和 `UNKNOWN` 禁止自动重放保持。

仍启用、未编辑且符合原始内置模板的 v1 仅发布一次 v2，为实现节点补充 `goal` 和 `contract`；原 v1、摘要和已有任务选择保持。停用、用户编辑或非规范模板不覆盖。旧成功节点的投影标记不回填，也不把旧结果改记成新规则已经生效。

新增 `npm run verify:core` 明确执行 `clean verify`，避免源码负对照恢复时间后沿用旧 class；清理前需归档 `core/target` 内的原诊断。本机 Windows 清洁 `verify` 于 2026-11-20 完成，52 个套件 **633 项（623 通过、0 失败、0 错误、10 项条件跳过）**；在位 class 和源码摘要稳定，177 个生产 class 与最终 Jar 内对应字节一致。生产 Web UI **272/272** 通过，实际 alpha.24 Jar 的本机确定性 HTTP 协议集成 **33/33** 通过，运行前后 Jar 与 smoke 源码摘要稳定。详细计数、条件跳过、命令回执、class 清单、Jar/build/UI 摘要见 [alpha.24 本机验收回执](./qa/alpha24-workflow-route-inputs-win32.json)。

实现提交 `26b8dedfe4571aa3436f24848041ec3822bc47fd` 的 [CI Run 44665907542](https://github.com/lihe-he/multi-agent/actions/runs/44665907542) 首次运行已三端成功：每端核心 **633 项、0 失败、0 错误**，Windows **625 通过、8 项条件跳过**，macOS/Ubuntu 各 **622 通过、11 项条件跳过**；每端 `WorkflowExecutionTest` 8/8、实际 Jar 协议 **33/33**、生产 UI **272/272**。实际桌面、故障恢复、发行构建和包内 Java/Web 终端等适用步骤成功；平台互斥的虚拟显示/非虚拟显示入口按条件跳过。逐平台步骤、日志原字节摘要与六份 artifact 元数据见[alpha.24 CI 终态回执](./qa/alpha24-ci-final-26b8ded.json)。完整 artifact ZIP 未在本机下载重验，不能把上传摘要视为本地逐字节验证；该 CI 也不等于完整 M0–M3 产品退出验收。

实现与来源见 [Workflow 协议](./workflow-contract.md)及[固定开源研究](./research/workflow-route-inputs-2026-11-20.md)。真实 Codex/Claude 混合阶段、任务/运行/领取限定 MCP、远程节点、长期负载、完整备份恢复及 M0–M3 全部退出条件仍未完成。

## 0.2.0-alpha.23 版本化 Workflow

新增版本化 Workflow 定义和 JSON DSL：限定允许字段、节点与依赖数量、逻辑产物输入输出、循环检查、角色定义版本、并行度和节点权限；按项目隔离保存版本，规范摘要用于 CAS 更新、版本导入/导出和回退。创建任务时固定选择的定义/版本/摘要、Agent 定义与模型路由、职责/范围交集及额外路由确认。运行新流程会创建持久基线和运行代次，只调度实际满足依赖的节点；每节点单独复制现场，固定祖先实际证据为声明输入，经过逐轮根预算、独立 Worker 租约、请求/证据回执及只读/文件范围门禁后完成。写入成果按结果版本核对、整合后，根任务仍独立验证、审查及等待人工验收。

恢复只复用完整成功记录及稳定输入/输出版本；新节点尝试保留累计根预算、唯一编号和原记录。暂停修复要求确认根已停止、原 Worker 调用返回，模型调用数为零、无原模型请求记录且无未知外部效果，才能把已派发但尚未请求模型的操作收尾为 `CANCELLED`；已经发出的模型请求或丢失的执行回执不据异常类型推断结果，保留 `UNKNOWN` 并禁止自动重放或续跑。

另提供只读生成候选：绑定实际根目标、合同、上下文、执行/锁定数据与允许的职责版本；解析输出后按同一 DSL、归属、权限和版本规则校验，所有失败继续保留原请求/Worker/模型来源。生成不会自动改写任务流程或发布定义；用户可编辑 DSL，按原候选摘要验证后显式发布，版本冲突或同一发布请求重放均有边界检查。任务界面支持版本选择、生成记录、原运行/节点回执与证据浏览、冲突后重新开始。任务 ZIP 新增 `workflow-runs.json`、`workflow-node-attempts.json`、`workflow-proposals.json` 和 `workflow-generations.json`。

协议和功能边界见[Workflow 协议](./workflow-contract.md)。alpha.23 实现提交 `5e17fad` 的 [GitHub Actions Run 44454119818](https://github.com/lihe-he/multi-agent/actions/runs/44454119818) 已结束，Windows、Ubuntu、macOS 三端均成功。各端核心均为 **611 项、0 失败、0 错误**，条件跳过分别为 **8 / 11 / 11** 项；各端 `WorkflowExecutionTest` **5/5**、生产 Web UI **260/260** 通过。平台互斥的桌面入口按条件跳过，其余 CI 步骤成功。[CI 终态回执](./qa/alpha23-ci-final-5e17fad.json)记录了三份原始日志的本机路径及 SHA-256；artifact 摘要来自 GitHub 元数据，完整 ZIP 未在本机重新下载核验。文档回执提交 `eb26bcb` 的[后续 Run 44463016113](https://github.com/lihe-he/multi-agent/actions/runs/44463016113)也已三端成功，核心为 Windows **611 项、603 通过、8 条件跳过**，Ubuntu/macOS 各 **611 项、600 通过、11 条件跳过**；各端 `WorkflowExecutionTest` 5/5、生产 UI 260/260。该 Run 的日志、步骤、artifact 元数据及未本机下载完整 ZIP 的范围一并记在同一回执中。

本机独立验证：Windows 固定 Chromium 通道生产 Web UI **260/260** 通过，0 跳过/失败/重试；源码与资产摘要前后稳定，44 张历史截图保持原字节，新增流程选择、候选发布、换版冲突和生成重试用例覆盖 1440px 与 430px。[UI 原始回执](./../.runtime/ui-production-vR7qei/receipt.json) · [UI 日志](./../.runtime/ui-production-vR7qei/command.log)。

Workflow 后端定向与完整核心回归中的 `WorkflowExecutionTest` 均为 **5/5** 通过，0 失败/错误/跳过，覆盖并行真实节点、在途请求 `UNKNOWN`、零请求暂停与同一代次恢复、只读权限以及原请求来源发布。[暂停恢复定向回执](./../.runtime/alpha23-pause-resume-fix-1197872ec522482199dc4159862a7f40/receipt.json)。本机 Windows 完整 `mvn verify` 为 **610/611 项无失败（600 通过、10 条件跳过），1 项失败**，源码快照一致。这是独立的本机记录，三端 CI 成功不改变该结果。原始唯一失败是 `TeamExecutionTest.cancellingChildHttpWaitPreservesUnknownFactsAndDoesNotReplay` 在 20 秒期限内没有观测到子模型请求开始；失败行是 [TeamExecutionTest.java](../core/src/test/java/dev/agentworkbench/TeamExecutionTest.java)，保存的 JUnit 夹具副本有两个文件锁定缺口，无法归因，也不能据此视作通过。[首次全量回执](./../.runtime/alpha23-workflow-final-6d20b0bf9b82471392a77fe3e04541e6/receipt.json)与原始日志均保留。此前另一轮的唯一失败是零请求等待取消被误记为 `UNKNOWN`，该问题已有定向修复验证，原回执保留于 `.runtime/alpha23-workflow-final-e388bf6a2eea43dd8d8cc8893e552cb9`。随后 `TeamExecutionTest` 的 12 项单独复跑为 **11 通过、1 失败**，失败换为 `disablingDefinitionStopsPendingChildWithoutChangingItsFixedVersionOrRetrying`；最后只运行这两个时序用例的复核为 **0/2 通过**，两者都没有在 20 秒期限内观测到子请求。[12 项复跑回执](./../.runtime/alpha23-team-cancellation-retry-813185e0508f42d0a975a279548392b7/receipt.json) · [双用例复核回执](./../.runtime/alpha23-team-two-method-recheck-cfdb3df5d7324f8ba95597cd75c6ea39/receipt.json)。

### Workflow 请求崩溃恢复与预算边界跟进

在实际 Workflow HTTP 模型请求挂起时强制终止独立 Worker，关闭并重开 SQLite 与核心后恢复原记录；节点尝试、流程、AgentRun、操作、租约与请求均以 `UNKNOWN` 结束，缺失回执写明 `remoteOutcome=UNKNOWN`，已承诺根调用不退回，恢复后没有再次派发原节点。修正节点终态及 AgentRun 收尾缺失请求回执时遗漏远端结果状态的问题。新增真实预算边界用例覆盖开发额度耗尽后的节点终结、拒绝第三个模型请求、保留额度并完成根验证和独立审查。[本次验收回执](./qa/alpha23-workflow-recovery-win32.json)，链接完整 50 套核心回归的逐套 JUnit 报告与原始日志；本机 Windows `mvn verify` 为 **613 项、0 失败、0 错误、10 条件跳过**，新增 Workflow/请求五个套件 **48/48**，含 `WorkflowExecutionTest` **7/7**。既有团队请求时序用例在本轮全量回归中 **12/12 通过**；历史失败及复核结果原样保留。提交 `13665a5` 的 GitHub Actions [Run 44490957185](https://github.com/lihe-he/multi-agent/actions/runs/44490957185) 已完成，Windows、Ubuntu、macOS 三端均成功；三端核心打包和 UI 步骤成功。随后仅更新 QA 文档的提交 `d7005b5` 触发 [Run 44503691251](https://github.com/lihe-he/multi-agent/actions/runs/44503691251)：Ubuntu/macOS 成功，Windows 在 `TeamExecutionTest.actualDelegationSharesRootBudgetAndDependencySnapshotBeforeGuardedAdoption` 失败（12 项中 1 项），步骤为 `Core tests and package`，原始 Worker 结果缺失导致 `UNKNOWN`。首次 Windows 失败的根因仍未确定；本机通过及其他 CI 成功不能排除代码缺陷。首次失败的完整证据 ZIP 已下载并核对 GitHub SHA-256，夹具保留存在核心锁、SQLite 共享内存锁及复制期间 WAL 变化三个缺口，数据库副本不能作为原子快照归因。随后仅重跑失败 Windows job 的 attempt 2 成功：Windows 核心 **613 项、605 通过、8 条件跳过**，Ubuntu/macOS 沿用首次成功执行，各为 **613 项、602 通过、11 条件跳过**；三端团队 **12/12**、Workflow **7/7**、生产 UI **260/260**。三份原始日志及 SHA-256 已保存，首次失败完整保留；成功执行的证据 ZIP 未在本机重新下载核验。

在完成上述全量回归后，用新构建的生产 Web 单独运行 Workflow 浏览器验收，8/8 通过，1440px 与 430px 各覆盖流程选择、候选编辑发布、过期现场冲突和生成请求重试；TypeScript 与 Vite 生产构建成功，源码/构建输入/资产摘要稳定，44 张历史截图未改变。[生产 Web 构建日志](./../.runtime/alpha23-workflow-final-6d20b0bf9b82471392a77fe3e04541e6/web-build.log) · [Workflow UI 回执](./../.runtime/ui-production-ZHIXaI/receipt.json)。之前的全量 260 项生产 UI 回执仍在 `.runtime/ui-production-vR7qei`。随后以实际 `agent-workbench-core-0.2.0-alpha.23.jar` 运行本机协议集成，**31/31** 通过，覆盖候选生成、原请求来源、显式发布、固定版本节点执行、根验证/独立审查、Workflow 导出以及原有团队/MCP/取消流程。[JAR 集成回执](./../.runtime/ci-ycdbol/report.json) · [JAR 集成日志](./../.runtime/alpha23-workflow-final-6d20b0bf9b82471392a77fe3e04541e6/jar-integration-final.log)。该回执仅证明 Windows 本机固定协议夹具，不能替代三端 CI、外部提供商或完整 M0–M3 退出验收。

### 子任务准备失联后的 UNKNOWN 保全

从原 Windows 失败继续审查，独立复现出一项确定的收尾缺陷：初始快照或依赖输入已在独立现场实际写入，Worker 失联先把准备操作与租约变为 `UNKNOWN`，协调器只识别 `DISPATCHED`，导致初始子运行未结束，或依赖子运行误记为 `FAILED`。两条路径现共用准备失败收尾，已保存的 `UNKNOWN` 及收尾期间发生的失联均优先于普通失败分类；原领取仍按实际返回和停止事实释放，其他收尾错误继续传播。

真实 Git/HTTP/独立 JVM 故障回归在修复前两项均失败，修复后 **2/2** 通过，核对子任务、AgentRun、操作、租约、独立现场实际写入、未开始的子模型零请求、预算保留及重启零重放。原仓库和根现场保留原内容；恢复仍要求先核对未知效果。开源参考、首次 CI 证据缺口与修复前原始失败见[准备恢复研究](./research/team-preparation-recovery-2026-11-19.md)。该修复处理确定复现的收尾缺陷，首次 CI Worker 失联的根因仍未确定。

同轮诊断修正区分原 Worker 已返回的合规错误与真正缺失结果：`UNKNOWN/500`、`API>=500` 保存受验证分类及状态，公开异常不附远端原消息或 cause。仍停止原进程、核对进程树，原操作/租约/任务保持 `UNKNOWN`，不退回承诺预算或自动重放；先前已经保存的失效原因不会被后到错误覆盖。错误仅带原 RPC sequence，不能称为完整效果 ACK。[错误回执研究](./research/worker-error-receipts-2026-11-19.md)保留旧生产实现的两项预期失败及真实 Worker 验证边界。

后续实质需求建议为固定版本的 API 与原生 Codex/Claude Workflow 阶段，配合任务、运行及原领取限定的 MCP 桥接。已核对官方源码/固定发行物，发现配置层合并、safe mode、认证及读取边界会影响现有隔离声明；尚未实现混合阶段，也未用官方 CLI 完成实际模型/MCP 兼容性验收。具体入口、门禁与交付条件见[原生混合阶段研究](./research/native-mixed-stages-2026-11-19.md)。远程节点、设备配对、完整 F01–F21 及 M0–M3 退出条件继续保留。

### 恢复修复的重新编译验证（2026-11-20）

前次最终验证被中断，续跑得到 24 项中 2 项失败。独立审查发现，负对照恢复源码时保留了较早修改时间，Maven 两次均跳过生产重编译，实际 `TeamCoordinator.class` 与内部 Session 仍为不含修复的旧实现。源码清单一致不能证明执行字节码一致，这两次运行不能归因于恢复后的修复；旧日志、JUnit、现场及原 class 和反汇编均保留。没有据此修改生产异常处理或放宽收尾期限。

归档旧 classes、test-classes 与编译状态后，重新编译 **69 份生产源码、51 份测试源码**，实际 `TeamExecutionTest` **14/14** 与 `ProcessWorkspaceRuntimeTest` **10/10** 通过，零失败、错误或跳过，并成功打包。反汇编已确认新 helper 存在，三份关键 class 与最终 JAR 内字节逐项相同；JAR SHA-256 为 `3f168b6405aa362435cc183fa40b7c6bf9c4d6a45353b51f0b5378f4a61d35a4`。四份 Java 保留全部 13 条原注释，两条新增 Javadoc 均为标准多行。[最终定向及字节码回执](./qa/alpha23-team-preparation-recovery-win32.json)另保留历史失败和证据缺口；本次不是新的完整核心回归或三端 CI。

## 0.2.0-alpha.22 请求失败诊断与进程观察跟进

API 失败回执增加可选 `errorChain`，保存外层与底层异常类型，最多八层并显式标记循环/截断，不读取异常消息。保留原 errorType、未知远端结果/费用、已承诺预算和不自动重试规则；核心脱敏后持久保存，UI 可展开查看并检索。旧请求缺失的原因不补造。实现依据和固定 OpenJDK 源码摘要见[研究记录](./research/request-failure-types-2026-11-18.md)，字段边界见[协议](./model-request-contract.md)。

本机验证：核心定向 14 项全部通过，涵盖实际 HTTP 断连/取消、独立 Worker、SQLite 重开、已知凭据脱敏、异常链深度和循环；生产 Web 构建成功，1440px/430px 模型请求 UI 两项通过，无重试/跳过，源码与资产摘要保持。六份受改历史 Java 文件的 113 条原注释保持，新增 Javadoc 一条为标准多行；新增测试文件无文档注释。版本声明统一 alpha.22。[本机回执](./qa/alpha22-request-diagnostics-win32.json)仅证明定向范围，alpha.22 完整三端流程仍需对应提交 CI。

上一提交 `8a7c797` 的 [run44249855968](https://github.com/lihe-he/multi-agent/actions/runs/44249855968) 已结束：macOS/Ubuntu 完整成功，Windows 核心、协议、UI、开发入口成功，发行包预览前三项成功后，在新建第二标签的实际 URL 等待超过 20 秒。该故障尚未归因；新异常诊断功能不声称修复它。较早 run44244487383 的 macOS 核心实际为 557 项、0 失败、0 错误、11 条跳过，已纠正回执中混入 UI 失败数的字段；原 UI 228/229 的失败保持。

### alpha.22 预览元数据竞争修复

页面标题/地址后台保存与用户打开新标签共用队列，旧 UI 版本会被自身后台更新拒绝；新增确定性排队用例在原宿主三项失败，修复后通过。宿主只允许跨越自身连续成功的最多 64 个元数据版本，外部变化、显式选择/打开、暂停与代次变化清空，原授权与 CAS 检查保留。相同页面元数据不重复保存，界面成功轮询不再清除操作错误。来源、证据限制及原失败见[研究记录](./research/preview-metadata-race-2026-11-18.md)。

本机桌面策略/宿主 26/26，生产 UI 230/230，均零失败/跳过/重试；当前字节摘要保持。真实开发与 Windows 发行预览各十组通过，涵盖实际标题变化后旧版本一次回调、完整退出恢复、项目/会话隔离、清理及撤权。发行原身份观察 12 条全部停止；首次发行十组功能通过后的单次停止观察失败保持，工具增加有界等待与每轮记录后同一发行物通过。Java 无修改；核心为显式跳过测试的增量打包，不能替代完整 CI。详见[验证回执](./qa/alpha22-preview-metadata-race-win32.json)。

修复前准确 `c60051b` 的 [run44257141250](https://github.com/lihe-he/multi-agent/actions/runs/44257141250) 已结束：Ubuntu 整条成功；Windows 核心 563 项/8 条跳过、协议和 UI 229 项成功，在开发桌面第二预览标签超时；macOS 核心 563 项/11 条跳过成功，UI 228/229、初始化 `signal timed out`，尚未归因。macOS 整包摘要与 46 套 XML 已核对，Windows 选取预览条目只核对大小/CRC32，完整范围见[CI 终态回执](./qa/alpha22-ci-final-c60051b.json)。后续步骤跳过不能作为成功。本机修复结果不改写这些失败，修复后的三端 CI 另验。

预览修复准确提交 `445de5245263a5885bf936a4cdfa3dee8fe2f1cc` 的 [run44263865457](https://github.com/lihe-he/multi-agent/actions/runs/44263865457) 已终态：Windows、Ubuntu 整条成功，核心均 563 项、零失败/错误，分别 8/11 条条件跳过，生产 UI 230/230，原日志记录开发和发行预览各十组通过。macOS 核心 563 项/11 条跳过成功，UI 229/230，仍在 diff-view 的共用任务入口初始化超时；后续步骤跳过。macOS 整包 79,709,128 字节的 GitHub digest 与 46 套 XML 已核对，原 trace 仍为配置 HTTP 200、无 `/api/state`、页面 `signal timed out`。Windows/Ubuntu 成功依据原日志，不能视作两端完整 artifact 已核验。详见[修复 CI 终态](./qa/alpha22-preview-followup-ci-final.json)。

### alpha.22 明确连接恢复

初始配置失败后增加“重试连接”，已验证的手工连接会恢复持续轮询。每次尝试清理原请求和计时器；旧配置及旧状态只在原连接对象仍为当前对象时回写，防止迟到响应覆盖新地址、令牌与项目。配置五秒、状态三十秒期限和原三秒轮询间隔保持，初始化没有自动重试，恢复不重放任务。固定 OpenCode 来源与问题边界见[连接恢复研究](./research/connection-recovery-2026-11-18.md)，使用见[独立连接](./standalone-deployment.md)。

本机完整生产 UI 236/236，零失败/跳过/重试，六项新增恢复用例涵盖 1440px/430px、原五秒真实超时、令牌保全、持续轮询及旧状态返回后下一次新轮询仍保持当前项目；原生产资产负对照因缺少按钮失败，原回执保留。实际独立核心/代理/浏览器/附加 Electron 流程与重新打包的十组预览通过，三次启动 12 条原身份观察全部停止，包内 JRE/asar 与无外部 Java/Node PATH 分别核对。两次实机检查在非输入 Windows 测试桌面，44 张历史截图和三份原报告恢复原字节。Java 本轮无修改，核心仍为先前显式跳过测试的增量打包；安装器未签名、安装/卸载未重测。准确范围见[本机回执](./qa/alpha22-connection-recovery-win32.json)，该修改的三端 CI 仍需新提交核验，不以局部恢复通过解释原 macOS 超时根因。

### alpha.22 页面与网络恢复

初始化/状态、会话列表、消息/活动及预览配置的定期读取在离页或断网时取消，实际原缓存文档返回或联网时立即恢复。消息/活动沿原游标去重，原选择、更早记录和未提交内容保留；配置明确失败不会被恢复事件自动重试或清除原错误。API 读取的调用方取消与原三十秒期限合并，任务和写操作不重放。

本机冻结生产 UI 241/241，零失败/跳过/重试，源码与资产摘要保持；新增五项恢复用例和原六项连接恢复均通过。实际 Edge BFCache 两轮恢复相同文档，原 1500ms 检查内读到新项目/消息/活动，观测 49ms/54ms；原游标、会话和草稿保全，全部 33 次 API 为授权 GET，零缓存未命中。缓存工具使用符合缓存条件的 HTTP 夹具，实际 Java API 仍为 `no-store`；本轮不代表真实核心/终端或操作系统休眠验收。受控与实际旧资产负对照、原拒绝缓存和返回等待超时均保留。

实际独立核心/代理/浏览器/附加 Electron 通过；重新打包的 Windows 原生预览十组、三次启动及 12 条原身份停止观察通过，包内 JRE/asar、无外部 Java/Node PATH 核对，非输入测试桌面保持。44 张历史截图与三份报告恢复原字节。Java 无修改，沿用先前显式跳过测试的增量 Jar；安装器未签名，安装/卸载未重测。21 项守卫、版本、语法及三平台 workflow 解析通过；新增实际缓存入口与现场保存不等于新提交的三端 CI 已通过。详见[页面恢复回执](./qa/alpha22-page-recovery-win32.json)与[研究](./research/page-recovery-2026-11-18.md)。

### alpha.22 回环核验与原终端续读

浏览器离线提示改为触发实际回环端点核验，初始提示离线仍读取可达核心；重复网络事件不增加读取，超过二十秒的前台返回重新核对。明确失败的配置初始化保持手工重试门禁，原选择、令牌、游标和草稿保全。

终端保留原 xterm 和排空游标，读取恢复等待已接受的原帧；传输失败或 HTTP 5xx 只重读 GET 元数据/输出。身份、epoch、摘要与原十五秒排空超时停止读取，恢复事件不能解除。离页/重新核对清除本窗口控制和未发送队列，迟到控制回执保持查看；原在途动作继续只核对原编号，shell、输入与尺寸不重放。研究和各轮原失败见[终端恢复](./research/terminal-recovery-2026-11-18.md)。原 241、248、251 项及对应实机成功按原字节保留；最终冻结生产 UI 252/252 通过，零失败、跳过或重试。新增排空期限用例的第一次完整运行 251/252 在异步屏幕阅读器树更新前计数失败，保留原失败；只补充等待原树文字后，定向 1/1 与完整 252/252 分别通过，产品资产、游标、请求和唯一性断言保持。

同一最终产物的实际 Edge BFCache 两轮通过，原文档、游标、选择与草稿保持，在原 1500ms 内恢复，观测 248ms/228ms，33 次 API 均为授权 GET。真实独立核心/代理/浏览器/附加 Electron 通过，浏览器实际断连期间原核心仍可达，恢复观测 44ms。开发资产与包内 JRE/Jar/asar Web 的实际核心/Worker/原生 shell 终端各七组通过，每轮六次本地 HTTP 模型夹具调用；CLONE/WORKTREE 恢复保留原进程、出生时间、epoch、排空游标与单次手工效果，只读取原 GET。真实开发与 Windows 发行桌面预览各十组通过，各三次完整启动、12 条原身份停止核对；新增期限记录全部在原期限内完成。

五次实机检查均使用非输入测试桌面，输入桌面保持 Default、句柄关闭，五份历史报告和44张截图恢复原字节；完整 UI 的历史报告也恢复指定原字节。最终安装器157,726,527字节，SHA-256 `925146e1bd6c073e826491115f938c20353be645cd1f9294f8f7e8812019de6c`，NotSigned，安装/卸载未重测。Java 本轮未修改，核心沿用增量 Jar，不作为新完成的本机完整核心构建。准确范围和原失败见[最终本机回执](./qa/alpha22-terminal-recovery-win32.json)；真实 Java API 仍为 `no-store`，操作系统休眠/网卡切换、外部 OAuth、远程转发与长期负载继续验收。

准确 `b3216d36683e3870606c5e69c2011d0c064b82fd` 的 [run44270470881](https://github.com/lihe-he/multi-agent/actions/runs/44270470881) 已终态 cancelled。Windows/Ubuntu job 完整成功，原日志分别确认核心 563 项/8 与 11 条条件跳过、零失败/错误，生产 UI 236 项、实际开发/发行终端各五组及开发/发行预览各十组通过；两端整包 artifact 本次未下载核验。macOS 整包 170,710,876 字节的 GitHub SHA-256 已匹配，46 套 XML 确认核心 563 项/11 条跳过、零失败/错误，UI 236 项和实际终端五组的源码、产物及时间对应已核对。预览只完成原日志中的八组，站点清理后无新记录；GitHub check 注释明确超过 1h15m0s 后取消，后续恢复/独立入口/发行步骤跳过。原截图和第一次重启已完成，具体未返回调用仍未归因。详见[终态证据](./qa/alpha22-connection-ci-final-b3216d3.json)。

本机增量 Jar 与该 macOS CI Jar 的 162 个生产 class、全部 178 份 class/资源文件和 36 份依赖逐项原字节相同。此比较不等于重新完成本机完整核心构建；Java 本轮未修改，最新整个提交仍须自己的三平台 CI。

## 0.2.0-alpha.21 会话网页预览

F05 已增加本机开发桌面预览：窄IPC与原生WebContentsView、核心/项目/会话/代次分区、每会话端口授权、多标签与活动选择、脱敏URL持久化、真实登录恢复、站点清理、代次账本及撤权销毁。工作台弹窗和任务详情暂停原生页面，独立Web明确能力边界。协议见[会话预览约定](./preview-contract.md)，固定来源与原失败见[预览研究](./research/previews-2026-11-17.md)。

| 检查 | 准确结果与范围 |
| --- | --- |
| 核心配置与完整回归 | Java21定向PreviewCatalogTest 8/8通过，涵盖重启、项目归属、关闭会话、旧版本、并发、端口撤销、URL脱敏和回环表达。当前完整verify为45套/555项，545通过、10条件跳过、零失败或错误，41分22秒，源码摘要保持；增量编译并重新打包，未声称clean构建。最终Jar SHA-256为`0d7fb612133569d6165551306cd9be8a9376a5782347e122ae647b8814fe903f`。见[完整核心](./qa/alpha21-core-build-win32.json) |
| Electron策略与宿主 | 21/21通过，覆盖管理端口、回环绑定、危险URL、窄IPC、原范围动作、回调一次加载、活动标签、撤权、代次与清理失败 |
| 完整生产UI | 冻结当前dist的229/229通过，零失败/跳过/重试；保留原226项并新增3项预览用例，源码/产物摘要保持，44张历史截图恢复原字节。见[完整UI](./qa/ui-production-win32.json) |
| 实际开发桌面 | 当前main/preload、生产Web和alpha.21 Jar九组通过：可见原生页面、登录回调一次加载、弹窗暂停恢复、无Node/管理桥接、项目/会话隔离、多标签、完整桌面/核心/Worker退出后HttpOnly Cookie与localStorage恢复、站点清理、重启后旧代次账本和Cookie清理、撤权销毁；原PID/出生停止独立核验。见[真实预览](./qa/preview-native-win32.json)。使用本地HTTP登录夹具，外部OAuth与发行包另验 |
| Windows发行预览 | 实际alpha.21解包发行程序九组通过，包内Jar与本机最终Jar摘要一致，31份桌面/Web文件、207份JRE文件逐项核对；PATH无外部Java/Node，三次完整启动及12个桌面/核心/Worker原PID/出生停止核验。独立非输入Windows测试桌面复验通过，输入桌面保持Default。安装器157,724,967字节，SHA-256 `0917e9cff3fe84b377b72c664f5dc7946e80692a1ec44fe6509d28690605a291`，NotSigned，安装/卸载本轮未重测。见[发行预览](./qa/alpha21-packaged-preview-validation-win32.json) |
| Java注释与版本 | 109份Java词法审计，370条原注释保持，5条新增Javadoc为标准多行；根/Web npm声明与Maven统一0.2.0-alpha.21 |
| 前版CI | 准确提交c6360ac的[run44049918025](https://github.com/lihe-he/multi-agent/actions/runs/44049918025)终态failure；Ubuntu成功，Windows长路径WORKTREE准备报`$GIT_DIR too big`，macOS检查点UI在任务入口点击超时。三份原日志及Ubuntu/macOS整包artifact大小和digest已核对，Windows缺少一段，原下载失败保留，本轮本机通过不改变前版CI失败 |

生产提交`3c70a083141a70c9aadd0fc229980028ccab7edc`的[run44082980225](https://github.com/lihe-he/multi-agent/actions/runs/44082980225)终态failure。GitHub元数据及三份原日志显示Ubuntu、macOS整条成功，两端555核心/10条件跳过、UI229及实际开发预览九组通过；Windows整包67,231,380字节的SHA-256已匹配GitHub digest，45套XML确认555核心/8条件跳过、零失败或错误，协议原回执前28项通过，最后取消夹具在原30秒内未观测到延迟模型请求。原工具未保存该任务状态、队列、核心数据库和完整现场，准确原因未确定；后续本机成功不改写远端失败。POSIX证据ZIP继续收集，不以日志结论代替整包核验。见[原CI失败回执](./qa/alpha21-ci-original-failure.json)。

跟进增强验收工具：取消等待保留原30秒期限，逐变化保存任务与原执行摘要，失败时保存队列、操作、模型请求、Worker租约和事件；CI保存独立核心日志、SQLite与原始Git夹具。取消对象明确匹配带SMOKE_DELAY的准确请求，原固定1.5秒响应改为持有至取消请求返回，新增断言确认取消时该响应仍在途。相同最终Jar完整协议29/29通过，零新增后续模型请求；此前仅加诊断的29项成功另存。见[准确在途响应回执](./qa/alpha21-protocol-held-response-win32.json)与[初次诊断回执](./qa/alpha21-protocol-diagnostics-win32.json)。本轮未改核心、桌面或Web产品代码，最新工具提交仍需完整三端CI。

更新后的同一预览工具另行复验开发入口九组通过，12个原身份停止，独立非输入Windows测试桌面保持；原开发与协议历史报告恢复原字节，本次结果单独保存。见[开发入口跟进](./qa/alpha21-preview-tools-followup-win32.json)。依赖/打包/版本/连接守卫21/21、工具语法与声明版本校验通过。

当前保留：远程执行节点端口转发、外部OAuth矩阵、三端发行预览、安装器生命周期、跨平台最终CI与长期存储/网络负载。端口授权不证明服务PID，URL路径/标题仍会保存；撤权按主动核验与一秒轮询检测，不能撤销已发到服务端的效果。

### Windows worktree 路径修复跟进（2026-11-18）

工具提交 `854bb6b8c5dbd5a7187b89ad3eb0c76ef1cd3d60` 的 [run44100293698](https://github.com/lihe-he/multi-agent/actions/runs/44100293698) 第二次运行已结束：Ubuntu/macOS job 成功，Windows 在核心测试步骤失败。原 Windows 现场中的 worktree `.git` 路径为 221 个 UTF-8 字节，触发 Git for Windows 的 `PATH_MAX - 40` 显式 `GIT_DIR` 检查。固定版本的开源源码与本机复现见[路径研究](./research/worktree-longpaths-2026-11-17.md)。

Windows 创建改为先登记同一锁定 detached worktree，再在目标目录执行固定 SHA 的检出；其他平台沿用原命令。PREPARED 意图仍先保存，只有检出、源状态与实际归属检查完成才写 READY，中断现场不自动重放。新增用例跨过 220 字节门槛，同时核对 READY 原字节复用、独立审查副本及源 HEAD/refs/index/config 保全；原三种长对象路径用例保留。

历史专项 XML 的四项全部通过，XML 与详细现场的摘要已重新核验，见[专项回执](./qa/alpha21-worktree-longpath-regression-win32.json)。随后完整核心回归被中断，且启动后的长路径测试源码有变化，因此不能将旧专项或这次未完成运行作为完整回归通过。11 月 18 日按当时源码重新完成完整 `mvn verify`：556 项、0 失败、0 错误、10 条条件跳过，源码摘要保持，Jar SHA-256 为 `bb869dd2c009b912e1a7f4494afeb1a552c26f47872874ce996ecb4f0456634e`，见[历史核心回执](./qa/alpha21-worktree-core-build-win32.json)。该回执从原始运行目录恢复，45 套 XML 摘要重新核验；其源码清单早于后续 PID 索引改动，不能代表最新源码。旧发行包仍对应修复前核心。三份受改 Java 文件保留 74 条原注释，两条新增 Javadoc 为标准多行。准确范围见[修复回执](./qa/alpha21-worktree-longpath-fix-win32.json)。

随后准确提交 `6205a295557ab353bc4b7136c772f2091143dd8c` 的三端 CI 中，Ubuntu 与 Windows job 全部成功；Windows 核心、协议、UI、工作区、发行预览及内置 Java 入口均通过。macOS 在 `NativePtySessionTest.stoppingARealForegroundChildWaitsForItsOriginalBirthAndTheOutputReader` 失败：同一后代 PID 的出生时间先可读、后一次枚举暂时为空，原实现把重复空值当作枚举失败并返回 UNKNOWN；原始日志和 10,055,504 字节证据包摘要已核对，见[macOS 失败回执](./qa/alpha22-macos-pty-ci-failure.json)。`3504476` 已修复该重复观察处理，未知新 PID 仍保持 UNKNOWN。

包含上述修复的准确提交 `53e6070cb5e6e70b51aa6293418cd0850e0295d6` 在 [run44233907633](https://github.com/lihe-he/multi-agent/actions/runs/44233907633) 中 Ubuntu、Windows 整条成功，macOS 核心成功，但 UI 229 项中 1 项失败、228 项通过：`checkpoints.spec.ts:57` 在 `workspaces.ts:85` 点击“固定启动现场的任务”超过原 30 秒期限。源码、构建源码与资产摘要保持；尚无证据将该 UI 超时归因于 Java/PT​​Y 改动，见[跟进 CI 回执](./qa/alpha22-post-fix-ci.json)。

本次将已验证出生时间改为显式 PID 索引，并增加确定性测试覆盖首次空值、已验证 PID 的空值重复、不同未知 PID 与同 PID 新出生时间。Windows 定向回归 30 项、0 失败、0 错误、1 条条件跳过，源码摘要保持，见[PID 索引定向回执](./qa/alpha22-pid-index-targeted-win32.json)。从 `854bb6b` 基线审计五份受改 Java 文件，94 条原注释保持，3 条新增 Javadoc 均为标准多行。最新提交的完整核心及三端验收以对应 CI 为准。

跟进审查补回原有空身份占位清理：首次空值后读到可靠出生时间时，从收尾集合移除同 PID 的空身份记录，防止旧占位影响停止核验；此前枚举失败标记仍保留。修改后再次完成同样 30 项定向回归与注释审计，见[最终定向回执](./qa/alpha22-pid-index-followup-win32.json)。

`34fff04` 的 [run44242815474](https://github.com/lihe-he/multi-agent/actions/runs/44242815474) 中，macOS 原生 PTY 11 项通过，核心共 557 项中另有 1 项失败：实时终端重复读取将增长的 `publishedEnd`（234→242）也作为不可变响应比较。两次原字节、摘要和段身份相同。测试改为仅对发布末尾断言单调不减，其余响应继续全量相等校验；本机 CLONE/WORKTREE 两项真实集成路径通过。六份 Java 文件保留 97 条原注释。见[原失败与定向复验](./qa/alpha22-terminal-read-regression-win32.json)和[固定版本进程研究](./research/process-identities-2026-11-18.md)。该失败运行不能作为三端成功验收。

包含输出测试修正的 [run44244487383](https://github.com/lihe-he/multi-agent/actions/runs/44244487383) 已终态：Ubuntu 完整成功；macOS 核心与协议成功、UI 228/229 通过，剩余一项在 diff-view 测试共用任务入口复现初始化 `signal timed out`；Windows 核心成功，协议取消场景未到达延迟模型夹具请求，任务/模型操作进入 UNKNOWN，其他后续步骤跳过。三端核心通过不等于完整工作流验收。macOS 两轮原始 trace 都记录 workbench 配置 HTTP 200、没有 `/api/state` 请求；原因尚未确定，未放宽初始化超时。Windows 原事件记录 `MODEL_REQUEST` 后收到 UNKNOWN，夹具没有对应请求；详细原因尚未确定，未增添重试。双平台日志和 artifact SHA-256 已核验，证据见[CI 终态回执](./qa/alpha22-ci-final-7f4c192.json)。

本轮汇总见[预览验证回执](./qa/alpha21-preview-validation-win32.json)。[原生页面截图](./qa/alpha21-native-preview.png)与[工作台外壳截图](./qa/alpha21-workbench-chrome.png)分别捕获，后者不包含独立原生视图的合成画面。

## 0.2.0-alpha.20 开发迭代

按 F01/F12 增加任务实际隔离目录中的交互终端。启动与持久根、写入意图同事务保存，原 Worker 保持完整调用与锁；多个查看者和一个显式控制者分离。输入/resize/停止记录原意图、派发、一次原生授权和 ACK，丢失回执只核对原动作，禁止重放。原始字节先持久保存再发布 SQLite 引用，UTF-8/ANSI 与实际尺寸由 xterm 排空回调和测量核对。停止后任务暂停并重新验证/审查，撤权或回执缺失保留 UNKNOWN。使用和导出边界见[任务终端协议](./terminal-contract.md)，来源与原失败见[终端研究](./research/terminals-2026-11-16.md)。

| 检查 | 当前准确状态 |
| --- | --- |
| 原生产核心构建 | 原 main 的 clean verify 完整执行43套/542项，529通过、10条件跳过、3失败，源码保持；未生成最终Jar。两项原团队60秒根收尾超时和一项20秒子请求未到达分别保存，临时现场缺口保留。原完整构建的1133份native夹具文件、两处输出发布边界、构造器对象返回丢失及48原身份停止独立核对；子集通过不改变整套失败。见[原构建失败](./qa/alpha20-production-core-original-team-failure-win32.json) |
| 当前核心跟进 | 完整Windows原生快照复用PID与出生事实，读取失败保留原系统枚举回退，停止仍核验原句柄。新增3项身份/刷新/不可读取边界及原3项团队用例均通过；定向29项为28通过/1原有条件跳过，原时限、预算、两份旧用例源码及载体2/2保持。临时汇总器零跳过误判另存，按原XML独立核对，实际JFR启动核验。见[定向跟进](./qa/alpha20-native-snapshot-team-repair-win32.json)。新完整clean verify为44套/545项，535通过/10条件跳过，零失败或错误，33分钟；源码前后摘要保持。最终Jar 44,336,302字节，SHA-256 `66d0a60fe86afa9e3a0eef86ab44412ed7a9b4d2eb59950a911d871f029e96fa`，160个class、16份资源、36份依赖与24份native逐项核对。Spring Boot内嵌工具Jar按原打包插件内实际字节核对，审计器两次定位错误保留。见[完整核心](./qa/alpha20-core-build-win32.json) |
| 生产 Web 与 UI | 独立干净 tsc/Vite 构建通过，20 个产物文件，13 份 third-party 资源逐项核对。自有随机端口、冻结生产 dist 的完整 UI 226/226，0跳过/失败/重试，261秒，源码与产物摘要保持；原196项与新增30项保留，44张历史截图另存本次结果后恢复原字节。见[生产 UI](./qa/ui-production-win32.json) |
| 三项原边界 | 输出提交前丢失、提交后ACK丢失、原生对象未交还三项定向全部通过；独立核对195原文件、原SQLite与游标、一次实际shell及8原身份停止。输出 UNKNOWN 不补造引用，构造器产品回执 PID 0/出生空/清理未确认；此为受控夹具边界，未推断任意上游内部失败覆盖 |
| 来源与许可 | 36份固定参考/许可证/NOTICE按原字节、SHA-256和Git blob核对；main xterm安装170份原npm字节，160份源绑定固定blob。pty4j原发布Jar及24份native、私有ConPTY class ABI、sources.jar与13份当前资源核对；实际native build commit与上游xterm bundle可复现构建缺口保留。见[正式来源清单](./research/terminal-sources-2026-11-16.json) |
| 原真实 UI 失败 | 计划等待、显示等待、第三条实际焦点报告、导出409及撤权UNKNOWN等待分别保留。最后两份461原文件独立核对；停止终端不等于根已结束，撤权不补造完整终端回执。后续暂存成功不回写原失败 |
| Java与历史 | 当前106份Java词法审计保留304原注释及顺序，64新增Javadoc均为标准多行；原RuntimeIntegrationTest与TeamExecutionTest源码、断言、时限和预算保持。旧alpha.19生产成功与文档CI失败回执独立保存 |
| 最终运行与发行 | 相同最终Jar的HTTP4、Web/native5、恢复11、派发13、工作区15、写入22、文件版本9、差异14、检查点16、协议29、完整UI226及守卫21均通过。独立浏览器/附加桌面、开发和发行主题12及侧栏10、完整重开、发行启动及包内JRE锁探针通过；四项原生桌面入口使用非输入测试桌面。本轮实际包内Jar/JRE/asar终端5项通过，PATH没有外部Java/Node，原人工输入、完整输出ZIP和撤权UNKNOWN分别核对。ASAR读取首轮因Windows路径分隔符失败，原回执保留，两处测试工具路径改用原生join；产品字节不变。安装包157,698,500字节，SHA-256 `fa37c2dcfaeea71de4d2d47df487514bd0a0a7099ecfb06f9e0fb3dff3913dd3`，实际NotSigned，完整安装/卸载本轮未重测。见[18步本机验证](./qa/alpha20-validation-win32.json)与[包内终端](./qa/terminals-native-ui-packaged-win32.json) |
| 首次三端CI与跟进 | `96d9edb` 的 [run 43995189833](https://github.com/lihe-he/multi-agent/actions/runs/43995189833) 三端核心失败，均545项：Windows532通过/8条件跳过/5失败，macOS533/10/2，Ubuntu534/10/1；没有生成本轮最终Jar。三份实际证据ZIP按GitHub大小/digest、44套原XML和两组native现场逐字节核对，见[原CI失败](./qa/alpha20-ci-first-failure.json)。POSIX尺寸文件创建早于写完，原保留文件最终均为37×101；macOS原第138行实际存在，行尾为CR/CR/LF。Windows长路径夹具混合stderr和stdout，另两项原PowerShell启动/执行等待原因仍UNKNOWN。跟进等待原命令完成标记、逐行验证完整编号且只忽略行尾CR、分别保存Git两流及原退出码；增加停止前原子进程和阶段标记诊断，原时限、预算及全部旧注释保持。本机终端20项、长路径3项、诊断10项均通过，1135原native文件及48原身份停止核对；产品78份核心输入未变。见[本机跟进](./qa/alpha20-ci-portability-followup-win32.json)，修订提交的整套三端CI仍待验收 |

第二轮提交`1d33e95`的[run 44002160511](https://github.com/lihe-he/multi-agent/actions/runs/44002160511)终态failure。三端均完整执行44套/545项：Windows535通过/8条件跳过/2失败，macOS与Ubuntu各535通过/10条件跳过/零核心失败。三份实际证据ZIP、原日志、XML、native字节与实际UI trace按整包digest和内部摘要独立核对，见[第二轮原CI失败](./qa/alpha20-ci-second-failure.json)。Windows仅余两项15/10秒原PowerShell等待，已写入命令进入标记，事实就绪/目录证明未产生，原子进程分别耗CPU约13.11/10.06秒；准确内部CPU栈未保存。macOS完整UI225通过/1失败，第三次输出响应在原请求计数失败后3.788ms返回。Ubuntu完整UI226通过，真实HTTP前三项通过，强杀独立探针`stopRequested`为true，`originalStopped`为false；随后原核心SIGKILL与全部原身份停止可核验，原探针完整返回值与准确OS状态缺失，未进入重启验证阶段。

跟进仅修改夹具与验收工具：Windows直接读取.NET实际进程目录/控制台事实并构造JSON，避免上述PowerShell命令入口；macOS重载先等待原输出排空，再保留准确三次读取、一次输入及零新shell断言；强杀核心异步执行原独立探针，使Node父进程可以处理子进程退出，原5秒停止核对和PID/出生代码保持。相同产品78份核心输入和Web产物未变，本机原生10/10、完整生产UI226/226、真实HTTP与崩溃恢复4/4通过，0重试/跳过；Java106份/370原注释保持，新增Javadoc0。原545项本机构建没有执行后来的测试源码，定向与完整UI结果分别绑定准确源码。见[本机执行跟进](./qa/alpha20-ci-execution-followup-win32.json)，新提交整套三端CI仍待验收。

第三轮提交`fec42fa`的[run 44011006549](https://github.com/lihe-he/multi-agent/actions/runs/44011006549)终态failure。Windows完整545项为534通过/8条件跳过/1失败/2错误，三处均为Git差异比较未完整收尾；原异常未保存具体状态、退出码和流/后代事实，准确原因仍UNKNOWN。macOS与Ubuntu核心各535通过/10条件跳过、完整UI各226通过；macOS真实终端HTTP读取到刚创建但尚未写完的尺寸文件，保留文件最终为`37 101\n`；Ubuntu真实HTTP4项通过，真实终端UI人工输入各一次ACK，但摘要预期使用LF，实际xterm输入为CR。三份原ZIP大小/digest、44套XML、Windows三份完整失败现场及POSIX原请求字节独立核验，见[第三轮原CI失败](./qa/alpha20-ci-third-failure.json)。

本机独立探针确认另一处相关产品缺陷：相同原子进程自然收尾时，父进程退出0得到SUCCEEDED，退出1却提前停止后代并返回UNKNOWN。现让非零退出也使用原有最多3秒、同PID/出生身份的等待，仍保留取消、超时、不完整输出和未确认后代的UNKNOWN边界。差异异常补记status、exitCode和outputComplete，接受条件保持。原RuntimeIntegrationTest用例名称、断言、时限与预算保留，新增退出1/37两个参数实例；首次定向38项因PowerShell把37映射成1而有1失败，夹具显式返回原退出码后的5项定向全部通过，两个原回执分别保存。本机探针不能证明远端原差异失败的精确原因。

POSIX终端尺寸夹具改为同目录临时文件写完后由原`mv`发布，最小PATH包含`mv`；UI命令摘要按实际CR计算，HTTP仍按LF。Git Bash中延迟分段输出的命令体检查核对了原子发布及两种准确换行字节；实际macOS/Linux PTY仍待新提交CI。新完整核心`clean verify`为44套/547项，537通过/10条件跳过、零失败或错误，40分56秒，全部当前核心输入摘要保持，原545项保留。新Jar 44,336,382字节，SHA-256 `d24dc14969c84d9425b6646cb683f55c1f3338bf28a0e350efaf18d733f81249`；160个class、16份资源、36份依赖、24份native和13份许可资源逐项核对，1,164份原native夹具及48原身份停止独立核验。

新Jar首轮HTTP在Unicode输出先到、环境事实文件尚未产生时ENOENT；夹具改为事实写完后再发布标记，尺寸和崩溃子PID文件写完后原子发布。首轮真实UI又因较长尺寸命令回显将标记挤出重载后的可访问视口而失败，后将真实Console尺寸测量移入同一夹具`size`分支，用短命令调用，保留原重开/重载、尺寸、输入摘要及一次效果断言。两次原失败和原进程停止分别保存。最终准确夹具的HTTP4、真实Web/native5、差异14和协议29均通过，原UNKNOWN、预算、完整ZIP和零重放保持；原Web生产资产未变，本轮没有重复完整226项本机UI。Java106份/370条原注释保持，新增Javadoc0。见[本机收尾跟进](./qa/alpha20-ci-settlement-followup-win32.json)。原三轮CI失败、旧545项Jar和旧发行物保持；新提交的完整三端核心、UI和包内JRE验收待运行，不能以本机成功代替。

第四轮准确提交`d8846e5`的[run 44037048478](https://github.com/lihe-he/multi-agent/actions/runs/44037048478)终态failure：Ubuntu与macOS job成功，Windows在547项核心、实际Jar的HTTP终端、包内JRE步骤之前，于原20秒CLONE Unicode输出边界失败。Windows artifact 134,911,394字节，整包 SHA-256 与GitHub digest一致；内部44套/547项为539通过、8条件跳过、0失败/错误。原手工计数为1，保留输出515字节且无中文目标，环境JSON不存在；脚本停滞的精确PowerShell内部原因仍UNKNOWN。新夹具以追加方式留下`COUNT`、`FACTS`、`MARKER`、`MARKUP`诊断，并保持事实JSON原子发布。Windows PowerShell 5 的HTTP/UI两类脚本各以四种环境变量全有/全无运行，共4/4通过；同一SHA-256 `d24dc14969c84d9425b6646cb683f55c1f3338bf28a0e350efaf18d733f81249`的真实Jar HTTP4项及生产Web/native5项通过，源、Jar、Web资产及原进程停止核验保持。失败artifact、修订前两个tracked QA版本和修订后两份本机原始报告均分别保存。新的完整三端CI仍待准确提交验收。见[第四轮原始失败](./qa/alpha20-ci-fourth-failure.json)与[夹具跟进](./qa/alpha20-ci-fourth-fixture-followup-win32.json)。

API/Worker帧、文件日志和检查点协议分别保持1、2、1，新增终端协议1，SQLite schema为10。原项目逐文件/代码块局部采纳、项目会话与远程终端、完整workflow/备份及其余 F01–F21 / M0–M3 条件继续实施，完整项目目标未完成。

## 0.2.0-alpha.19 开发迭代

按F04增加实际隔离目录的文件/index检查点、稳定历史游标、独立撤销预览与原Worker文件恢复。根就绪、阶段开始/结束及原成功工具分别保存完整归档引用；确认时重新核对当前文件、HEAD/index、原准备归属和根写入租约，将原预览与新根尝试同事务排队。受影响的后续修改阻止撤销，未参与路径保留；成功后任务暂停，旧验证、审查、运行及预算保留，新现场等待重新验证。具体保存、权限、恢复与完整ZIP边界见[检查点协议](./checkpoint-contract.md)，22份固定OpenCode/Git来源、原失败和派生证据见[检查点研究](./research/checkpoints-2026-11-15.md)。

文件操作回执、SQLite确认与本地进度分别保存，已领取撤销在核心失联或发布故障后保持UNKNOWN并禁止重放。导出收齐原目标、来源、预览、结果及日志引用的文件和暂存对象，原日志缺失、当前版本与原任务版本不一致分别标明。人工核对原效果后继续沿用重新验证门禁。归档批读取保留有界协议和逐对象Git哈希；单次相同对象发布/读回去重，普通内容指纹合并成员与模式读取并保持原v2版本兼容。

| 检查 | 当前准确状态 |
| --- | --- |
| 干净核心构建 | 最终第7轮 clean verify 34套/447项，439通过/8条件跳过，0失败或错误，28.39分钟，载体2/2；原356项保留。冻结Jar SHA-256 `c912bf2dbbbcf7d3900762ef00a55acd3978923867d87259f4736cb9984ca40e`，138个class、版本资源、原依赖与许可证字节逐项核对，源码前后摘要一致。见[核心构建](./qa/alpha19-core-build-win32.json)。原433项完整失败、443项旧构建、启动前EPERM及第六轮暂停后的11套/149项部分报告分别保留 |
| 最新原边界定向 | 原归属七项全部通过，真实完整计划CLONE/WORKTREE、选择记录改写后的零新归档/回调及一次模型请求分别核对，原CONFIRMED工具和SUCCEEDED模型保持。指纹十项为9通过/1 Windows POSIX条件跳过；两种Git对象格式固定旧版本及各引用长度/限额保全。两个原团队60/20秒边界保持，定向与同源探针范围分别记录 |
| Web与完整UI | Edge与Chromium headless shell完整UI各196/196，无失败、跳过或重试，原162项及新增检查点34项保留。每种浏览器原六主题/两宽度/22视图264次测量及差异12次保持，新增检查点12次，最低实际检查点文字对比度4.899217:1。准确源码、生产Web与原附件逐项核对，见[UI验证](./qa/alpha19-ui-validation-win32.json) |
| 实际撤销与原生命周期 | 冻结普通最终Jar、原Worker、真实CLONE/WORKTREE和生产Web的检查点16项通过，共4任务/32模型请求/3次核心启动。原index、二进制、删除和用户后续文件保全，成功撤销后暂停并重置当前验证。两处SQLite故障保留原APPLIED/ACK/UNKNOWN、完整引用ZIP和原身份；人工核对后旧版本导出409、零重放均核验。原差异14、协议29、恢复11、队列13、工作区15、写入22、文件版本9及独立客户端、开发/发行主题12与侧栏10、发行/内置JRE和守卫21均通过。发行安装器152743998字节、SHA-256 `28554715ec3a6f97d8b2b4240bdb95e63230db0bd51a3ea754912c1391d6b566`，实际NotSigned；四项原生桌面入口均使用独立非输入测试桌面，原时限与预算保持；故障锁断言要求锁仍被持有或独立确认原Worker停止，原失败与源码保留 |
| 性能 | 最终Jar对应的100个不同对象两次完整捕获为9633.4 / 7927.8ms，原顶层Git启动对照220→6 / 220→6，各次完整字节与源HEAD/index核对。同源四文件对象去重的17.69%–24.52%变化与完整JFR分别保留；这些本机测量不替代长期性能验收 |
| 来源与注释 | 22份固定来源逐项核对SHA-256/Git blob，无新增运行时依赖。最新17份受改/12份新增Java词法审计保留原110条注释，67条新增Javadoc均为标准多行；旧审计保留。原RuntimeIntegrationTest行和原侧栏产品/验收源码保持，依赖锁仅更新根版本；生成历史PNG另存后恢复原字节，新增检查点两张保留 |
| CI 夹具跟进 | 原提交 `40e98fa9a1e134ec75608681c5fc654d97f1f474` 的 macOS 核心447项为1失败/1错误/9跳过。原检查点夹具70份文件按上传ZIP逐项核对，已发布READY规范路径；Diff原临时夹具未上传，锁文件消失的参与者和准确时序仍有缺口。现遍历前排除顶层`.git`，保留完整普通文件及HEAD/index/config核对；旧数据目录准备仍使用未解析路径，POSIX旧任务指针使用规范路径，Windows普通短路径兼容保留，新增三种符号目录别名拒绝及实际不可读Git目录检查。两套完整本机回归65项为59通过/6条件跳过，原63项、全部断言/时限及138个生产class保留，原两条Java注释保持、新增一条标准多行Javadoc。见[夹具跟进](./qa/alpha19-ci-fixture-followup-win32.json)。JUnit在Windows停用整个POSIX参数化模板，预期准确提交全套win32为449项、darwin/linux为451项 |
| 并发归档与重启暂停修复 | 原生产类的八个真实CLONE现场首次同时捕获，六个READY、两个因共享`data/checkpoints`创建竞争发生`FileAlreadyExistsException`；原298份夹具文件、六份成功清单及138个原class独立核对。现仅接收并发目录已存在这一异常，仍逐级核对NOFOLLOW目录和规范路径，再同步父目录；不吞掉其他I/O失败。原restart-pause夹具在恢复前先阻塞替换执行器，补核对原PENDING/count0，保留全部原断言与时限。五项定向全部通过，三份受改Java保留原18条注释，新增三条标准多行Javadoc |
| 修复产物复验 | 新clean verify 34套/450项，440通过/10条件跳过，0失败或错误，42:40分钟，源码前后摘要一致；原447项及更早356项均保留。新Jar SHA-256 `048141550c1bf8f9e46dfd39d5bb12f559c4b0d36c2b725e9946da0a7eff5508`，138个生产class中仅归档类改变，原依赖/许可证与资源逐项保持。普通新Jar的检查点16、差异14、协议29、恢复11、队列13、工作区15、写入22、文件版本9均通过；同源新安装器152744012字节、SHA-256 `01922b6904659b7ec921fd89400a1f469044080a63d867e518cdbf03f8e07518`，NotSigned。发行程序禁用外部Java后启动与内置JRE写入通过，守卫21/21；包内核心、全部Web/桌面字节及原进程停止核对。两浏览器原196项对应的UI源码/Web保持，本次运行时修复未重复UI全套。15份被工具更新的历史报告/截图另存后恢复原字节。见[新核心](./qa/alpha19-runtime-repair-core-win32.json)与[修复冻结](./qa/alpha19-runtime-repair-validation-win32.json) |
| 前两条 CI | 原提交`40e98fa9a1e134ec75608681c5fc654d97f1f474`的 [run 43800367811](https://github.com/lihe-he/multi-agent/actions/runs/43800367811) 整条终态failure，Windows与Ubuntu完整成功，macOS核心失败；三端完整日志/ZIP已核对，见[原失败回执](./qa/alpha19-ci-original-failure-receipt.json)。测试夹具跟进`41a5145b8578fb55f5db8b2e31023c8685298d46`的 [run 43805087356](https://github.com/lihe-he/multi-agent/actions/runs/43805087356) 也终态failure，Windows完整成功，Ubuntu/macOS核心失败；三份ZIP digest及失败夹具300份文件核对，见[跟进失败回执](./qa/alpha19-ci-followup-failure-receipt.json)。Ubuntu原团队首次检查点捕获失败，随后另一个父请求屏障失败；macOS还有重开后原撤销已领取的暂停夹具竞争。独立并发复现证明共享目录缺陷，不补造原CI未保存的具体异常参与者和时序。原[本机冻结](./qa/alpha19-validation-win32.json)、失败、UNKNOWN、复制缺口及15秒选择夹具隔离说明保持 |
| 并发归档修复的原 CI | `38155bb14e3eab977d30f2ad4d25603c18e11922`的 [run 43816939938](https://github.com/lihe-he/multi-agent/actions/runs/43816939938) 整条终态failure，三端日志及证据ZIP digest均核对。Windows完整成功，450核心为442通过/8跳过，UI196与原协议、检查点、发行/内置JRE和UNKNOWN历史独立复核；发行附件仅列出，未下载核对。Ubuntu452项为1失败/9跳过，原暂停撤销实际为PAUSED、日志APPLIED、八个文件均已恢复，94份原夹具逐项核对，原生取消的准确到达仍未观测。macOS核心452项零失败/错误、9跳过，UI195通过/1失败；原trace保存focus时按钮disabled。见[原失败回执](./qa/alpha19-per-file-boundary-ci-original-failure-receipt.json) |
| 逐文件撤销授权与键盘修复 | 原RESTORE_CHECKPOINT的每个停止/写入边界同步调用原CHECK_CURRENT，后续文件效果等待核心授权回执；CLONE/WORKTREE新增两项在首个文件后撤回授权，任务、根动作和日志保留UNKNOWN，原模型预算为0、恢复次数为1、旧resume返回409。定向核心25/25，两个导出补丁各有八个路径，其中一个已恢复、七个保持原现场，原Worker PID/出生停止分别核对；临时工作区原文件未另复制，证据范围明确。原暂停/取消断言、时限和预算保持。键盘用例仅在原focus/Enter前等待按钮enabled，Edge与Chromium headless shell各34/34；生产Web字节与原两浏览器196项完整结果保持。两份受改Java的原六条注释保持，新增两条Javadoc为标准多行 |
| 逐文件修复产物复验 | clean verify 34套/452项，442通过/10条件跳过，零失败或错误，45:34分钟，源码摘要保持；原356/447/450项逐项保留。新Jar SHA-256 `7db450e119112484f971c7d2276a1a39a13438cce35484f4598370ef1adf568f`，138个class与编译产物/Jar逐项绑定。相对450项产物，Worker四个class变化，其中两个仅LineNumberTable变化，去除这些属性后的原/新字节完全相同；依赖、许可证和版本保持。普通Jar检查点16、协议29、队列13、恢复11、工作区15、写入22、文件版本9、差异14均通过。原构建器的新安装器152743970字节、SHA-256 `54e988d3ce3166ebf7ae1d4fa17d724f32382a644d678cbb847635d8af0375f6`，NotSigned；发行程序禁用外部Java后的实际启动、内置JRE写入、原进程停止与守卫21/21均通过，包内Jar及全部Web/桌面字节核对。见[新核心](./qa/alpha19-per-file-boundary-repair-core-win32.json)与[完整本机冻结](./qa/alpha19-per-file-boundary-repair-validation-win32.json) |
| 本轮证据与三端 CI | 接受源码206份及12组本机回执保持原字节，绑定准确生产提交 `eb666f4120a45139f56d2d46224a985ea2eefb75` 的 [run 43834820969](https://github.com/lihe-he/multi-agent/actions/runs/43834820969) 三端终态success，三份实际证据ZIP大小/SHA-256均匹配GitHub digest。每端34套，win32 452项/444通过/8条件跳过，darwin 454项/445通过/9条件跳过，linux 454项/445通过/9条件跳过，零失败或错误，载体2/2；Windows停用的符号目录参数容器在POSIX展开三项，原源码完全一致且三项通过，具体映射保存。完整UI196、四项关键修复、CLONE/WORKTREE各一个恢复/七个原路径、原UNKNOWN及Worker停止核对；检查点16、差异14、协议29、恢复11、队列13、工作区15、写入22、文件版本9、发行主题12/侧栏10、独立客户端和内置JRE均通过。[正式成功回执](./qa/alpha19-per-file-boundary-ci-success-receipt.json)另增；原三条CI失败、本机PENDING快照、114份历史文件及证据缺口保持。首次验证器把Windows停用容器按名称直接匹配POSIX展开项而失败，原失败保留，明确映射后核验通过；发行附件仅列出元数据 |
| 文档提交的独立CI失败 | 文档提交 `e06f770` 的 [run 43851324554](https://github.com/lihe-he/multi-agent/actions/runs/43851324554) 终态failure，三份实际ZIP大小及GitHub摘要全部核对。macOS/Linux每端454项/445通过/9条件跳过、UI196及完整实际核验通过；Windows452项/444通过/8条件跳过、UI196、差异14、检查点16、恢复11通过，在队列held根首次模型调用等待处失败。原modelRequest 9ms UNKNOWN/ExecutionException、预算1/派发1，模型服务仅观察前一任务三次调用，未到强杀核心；原26份队列文件、SQLite、原完整pending ZIP与停止记录核对。206份产品接受源码与先前三端成功生产提交完全一致。底层传输cause/message/socket、held工作区与原准确poll缺口保留；上传清理后SQLite与failure-before-cleanup分别记录；历史tracked队列成功报告不计作本步成功。见[独立失败回执](./qa/alpha19-documentation-ci-original-queue-failure-receipt.json)，先前生产成功回执保持原字节 |


API/Worker帧仍为1，SQLite schema为9，文件日志协议仍为2，检查点协议为1。根目录外副执行归档、原项目逐文件/代码块局部采纳、完整workflow和备份、PTY/远程能力及其余F01–F21/M0–M3退出条件继续实施，完整项目目标未完成。

## 0.2.0-alpha.18 开发迭代

按 F04 增加逐文件树、原/新行坐标、上下文与新增/删除高亮。显示内容绑定同次捕获的文件摘要及固定 Git HEAD，对比只读取经摘要核验的拥有副本；全部差异行与省略区间必须还原原/新字节，返回前重查现场版本、HEAD 和合并冲突。二进制、排除、空文件、文件/行数上限分别显示状态，旧文本接口提供经过核验的有界预览。界面使用字面文本、键盘树导航和请求序号/中止，真实 409 清除旧行、刷新保留文件选择。具体约定见[差异协议](./diff-view-contract.md)，十份固定 OpenCode/Git 原来源及各轮失败见[差异研究](./research/file-diff-review-2026-11-14.md)。

完整核心回归发现 Windows 不完整输出路径同步关闭管道会等到原子进程退出，丢失子身份诊断。现由读取线程关闭拥有的流，先保留不完整输出与原子身份并处理原进程停止。原 RuntimeIntegrationTest 源码、断言、常量及预算保持，独立原/候选进程和实际线程栈另行归档，不用诊断重建原完整失败的时间线。

| 检查 | 当前准确状态 |
| --- | --- |
| 干净核心构建 | 第二轮 clean verify 30 套 / 356 项，350 通过 / 6 条件跳过，0 失败或错误，载体 2/2。冻结 Jar SHA-256 `e82eae779857fe0f7e667d5d3f7f2725196edcf7c18d893361ac09afede2990b`，118 个 class、版本资源、未过滤配置及原依赖/许可证字节逐项核对。见[核心构建](./qa/alpha18-core-build-win32.json) |
| 最终 Web 与 UI | Edge 与 Chromium headless shell 完整 UI 各 162/162，无失败、跳过或重试，原 129 项保留，新增差异 33 项。每种浏览器保留原六主题/两宽度/22 视图的 264 次测量，新增差异 12 次；最低实际差异文字对比度 4.718681:1。准确源码、生产 Web 和原附件分别归档，见[UI 验证](./qa/alpha18-ui-validation-win32.json) |
| 真实文件差异 | 冻结普通最终 Jar、原独立 Worker、真实 CLONE/WORKTREE 和生产 Web 的 14/14 通过，十次实际 HTTP 请求、原/新行 2/20、原交付 ZIP、真实限制状态、字面文本、409/刷新选择和 HEAD 门禁均核对。301 个原身份独立确认停止，预览 Git 不在 Worker 账本的覆盖限制保留。见[实际差异](./qa/diff-view-win32.json) |
| 生产首次渲染与真实桌面 | 同一最终 Web 四场景通过。开发与发行的原桌面脚本在各自独立 Windows 测试桌面分别通过主题 12 项、侧栏 10 项及两次完整启动/原身份停止，原断言和时限保持，未切换用户输入桌面。原生最小内容窗口 986×644，侧栏 250px、主内容 720.666687px，320px 保存意图保持。每种入口六个原身份先核验再停止，开发与发行指定截图已查看。隔离前的原拖动超时和第二启动尺寸超时仍各为 UNKNOWN；独立观察器成功、捕获丢失诊断与最终原验收分开记录 |
| 原协议、恢复与独立客户端 | 冻结最终 Jar/Web 的原协议 29、崩溃恢复 11、队列 13、所选工作区 15、整次写入 22 和文件版本 9 项均通过；UNKNOWN、原请求/执行编号、READY 与预算保全、零重放和原进程停止分别核对。文件版本共 28 次原请求、每个 clone/worktree 130 条完整历史与 ZIP，278 个原身份独立确认停止。独立 Web/附加桌面退出保持同一在途请求与 Worker 租约，重连后完成团队与原来源核对 |
| Windows 发行物 | 原 builder 一次成功，安装器 152670556 字节，SHA-256 `07604edcf9418f02040135eb00a52a7b9822694ad2d08bd70239a73b0c22cbd0`。后续签名收集的模块加载失败单独保留，子进程默认模块路径下核验原安装器签名状态 NotSigned；第二份收集不重复 builder。发行程序生命周期、禁用外部 Java 后的原主题/布局及内置 JRE 写入探针均通过，asar 中 Web/桌面与包内核心逐项匹配准确产物。版本/连接/下载守卫 21/21，本轮未重测完整安装/卸载 |
| 来源、注释与冻结 | 十份固定 OpenCode/Git 源码和许可证按 Git blob/SHA-256 核验，无新增运行时依赖，两份依赖锁仅更新根版本。三份受改和三份新增 Java 以词法核验保留原 33 条注释，16 条新增 Javadoc 为标准多行。原 RuntimeIntegrationTest 和原侧栏产品/验收源码保持；15 条最终验收前后准确 Jar/Web/源码摘要一致，完整原现场、两浏览器附件、原成功 builder 与各失败冻结在 `.runtime/alpha18-final-local-qa/`。41 张生成的历史 PNG 另存后恢复原字节，新差异图两张保留，见[本机最终验证](./qa/alpha18-validation-win32.json) |
| CI | 生产提交 `1ead6b29d9532a7d31f89b040bd73fdb6ed4a1b9` 的 [run 43583094529](https://github.com/lihe-he/multi-agent/actions/runs/43583094529) 三端终态 success，三份实际证据 ZIP 大小和 GitHub SHA-256 digest 均核对。每端 30 套 / 356 项、载体 2/2，win32 352通过/4条件跳过，darwin 347通过/9条件跳过，linux 347通过/9条件跳过；完整 UI 162、实际差异 14、生产主题四场景、实际发行主题 12 / 侧栏 10 / 两次完整原启动、文件版本 9 / 原请求 28 / 每个 clone/worktree 130 条完整历史，原协议/恢复/队列/工作区/写入/独立客户端及内置 JRE 均核对。[正式记录](./qa/alpha18-ci-diff-receipt.json)保留条件跳过原因及预览进程覆盖限制；发行物 artifact 仅记录元数据。整条期限 50 分钟 |

API/Worker 帧仍为 1，SQLite schema 仍为 8，文件日志协议仍为 2，新增差异协议为 1。轮次撤销、检查点事务和原项目逐文件/代码块局部采纳继续实施；其余 F01–F21 / M0–M3 的退出条件保持，完整项目目标未完成。

## 0.2.0-alpha.17 开发迭代

按 F01 增加 200–420px 可拖动侧栏，主指针捕获、逐帧预览和松开提交；方向键、Shift、Home/End、Enter 与 Escape 支持完整键盘操作。取消、捕获丢失、失焦、隐藏、窗口变化和卸载恢复已提交布局及原 body 样式。实际容器测量扣除滚动条与预留边缘，为主内容保留 720px；缩窗只限制显示，扩大后恢复保存意图。独立客户端记录保存宽度和收起选择，同源读取最新值，拖动期间延后同步，存储失败保留本窗口意图及提示。外观页可恢复响应式默认值。协议见[侧栏布局约定](./sidebar-layout-contract.md)，固定 OpenCode/W3C 来源及逐轮原结果见[侧栏研究](./research/sidebar-layout-2026-11-14.md)。

实际重开同时发现旧核心版本字面值和收起后连接按钮缺少可访问名称。核心现从单独过滤的 Maven 构建资源读取版本，health/state、MCP 客户端/服务端和任务策略共用；应用配置保持未过滤。根、Web、两份锁文件及 POM 的版本守卫接入构建和 CI。连接按钮按原状态提供稳定名称。原主题桌面 12 项继续保留，新增侧栏 10 项独立计数。

| 检查 | 当前准确状态 |
| --- | --- |
| 干净核心构建 | 最终第三轮 clean verify 29 套 / 324 项，320 通过 / 4 条件跳过，0 失败或错误，全部载体 2 / 2。Jar SHA-256 `cd19e194627d82d758ac14252f1bc9b89a6ead9de801c55e71eb59215fd6cc85`，112 个 class 与本次原编译逐项对应，过滤版本和未过滤配置均核对。准确源码、类和报告在 `.runtime/alpha17-final-core-evidence-v3/`，正式结果见[核心构建](./qa/alpha17-core-build-win32.json) |
| 最终 Web 与 UI | 缩窗竞态修订的生产构建通过，Edge 与 Chromium headless shell 完整 UI 各 129 / 129，无失败、跳过或重试；原 127 项保留，新增两个事件顺序回归，侧栏共 23 项。每种浏览器六主题 / 两种宽度 / 22 视图均有 264 次实际颜色与溢出测量；分隔器最低左侧 7.694:1、右侧 11.448:1。986px 视口和预留边缘下实际容器 956px、侧栏 236px、主内容 720px，420px 保存意图保留。准确源码、Web 和各次附件在 `.runtime/alpha17-layout-ui-repaired-{edge|chromium-shell}-full/`，原 127 项归档保留，见[UI 验证](./qa/alpha17-ui-validation-win32.json) |
| 生产首次渲染 | 相同最终 Web 的四场景通过，保留 React 入口阻塞时的主题恢复、系统变化、读取受阻、配额失败和页面恢复检查；首次存储受阻定位冲突仍单独保留。报告见[生产 Web](./qa/themes-web-win32.json) |
| 真实开发与发行桌面 | 两种入口分别 12 项原主题与 10 项侧栏通过，各在同一独立用户目录完整启动两次。指针仅松开保存、Escape、拖动中重载、320px 与收起选择在完整重开后恢复、键盘展开、缩窗与扩大及默认恢复均核对。实际最小内容窗口 986×644，侧栏 250px、主内容 720.666687px，保存意图仍为 320px。每种入口六个原桌面/核心/Worker 身份先存活核验再停止，第二轮另核验两条历史身份；发行目录禁用外部 Java。开发与发行最终截图已查看，见[开发侧栏](./qa/sidebar-desktop-win32.json)和[发行侧栏](./qa/sidebar-packaged-win32.json) |
| 原协议与恢复 | 相同最终 Jar 的协议 29、崩溃恢复 11、派发 13、所选工作区 15、整次根写入 22 和文件版本 9 项通过。文件版本共 28 次原请求、每个 clone/worktree 130 条完整历史及 ZIP、独立审查和跨任务隔离均核对，502 条原身份独立确认停止。独立浏览器/附加桌面的客户端退出保留在途请求、租约及预算，原 UNKNOWN、READY 与零重放保留 |
| 来源、注释与产物 | 五份固定 OpenCode 源码及 MIT 按 Git blob / SHA-256 核验，W3C 原 HTML 摘要保留，无新增运行时依赖。词法核对排除字符串/字符/文本块，五份受改 Java 的原 16 条注释原文和开头缩进保留，6 条新增 Javadoc 为标准多行；旧正则的 18 段统计及修正前报告保留。原 13 条验收冻结在 `.runtime/alpha17-final-local-qa/`；本次只修改侧栏与其回归，核心源码和 Jar 原字节保持，另有八条最终产物跟进前后摘要一致，asar 内 Web/桌面字节逐项对应。本次生成的 37 张历史 PNG 另存后恢复原字节，当前归档在 `.runtime/alpha17-layout-followup-local-qa/`，原 41 张图及各轮失败继续保留 |
| Windows 发行物 | 修订 Web 重新打包后的生命周期、内置 JRE 锁探针及原身份停止通过，原下载/打包及版本守卫 21 / 21 保留。当前安装器 152642879 字节，SHA-256 `a3cd42ee366da71f1cb36ceb102bb1b00308ccf3e5cd78a27dc0c5c4bec9c2ce`，实际签名状态 NotSigned，完整安装/卸载本轮未重测。原安装器和验收归档保留，本次八条跟进见[布局复验](./qa/alpha17-layout-followup-win32.json)，全部汇总见[alpha.17 验证](./qa/alpha17-validation-win32.json) |
| CI | 生产提交 `71743f6cff18e57f93553ddc8e2897411e339548` 的 [run 43561584652](https://github.com/lihe-he/multi-agent/actions/runs/43561584652) 三端终态 success，三份实际证据 ZIP 大小和 GitHub SHA-256 digest 均核对。每端 29 套 / 324 项、载体 2 / 2，win32 321通过/3条件跳过，darwin 316通过/8条件跳过，linux 316通过/8条件跳过；UI 129、生产主题四场景、实际发行桌面主题 12 项及侧栏 10 项 / 两次完整原启动、320px 与收起恢复、拖动中重载、原生最小窗口、准确 health/state 版本、原进程停止、文件版本 9 项 / 28 次请求及每个 clone/worktree 130 条完整历史、原写入 / 工作区 / 恢复 / 派发 / 协议、独立客户端和包内 JRE 均核对。[正式记录](./qa/alpha17-ci-sidebar-receipt.json)保留条件跳过原因；发行物 artifact 仅记录元数据。整条期限 50 分钟 |

原基线缺少分隔器、首轮浅色背景测量错误、UI/生产主题状态定位冲突、旧 API 版本、首次清理遮住原错、收起后重开超时及 705px 主内容分别保留。第二轮核心 clean verify 为 319 通过 / 1 失败 / 4 条件跳过，子请求在原 20 秒内未到达，尚未执行禁用定义；原临时现场没有此等待点快照且随 JUnit 清理，原因仍为 UNKNOWN。原源码、期限和预算的独立 1 / 1 诊断与最终第三轮成功分开记录；新增代码只在断言失败时保存事实，原业务断言及期限保持。原 323 项初始 Jar、各失败归档和重复参考回执的 EEXIST 记录不回写。

原 CI 三端均未把隐藏分隔器的焦点移交给按钮，macOS/Ubuntu 的拖动取消另将临时 344px 保存而未恢复 215px。延后页面缩窗/观察回调的独立生产 Web 诊断复现两种状态，但没有捕获原 CI 的准确回调顺序。原源码的四项定向为 1 通过 / 3 失败，修订后 4 / 4；原有断言和 5 秒等待保持。松开提交现核对实际视口及可用宽度，CSS 隐藏失焦时移交焦点，已聚焦其他输入时保持用户选择；测量更新放到观察通知后的动画帧，保留原观察器与取消收尾。完整 Chromium 本机启动的 spawn UNKNOWN 和首次诊断对隐藏分隔器的定位超时也单独保留，不计作业务通过。

SQLite 仍为 8，API/Worker 帧仍为 1，文件日志协议仍为 2。PTY/终端重连、真实触控与笔、完整 BFCache、完整历史进程树、远程配对/队列、长期负载和其余 F01–F21 / M0–M3 退出条件继续实施，完整项目目标未完成。

## 0.2.0-alpha.16 开发迭代

按 F10 增加纯白、纸墨、经典暖色、青瓷、墨夜、墨夜蓝六套外观。默认跟随系统，浅色青瓷、深色墨夜；固定选择持久保存，同源标签接受最新偏好。外部脚本在 React 入口到达前恢复主题，生产脚本 CSP 保持 `self`。存储不可用时外观、会话和已验证连接保留内存状态；写入失败后的页面恢复保留未保存选择及提示。核心离线时外观入口仍可使用。固定来源与原失败见[主题研究](./research/themes-2026-11-12.md)。

自审同时修复 MCP stdio 派发前取消绕过关闭的问题。请求/通知的检查、派发与等待统一失败收尾，保留原异常及停止核验错误。原 500000 字节、150ms 取消窗口、3 秒等待和原进程断言完整保留，新请求/通知两项基线均失败，修复后三项定向通过。原失败和独立诊断见[回归证据](./qa/alpha16-regression-evidence-win32.json)。

原生产提交 `a7a939fed65881b5e9816a1a994fe8b42e7b890e` 的三端 CI 在 Windows/macOS 的设置入口点击处失败。跟进修复较矮窗口的侧栏滚动、标签栏自身横向滚动和完整键盘焦点；在 986px/1280px × 640px、空项目/八个项目下验证鼠标、键盘和收起侧栏后的访问。真实桌面另记录默认及声明的 1000×680 最小窗口实际内容尺寸、设置滚入视口、整页宽度和截图。原 CI 未记录尺寸，不把本机复现尺寸作为原 CI 尺寸。具体原失败与最终证据见[布局跟进验证](./qa/alpha16-layout-validation-win32.json)。

| 检查 | 当前准确状态 |
| --- | --- |
| 干净核心构建 | 第二轮 clean verify 28 套、323 项，319 通过 / 4 条件跳过、0 失败或错误，全部载体 2 / 2。Jar SHA-256 `1dc2dc35d8147e403c988d2215c6cc69471dc75f9fc300e782d7e71f40fc9df7`，准确源码、类和报告在 `.runtime/alpha16-final-core-evidence/` |
| 最终 Web 与 UI | 最后布局源码的生产构建通过，完整 UI 106 / 106，无失败或跳过；六主题 × 1440px/430px × 22 视图共 264 次实际颜色与溢出测量，另有四项较矮窗口导航与完整标签焦点回归。侧栏焦点最低 7.69:1，六主题和窄屏最终截图已查看。完整源码、产物和同次原始附件在 `.runtime/alpha16-layout-final-local-qa/`，独立复核见[UI 验证](./qa/alpha16-ui-validation-win32.json) |
| 生产首次渲染 | 实际打包入口阻塞时 React 根仍空，已保存深色、系统深色与背景已应用；四场景通过，包括系统变化、存储被阻止、配额写入失败及页面恢复事件。报告见[生产 Web](./qa/themes-web-win32.json) |
| 实际桌面 | 最后布局产物的 12 / 12 检查通过，同一独立用户目录完整启动两次、六主题与渲染器重载通过；默认及最小窗口设置可访问、整页无横向溢出。六个本轮原身份先核验存活/出生，再确认停止，第二轮另核验两条历史身份。报告见[实际桌面](./qa/themes-desktop-win32.json)。原历史行误判和本轮最小尺寸等待超时分别保留；后者原内容区域为 0×0，独立诊断未复现，原因仍为 UNKNOWN，同源码及原 30 秒等待的完整重跑通过 |
| 原协议与恢复 | 相同最终 Jar 的协议 29、原崩溃恢复 11、派发 13、所选工作区 15、整次根写入 22和文件版本 9 项均通过；原 UNKNOWN、预算、READY、零重放与原 PID/出生停止分别核验，独立浏览器/附加桌面的在途任务和重连通过。文件版本仍为每个 clone/worktree 130 条完整历史与 ZIP、共 28 次原请求 |
| 来源与源码 | 十一份固定 OpenCode/next-themes 源码与原许可证按 Git blob / SHA-256 核验，无新增运行时依赖；原 6 份受改 Java 的 14 条原注释保留，新 Javadoc 为标准多行，Jar 111 个 class 与编译输出逐项对应。本次布局跟进没有修改 core/desktop 源码，八条验证前后 Jar 和最终源码摘要一致，asar 内 Web/桌面字节与当前构建逐项相同；版本/语法/whitespace 已核对 |
| Windows 发行物 | 最后布局源码重新打包，禁用外部 Java 后的生命周期、真实六主题/完整退出重开 12 项、最小窗口导航和包内 JRE 实际锁探针通过。原 17 项下载/连接守卫源码及通过报告保留；当前安装包 152638855 字节，SHA-256 `061380a862d262af76597e35a936fb23364d3d2f285c9c415565d44917fd09f3`，实际签名测量为 NotSigned，完整安装/卸载本轮未重测。原 13 条验收冻结不回写，本次布局跟进八条产物核对步骤均退出 0，原失败继续保留。正式汇总见[alpha.16 本机验证](./qa/alpha16-validation-win32.json) |
| CI | 生产提交 `045f72b913370e5249508c140226e66e630bdd99` 的 [run 43177701330](https://github.com/lihe-he/multi-agent/actions/runs/43177701330) 三端终态success，三份实际证据ZIP大小和GitHub digest均核对。每端28套/323项、载体2 / 2，win32 320通过/3条件跳过，darwin 315通过/8条件跳过，linux 315通过/8条件跳过；UI106、生产首次渲染四场景与实际发行桌面12项/完整重开、默认及最小窗口实际尺寸/设置滚动/整页宽度、文件版本9项/28次原请求、各130条完整历史/ZIP、独立审查读取及跨任务隔离、原写入/工作区/恢复/派发/协议、独立客户端和包内JRE均核对。原PID/出生停止与准确源码/Jar/Web/config保留，[正式记录](./qa/alpha16-ci-themes-receipt.json)包含原条件跳过原因；发行物artifact只保存元数据。整条期限50分钟 |

开发桌面首轮主题与重载通过，第二轮对保留的历史 Worker 误用本轮存活断言而失败。原 SQLite 的只读核验把两条 Worker 行分别对应到两轮已核验的原 PID/出生；修订后历史身份必须已由前轮核验存活并确认停止，本轮新身份仍保留原存活及停止断言。原 25 秒关闭保护保留，原失败、实际 Jar/Web、用户数据与源码没有改写。核心首轮 321 项中的原失败、10 次原类诊断中的真实复现、焦点对比不足及配额恢复失败分别保留；最终成功不代替原失败事实。

SQLite 仍为 8，API/Worker 帧仍为 1，文件日志协议仍为 2。F10 的局部验收不能代替其余 F01–F21、完整历史进程树、远程配对、长期负载和 M0–M3 退出条件，完整项目目标仍在实施。

根写入首轮 22 项业务和第一次 1,407 条独立停止检查通过，但 finally 第二次检查有两条历史身份缺少当前出生，整条命令退出 1。原 CIM 保存 PID 23960 的后续出生，但枚举/元数据的准确时间窗口不能重建，原因仍为 UNKNOWN。完整原报告、数据、源码、Jar/Web 与失败回执在 `.runtime/alpha16-workspace-writes-failure1/`。使用原编译探针的只读补核对确认原 1,407 条身份均停止，未发出终止请求；随后同一源码、产物、期限和断言的整条重跑退出 0，原 22 项和最终清理通过。后续成功不回写首轮失败。

文件版本首轮 clone 的冲突保护、原请求关联和 130 条完整 ZIP 通过；下一次 worktree 创建请求超过原 15 秒后退出 1。原只读 SQLite 确认该任务随后才保存为 DRAFT，模型调用 0，失败清理 84 条原身份均停止。完整原现场在 `.runtime/alpha16-file-versions-failure1/`。带请求计时的独立诊断使用原源码和原 AbortSignal，三次创建在 15 秒内并完成 9 项 / 28 次请求，但没有捕获原超时的线程，原因仍为 UNKNOWN。其后普通脚本同一产物、源码、预算与期限的完整验收通过；诊断与最终普通验收分开记录，原失败不回写。

## 0.2.0-alpha.15 开发迭代

按 F03/F12/F16 与计划书9.4–9.6、18.1，增加完整已读文本版本保护、有界二进制检查、原请求关联的文件历史和完整根/副Agent导出。协议见[文件版本约定](./file-version-contract.md)，固定开源与逐轮失败见[文件版本研究](./research/file-versions-2026-11-11.md)。

| 检查 | 当前准确状态 |
| --- | --- |
| 干净核心构建 | 最终clean verify成功：28套/321项，317通过/4条件跳过，0失败/错误，全部报告载体2 / 2。准确Jar 39243784字节、SHA-256 `b7fc97e4fcb0f9316c093fad7a22294ed13561a517487c04036290b210004ea8`，源码/类/完整报告在 `.runtime/alpha15-final-core-evidence/` |
| 版本与完整历史 | 普通最终Jar和原独立Worker的9项、28次实际模型请求通过。CLONE/WORKTREE各9条原请求关联回执及2次冲突，包含真实独立审查读取；分别加入121条明确旧日志后，130条稳定分页/完整ZIP通过，另一任务审查后原历史保持本任务归属。同大小/恢复mtime改动拒绝旧覆盖和删除，重新读取恢复，未解决冲突保留WAITING_INPUT。原身份520项独立确认停止，覆盖仍为OBSERVED_ONLY |
| Web | 第二轮生产构建与全量79 / 79通过，1440px/430px卡片已目视，跨任务请求焦点与迟到轮询通过；原73通过/6失败仍保留。准确源码/Web/config在 `.runtime/alpha15-ui-final-evidence/`，无关历史截图恢复原字节，实际Jar验收截图另行归档 |
| 原生命周期与发行物 | 相同最终Jar的根写入22、工作区15、恢复11、派发13、协议29及独立浏览器/附加桌面均通过；四个原回执故障窗口、原预算/UNKNOWN、新尝试、READY与原进程停止继续核对。打包启动和实际内置JRE探针通过，17项下载/连接守卫通过。安装包152636765字节、SHA-256 `3cea3a6e4f408d9af013bcd0a7f986b727e5d0f8b18b7d811743ea5391afe565`，签名状态NotSigned，本轮未重测完整安装/卸载 |
| 源码审查 | 15份新增/受改Java的80条原基线注释、首次alpha.15提交的99条原注释均保留，新Javadoc为标准多行；版本、语法、whitespace与Jar全部class对应编译输出通过。十个顺序步骤均保存原脚本SHA、退出码和前后Jar/Web/config摘要，正式汇总见[alpha.15本机验证](./qa/alpha15-validation-win32.json)，完整本机归档在 `.runtime/alpha15-final-local-qa/` |
| CI | 生产提交 `0663bd463fe049eca4e8c377907a57f81fd4cfc0` 的 [run 42992001214](https://github.com/lihe-he/multi-agent/actions/runs/42992001214) 三端终态success，三份实际证据ZIP大小和GitHub digest均核对。每端28套/321项、载体2 / 2，win32 318通过/3条件跳过，darwin 313通过/8条件跳过，linux 313通过/8条件跳过；UI79、文件版本9项/28次原请求、各130条完整历史/ZIP、独立审查读取及跨任务隔离、原写入/工作区/恢复/派发/协议、独立客户端和包内JRE均核对。原PID/出生停止与准确源码/Jar/Web/config保留，[正式记录](./qa/alpha15-ci-file-versions-receipt.json)包含原条件跳过原因；发行物artifact只保存元数据。整条期限50分钟 |

文件工具日志协议为2，公开API/实体/Worker帧仍为1，SQLite为8。alpha.14的准确Jar、QA和三端CI保留原版本与原结果。外部进程在最后比较至原子替换之间仍有写入窗口；CLI、命令、MCP没有一般文件CAS。当前目录、跨核心现场协调、完整归档恢复及其余F01–F21/M0–M3仍在实施，完整目标未完成。

首轮完整核心311项/3旧Worker夹具失败/4条件跳过在 `.runtime/alpha15-core-clean-failure1/`；三条真实读取后覆盖复验3 / 3通过，原预算上限不增加。第二轮在自审发现顶层自定义日志键脱敏遗漏后主动结束，部分记录在 `.runtime/alpha15-core-clean-interrupted2/`；遗漏真实复现1项失败，补齐后版本/历史26项中25通过/1实际Windows POSIX条件跳过。第三轮311项/1失败/4条件跳过在 `.runtime/alpha15-core-clean-failure3/`；XML栈和原95份临时文件确认恢复后成功收尾发生在夹具两次读取之间，补原条件二次核对，原90秒和业务断言保留。短凭据破坏协议的5项原代码失败在 `.runtime/alpha15-short-credential-failure1/`；修订后33项定向32通过/1Windows POSIX条件跳过。第四轮因发现共享审查目录而主动结束，部分293项/0断言失败/4跳过仍为不完整验证；5个原进程身份确认停止。两项共享审查目录问题在原代码复现1失败/1错误，原源码/报告和117份实际临时文件保留，隔离修订后47项定向46通过/1跳过。新审查副本各自存放操作清单，旧共享日志不能可靠归属时返回409并保留原文件。固定协议事实按格式保留，自由文本、扩展和无效版本继续脱敏。原无效UTF-8、目标消失、已产生效果后的租约关闭UNKNOWN、短路径、long游标、原日志字节和完整根/子导出均保留断言。

首次生产提交 `f3588639a99c3644c2fa288aa6d5e61e309492c7` 的 [run 42976352869](https://github.com/lihe-he/multi-agent/actions/runs/42976352869) 保留为失败：Ubuntu整条success，macOS核心318项/0失败/1错误/8条件跳过，原请求目录保留系统别名时被误拒绝；Windows核心、UI及原生命周期通过，文件版本前两个任务通过，等待未解决冲突根时提前读取更新中的日志而取得原409。三份实际ZIP均核对大小和GitHub digest，正式事实在本机QA的 `initialProductionValidation` 中。原Jar、源码/类、安装器和QA保存在 `.runtime/alpha15-pre-canonical-core-evidence/` 与 `.runtime/alpha15-pre-canonical-local-qa/`，不改写为三端通过。

真实Windows祖先junction在原生产类上复现3项中1错误；修订后63项定向61通过/2条件跳过。现在先定位实际数据根，再逐项拒绝根内链接；指向本数据根和另一任务的链接仍拒绝。实际客户端函数的受控HTTP对照保留原409，修订后只在同一原根结束后读取完整日志，不重试吞掉409，原60秒/模型预算不变。该客户端对照只证明请求顺序，最终Jar的实际9项/28次模型请求另行核对。

打包验收 attempt2 在 `page.screenshot` 处触发原30秒超时，未写入PASS报告；原桌面、核心和Worker三个PID/出生身份均独立确认停止，没有强制关闭。原产物、失败、完整用户数据与探针在 `.runtime/alpha15-packaged-failure1/` 保留，原因仍为UNKNOWN。补核对的辅助清单首次因缺少同目录原夹具文件被探针拒绝，原拒绝和修正输入后的核对分开保留；探针约束未修改。attempt3 使用同一Jar/Web/桌面产物、原脚本和原30秒截图期限通过，包内JRE探针另行通过；后续成功不改写原失败。

## 0.2.0-alpha.14 开发迭代

按 F03/F12 与计划书9.1、9.4–9.6、18.1，为已有本机 clone/worktree 增加独立的整次根写入归属。根领取与意图、实际锁 grant 与操作ACK分别同事务保存；原Worker跨阶段持有文件锁，模型容量释放不解除保护。未知核对另存释放依据，原UNKNOWN、新尝试和预算继续保留。协议见[根现场写入保护](./workspace-write-contract.md)，固定Git/JNA/Temurin源码、路径兼容与真实释放心跳阻塞复现见[来源与自审](./research/workspace-writes-2026-11-10.md)。

| 检查 | 当前准确状态 |
| --- | --- |
| 干净核心构建 | POSIX 文件描述符修订后的第五轮 clean verify 成功：26 套、285 项中 282 通过、3 项条件跳过，0失败/错误，全部报告载体2 / 2。最终 Jar 39213501 字节、SHA-256 `f262f5e88fff99b01d3a4881673afd0c41821836aa5bfa99a8c7ef816cd86b12`；准确源码/类/报告在 `.runtime/alpha14-final-core-evidence/`，修订前285项产物在 `.runtime/alpha14-pre-posix-core-evidence/`，第三轮278项产物仍在 `.runtime/alpha14-pre-native-process-core-evidence/` |
| 路径与进程兼容 | 74项定向中Ledger15、ManagedProcessLedger16、MCP23和WorkspaceWriteEngine8通过；两项团队夹具边界失败已保留，原两个期限复验2 / 2通过 |
| 真实释放与容量 | 旧实现两项释放心跳阻塞真实复现继续保留；最终完整测试两门心跳分别 6→7、6→7，store monitor 未持有，原RPC读管道，暂停/取消、原锁释放、ZIP及原Worker停止均核对。原八秒容量屏障在完整团队12项中通过；原释放与自然/未确认后台子进程边界定向5 / 5通过 |
| Web、最终Jar与发行物 | Web源码和生产产物摘要与已通过的69 / 69全量UI一致，原桌面与430px长卡片目视记录保留。修订后的准确最终Jar写入保护22项、5次核心启动、26次模型请求通过；工作区15、恢复11、队列13、协议29、独立浏览器/附加桌面、打包启动及内置JRE的实际授予/借用/释放和系统进程快照均通过。17项未修改守卫的原通过记录已核对；新安装包152607646字节、SHA-256 `c420568025e08536667374a841f7cf79ba71d1ba8693e7b224b178c579e4375c`，签名状态NotSigned，本轮未重测完整安装/卸载 |
| 源码审查 | 27 份新增/受改Java的 95 条原注释保留，新Javadoc为标准多行；版本、脚本语法和whitespace通过，最终Jar全部class匹配实际编译输出。验收命令均保存脚本SHA、退出码和前后Jar/Web/config摘要；九条顺序步骤均 passed，完整本机证据在 `.runtime/alpha14-final-local-qa/`，正式汇总见[alpha.14验证](./qa/alpha14-validation-win32.json) |
| CI | 修订提交 `cff00fb3bca47cf13986928146aa9879f06980f4` 的 [run 42941627882](https://github.com/lihe-he/multi-agent/actions/runs/42941627882) 三端终态success，三份实际证据ZIP大小与GitHub digest均核对；核心每端26套/285项、载体2 / 2，win32 283通过/2条件跳过，darwin 277通过/8条件跳过，linux 277通过/8条件跳过。三端UI69、写入22、工作区15、协议29、恢复11、队列13、独立客户端及包内JRE锁探针均通过，四个真实写入故障窗口、UNKNOWN/预算历史、原PID/出生停止与准确Jar/Web/config/夹具已核对。[正式记录](./qa/alpha14-ci-writers-receipt.json)保留原跳过原因及初始Unix四项失败；初始收取不完整，发行包artifact仅保存元数据。整条期限仍为50分钟 |

SQLite schema 为8，公开API/实体/Worker帧仍为1；原alpha.13的Jar、QA和准确CI保留原版本。第二轮WORKTREE释放夹具在Node基线返回0后发现未确认原子进程而保留UNKNOWN，尚未进入释放故障窗口；独立八次PowerShell/Node自然退出观察未复现，原因仍未确定，后续定向成功不回写原失败。当前目录、跨核心现场协调、已读版本保护、完整归档恢复及其余F01–F21/M0–M3仍继续实施，完整目标未完成。

Windows PID 复用回归定向23项中22通过、1项当时无受限候选而跳过。缺失Java句柄出生使用实际原生快照、快照失败继续UNKNOWN两项强制条件均通过。独立WMI与原生快照的527条前后稳定出生记录相同；当时受限候选为0，特定受限对照未执行。原夹具先完成22项业务与全部独立停止报告，重复逐JVM清理被主动中止，命令保留失败；后续原1266个身份批量补核对通过。第二轮原PID63096被LogonUI复用，新出生比原记录晚约47秒；该轮真实恢复失败与未确认记录保留。最终第三轮写入验收退出0，独立确认 1447 个原PID/出生停止，覆盖仍为OBSERVED_ONLY。

内置Java首次验收的锁已释放、原探针已停止，但默认GBK标准输出按UTF-8解码后，中文javaHome路径核对失败，原命令保留exit1。显式设置UTF-8标准输出和错误输出后的第二轮通过，最终Jar、Web和配置字节未变化；原失败、独立停止和一次PowerShell日期转换造成的辅助核验输入失败分别保存在 `.runtime/alpha14-bundled-writer-failure1/`。本轮未重测完整安装/卸载。

2026-11-11，POSIX修订后的本机九组顺序验收均退出0，前后准确Jar/Web/config及命令源码摘要相同；写入验收独立确认1379个原PID/出生身份停止，进程覆盖仍为OBSERVED_ONLY。两份原释放门的心跳均为6→7，原第二JVM竞争、暂停/取消及完整UNKNOWN历史继续核对。修订前九步骤、安装器和app.asar保存在 `.runtime/alpha14-pre-posix-local-qa/`；新归档为 `.runtime/alpha14-final-local-qa/`，本轮实际客户端截图另存 `.runtime/alpha14-posix-acceptance-screenshots/`，无关历史截图恢复原字节。

## 0.2.0-alpha.13 开发迭代

按 F03/F12 与计划书 9.1、9.4、10.2、18.1 增加实际本地/远程提交选择和 locked detached Git worktree。任务、根尝试、准备操作和 Worker 租约固定同一 SHA、源文件/index 快照与规则；完整 READY 通过原目录、Git 关联、owner 和内容核对后可复用，原未知尝试与累计预算保留。协议见[启动现场](./workspace-selection-contract.md)，固定 Git v2.51.1 提交、取舍及每轮失败见[worktree 研究](./research/git-workspaces-2026-11-09.md)。

| 检查 | 本轮准确产物与当前状态 |
| --- | --- |
| 干净核心构建 | 含读取时准备字段的最后 `clean verify` 成功：22 套、246 项中 244 通过、2 项 Windows 权限跳过，0 失败/错误；全部 XML 载体 parallelism/maxPoolSize 均为 2。最终 Jar 为 35793599 字节，SHA-256 `c625a2a97afe1e325d5078927b22f63756acfe5c1ded5d23d655c0f6814dcee8`；完整 Jar、源码哈希和报告在 `.runtime/alpha13-final-core-evidence/` |
| 最终 Jar 工作区 | 最终第四轮 15 / 15、退出 0：固定提交 worktree/remote-only clone、原 HEAD/branch/index/config/refs/文件保全、排队源变化零操作、生产 Web 409 刷新、锁定归属变化拒绝、原 Worker READY+ACK 后 task 回执存储故障、普通 Jar 重开与同源授权、原 READY owner 复用和两尝试 ZIP 均通过。12 次真实本地模型协议请求，52 个原 PID/出生身份在报告前及报告后均独立确认停止；页面/模型错误为空。[实际报告](./qa/workspace-selection-win32.json)、`.runtime/workspace-selection-kYJdBk/reports/` 和 `.runtime/alpha13-workspaces-jar-attempt4.log` 保存完整来源 |
| Web 与界面 | 最终 TypeScript/生产构建成功，全量 UI 62 / 62；1440px/430px 的固定提交、纯文本 ref/owner、旧选择规则、版本冲突及 READY 已保存但 task 回执缺失的同源授权均验证。四张新截图已查看，六张无关历史截图恢复原字节；最终 HTML/JS/CSS/config 哈希及 UI 报告在 `.runtime/alpha13-ui-full-evidence2/` |
| 原进程恢复 | 同一最终 Jar 的 11 / 11、退出 0：原 Worker/在途 HTTP/旧 MCP EOF 存活、三次核心启动、进程覆盖与任务效果分别核对、UNKNOWN/原请求/预算保全及新任务 ZIP 通过；原夹具停止独立核验。[实际报告](./qa/process-recovery-win32.json)，日志 `.runtime/alpha13-recovery-final.log` |
| 持久根队列 | 同一最终 Jar 的 13 / 13、退出 0：批准事务故障零执行、原未领取撤回/跨重启领取一次、实际领取后 HTTP 在途核心退出、原 UNKNOWN/请求/预算和显式新尝试完整 ZIP 通过；预算 1→4，原核心与 Worker 身份独立核验停止。[实际报告](./qa/dispatch-queue-win32.json)，日志 `.runtime/alpha13-dispatch-final.log` |
| 完整本机协议 | 同一最终 Jar 的 29 / 29、退出 0，含三模式、实际团队依赖/采纳、根尝试/动作与预算、MCP 原来源、版本门禁、审查/验收和 ZIP；[协议报告](./qa/smoke-win32.json)，日志 `.runtime/alpha13-integration-final.log` |
| 独立客户端 | 核心 PID 38724、Worker PID 43160，真实生产 Web/同源代理核对客户端和附加 Electron 退出与重连保留原请求/租约且在途请求仍为 1；随后 18 次根调用、两名副 Agent、13 条 Worker 回执及一次 MCP 派发完成。无页面/模型异常；[报告](./qa/standalone-win32.json)与实际 Worker/团队截图已查看，日志 `.runtime/alpha13-standalone-final.log` |
| Windows 打包 | 原依赖/打包/连接守卫 17 / 17；原 electron-builder 26.0.12 一次生成 alpha.13 NSIS，安装器 149461427 字节，SHA-256 `3163ec3b58641b96b48c2dd94b76ffb957fcf2184b6fa19328138ee19db3a177`。打包程序 API 200、version/application.version=alpha.13、packaged=true，外部 Java 禁用后以内置 Java 21.0.13 启动，无页面异常且正常退出；包内核心、全部 Web 文件（含 config）、桌面脚本和 Java 来源逐项哈希核对。[打包报告](./qa/desktop-packaged-win32.json)及[产物汇总](./qa/alpha13-validation-win32.json)保存实际事实，本轮未重复完整安装/卸载，安装器签名状态为 NotSigned |
| 源码审查 | 22 份新增/受改 Java 中 71 条原注释逐项保留，新增 Javadoc 为标准多行；根/Web/锁文件/POM 版本一致，diff whitespace 与脚本语法通过，最终 Jar 全部 class 与原编译输出相同。[源码审查](./qa/alpha13-source-audit-win32.json)保存准确源码与类哈希 |
| 证据归档与 CI | `33863a42c5e2e84a6072daa78d24428c77aed5c5` 的 [run 42741955481](https://github.com/lihe-he/multi-agent/actions/runs/42741955481) 三端终态 success，三份实际证据 ZIP 的大小与 GitHub digest 均逐字节核对。各端核心 22 套 / 246 项、载体 2 / 2，Windows 245 通过 + 1 跳过，macOS/Linux 243 通过 + 3 跳过；实际 UI 62、工作区 15、协议 29、恢复 11、队列 13、独立客户端及打包启动均通过。原 READY owner、两次根尝试、隐藏现场、一次编译夹具、准确 Jar/Web/config 与包内核心分别核对；Windows/macOS/Linux 分别独立确认 52/51/52 个原 PID/出生身份停止。[准确提交记录](./qa/alpha13-ci-workspaces-receipt.json)保留全部 SHA、原跳过原因、下载失败与核验来源，发行包 artifact 仅记元数据 |

SQLite schema 为 7，API 与 Worker 帧协议仍为 1。`workspacePreparationPresent` 只表示读取时已有准备记录/目录，不作为 READY 成功事实持久化；实际恢复仍核对原回执和 Git 关联。READY 回执保存故障来自真实 Worker 完成及 ACK 后的 SQLite 触发器；人工 PREPARED 故障窗口另行标记，不能互相替代。选择历史保存原规则全文，源变化后同源更新授权保留原规则。

原 junction 辅助进程超时、旧 JDK 在测试前中止、UI 请求数量假设和前两轮 Jar 脚本等待/名称定位失败均保留。第三轮工作区成功与一次编译探针修订后的第四轮成功分别保存；本机 QA 首次 ASAR 路径分隔符读取失败及修正也记录于汇总，未改变生产源码或原验证结果。alpha.13 最终生产源码以 `33863a42c5e2e84a6072daa78d24428c77aed5c5` 固定，本次 CI 核验只读取该提交的实际归档及上述保留产物；alpha.14 的后续源码与验证另行记录。

本轮完成 F03 的所选提交 clone/worktree 与上述恢复边界；当前目录执行、排他写入租约、完整工作区归档恢复、远程配对/队列、完整历史进程树及其他 F01–F21/M0–M3 退出条件继续实施。完整项目目标仍未完成。

## 0.2.0-alpha.12 开发迭代

按 F03/F12 与计划书 9.1、9.5、9.6 增加持久根执行尝试与待派发动作。计划确认、显式继续、未领取暂停/取消、原子领取及根结束回执分别保存；PENDING 保留原编号跨重启等待条件，CLAIMED 缺少结束回执保持 UNKNOWN，核对后继续建立新尝试并沿用累计预算。协议见[根任务派发](./task-dispatch-contract.md)，固定 db-scheduler 来源、原缺口、实现取舍及失败记录见[队列研究](./research/dispatch-queue-2026-11-08.md)。

| 检查 | 本轮证据与当前状态 |
| --- | --- |
| 干净核心构建 | 最新 `mvn -B -ntp -f core/pom.xml clean verify` 成功：20 套、212 项中 211 通过、1 项 Windows POSIX 权限跳过，0 失败/错误；全部报告的虚拟线程 parallelism/maxPoolSize 均为 2。含队列 20、根引擎 11 和原团队 12 项；原等待/容量期限保留。最终 Jar SHA-256 为 `d8a3a837a377dd7cfe1f7b4f635c20dab73c569d3743d91ecfe77cd8a923060f`，完整产物/报告在 `.runtime/alpha12-final-core-evidence-212/` |
| 最终 Jar 队列验收 | 13 / 13：批准事务故障零执行、未领取暂停/取消、原编号重开等待旧进程核验后领取一次、实际模型 HTTP 在途核心退出、原 UNKNOWN/请求/预算、核对后新尝试与完整 ZIP 均通过。[实际报告](./qa/dispatch-queue-win32.json)保存四次核心/Worker 启动、原编号及预算 1→4；受控执行器仅建立未领取窗口，普通恢复执行使用生产 JarLauncher，原类/Worker 均来自准确最终 Jar |
| Web 与界面 | 最后 TypeScript/生产构建及全量 UI 48 / 48 通过；最后静态产物哈希与上述 Jar 队列验收完全相同。1440px/430px 实际排队来源、历史翻页/轮询、核对输入纯文本与零横向溢出均已检查；首次五项定位失败另保留 |
| 原进程恢复 | 最终 Jar 11 / 11；旧 MCP 核心 EOF 后存活、原 Worker/请求、两种任务根尝试/动作、预算和零重放均核对，进程/覆盖与任务效果分别确认，另一次重启仍保留原 UNKNOWN 历史。最终新任务完成和 ZIP 原来源通过，三次核心及原夹具退出已独立确认；[报告](./qa/process-recovery-win32.json) |
| 完整本机协议 | 最终 Jar 29 / 29，包含新增根尝试/动作查询鉴权、状态/游标、领取核心、累计预算、根来源、三模式、真实团队依赖/采纳、MCP 原来源和 ZIP；[Windows 协议报告](./qa/smoke-win32.json)，日志 `.runtime/alpha12-integration-final.log` |
| 独立客户端 | 最终 Jar/生产 Web 的 Worker PID 23484、核心 PID 21296；浏览器/会话/附加 Electron 退出和重连保持原请求/租约编号且在途派发仍为 1，随后 18 次根调用、两名副 Agent、13 条 Worker 回执及一次 MCP 原来源派发完成。页面/模型均无异常；[Windows 独立报告](./qa/standalone-win32.json)，日志 `.runtime/alpha12-standalone-final.log` |
| 打包资产 | 原 Electron 安装守卫 6、打包守卫 8、连接策略 3 共 17 / 17。Windows 两个官方资产实际下载/原 SHA-512/7zip/原 app-builder 缓存消费通过；Linux 资产实际字节核验通过，本机 Windows 解压符号链接权限失败保留，不计作 Linux 原生通过。原失败 run 已终态，原打包器一次回退及固定来源见[打包研究](./research/electron-builder-assets-2026-11-09.md)和[资产报告](./qa/alpha12-desktop-assets-win32.json) |
| Windows 发行物 | 最终 Jar/Web 使用已核验的 NSIS 资产缓存，由原 electron-builder 26.0.12 生成 alpha.12 安装包；149444501 字节，SHA-256 `9d744f178b7174e04b01d8c66563314b6489e73f929d22a06f1ee17e191c09b9`。打包程序 version/application.version 均为 alpha.12、packaged=true，禁用外部 Java 后以内置运行时启动，API 200、无页面异常；内置核心 SHA 与最终 Jar 一致，见[产物核对](./qa/alpha12-validation-win32.json)和[打包报告](./qa/desktop-packaged-win32.json)。本轮未重复完整安装/卸载，安装包未签名 |
| 源码审查 | 16 份新增/受改 Java 的 50 条原注释逐项保留，新 Javadoc 为标准多行；根/Web/锁文件/POM 版本一致，diff whitespace 通过，原源码与准确 Jar 哈希见[源码核对](./qa/alpha12-source-audit-win32.json) |
| 三端 CI | 修订 `835d27c450f16b3c0e562e374301c76cb1ccb950` 的 [run 42623675831](https://github.com/lihe-he/multi-agent/actions/runs/42623675831) 已终态 success，Windows、macOS、Ubuntu 整条通过。三份实际证据 ZIP 均下载核对 GitHub digest；各平台核心 20 套 / 212 项、载体 2 / 2，Windows 211 通过 + 1 跳过，macOS/Linux 210 通过 + 2 跳过；准确 job 日志确认 UI 48，报告确认队列 13、恢复 11、协议 29，独立客户端和打包启动均通过。1.64.1 Chromium 的实际队列夹具、原编号、停止身份与 `.runtime` 报告已在归档核对。证据 SHA-256 分别为 Windows `9fb02ab40199804d2c43b2b0732641529b4def6f8647c012afa4639791cf175c`、macOS `2e13cf3814d9994a1a18e1a8ee9047130fc20138182ddfaaad6e57a4d8510863`、Ubuntu `c9929b4ca8222ea3a046a768b4a7b7fe1f3ce6262c6aef5df4143c6e9c16c66d`。原 `43da58f` 的 [run 42619100655](https://github.com/lihe-he/multi-agent/actions/runs/42619100655) 三端浏览器版本错误、已执行/未执行步骤、旧归档缺少隐藏现场，以及本机 Chromium spawn UNKNOWN 继续保留在[准确提交记录](./qa/alpha12-ci-dispatch-receipt.json)。发行包 artifact 另只保存元数据，未下载核验全部字节 |

本轮 SQLite schema 为 6，API、实体及 Worker 帧协议仍为 1；旧记录不补造根尝试。执行结束、未知核对和人工验收分别保存，验收/导出等待根结束回执；并发任务变化会拒绝混合导出。旧核心不能打开新库。原 15 秒子请求等待超时尚无足够证据确定原因，相同期限定向与最后完整回归通过，新增失败线程/派发快照进入 CI 证据；不以重跑通过改写旧失败。

本轮完成本机根队列的上述边界。完整历史进程树、远程配对/队列、PTY、角色/写入租约、workflow、原项目局部采纳、完整备份、其他 F01–F21 和 M0–M3 退出条件继续实施，完整项目目标仍未完成。

## 0.2.0-alpha.11 开发迭代

按 F03/F12/F14 和计划书 9.1–9.6 保存 Worker/MCP stdio 原启动意图、核心会话、PID/出生时间及已观察后代。重启后新派发受原进程和清单覆盖核验约束，任务外部效果另行核对；原 UNKNOWN、请求和预算保留，不自动重放。协议见[进程恢复约定](./process-recovery-contract.md)，固定 OpenJDK 来源、取舍和每轮失败见[恢复研究](./research/process-recovery-2026-11-08.md)。

| 检查 | 本轮证据与当前状态 |
| --- | --- |
| 清理与身份定向 | 原父身份快照等 68 项中 67 通过、1 项 Windows POSIX 跳过；停止批处理后的账本 15、MCP 23 共 38 / 38 通过，64 条身份最多四次系统快照，未知/复用门禁保留。日志 `.runtime/alpha11-parent-snapshot-guard-targeted.log`、`.runtime/alpha11-stop-history-fixed.log` |
| 完整核心产物 | 停止批处理修订后的干净 verify 成功：181 项中 180 通过、1 项 Windows POSIX 权限跳过，0 失败/错误；18 份报告均核对载体 parallelism/maxPoolSize 为 2。最终 Jar SHA-256 为 `2232e0b6db7c61de9695702ba802fa5c29b3bcc27c290517ca2383294804a261`，完整产物与报告保留于 `.runtime/alpha11-final-core-evidence-181/`；[最终产物核对](./qa/alpha11-recovery-validation-win32.json)同时记录各条验证及源码哈希 |
| Web 与界面 | TypeScript/生产构建及全量 UI 43 / 43 通过；桌面、430px 弹窗、原出生/PID 复用、轮询输入和显式重提交已检查。Web 源码在后续 Java 修订期间没有变化 |
| 实际核心重启 | 最终 181 项 Jar 的真实恢复 11 / 11 通过：原 Worker PID 46652、MCP PID 17148、三次实际核心启动；原 3 次模型调用和 1 次外部工具不重放，原 UNKNOWN/预算保留，覆盖与任务效果分别核对后新任务完成。原 47 条 Worker 及 2 条 MCP 记录确认退出，最终核心与原夹具独立核验停止；[实际报告](./qa/process-recovery-win32.json)和 1440px/430px 截图已复查。各轮失败仍分别保留 |
| 最终 Jar 协议 | 实际协议 28 / 28 通过，包含三模式、独立 Worker、动态团队、依赖采纳、MCP 原来源和 ZIP 导出；[Windows 协议报告](./qa/smoke-win32.json)，日志 `.runtime/alpha11-integration-final.log` |
| 独立运行 | 最终 Jar/生产 Web 的 Worker PID 54444、核心 PID 54008；客户端退出和重连保持原请求/租约编号，随后 18 次根调用、两名副 Agent、13 条 Worker 回执及一次 MCP 派发完成。无页面/模型异常；[Windows 独立报告](./qa/standalone-win32.json)与实际 Worker/团队截图已复查 |
| Windows 打包运行 | 最新 Jar/Web 生成 NSIS，打包程序 version/application.version 均为 alpha.11、packaged=true；禁用外部 Java 后使用内置运行时，API 200、无页面异常并正常退出。内置核心 SHA 与最终 Jar 一致，安装包及来源哈希见[最终产物核对](./qa/alpha11-recovery-validation-win32.json)；本轮未重复完整安装/卸载验收 |
| 源码审查 | 17 份新增/受改 Java 的 59 条原注释全部保留，新增 Javadoc 为标准多行；根/Web/锁文件/POM 版本一致，脚本语法和 diff whitespace 通过。连接策略原 3 / 3，连接代码无本次变更 |
| 三端 CI | `3471160c0e9e6cfd86fc849f29a1a172b2c162ce` 的 [run 42464690847](https://github.com/lihe-he/multi-agent/actions/runs/42464690847) 终态为 failure：macOS、Ubuntu 整条成功，Windows 三次在固定 Electron 下载 HTTP 504 处失败。安装回退修订 `0bb421f82b5e888136881cef2199464313de1db8` 的 [run 42468924458](https://github.com/lihe-he/multi-agent/actions/runs/42468924458) 也已终态：三个平台核心 181 项、协议 28、UI 43、原恢复与独立生命周期通过，三个 ZIP digest/18 套报告均核对；macOS 整条成功，Windows/Linux 原 Electron 安装成功后分别在 NSIS resources/AppImage 资产 HTTP 504 处失败，后续打包启动未执行。原失败及证据见[准确提交记录](./qa/alpha11-ci-process-receipt.json)；alpha.12 的打包资产回退和自身三端 CI 另行验收 |

本轮 schema 为 5，公开 API 与私有 Worker 协议仍为 1。进程覆盖为 OBSERVED_ONLY，真实完整历史树、持久派发队列、远程配对/重连、PTY、角色/写入租约、workflow、完整备份及 F01–F21/M0–M3 退出条件继续实施。完整项目目标仍未完成。

## 0.2.0-alpha.10 开发迭代

按 F03/F12/F14 与计划书 9.1–9.6，将实际任务现场、API/CLI 模型、文件工具、验证和依赖采纳迁移至独立 Java Worker。核心仍独占 SQLite、预算、授权、调度、资源和 MCP 传输；私有双向管道交接原操作领取，原 PID/出生时间、请求、工具和回执逐步核验。协议见[独立进程约定](./worker-process-contract.md)，固定 VS Code 源码、取舍及失败记录见[来源与自审](./research/worker-processes-2026-11-08.md)。

| 检查 | 本轮最终证据 |
| --- | --- |
| 核心构建 | Windows 元数据替换修订后的最终 package 成功：162 项中 161 通过、1 项 Windows POSIX 权限跳过，0 失败/错误；17 份 Surefire 报告均核对载体 parallelism/maxPoolSize 为 2。最新 Jar 与完整报告单独保留，见[产物核对](./qa/alpha10-receipt-validation-win32.json) |
| 进程与回调边界 | 最终完整构建中的 Wire 2、RPC 4、真实 Worker JVM/Node 4、核心桥接 5、Worker 租约 9、实际独立 JVM 团队 12、团队账本 9、MCP 19 全部通过；包含原请求在 HTTP 前落库、存储故障零派发、模型成功/回调回执丢失的不同 UNKNOWN 边界、EOF 后真实命令停止、原序号心跳、两个父子进展、冻结权限、根取消与 MCP 原来源；新增真实暂停 stdin 后的大参数取消和进程退出 |
| 浏览器与 Web | 原独立 Worker 迭代全量 37 / 37，TypeScript/生产 Web 构建成功；1440px/430px 的 Worker 与核心 PID 分别展示，截图已查看。本次锁和 stdio 修订无 Web 源码变化，继续使用这份 Web 构建；最终 Jar 的独立浏览器和打包程序另行验证 |
| 最终 Jar 集成 | 最新 162 项构建的 Jar 实际协议 28 / 28；包含此前失败的圆桌质疑、三模式、实际团队、依赖采纳、MCP 原来源及 ZIP 交付完整流程，见[Windows 协议报告](./qa/smoke-win32.json)。此前管道修订 Jar 的 26 项中 25 通过、一项失败及原 SHA 保留于 `.runtime/alpha10-carrier-integration-attempt1/` |
| 独立运行 | 最新 Jar/生产 Web 核对 Worker PID 16044、核心 PID 6996；退出会话、浏览器及附加桌面，重连保持原请求/租约。随后 18 次根调用、两名副 Agent、13 条 Worker 回执及一次 MCP 派发完成；无页面或模型夹具异常。[Windows 独立报告](./qa/standalone-win32.json)、[实际 Worker](../web/qa/worker-real-win32.png)与[团队截图](../web/qa/team-real-win32.png)已复查 |
| Windows 打包运行 | 最新 Jar/Web 重新生成 NSIS，`npm run test:packaged` 成功；packaged=true、version=alpha.10，禁用外部 Java 后使用内置 Java，API 200、无页面异常、正常退出。打包核心 SHA-256 与最新 Jar 同为 `c64d2d2c21b2647b3c0747f5d2292ab2db539aa2194e6095fff06f8786d6fea7`，见[产物核对](./qa/alpha10-receipt-validation-win32.json)与[打包报告](./qa/desktop-packaged-win32.json)。首次独立 Worker 产物另存，本轮未重复完整安装/卸载验收 |
| 源码与连接审查 | 原独立 Worker 23 份新增/受改 Java 文件的 50 条原注释逐项保留；本次十份受改 Java 文件另核对 27 条原注释全部保留，新增 Javadoc 为标准多行。版本一致性、脚本语法、diff whitespace 通过；连接策略原 3 / 3，连接代码无本次变更 |
| 三端 CI | 最终修订 `c4a7558f56f65336f05c236c717e271cdd243b74` 的 [run 42451935456](https://github.com/lihe-he/multi-agent/actions/runs/42451935456) 已完成，Windows、macOS、Ubuntu 均成功，见[准确提交的 CI 记录](./qa/alpha10-ci-carrier-receipt.json)。首次 `391d42e` 的 [run 42447144181](https://github.com/lihe-he/multi-agent/actions/runs/42447144181) 的两端团队超时、Windows 后代清理错误及 alpha.9 历史结果分别保留 |

普通固定阶段的 MCP 来源缺口已先用真实独立 JVM/HTTP 复现，再修复成功运行回执与团队资格的检查。所有新阶段冻结根/阶段/角色权限；固定 MCP 仍要求成功模型回执、原工具编号及写入/MCP 权限，窄范围副任务和独立提案/审查拒绝调用。完整构建中原两个 MCP 参数化夹具和新增门禁回归均通过。此前中断、157 项中的两个夹具失败、Windows BIND/NIO 失败及固定阶段产品失败继续保留于研究记录，不改写为通过。

CI 的两项团队超时已在实际两载体 JVM 中复现：阻塞核心回调持有 monitor，使父调用占满载体；原线程栈、失败报告和固定 OpenJDK 21 源码核对见[来源与自审](./research/worker-processes-2026-11-08.md)。核心/Worker 回调、私有管道写入和资源等待改为 ReentrantLock/Condition，继续保留原序号与原子授予。定向 22 / 22 通过。首次完整两载体回归另暴露 MCP stdio 原生读取与同步请求占满载体；修订后 159 项中 158 通过、1 项 Windows POSIX 跳过。随后大参数实际探针发现原生 stdin 写入也会阻塞取消，现请求/通知读写均在受限平台线程；最终完整核心 160 项中 159 通过、1 项 Windows POSIX 跳过，0 失败/错误。Windows 夹具另补失败路径清理和原后代进程停止断言，不能用 cwd 修订掩盖仍在途的后代。首次 Jar/打包产物与最终修订分别记录，不以旧 SHA 替代最新验证。

实际 Jar 在工具返回后的 Windows 元数据替换处失败后，使用真实 NOSHARE_DELETE 共享锁复现临时失败与持续失败。修订只对原临时文件的元数据替换做每次最多一秒的 Windows AccessDeniedException 重试；实际工具及用户文件写入不重放，持续失败仍 UNKNOWN。最终 162 项构建、28 项 Jar 协议、独立生命周期与 Windows 打包均已完成，日志与报告在 `.runtime/alpha10-receipt-final-core-evidence/` 分别保存；正式 QA 记录最新结果，原失败副本继续保留。

schema 仍为 4，公开 API 仍为 1；私有 Worker 帧协议为 1。生产方式为 LOCAL_PROCESS，基础运行时测试和历史记录保留 CORE_PROCESS。失联封闭原会话，执行/远端效果保持 UNKNOWN，实际进程停止前保留收尾和资源。持久拉取队列、旧进程树跨重启完整核验、远程配对/重连、PTY、角色/写入租约、workflow、完整备份及其他 F01–F21/M0–M3 退出条件继续实施，完整项目目标未完成。

## 0.2.0-alpha.9 开发迭代

继续 F03/F12/F14 的执行归属基础：实际本机节点、项目仓库绑定、冻结源目录和授权版本；Worker 记录实际 JVM、执行代次与持久操作租约，失效和重启不重放。设置、创建计划、任务 Worker 活动和授权更新对应持久来源，模型/MCP 原来源及 ZIP 保存归属。协议见[本机 Worker 约定](./worker-contract.md)，固定开源来源及失败记录见[审查记录](./research/worker-leases-2026-11-08.md)。

| 检查 | 本轮证据 |
| --- | --- |
| 核心最终构建 | 补充进程事实后的 `npm run build` 及最后 `npm run build:core`，142 项中 141 通过、1 项 Windows POSIX 跳过，0 失败/错误；Jar、TypeScript 与生产 Web 构建成功。包含规则来源、时钟、错误保全、副任务 UNKNOWN、快速停止与交付收尾；新增子进程退出核验与大输出截断后的原 PID 证据。夹具增加 PID 复用清理保护后，两项定向再次通过 |
| Worker/执行归属 | 最终完整回归中的 Worker 租约 9 / 9、实际团队 11 / 11；真实 Git/HTTP 覆盖绑定版本更新、草稿换仓库/规则历史、节点撤回/子请求 UNKNOWN 与重启不重放；定向修正后的 10 / 10 为补充证据 |
| 浏览器 | 全量 35 / 35；6 项新增覆盖 1440px/430px 来源、未知停止事实、历史游标、配置冲突/输入保全、创建时固定绑定和授权版本刷新；截图已查看 |
| Jar 集成 | 最终 Jar 的本机协议 28 / 28；实际两名副 Agent、依赖采纳、共享根预算、原模型/MCP/Worker 来源、一次派发和 ZIP 去除领取摘要均核对；[Windows 协议报告](./qa/smoke-win32.json) |
| 独立运行 | 真实最终 Jar/生产 Web/同源代理核对 Worker PID 48116；关闭会话、浏览器和附加桌面后，同一副请求与租约均保持原编号、不重放。随后 18 次根模型调用、两名副 Agent、13 条 Worker 回执及一次实际 MCP 派发完成；无页面或模型夹具异常。[Windows 独立报告](./qa/standalone-win32.json)及[真实 Worker 截图](../web/qa/worker-real-win32.png) |
| Windows 打包运行 | `npm run package:prepared` / `npm run test:packaged` 均成功；NSIS 与 packaged=true 程序为 alpha.9，禁用外部 Java 后以内置 Java 启动，API 200、无页面异常、正常退出。打包核心 SHA-256 与最终验证 Jar 一致；[Windows 打包报告](./qa/desktop-packaged-win32.json)。本轮未重复完整安装/卸载验收 |
| 代码及连接审查 | 首个提交 15 份受改 Java 文件的 29 条已有注释原文保留；停止修订的三份 Java 文件六条基线注释及本次三份文件的 14 条基线注释逐项保留，新 Javadoc 为标准多行；版本一致性、脚本语法、diff whitespace 通过；连接策略 3 / 3，API 兼容仍独立于数据库版本 |
| 三端 CI | 补充进程事实的 `4f21a83ad4488e73e88bccd1da4495f92e432f8c` 的 [run 42440191423](https://github.com/lihe-he/multi-agent/actions/runs/42440191423) 已完成，Windows、macOS、Ubuntu 均成功。此前 `8c37fb0` 的 [run 42435846414](https://github.com/lihe-he/multi-agent/actions/runs/42435846414) 及 `158fcda` 的 [run 42437567111](https://github.com/lihe-he/multi-agent/actions/runs/42437567111) 失败均保留；后者的第二父任务在基线验证进入 UNKNOWN，原输出不足以确定进程或版本原因，不用后续成功回写原失败 |

SQLite schema 为 4，API 仍为 1。当前 Worker 的实际执行方式为 CORE_PROCESS，不代表独立远程执行进程或已交付的设备配对。原工具磁盘账本、模型预算和 MCP 停止明细保留；完整持久队列、独立 Worker、远程重连/旧进程核对、PTY、角色/写入租约、workflow 与其他 F01–F21/计划退出条件继续实施。

## 0.2.0-alpha.8 开发迭代

基于实际模型回执建立动态副任务、父子 AgentRun 和 Team，固定定义版本/路由/限制，后代共用根预算和取消。新增实际权限与多层范围、独立现场、同父依赖、预检采纳、消息原来源与固定 MCP 子来源/父去重；设置、创建计划和团队界面对应真实记录。协议见[动态团队约定](./team-contract.md)，AutoGen/LangGraph 固定提交、设计与失败记录见[来源与自审](./research/dynamic-teams-2026-11-07.md)。

| 检查 | 本轮最终证据 |
| --- | --- |
| `npm run build` | 最终核心 127 项中 126 通过、1 项 Windows POSIX 跳过，0 失败/错误；新增输入边界和只读结果不可标为文件采纳均在最后完整回归中通过；Jar、TypeScript 与生产 Web 构建成功 |
| 实际委派与故障回归 | `TeamExecutionTest` 8 项、`RuntimeDelegationTest` 4 项、`TeamRecordsTest` 8 项全部通过；包括容量二下两个父子推进、真实递归/根累计预算、越界权限、依赖更新基线、冲突不写入、暂存/执行位保全、子 HTTP 取消/定义撤回/重开 UNKNOWN、消息与采纳事务故障、MCP 实际来源与父去重 |
| `npm run test:ui --prefix web` | 29 / 29；1440px/430px 覆盖定义编辑/版本冲突、额外路由和冻结计划、团队状态/依赖/权限/来源、请求/证据定位、历史轮询、消息回执丢失切页/重载/原编号重试及明确结束重试。窄屏布局修正后另重验定义用例 2 / 2，截图已查看 |
| `npm run test:integration` | 最终 Jar 的本机协议 27 / 27；两名实际副任务、依赖成果、父新增文件保全、采纳、共享根模型/MCP 预算、用户及模型来源、子 MCP 一次派发和实际 ZIP 解压来源均核对；[Windows 协议报告](./qa/smoke-win32.json) |
| `npm run test:standalone` | 最终 Jar/生产 Web 经真实同源代理显示在途副请求；关闭会话、浏览器和附加桌面后原请求仍为 1、不重放，父等待只释放模型容量；随后 18 次根模型调用完成两名副任务、采纳与独立审查，MCP 派发 1 次，团队消息重载后仍只有一条用户来源；[Windows 独立报告](./qa/standalone-win32.json)及[真实团队截图](../web/qa/team-real-win32.png) |
| `node --test tools/connection.test.cjs` | 3 / 3；API 兼容仍独立于数据库版本 |
| `npm run package:prepared` / `npm run test:packaged` | 最终 Jar/Web 重新生成 Windows NSIS alpha.8；打包程序 packaged=true、version=alpha.8，在禁用外部 Java 后以内置 Java 启动，API 200、无页面异常；[Windows 打包报告](./qa/desktop-packaged-win32.json)。本轮未重跑完整安装/卸载验收 |
| 代码与文档审查 | 已有九份受改 Java 文件的全部原注释逐项保留；新增 Javadoc 为多行；diff whitespace、版本一致性、固定开源 blob 和完整 F01–F21 状态核对通过 |
| 多端 CI | 提交 `75cf450a5b259ed0f6347ca434aeccdc6cb78197` 的 [run 42386082344](https://github.com/lihe-he/multi-agent/actions/runs/42386082344) 已完成，Windows、macOS、Ubuntu 三项均成功；这是 alpha.8 历史结果 |

schema 仍为 3，API 仍为 1。最终构建之前的一轮失败保留在本机：MCP 测试在 Windows/JDK 通道初始化处未进入断言；新增用例重复开始已运行 Agent 的操作被既有门禁拒绝，修正夹具后最后完整回归通过。失败记录未计作通过。

本轮完成本机 API 动态团队的基础路径，F12/F13/F14 的具体边界和其他 F01–F21 见下表。原生 CLI 委派/远程 Worker、PTY、workflow、五档操作审批、预览、主题/图像/技能/调度/用量、移动与 IM、Computer Use、完整备份和长期验收继续实施；完整项目目标仍未完成。

## 0.2.0-alpha.7 开发迭代

接续实际 AgentRun，按 F16 保存每轮模型请求身份、根预算、输入摘要、供应商回执、耗时和脱敏输入输出片段。任务详情与单次运行支持状态/字面检索、稳定游标分页和保留历史位置的轮询；交付包包含请求记录。协议见[模型请求追踪协议](./model-request-contract.md)，固定提交的开源参考、取舍及失败记录见[请求追踪来源与自审](./research/model-requests-2026-11-07.md)。

| 检查 | 本轮证据 |
| --- | --- |
| `npm run build`、最后修正后的 `npm run build:core` / `npm run build:web` | 核心 107 项中 106 通过、1 项 Windows POSIX 权限跳过，0 失败/错误；最后的截断标记修正后核心全部重跑通过，最终 Web TypeScript 与生产构建通过 |
| 请求存储、真实 HTTP 与引擎回归 | 请求/预算/运行计数事务故障回滚、持久重开、终态不可覆盖、回执缺失 UNKNOWN、作用域及字面分页；两轮 HTTP 工具请求/供应商身份/已知及缺失用量、HTTP 500/无效协议/断连/取消均不重试；凭据先脱敏再截断、最终长度标记及重启保留旧终态均通过 |
| `npm run test:ui --prefix web` | 最终 21 / 21；1440px/430px 覆盖 UNKNOWN 与 0、状态/检索、历史轮询、返回最新、脱敏输入输出纯文本、单次运行展开/收起及真实 runId 参数；请求回执文案已验证，最终截图已复查，无横向溢出 |
| `npm run test:integration` | 最终 alpha.7 Jar 本机协议 26 / 26；逐轮身份/预算/用量/输入片段、任务/运行筛选、供应商身份、认证及游标边界和交付 ZIP 均覆盖；[Windows 协议报告](./qa/smoke-win32.json) |
| `npm run test:standalone` | 真实 Java 和生产 Web 经同源代理显示 DISPATCHING 请求并核对 AgentRun 归属；客户端退出后同一在途模型请求仍为 1，无页面异常；[Windows 独立运行报告](./qa/standalone-win32.json) |
| `node --test tools/connection.test.cjs` | 3 / 3；API 兼容仍独立于数据库版本 |
| `npm run package:prepared`、`npm run test:packaged` | 最终 Web 构建后的 Windows NSIS alpha.7 生成成功；打包程序 packaged=true、version=alpha.7，禁用外部 Java 后以内置 Java 启动，API 200，无页面异常；[Windows 打包报告](./qa/desktop-packaged-win32.json)。本轮未重复完整安装/卸载验收 |
| 多端 CI | 提交 `07dde3a094be2e7186f6489ed505c9c01e88273a` 的 [run 42377177250](https://github.com/lihe-he/multi-agent/actions/runs/42377177250) 已完成，Windows、macOS、Ubuntu 三项均成功；这是 alpha.7 历史结果 |

schema 仍为 3、API 仍为 1。结束记录不可覆盖，传输中断/在途 HTTP 取消/重启回执缺失均保留 UNKNOWN，不自动重试或重放。缺失用量与 0 分别保存，费用和 CLI 内部调用仍未知；当前输入输出是本机保存的脱敏片段，尚无遥测内容采集开关。本轮完成 F16 的逐轮定位基础，Token 趋势/F21、动态 SubAgent/Teams、远程 Worker、终端与完整 F01–F21/计划验收仍继续实施。

## 0.2.0-alpha.6 开发迭代

按架构迁移第二步建立持久 AgentRun：每次实际模型阶段和独立审查先保存排队身份，再关联操作意图、根预算调用、输入输出版本与原始证据。任务详情和会话活动提供状态筛选、稳定游标分页及来源定位；交付包包含运行记录。协议见 [Agent 运行协议](./agent-run-contract.md)，固定提交的开源来源、设计取舍和失败记录见 [AgentRun 来源与自审](./research/agent-runs-2026-11-07.md)。

| 检查 | 本轮证据 |
| --- | --- |
| `npm run build` | 最终 alpha.6 核心 98 项检查中 97 通过、1 项 Windows POSIX 权限跳过，0 失败/错误；Jar、Web TypeScript 与生产构建通过 |
| 核心生命周期与存储回归 | 覆盖持久重开、独立尝试号、作用域/游标、结束不可覆盖、调用保存故障时根预算与运行计数同时回滚；排队取消不派发且不扣预算、运行/证据关联、预算不足、取消、重启 UNKNOWN 与重复审查均通过 |
| `npm run test:ui --prefix web` | 19 / 19；桌面/430px 覆盖状态筛选、翻页后轮询不跳回、返回最新、原因纯文本及证据展开定位；最终截图已复查，无横向溢出 |
| `npm run test:integration` | 最终 alpha.6 Jar 的本机协议 25 / 25；真实 HTTP 运行身份/计数/证据、会话查询、认证、非法游标/状态、凭据排除和交付 ZIP 均覆盖；[Windows 协议报告](./qa/smoke-win32.json) |
| `npm run test:standalone` | 真实 Java 与生产 Web 经同源代理展示在途 AgentRun，跳转来源任务/运行页后返回会话；退出客户端后在途请求仍为 1、无页面异常；[Windows 独立运行报告](./qa/standalone-win32.json) |
| `node --test tools/connection.test.cjs` | 3 / 3；API 兼容判断保持独立于数据库版本 |
| `npm run package:prepared`、`npm run test:packaged` | Windows NSIS alpha.6 生成成功；打包程序 packaged=true、version=alpha.6，禁用外部 Java 后以内置 Java 启动，API 200、无页面异常；[Windows 打包报告](./qa/desktop-packaged-win32.json)。本轮未重复完整安装/卸载验收 |
| 多端 CI | 提交 `f5ab9660db3a6b4209f8605b531a77fc6c797e94` 的 [run 42360593180](https://github.com/lihe-he/multi-agent/actions/runs/42360593180) 已完成，Windows、macOS、Ubuntu 三项均成功；这是 alpha.6 历史结果 |

schema 仍为 3、API 仍为 1；旧数据不推测补造运行。重启和未知外部效果保留 UNKNOWN，不自动重放；运行成功、审查意见与人工验收分别保存。动态 SubAgent、父子运行、Teams、远程 Worker、F16 请求级追踪和 Token 趋势仍未完成，本轮不代表完整 F01–F21 或计划验收。

## 0.2.0-alpha.5 开发迭代

按 F02 的会话记录检索方向新增项目内跨会话消息搜索。SQLite FTS5 trigram 索引支持连续子串；少于三个 Unicode 码点的查询使用项目消息字面回退。返回结果带会话标题、消息定位和纯文本片段，前端以文本节点高亮。schema 升至 3，旧消息回填派生索引，消息与索引写入处于同一事务。开源来源、自审与范围见[会话检索审查](./research/session-search-2026-11-07.md)。

| 检查 | 本轮证据 |
| --- | --- |
| `npm run build` | 最终 alpha.5 核心 93 项中 92 通过、1 项因 Windows POSIX 权限跳过；Jar、Web TypeScript 与生产构建通过；顶栏快捷键接入后另行 `npm run build:web` 通过 |
| `npm run test:ui --prefix web` | 17 / 17；包含跨会话搜索、关闭会话重新打开、历史阅读不被轮询跳走、消息定位/高亮、全局按钮及 Ctrl/Cmd K；桌面/430px 无横向溢出，截图已复查 |
| `npm run test:integration` | 最终 alpha.5 Jar 的本机协议 24 / 24；真实 HTTP 搜索路由、认证/空查询、大小写、中文短词及 schema=3 均覆盖；[Windows 协议报告](./qa/smoke-win32.json) |
| `npm run test:standalone` | 生产 Web 和真实 Java 经同源代理搜索、重新打开已关闭会话并定位原记录；客户端退出后在途模型请求仍为 1、无页面异常；[Windows 独立运行报告](./qa/standalone-win32.json) |
| `node --test tools/connection.test.cjs` | 3 / 3；附加模式兼容判断仍独立于数据库版本 |
| `npm run package:prepared`、`npm run test:packaged` | Windows NSIS alpha.5 生成成功；打包程序 packaged=true、version=alpha.5，外部 Java 禁用时使用内置 Java 启动，API 200、无页面异常；[Windows 打包报告](./qa/desktop-packaged-win32.json)。本轮不替代完整安装/卸载验收 |
| 多端 CI | 推送后按本轮提交 SHA 核对；不以 alpha.3/alpha.4 历史结果替代 |

F02 在会话消息范围的全文检索已实现；项目文件符号索引、语义检索、跨仓库检索及完整 F01–F21 仍继续实施。本版本不是完整计划验收。

开发中直调 Maven 选择了系统旧 Java，未进入编译；改用项目 Java 选择脚本后完成最终构建。首次中文短语用例漏写了正文中的“话”，预期与字面查询不符，修正为实际连续短语后通过；首次 UI 用例点击到关闭标签按钮，已使用结果区域定位器。自审另修复已关闭会话结果无法打开、定位历史被轮询跳走、Unicode 高亮区间及迁移原子性，并新增故障/浏览器回归。失败尝试不计作通过证据。

首次推送 `30cc344` 的 run `42357045462` 在 Ubuntu 的既有 `modelCrashRequiresReconciliationInsteadOfAutomaticReplay` 用例失败：UNKNOWN 已落库但执行控制仍在 finally 收尾，人工核对正确返回 409。用例现仅对该停止收尾 409 做有界重试，期间断言任务仍为 UNKNOWN；其他异常继续直接失败，产品停止门禁保持原样。该次失败不计作三端验收，修订后的当前提交需重新跑 CI。

后续核验：修订提交 `28ff22834dd7bb3492c55ebc24cfec91b6f655cd` 的 run `42357684175` 已在 Windows、macOS、Ubuntu 全部成功。该结果只对应 alpha.5 修订提交。

## 0.2.0-alpha.4 开发迭代

按 F01/F12 及架构迁移第二步建立项目会话基础：持久标签、重命名、历史分页、幂等笔记、同会话多任务及原始活动来源。创建任务和目标记录原子保存；旧任务迁移保留执行账本。来源与自审见[会话基础审查](./research/session-foundation-2026-11-07.md)，协议见[会话接口](./session-contract.md)。

| 检查 | 本轮证据 |
| --- | --- |
| `npm run build` | 88 项 Java 检查中 87 通过、1 项 Windows POSIX 权限跳过，0 失败/错误；alpha.4 Jar、TypeScript、生产 Web 构建成功 |
| `mvn -B -ntp -f core/pom.xml -Dtest=SessionStoreTest test` | 8 / 8；后补实际 schema=1 且无会话表的迁移回归亦通过；事务故障注入、消息分页、关闭标签不改任务、未来 schema 拒绝及重新打开均覆盖 |
| `npm run test:ui --prefix web`、后补 `sessions.spec.ts` | 全量 13 / 13 后，新增冲突场景；会话套件 5 / 5，原界面 9 项保持通过。桌面/430px 截图已复查，成功流程无错误提示 |
| `node --test tools/connection.test.cjs` | 3 / 3；API 版本与数据库版本分离，拒绝未知协议或退化核心 |
| `npm run test:integration` | 最终 alpha.4 Jar 的本机协议 24 / 24；新增真实会话 HTTP、消息服务端身份、幂等、版本冲突、任务目标来源和活动聚合；[Windows 报告](./qa/smoke-win32.json) |
| `npm run test:standalone` | 真实独立 Java + 生产 Web 经同源代理保存会话/笔记、页面重载、关闭标签后在途任务仍运行；附加桌面退出后仍只有 1 个在途模型请求，无页面异常；[Windows 报告](./qa/standalone-win32.json) |
| `npm run package:prepared` | Windows NSIS alpha.4 已生成；本轮不重复安装/卸载验收 |
| `npm run test:packaged` | alpha.4 打包程序在外部 Java 被禁用时使用内置 Java 启动，API 200、无页面异常；[Windows 打包运行报告](./qa/desktop-packaged-win32.json) |

真实独立生命周期首次发现附加桌面把 schema 当成接口版本，导致连接被拒绝；修复为 `apiVersion=1`、`schemaVersion=2` 后重新构建并验证通过。测试代理原先仅转发 GET，现保存方法、请求体和查询参数，真实写入流程得到覆盖。协议回归中的同目标任务被既有去重门禁拒绝，夹具改为两个不同的真实任务目标，保留产品准入规则。

远端本轮提交和三端 CI 需以推送后当前 SHA 的实际记录为准。F01 的终端/PTY/侧栏拖动、F12 的 Agent 层级，以及 AgentRun/Team/Worker、动态委派、完整备份恢复和其他 F01–F21 要求仍未完成。会话笔记不是自动执行对话，不能以本轮通过替代完整计划验收。

## 0.2.0-alpha.3 开发迭代

本轮补齐 MCP 本地停止确认、容量保留及人工核对门禁；未知外部效果继续保留，已收到的结果不因清理失败丢失。真实 stdio 父子进程取消先复现旧账本错误，再验证修复；受控停止故障和恢复窗口另有回归。开源来源、自审和未覆盖边界见[本地停止审查](./research/mcp-stop-accounting-2026-11-07.md)。全部提交继续使用 `main`。

| 检查 | 当前证据 |
| --- | --- |
| `npm run build` | Java 核心 80 项中 79 通过，0 失败，0 错误，1 因 Windows 不支持 POSIX 权限跳过；alpha.3 Jar、Web TypeScript 与生产构建成功 |
| `PLAYWRIGHT_CHANNEL=msedge npm run test:ui --prefix web` | 9 / 9 通过；包含核对 POST 响应、请求体与恢复按钮 |
| `node --test tools/connection.test.cjs` | 1 / 1 通过 |
| `npm run test:integration` | 最终 alpha.3 Jar 的本机协议流程 22 / 22 通过；[Windows 协议报告](./qa/smoke-win32.json) |
| `npm run test:standalone` | alpha.3 独立 Java、生产 Web、附加桌面生命周期通过；关闭客户端后在途模型请求仍为 1，页面无异常；[Windows 报告](./qa/standalone-win32.json) |
| `npm run package:prepared`、`npm run test:packaged` | Windows NSIS 生成成功；打包程序 alpha.3 在外部 Java 无效时使用内置 Java 启动，API 200，页面无异常；[打包报告](./qa/desktop-packaged-win32.json) |

附加的本地 Chromium 检查未通过启动：起初缺少浏览器，下载直连超时后改用现有本机代理完成安装；Node 单独启动 Chrome 也返回 spawn UNKNOWN，UI 断言尚未执行。此项不计作通过，未修改产品代码来隐藏环境问题。三端 Chromium、打包与运行结果以本次提交的远端 GitHub Actions 实际记录为准。本轮未重跑安装/卸载。

上一版本产品代码加 main 约定的 `4ba1c06` 在 run `42347134703` 中三端全部通过；这条历史结果不替代 alpha.3 验收。完整动态副 Agent、Session/Team/Worker、F01–F21、完整备份恢复及正式发布继续实施，不能以本轮回归替代完整计划验收。

后续核验：alpha.3 提交 `c6281ebe4356eaf9615cf11720f35edc34be0abd` 的 GitHub Actions run `42348756640` 已在 Windows、macOS、Ubuntu 全部成功，包含各端 Chromium、协议、独立生命周期、打包与运行步骤。该证据只对应 alpha.3 提交。

## 0.2.0-alpha.2 开发迭代

全部开发集中在 `main`。按计划书 7.4、8、9.3、9.5 节补齐 MCP 等待取消、模型容量释放、并发回执去重和派发拒绝后等待人工处理；本轮仍不代表完整 M0–M3 验收。开源参照、失败复现、自审与剩余范围见[调度审查](./research/mcp-scheduling-review-2026-11-06.md)。

新增回归使用真实本机 HTTP MCP 端点和受控锁存器，先在旧代码上复现服务等待不可取消和并发动作无法取回确认回执，再验证修复。引擎回归从创建任务、确认执行进入真实 MCP，分别覆盖确认回执和响应丢失；后者使根任务 UNKNOWN，拒绝直接恢复/验收，人工核对后重建引擎并手动恢复仍不重放外部动作。该引擎用例的模型运行器为 mock；实际模型 HTTP 工具循环的终止分支另由 RuntimeIntegrationTest 覆盖，不能据此宣称完整外部端点组合验收。

本轮构建和生命周期脚本原本选择不同 Java：构建选项目内 Java 21，验收误选系统 Java 17并启动失败。已抽出公共运行时选择入口，重跑本地协议与独立生命周期通过；失败记录不计作通过。

| 检查 | 当前证据 |
| --- | --- |
| `npm run build` | Java 核心 76 项中 75 通过、0 失败、0 错误、1 因 Windows 不支持 POSIX 权限而跳过；核心 Jar 与 Web TypeScript/生产构建成功 |
| `npm run test:ui --prefix web` | 9 / 9 通过，无界面代码变化 |
| `node --test tools/connection.test.cjs` | 1 / 1 通过 |
| `npm run test:integration` | 最终 alpha.2 Jar 重跑 22 / 22 通过；[Windows 协议报告](./qa/smoke-win32.json) |
| `npm run test:standalone` | 最终 alpha.2 Jar、生产 Web、附加模式桌面检查通过；客户端退出前后在途模型请求数均为 1，页面无异常；[Windows 生命周期报告](./qa/standalone-win32.json) |
| `npm run package:prepared`、`npm run test:packaged` | Windows NSIS 安装包生成成功；打包程序 alpha.2 在外部 Java 路径无效时使用内置运行时启动，核心 API 200、页面无异常；[Windows 打包报告](./qa/desktop-packaged-win32.json) |

本轮未重跑安装/卸载，macOS/Linux 本轮打包及运行结果以本次提交的远端 CI 为准，不使用 alpha.1 历史报告替代。动态委派、原生 CLI MCP 注入、完整备份恢复、外部服务副作用以及长期负载继续实施。

## 0.2.0-alpha.1 开发迭代

本轮从未完成的 0.2 现场恢复，修复构建脚本语法和 Java 缺失导入。新增独立核心/Web 构建入口、无凭据运行时连接配置、Electron 连接已有核心模式，以及 CLI 配置隔离参数与旧版本拒绝检查。后续迭代已将固定 MCP 动作接入任务创建、Web 确认流程、API 模型工具回路、独立工具预算、操作查询、未知结果核对及版本化重新授权；真实外部服务副作用仍需环境验收。

2026-11-06 Windows 实测：

| 检查 | 结果与证据 |
| --- | --- |
| `npm run build` | 本轮 Java 21 核心 68 项中 67 通过、0 失败、0 错误、1 因不支持 POSIX 跳过；Web TypeScript 与生产构建成功 |
| `npm run test:ui --prefix web` | 9 / 9 通过；运行时代理前缀、凭据与外部地址拒绝、任务与 MCP 管理流程 |
| `node --test tools/connection.test.cjs` | 1 / 1 通过；校验已有核心的地址与独立令牌要求 |
| `npm run test:integration` | 22 / 22 通过；[Windows 报告](./qa/smoke-win32.json)，使用本机协议测试端点 |
| `npm run test:standalone` | [Windows 报告](./qa/standalone-win32.json)：Java 从无源码/npm/Web 的独立目录启动；生产 Web 无桌面桥接可连接、设置与刷新；真实测试任务已进入在途模型请求，关闭浏览器、连接并退出附加模式 Electron 后仍 RUNNING，请求数始终为 1；桌面 Java 路径故意设为无效 |
| `npm run package:prepared`、`npm run test:packaged` | Windows NSIS 安装包构建成功；[打包启动报告](./qa/desktop-packaged-win32.json) 确认 packaged=true、核心版本 0.2.0-alpha.1、外部 Java 路径无效时 API 200、页面无异常并正常退出；本轮未重新执行安装/卸载 |

三端 CI 已增加界面交互、独立生命周期、带 Java 的桌面打包及打包启动检查；配置存在不等于三端验收已经通过，本轮远端实际结果需另外核对。上述证据不能证明外部供应商、完整 CLI 自定义隔离、远程身份/Worker、全部截图业务或长期运行能力。

首次新增 CI（提交 `1aba678`，run `42227764674`）在 macOS 已通过核心、UI 与独立生命周期，DMG 也已生成，但 electron-builder 自动进入发布检查并因缺少 GH_TOKEN 使步骤失败。打包入口已补上 `--publish never`，保持只生成本地产物；不以该次失败运行宣称打包检查全部通过。

后续 run `42228328055` 中 macOS 全部通过；Linux 在 AppImage 已生成后，Xvfb 中 packaged Electron 的 Playwright 启动失败。打包启动检查已补上 Linux 必要的 `--no-sandbox` 参数并启用完整 Electron 输出诊断；以提交后的 Linux CI 为准。

run `42229839029` 验证 Linux 的 `--no-sandbox` 修复成功；随后 macOS UI 用例发现首个同源 API 代理请求时序不稳定。用例现改为从连接对话框确认运行时前缀，再以真实认证请求断言 URL 路径和 bearer 值，并完整等待连接完成。

部署与边界见[独立部署说明](./standalone-deployment.md)，来源和后续依赖见[迭代记录](./research/iteration-foundation-2026-11-06.md)。下面原有验收矩阵和 0.1.0 运行记录继续保留，完整计划尚未完成。

## 状态口径

- **已验证**：已有可复现命令及实际运行结果；范围以证据为准。
- **已实现，待验证**：代码存在，尚未完成相应环境或真实集成检查。
- **部分实现**：具备基础路径，但没有满足该里程碑的完整退出条件。
- **待实现**：尚无实现，或仅有接口与展示。

本地模型测试端点只验证平台协议、工具回路与门禁，不能证明外部供应商可用。模拟事件不能证明原生运行器能力。仅 Windows 上执行的检查不能证明 macOS 或 Linux 兼容。

## 里程碑追踪

| 里程碑 | 产品退出条件 | 当前验收边界 |
| --- | --- | --- |
| M0 架构与可执行性 | 能力探测、计划检查、持久状态与操作账本、崩溃核对、分类资源、预算及锁定；三端进程与凭据验证 | 部分实现；具备契约、计划检查、SQLite 记录及分类容量，三端故障验收待完成 |
| M1 可靠单任务闭环 | 真实项目导入、任务执行、暂停恢复、独立验证审查、人工验收；取消、验证预留、版本证据及必要降级 | 部分实现；具备完整基础路径，真实外部运行器与故障验收仍须逐项验证 |
| M2 三模式与混合接入 | 三种模式真实任务验证，Codex / Claude Code / Java Agent，双向 MCP、等待释放、模板版本、权限交集 | 部分实现；本机 API 动态委派、依赖、权限交集、根预算与容量二等待已通过实际 HTTP/Git 调度。alpha.24 完成 Workflow 路由版本检查、声明输入、模板 v2 安全迁移与提示投影；alpha.25 增加原调用限定内部 `stage_input` 桥；alpha.26 加入 fail-closed OS 沙箱策略接口；alpha.27 增加 Codex/Claude 结构化终态及脱敏持久回执，本机完整核心 752 项（742 通过、0 失败、10 条件跳过）、生产 UI 273/273、最终 Jar 协议 34/34；其 macOS 暂停测试两次失败保留原记录；alpha.28 修正零请求取消结果处理并补充租约与写锁终态断言，准确提交三端 CI 成功。真实官方 CLI 的 MCP 消费、混合接管、真实 OS 强制器、远程节点与完整故障退出矩阵仍待验收；Worker 失联与 alpha.27 macOS 收尾失败的根因仍未确认。 |
| M3 日常使用 | 长期运行、完整备份恢复、未提交修改共存、接管、局部采纳、三端安装及性能验收 | 尚未完成发布验收 |
| M4 效率与扩展 | 对照评测、混合检索、跨仓库、关联重开 | 后续迭代；不计入 M0–M3 完成度 |

## 当前实现边界

- 三种模式提供固定角色阶段，API 阶段可按任务固定定义在运行中实际创建副 Agent；后代使用独立现场、同父依赖和受控采纳，根验证/独立审查/人工验收保留。alpha.23 增加本地 API 的固定版本 Workflow DSL 与独立节点 DAG；alpha.24 增加创建/替换前的路由与输入检查、精确路由版本确认、节点提示投影、适用仓库规则独立提供及对内置模板 v2 的幂等迁移，并防止旧探针结果覆盖新版配置。本机 alpha.24 Windows 清洁核心为 **633 项（623 通过、10 条件跳过）**，Workflow 执行 8/8；生产 UI **272/272**，实际 alpha.24 Jar 本机协议 **33/33**。实现提交 `26b8ded` 的三端 CI 核心各 633 项零失败/错误，适用发行与包内运行步骤成功，具体平台跳过见[终态回执](./qa/alpha24-ci-final-26b8ded.json)。历史本机失败、首次 Windows CI 失败与重跑成功均保留在上文；原生 CLI 混合运行器、远程节点、任意跨核心等待环和完整计划退出条件未完成。
- 生产入口用同一 Jar/JRE 启动实际独立本机 Worker，现场、模型、文件工具和验证经过原领取/回执；核心独占 SQLite、预算、授权和调度。实际子进程心跳、PID/出生时间和核心 PID 分别保存。alpha.11 持久保存原核心会话、启动意图和已观察后代，跨重启先核验原进程与清单覆盖，再核对任务效果；alpha.12 增加本机根 PENDING/CLAIMED 原子领取、未领取保全与 UNKNOWN 核对后新尝试，失联不自动重放。完整操作系统历史树、远程拉取队列与配对仍需扩展。
- API 运行器支持兼容 Chat Completions 的工具调用；Codex 与 Claude Code 有原生命令适配与版本探测。版本探测不会确认登录、模型访问、费用或长期接管能力。
- 每轮 API 请求和 CLI 会话已有持久请求身份、根预算及 AgentRun 归属、脱敏输入输出、供应商回执和可观测用量；缺失回执及远端未知保留 UNKNOWN。Token 趋势、账单核对、CLI 内部请求与内容采集/保留治理仍需扩展。
- API 工具强制路径与只读限制，启用 collaboration 的运行还强制实际能力和多层委派范围；枚举/检索先过滤再计数，窄范围不开放命令/MCP。未启用 collaboration 的历史固定阶段仍走既有路径，不能宣称全部历史权限声明已执行新交集。根约定命令在本机子进程中执行，隔离副本不是操作系统沙箱，适用于可信项目与验证命令。
- API 密钥仅会话内保存。系统凭据服务、账号额度组与自动跨账号接管尚未完成。
- 独立 MCP 客户端支持 HTTP JSON/SSE 和 stdio 协议、服务定义与权限检查、操作去重及未知状态；固定参数动作已接入 API 实现/修复阶段，使用无参数别名、根工具预算和持久操作状态。普通固定阶段及子执行保存实际运行/模型/工具、Worker/核心进程来源，并核对阶段冻结权限，父引用不重复派发；窄范围副任务不开放 MCP。项目专属会话令牌只访问授权项目的只读 RPC；原生 CLI MCP 注入及混合运行器协同仍未完成。
- 项目检索为实时关键词扫描，显示覆盖范围；Lucene 持久符号索引、引用关系、语义检索与检索缓存校准尚未完成。
- 记忆支持项目归属、编辑、停用与修订；自动提炼、完整来源图、跨项目确认偏好和全部缓存失效传播仍需扩展。
- 已有修改可整体复制到独立任务现场，并保全原暂存状态；动态副成果采纳保全父现场后续修改、暂存 blob 和执行位。alpha.19 本机已验证根隔离目录的文件/index 检查点和撤销；alpha.68 已验证原仓库文件级整合队列、逐文件部分采纳、原 index 与未选内容保护，以及未知写入不重放和恢复绑定核对。按文件或代码块选择带入、代码块采纳、组合版本验证/独立复审绑定及完整工作区闭环仍待完成。
- alpha.13 从实际本地/远程 refs 固定提交，独立 clone 与 locked detached worktree 保存原源 HEAD/分支、文件/index 快照和实际 Git 归属；排队源变化零准备/零请求，完整 READY 在原回执和关联核对后复用。alpha.14 已实现独立根写入意图、原Worker实际整次持锁、迟到停止收尾和UNKNOWN核对后新编号，已由其原最终Jar和发行物核对。alpha.15在执行/路径绑定的完整读取后拒绝旧覆盖和删除，原请求关联的完整历史通过本轮准确Jar 9项和Web 79项验收。当前目录执行、跨核心现场协调/一般文件CAS与完整worktree归档恢复继续实施。
- 导出为任务 JSON、补丁及证据 ZIP；它不是数据库、配置和所有成果的一致备份。完整备份恢复、保留策略和磁盘治理仍待实现。
- 已提供构建与桌面打包入口，三端安装、签名分发及长时间负载验收没有因入口存在而自动完成。

## F01–F21 当前追踪

下表记录已验收的alpha.18与alpha.19本机新增范围，三端CI以准确提交回执为准；原[架构审查](./research/current-architecture-audit-2026-11-06.md)保留审查时的历史快照。局部通过与完整需求完成分别记录。

| 编号 | 当前实现与证据 | 保留的工作 |
| --- | --- | --- |
| F01 多会话工作台 | 持久标签、项目切换、历史与笔记、同会话多任务及较矮窗口导航已验；alpha.17 侧栏指针 / 键盘 / 取消 / 同源保存与实际可用宽度通过 23 项，真实开发与发行程序及准确提交三端发行目录完整重开、320px / 收起恢复、原生最小窗口和原身份停止均通过；alpha.22 最终本机页面/联网/终端恢复通过生产 UI 252 项、实际 BFCache 夹具两轮及开发/发行资产原生终端各七组，原会话游标、草稿、shell与排空位置保全，恢复保持仅查看 | 最新三端终端恢复、核心不可达/重启与实际 Java BFCache、操作系统休眠/网卡切换、真实触控与笔和长期负载 |
| F02 全文搜索 | 项目内跨会话消息搜索、Ctrl/Cmd K、纯文本片段和原记录定位已验证 | 文件/符号/语义混合检索及校准 |
| F03 启动现场 | 固定SHA clone/locked detached worktree、READY/根队列及整次原Worker锁已验证；alpha.15执行/路径绑定完整读取、旧覆盖/删除拒绝、重新读取恢复、权限保留及未解决冲突等待，在准确Jar 9项及核心版本13项中验证 | 当前目录执行、跨核心现场协调/一般文件CAS、完整worktree归档恢复、远程队列/配对和完整历史树 |
| F04 Diff 与撤销 | alpha.19文件/index检查点、独立预览、实际原Worker撤销、完整引用ZIP与UNKNOWN恢复已验；准确生产提交三端核心win32 452/darwin与linux 454项、UI196项、真实撤销16项及逐文件撤权均通过。原差异与后续用户修改保全保留；alpha.68 增加原仓库文件级整合队列、逐文件部分采纳、index/未选内容保护及 UNKNOWN 核对，本机范围见 [alpha.68 QA](qa/alpha68-repository-integration-win32.json) | 代码块采纳、组合版本验证/独立复审绑定、根目录外副执行归档及完整 workflow 接续 |
| F05 预览浏览器 | alpha.21本机开发桌面已实现会话/项目/代次隔离、明确端口授权、多标签、真实登录持久化、站点/旧代次清理与撤权销毁；核心8项、Electron21项、完整UI229项及真实主程序九组验收通过，Windows包内JRE/asar发行预览九组通过；alpha.22 最终开发/Windows发行桌面各十组通过，原操作期限、三次启动与12条原身份停止分别核对 | 远程节点端口转发、外部OAuth矩阵、三端发行预览、安装器、三端最终CI与长期负载 |
| F06 五档权限 | 计划确认、文件范围、动态能力交集、未知操作人工核对已验证 | 五档预设、逐操作审批事务、反问和跨设备审批 |
| F07 模型资源 | API/两类原生 CLI 配置与能力探测入口；凭据仅核心会话内 | 正式账号接入核验、系统凭据服务、额度组/跨账号接管及本地模型发现 |
| F08 图像 | 待实现 | 附件、生成/编辑、供应商能力、取消与用量 |
| F09 MCP | HTTP JSON/SSE 响应和 stdio、项目只读令牌、API 固定动作、成功请求与实际 Worker 来源、冻结权限及父去重已验证；实际 stdio 在核心退出后仍存活的原身份、409 新派发门禁、停止和覆盖核对通过最终 Jar 恢复 | 动态参数、原生注入、共享/全局继承、完整历史树及完整传输矩阵 |
| F10 六主题 | 六套 63 变量、持久选择、系统浅深色、首次渲染与存储失败回退；alpha.17 全量 UI 129 项 / 264 视图和分隔器两侧焦点、开发与发行桌面原主题各 12 项，准确提交三端生产四场景 / 主题 12 项 / 侧栏 10 项 / 原生最小窗口 / 完整退出重开均通过；alpha.16 原 CI 与失败保持原记录 | 未覆盖交互状态 / 系统原生控件、完整浏览器 BFCache 生命周期持续核验 |
| F11 技能 | 职责模板可导入和版本固定，不等同于技能安装 | 技能源、许可证/权限/安全状态、隔离安装与回退 |
| F12 活动来源 | 会话/AgentRun/请求/副任务、原Worker/核心PID、根/动作/写入及MCP已验证；alpha.15原请求/工具顺序/参数摘要/读操作关联、long稳定游标、全部根/子/独立审查日志和缺失清单事实通过Web 79项及准确Jar验收，各130条ZIP区分实际回执与旧日志夹具，跨任务/重复审查隔离及旧共享日志409保全通过 | 终端/其他后台活动、完整历史树、远程Worker与长期事件负载 |
| F13 副 Agent | 可视化定义/模型/能力/范围、版本冻结、实际受控委派、数量/深度/预算已验证 | 原生/远程运行器能力与完整生命周期验收 |
| F14 Teams | 实际团队、父子/同父依赖、深度视图、来源消息、等待与采纳已验证 | 完整角色租约、任意 workflow DAG 与跨节点团队 |
| F15 Workflow | alpha.23 已实现版本化 DSL 与固定快照、项目目录/版本 CAS、依赖 DAG、独立节点 Worker/请求/证据来源、候选显式发布及运行记录导出。alpha.24 完成创建/替换前的实际路由与声明输入检查、额外接收者明确版本确认及过期结果拒绝、提示投影与内置模板 v2 幂等迁移；alpha.25 新增任务、代次、节点尝试、输入回执、Worker 领取和权限变化均绑定的内部只读 `stage_input` MCP 桥，`arguments` 可省略。alpha.25 本机 Windows 清洁核心 673 项（663 通过、10 条件跳过），生产 UI 272/272、实际 Jar 协议 34/34；详情见[本机回执](./qa/alpha25-stage-input-win32.json)。 | 真实 Codex/Claude Worker 消费、配置与凭据隔离、外部文件系统沙箱、完整 UNKNOWN/崩溃/预算竞争矩阵、远程节点、任意工作流等待环、长负载及全计划退出条件仍待完成 |
| F16 模型追踪 | 每轮身份、耗时、筛选/游标、供应商回执与脱敏片段已验证 | 内容采集开关/保留、CLI 内部事实及账单核对 |
| F17 Computer Use | 待实现 | 三端原生能力与系统授权分别验收 |
| F18 桌面宠物 | 待实现 | 默认关闭、随任务动作、自定义和权限隔离 |
| F19 移动端 | 待实现 | 设备配对/撤销、H5/App、远程审批与熄屏验收 |
| F20 IM | 待实现 | 各平台正式连接器、身份/项目绑定、回调去重与能力矩阵 |
| F21 定时与用量 | 根调用预算及逐请求可观测 Token 已保存；alpha.30 项目用量趋势已交付子集；alpha.31 本机持久每日调度通过定向/核心/协议与 UI 验收；alpha.32 增加调度管理 UI、occurrence 历史、幂等审计单次恢复、现有 task 账本核对和高级模板保留，本机 Maven 813 项、JAR 协议 36 项、完整 UI 294 项通过；准确提交 eac28b77 的 CI Run 46111132645 已在 Ubuntu、Windows、macOS 三平台终态成功，详见 alpha.32 QA | 跨核心/远程协调、完整恢复与长负载；供应商计费核对与完整 F21 验收 |

## 场景覆盖表

自动化用例通过后只把相应局部行为记为已验证；其余条件继续保留。

| 场景 | 检查重点 | 验收方式 / 状态 |
| --- | --- | --- |
| T01 | DAG 循环、输入产物、权限、角色及资源约束 | 单元测试及 HTTP 循环计划拒绝已通过 |
| T02 | 重复任务与非成功结束 | 同目标提示、并发建单、原任务回查、部分交付、停止投入、重复失败后重新规划和验收计数已验证。跨分支成果的适用性仍需核对。[建单回执](qa/alpha103-duplicate-goals.json) [交付回执](qa/alpha104-partial-delivery.json) [停止回执](qa/alpha105-stop-decision.json) [重新规划](qa/alpha106-repair-replan.json) |
| T03–T05 | 模式选择、独立圆桌、流水线失败返回 | 三种固定阶段、本机 API 动态委派及独立提案/审查隔离已通过实际协议/Git 回归；真实外部运行器另验 |
| T06、T16、T20–T21 | 固定上下文、缓存失效、记忆撤回、策略版本 | 记忆修订、新任务排除失效记忆及验收时编辑/撤回竞争拒绝通过；完整缓存传播待实现 |
| T07–T08 | 委派权限交集、MCP 身份与定义 | 动态定义版本/路由锁定、实际能力与范围交集、越界读写/命令/MCP 拒绝、固定动作原来源与父去重引用已通过；原生/远程运行器另验 |
| T09–T10 | 结果未知与崩溃边界 | 状态/存储故障、原进程和在途 HTTP/stdio 的最终 Jar 恢复 11 / 11、根队列 13 / 13 通过；alpha.13 原 Worker 保存 READY 并 ACK 后 task 回执落库失败、普通 Jar 重开、原 UNKNOWN/预算和同 owner 新尝试复用通过，人工部分 PREPARED 保全另验；完整外部供应商及崩溃组合待验 |
| T11–T12 | 根取消及限制覆盖所有后代 | 实际子 HTTP 取消/重开保留 UNKNOWN、停止后无新增请求、两层递归/累计上限、根预算与验证预留通过；跨账号/原生接管另验 |
| T13–T15 | 语义冲突、版本变化、验证规则变更 | 已验证二进制内容和 Git 执行位指纹、独立审查副本篡改拒绝、交付版本门禁及所选 OpenAPI、SQL 迁移、配置等变化的预警。alpha.107 对识别到的检查文件和断言变更逐文件核对原检查点与审查依据。实际调用方、完整迁移历史和更广泛的检查语义仍待核对。[整合范围](repository-integration-contract.md#所选组合的语义预警) [检查变更](qa/alpha107-verification-changes.json) |
| T17 | 原暂存、未暂存、未跟踪修改共存 | 已验原 index 和未选内容保留、重命名与文件目录互换、分块采纳、组合版本独立复审、过期组合拒绝及重启后导出。未知采纳需核对原结果，完整故障恢复和更广泛的兼容性分析待验。[现场与整合回执](qa/alpha102-workspace-copy.json) |
| T18–T19 | 生命周期、磁盘、完整备份恢复 | Windows 进程与文件故障；其他系统待验证 |
| T22–T23 | 效率评测、实验预算与隔离 | 未开展付费评测，不报告收益数字 |
| T24 | Windows / macOS / Linux 安装及中文空格路径 | 三端完整验收待完成 |
| T25–T26 | 模型容量二推进、等待环与取消 | 实际调度/HTTP 场景中两个父执行者释放容量、两个子请求同时前进；同父已创建依赖限制、整体资源申请及等待取消通过。远程租约/任意 workflow 等待环与原生挂起仍需验证 |
| T27–T28 | 验证预留、平台开销、硬锁定 | 预算不可越界、已用预留不重复扣算、无额度不发请求及硬锁定拒绝通过 |
| T29–T30 | 基线失败与有限复现，保留全部结果 | alpha.108 增加逐命令基线对照、原始输出与版本环境回查。alpha.109 对相同命令、版本及记录环境中的相反结果最多追加两次，准备意图按根归属持久计数。alpha.110 分别核对各次原执行、派发、租约和 Worker 回执，重新验证后的历史对照沿用根计数，保留相同版本历史失败。完整环境固定和全部归因组合继续验收。[对照回执](qa/alpha108-baseline-comparison.json) [有限复现](qa/alpha110-verification-history.json) |
| T31 | 索引覆盖、来源与无语义服务的降级 | 已有源码捕获、关键词查询、授权范围内的任务工作区检索及异步队列，桌面跨文件、有效记忆和本项目会话检索逐来源保留覆盖。alpha.51 绑定关键词选材与实际请求；alpha.52 增加 ROOT TypeScript SOURCE 的符号/定义/引用诊断及独立人工反馈。alpha.53 建立固定关键词质量基线并保留缺口；alpha.54 增加公共项目/任务符号名称查询与项目选材，实际请求和 READY 往返分别验收；alpha.56 已交付同视图公共定义/引用续查、原捕获输入核验及异步重试。语义混合检索、多语言、完整质量指标及按冷热缓存配置计算的固定对照评测继续实施，完整 T31 未退出。 |
| T32 | 职责模板版本与权限 | 导入未支持权限拒绝、任务固定版本、Markdown 交换、历史预览与明确回退已验；alpha.59/65/67 已分别验证候选 read/search/write、verify 及单层受控 delegate 试运行和明确发布。alpha.71 补充固定 MCP 选择、根执行授权、原始回执与明确发布，本机确定性模型及 HTTP/STDIO echo 场景通过 19 项。外部业务质量、真实混合 CLI 和完整 T32 继续验收。[MCP 试运行记录](qa/alpha71-mcp-trial-win32.json) |
| T33–T34 | 必要降级、持久事件续读、负载下控制响应 | SQLite 重开、有界分页与游标续读通过。alpha.111 核对任务详情的在途读取取消、恢复和错误提示，实包追加 20,000 条持久活动并完成 101 页追赶，8 路短时读取下等待输入任务可明确取消。长期混合负载、运行中写入者停止及全故障组合待验。[续读回执](qa/alpha111-task-recovery.json) |
| T35–T36 | 跨仓库与验收重开 | M4，待实现 |

## 可重复的集成验收

`tools/smoke-test.mjs` 使用临时目录创建独立 Git 样例仓库，启动仅用于测试的本机模型端点，并通过已启动核心的 HTTP API 执行测试。

样例任务修改 `src/greeting.txt`，运行固定命令核验文件，随后经过独立审查和人工验收接口。覆盖流水线、负责人模式和圆桌固定阶段；检查独立提案输入、根调用预算、项目原目录未被改写、验证结果绑定版本、事件续读、令牌校验、硬锁定、计划错误与验收门禁。

alpha.8 起另使用实际根任务委派实现副任务和依赖只读副任务，保全父新增文件、采纳副成果、发送来源消息、共享根模型/MCP 预算；解压实际 ZIP 核对团队、采纳、消息、请求和 MCP 原来源。alpha.9 同时核对实际 Worker/租约、绑定/节点版本与去除领取摘要的执行导出；alpha.10 进一步核对独立 Worker 与核心的不同 PID、原出生时间、子进程管道心跳和模型/MCP 执行来源。生产独立 Web 经同源代理完成团队界面与消息重载，关闭客户端时在途子请求及其 Worker 租约保持同一编号且不重复派发，随后继续完成交付。

alpha.11 的 `npm run test:recovery` 另使用同一最终 Jar 与生产 Web，在真实 stdio 工具和 HTTP 模型请求在途时只终止核心，再打开同一数据目录。核对原进程存活、UNKNOWN/预算/来源保全和 409 门禁；有界等待原进程清单确认停止、分别保存覆盖与任务效果依据，再次重启检查持久记录，新任务完成后解压原 ZIP。失败先保全当时事实，最后核心与原夹具独立确认退出后才保存成功报告，完整历史树和外部供应商仍另行验收。

脚本还会在审查完成后改变样例现场，确认验收和导出均拒绝旧版本证据；恢复相同内容后再验收。实际验证子进程会检查它没有继承平台启动令牌。在真正发起一个延迟模型请求后取消，允许按适配器实际情况保留结果未知，而不把取消请求等同于远端效果撤销。

测试端点的响应与工具请求是确定性构造，目的是检查 Java 运行器是否真实读写隔离工作目录和执行命令。它不衡量模型能力，也不表示已经使用真实 Codex、Claude Code 或外部 API 完成任务。测试会消耗配置的测试调用次数，但不会调用外部付费模型。

测试产生的仓库、工作目录、事件与核心数据应使用独立数据目录保留供排查。不要把测试数据目录指向日常项目。报告默认写入样例临时目录；CI 启动入口另写入 `docs/qa/smoke-<platform>.json`，直接调用脚本可通过 `WORKBENCH_REPORT_PATH` 指定副本位置。报告只保存调用元信息与检查结果，并替换可能出现在失败信息中的启动令牌和测试密钥。

## 实际运行记录

2026-11-05 在 Windows、Java 21.0.13、Maven 3.9.11、本地 Git 与 Node.js 环境完成以下检查：

| 检查 | 命令 / 证据 | 结果 |
| --- | --- | --- |
| Java 核心测试与打包 | `mvn -q test package`；Maven Surefire 报告 | 60 / 60 通过，0 失败、0 错误、0 跳过；覆盖计划/预算/资源、SQLite、执行门禁、本机鉴权、运行器及 MCP |
| 全链路本地协议验收 | `node tools/ci-smoke.mjs`；[Windows 报告](./qa/smoke-win32.json) | 最终核心 22 / 22 通过；三模式实际读写、命令、独立审查、人工验收、版本变更后导出拒绝及项目命令不继承控制令牌 |
| 运行器与交付补丁 | 完整 Java 测试中的 `RuntimeIntegrationTest` | 11 / 11 通过；含二进制及无末尾换行补丁往返、新暂存文件、内容边界编码、Git 可执行位及工具 UNKNOWN |
| 独立 MCP 模块 | 完整 Java 测试中的 `McpIntegrationTest` | 11 / 11 通过；HTTP JSON/SSE、真实 stdio 进程、身份/定义/权限、固定动作原子预算与去重、响应丢失 UNKNOWN 与控制令牌不继承 |
| 脚本语法 | `node --check tools/smoke-test.mjs` | 通过 |
| 前端构建与界面夹具 | `npm run build --prefix web`、`npm run test:ui --prefix web` | 构建通过，7 / 7 界面测试通过；包括 MCP 项目令牌生命周期与不写浏览器存储 |
| Windows 打包程序 | `WORKBENCH_EXPECT_PACKAGED=1`、`node tools/desktop-smoke.cjs`；[报告](./qa/desktop-packaged-win32.json) | 打包状态为真；故意设置无效外部 Java 路径后，本机 API 200、存储健康、页面无异常、正常退出 |

发布前另修正了跨平台权限测试：index 模式场景显式关闭 `core.filemode`，新增真实 POSIX 0644→0755 的权限场景。仅定向运行这两项，Windows 结果为 1 通过、1 因无 POSIX 权限支持跳过；生产 Jar 未变化，不把它记作全量 61 项已运行。POSIX 实际结果以三端 CI 为准。

Windows 安装包打包成功，程序内含 Java 21。打包启动测试曾发现裁剪运行时缺少 `java.security.jgss`，现已将运行时模块集扩为 `java.se` 及必要 JDK 扩展，并使用该内置运行时再次执行完整本地协议流程，22 / 22 通过。该次报告覆盖了前述报告副本，完整样例位于 `C:\Users\ZENGQI~1\AppData\Local\Temp\agent-workbench-smoke-2w1I8u`。安装器尚未签名，不能据此声称正式分发与三端支持完成。

打包前独立审查的完整样例与交付包保留在本机 `C:\Users\ZENGQI~1\AppData\Local\Temp\agent-workbench-smoke-AzmhZO`。22 项检查全部通过，实际发起 37 次本地模型协议请求。报告不包含启动令牌或 API 密钥。流水线交付包包含任务、补丁、操作账本与事件；任务为 `COMPLETED`，基线、验证及审查记录均为 `PASSED`，审查状态为 `APPROVED`，代码版本与审查版本一致。本轮使用系统默认 TEMP/TMP，测试核心自动启动和关闭。仓库中的报告副本已由上述内置运行时验收更新。

Windows 安装器已完成当前用户静默安装，目标路径含中文和空格；安装后的程序在外部 Java 路径无效时启动成功，核心 API 200、页面无异常并正常退出。安装验收使用独立数据目录。随后卸载返回 0，已确认测试程序移除，安装与卸载结果见[报告](./qa/installer-win32.json)。安装测试时 `/D` 参数必须引用完整路径，未引用的路径会被安装器参数处理截断到第一个空格。

Java 测试使用 Windows junction 覆盖重解析点穿越拒绝，未以缺少创建符号链接的权限跳过这项检查。测试期间发现并修复了 JDK 21 在 Windows 短格式临时路径上的本地管道初始化、Git 标准错误混入文件清单、UTF-8 分块读取及元数据截断问题。

交付补丁测试将新增二进制文件、含空格文件名和没有末尾换行的文本应用到同一基线的新克隆，重新计算内容指纹并确认完全一致。包含敏感文件的变更与超过读取上限的补丁拒绝导出，不能交付截断内容。

最后一轮回归还检查：内容指纹不能把文件字节误当成另一条文件记录；Git 可执行模式变化会改变交付版本；模型内部命令返回未知后保留未知账本并停止后续请求；同一数据目录不能被第二个 Java 进程同时持有；基线失败、独立审查副本变化及验收前记忆撤回均不能被忽略。这些具体回归通过不等于所有故障场景已完成验收。

## 首版发布前剩余检查

1. 使用用户配置的真实端点与原生 CLI 分别验证能力声明、停止边界、授权和费用字段。
2. 对启动前后、工具响应丢失、核心存储不可写和旧进程未停止进行故障注入。
3. 执行容量二、相互依赖与取消竞争，验证没有失去写入归属或无限等待。
4. 验证完整备份恢复、引用完整性、磁盘不足与清理策略。
5. 实测三端安装包，包含中文与空格路径、休眠、托盘退出和长时间运行。
6. 记录声明设备、任务并发、日志速率及持续时间后，再进行性能验收。

M0–M3 的完整退出条件全部满足后才能标记首个日常使用版本完成。测试失败、未知与未覆盖项不以用户验收或后续偶然成功改写。
